package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoNumericKernel
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * Compiled JVM bytecode handle for a [DynamoModule], retaining its emitted `.class` bytes,
 * isolated [DynamoClassLoader], loaded [Class] instances, and cache-hit status, and releasing
 * all strong class/method/context/byte references upon [close].
 */
class JvmCompiledModule(
    override val declaration: DynamoModule,
    override val tier: DynamoExecutionTier,
    functions: Map<String, DynamoCompiledFunction>,
    classBytes: Map<String, ByteArray>,
    val classLoader: DynamoClassLoader,
    loadedClasses: Map<String, Class<*>>,
    val cacheHit: Boolean,
    val stats: DynamoExecutionStats = DynamoExecutionStats(),
    functionsByName: Map<String, DynamoCompiledFunction> = emptyMap(),
    topLevelInitFn: DynamoCompiledFunction? = null,
    private val moduleContext: JvmHooksContext.ModuleContext? = null,
    val cacheKey: String? = null
) : DynamoCompiledModule, AutoCloseable {
    private val lifecycleLock = Any()
    private val mutableFunctions = LinkedHashMap(functions)
    private val mutableClassBytes = LinkedHashMap(classBytes)
    private val mutableLoadedClasses = LinkedHashMap(loadedClasses)
    private val mutableFunctionsByName = LinkedHashMap(functionsByName)
    private var mutableTopLevelInitFn: DynamoCompiledFunction? = topLevelInitFn

    @Volatile
    var isClosed: Boolean = false
        private set

    override val functions: Map<String, DynamoCompiledFunction>
        get() = synchronized(lifecycleLock) { LinkedHashMap(mutableFunctions) }

    val classBytes: Map<String, ByteArray>
        get() = synchronized(lifecycleLock) { LinkedHashMap(mutableClassBytes) }

    val loadedClasses: Map<String, Class<*>>
        get() = synchronized(lifecycleLock) { LinkedHashMap(mutableLoadedClasses) }

    override fun getFunction(idOrName: String): DynamoCompiledFunction? = synchronized(lifecycleLock) {
        if (isClosed) return null
        mutableFunctions[idOrName] ?: mutableFunctionsByName[idOrName]
    }

    fun resolveDirectMethodHandle(functionIdOrName: String): MethodHandle? {
        val fn = getFunction(functionIdOrName) as? JvmCompiledFunction ?: return null
        val ctx = moduleContext ?: return null
        if (ctx.classLoaderOrNull() == null) return null
        return JvmDynamoRuntimeSupport.resolveMethodHandle(fn.binding, ctx)
    }

    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? {
        val fn = synchronized(lifecycleLock) {
            if (isClosed) {
                throw DynamoException(this, "JvmCompiledModule '${declaration.name}' has been closed")
            }
            mutableFunctions[idOrName] ?: mutableFunctionsByName[idOrName]
                ?: throw NoSuchElementException("Function '$idOrName' not found in JVM module '${declaration.name}'")
        }
        return fn.invoke(args, receiver)
    }

    override fun executeTopLevelInit(): Any? {
        val initFn = synchronized(lifecycleLock) {
            if (isClosed) {
                throw DynamoException(this, "JvmCompiledModule '${declaration.name}' has been closed")
            }
            mutableTopLevelInitFn
        }
        return initFn?.invoke() ?: Unit
    }

    override fun resolveNumericKernel(idOrName: String): DynamoNumericKernel? {
        val fn = getFunction(idOrName) as? JvmCompiledFunction ?: return null
        val decl = fn.declaration
        val params = decl.params
        val firstType = params.firstOrNull()?.type
        val passArenaParam = firstType != null && !firstType.isPrimitiveNumeric() && firstType != DynamoType.Str
        val fastInvoker = if (fn.binding.isStatic && !fn.binding.hasCapturesParam && !decl.isGenerator && !decl.isAsync) {
            resolveDirectMethodHandle(idOrName)?.let { mh ->
                buildFastKernelInvoker(mh, passArenaParam)
            }
        } else {
            null
        }
        return object : DynamoNumericKernel {
            override val name: String = decl.name

            override fun invokeArena(arena: DynamoLinearArena, iArg0: Int, iArg1: Int, fArg0: Double): Int {
                if (isClosed) {
                    throw DynamoException(this@JvmCompiledModule, "JvmCompiledModule '${declaration.name}' has been closed")
                }
                if (fastInvoker != null) {
                    fn.recordDirectInvocation()
                    return JvmDynamoRuntimeSupport.withArena(arena) {
                        fastInvoker(arena, iArg0, iArg1, fArg0)
                    }
                }
                val callArgs: Array<Any?> = if (passArenaParam) {
                    arrayOf(arena, iArg0, iArg1, fArg0)
                } else {
                    arrayOf(iArg0, iArg1, fArg0)
                }
                val raw = JvmDynamoRuntimeSupport.withArena(arena) {
                    fn.invoke(callArgs, null)
                }
                return when (raw) {
                    null, Unit -> 0
                    is Int -> raw
                    is Number -> raw.toInt()
                    is Boolean -> if (raw) 1 else 0
                    else -> DynamoValueCodec.toInt(raw)
                }
            }
        }
    }

    private fun buildFastKernelInvoker(
        mh: MethodHandle,
        passArenaParam: Boolean
    ): ((DynamoLinearArena, Int, Int, Double) -> Int)? {
        val mt = mh.type()
        val pCount = mt.parameterCount()
        val canonicalParams = arrayOf<Class<*>>(
            DynamoLinearArena::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Double::class.javaPrimitiveType!!
        )
        val adaptedBase: MethodHandle = if (passArenaParam) {
            if (pCount !in 1..4) return null
            for (i in 0 until pCount) {
                if (!canAdaptKernelParam(canonicalParams[i], mt.parameterType(i))) return null
            }
            if (pCount < 4) {
                MethodHandles.dropArguments(mh, pCount, *canonicalParams.copyOfRange(pCount, 4))
            } else {
                mh
            }
        } else {
            if (pCount !in 0..3) return null
            for (i in 0 until pCount) {
                if (!canAdaptKernelParam(canonicalParams[i + 1], mt.parameterType(i))) return null
            }
            val withTrailing = if (pCount < 3) {
                MethodHandles.dropArguments(mh, pCount, *canonicalParams.copyOfRange(1 + pCount, 4))
            } else {
                mh
            }
            MethodHandles.dropArguments(withTrailing, 0, DynamoLinearArena::class.java)
        }

        val canonicalVoid = MethodType.methodType(Void.TYPE, canonicalParams)
        return when (val retType = mt.returnType()) {
            Int::class.javaPrimitiveType -> {
                val typed = adaptedBase.asType(MethodType.methodType(retType, canonicalParams))
                val invoker: (DynamoLinearArena, Int, Int, Double) -> Int = { arena, i0, i1, f0 ->
                    typed.invokeExact(arena, i0, i1, f0) as Int
                }
                invoker
            }
            Long::class.javaPrimitiveType -> {
                val typed = adaptedBase.asType(MethodType.methodType(retType, canonicalParams))
                val invoker: (DynamoLinearArena, Int, Int, Double) -> Int = { arena, i0, i1, f0 ->
                    (typed.invokeExact(arena, i0, i1, f0) as Long).toInt()
                }
                invoker
            }
            Double::class.javaPrimitiveType -> {
                val typed = adaptedBase.asType(MethodType.methodType(retType, canonicalParams))
                val invoker: (DynamoLinearArena, Int, Int, Double) -> Int = { arena, i0, i1, f0 ->
                    (typed.invokeExact(arena, i0, i1, f0) as Double).toInt()
                }
                invoker
            }
            Float::class.javaPrimitiveType -> {
                val typed = adaptedBase.asType(MethodType.methodType(retType, canonicalParams))
                val invoker: (DynamoLinearArena, Int, Int, Double) -> Int = { arena, i0, i1, f0 ->
                    (typed.invokeExact(arena, i0, i1, f0) as Float).toInt()
                }
                invoker
            }
            Short::class.javaPrimitiveType -> {
                val typed = adaptedBase.asType(MethodType.methodType(retType, canonicalParams))
                val invoker: (DynamoLinearArena, Int, Int, Double) -> Int = { arena, i0, i1, f0 ->
                    (typed.invokeExact(arena, i0, i1, f0) as Short).toInt()
                }
                invoker
            }
            Byte::class.javaPrimitiveType -> {
                val typed = adaptedBase.asType(MethodType.methodType(retType, canonicalParams))
                val invoker: (DynamoLinearArena, Int, Int, Double) -> Int = { arena, i0, i1, f0 ->
                    (typed.invokeExact(arena, i0, i1, f0) as Byte).toInt()
                }
                invoker
            }
            Boolean::class.javaPrimitiveType -> {
                val typed = adaptedBase.asType(MethodType.methodType(retType, canonicalParams))
                val invoker: (DynamoLinearArena, Int, Int, Double) -> Int = { arena, i0, i1, f0 ->
                    if (typed.invokeExact(arena, i0, i1, f0) as Boolean) 1 else 0
                }
                invoker
            }
            Void.TYPE -> {
                val typed = adaptedBase.asType(canonicalVoid)
                val invoker: (DynamoLinearArena, Int, Int, Double) -> Int = { arena, i0, i1, f0 ->
                    typed.invokeExact(arena, i0, i1, f0)
                    0
                }
                invoker
            }
            else -> {
                val typed = adaptedBase.asType(MethodType.methodType(Any::class.java, canonicalParams))
                val invoker: (DynamoLinearArena, Int, Int, Double) -> Int = { arena, i0, i1, f0 ->
                    val raw: Any? = typed.invokeExact(arena, i0, i1, f0)
                    when (raw) {
                        null, Unit -> 0
                        is Int -> raw
                        is Number -> raw.toInt()
                        is Boolean -> if (raw) 1 else 0
                        else -> DynamoValueCodec.toInt(raw)
                    }
                }
                invoker
            }
        }
    }

    private fun canAdaptKernelParam(from: Class<*>, to: Class<*>): Boolean {
        if (from == to) return true
        if (to == Any::class.java) return true
        return when (from) {
            Int::class.javaPrimitiveType -> to == Long::class.javaPrimitiveType ||
                to == Float::class.javaPrimitiveType ||
                to == Double::class.javaPrimitiveType ||
                to == java.lang.Integer::class.java ||
                to == Number::class.java
            Double::class.javaPrimitiveType -> to == java.lang.Double::class.java ||
                to == Number::class.java
            else -> false
        }
    }

    override fun close() {
        synchronized(lifecycleLock) {
            if (isClosed) return
            isClosed = true
            mutableFunctions.clear()
            mutableFunctionsByName.clear()
            mutableClassBytes.clear()
            mutableLoadedClasses.clear()
            mutableTopLevelInitFn = null
        }
        moduleContext?.clear()
        classLoader.close()
    }
}
