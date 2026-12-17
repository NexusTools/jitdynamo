package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class ModTestHooks : DynamoRuntimeHooks {
    val globals = HashMap<String, Any?>()

    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = null
    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = false
    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? = null
    override fun dynamicConcat(left: Any?, right: Any?): Any? = "$left$right"
    override fun isTruthy(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)
    override fun typeOf(value: Any?): String = "any"
    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean = false
    override fun cast(value: Any?, targetType: DynamoType): Any? = DynamoValueCodec.coerceToType(value, targetType)
    override fun getProperty(target: Any?, name: String): Any? = null
    override fun setProperty(target: Any?, name: String, value: Any?) {}
    override fun deleteProperty(target: Any?, name: String): Boolean = false
    override fun getIndex(target: Any?, index: Any?): Any? = null
    override fun setIndex(target: Any?, index: Any?, value: Any?) {}
    override fun deleteIndex(target: Any?, index: Any?): Boolean = false
    override fun getStatic(ownerAndMember: String): Any? = null
    override fun setStatic(ownerAndMember: String, value: Any?) {}
    override fun callDirect(functionName: String, args: Array<Any?>): Any? = null
    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? = null
    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? {
        @Suppress("UNCHECKED_CAST")
        return (callee as (Array<Any?>) -> Any?)(args)
    }
    override fun construct(callee: Any?, args: Array<Any?>): Any? = null
    override fun newObject(className: String?): Any = Any()
    override fun newArray(elements: Array<Any?>): Any = elements
    override fun newInstance(className: String, args: Array<Any?>): Any = Any()
    override fun createClosure(function: DynamoFunctionDecl, captures: Array<Any?>, executor: (Array<Any?>) -> Any?): Any = executor
    override fun allocCell(initialValue: Any?): Any = arrayOf(initialValue)
    override fun loadCell(cell: Any?): Any? = (cell as Array<*>)[0]
    override fun storeCell(cell: Any?, value: Any?) {
        @Suppress("UNCHECKED_CAST")
        (cell as Array<Any?>)[0] = value
    }
    override fun loadEnv(name: String): Any? = globals[name]
    override fun storeEnv(name: String, value: Any?) {
        globals[name] = value
    }
    override fun defineEnv(name: String, value: Any?) {
        globals[name] = value
    }
    override fun wrapException(throwable: Throwable): Any? = throwable
    override fun toThrowable(value: Any?): Throwable = value as? Throwable ?: DynamoException(value)
    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean = true
    override fun awaitValue(value: Any?): Any? = value
}

@JestSuite
val dynamoGeneratorAndModuleTestSuite = jestSuite("DynamoGeneratorAndModuleTest") {
    val verifier = DynamoIrVerifier()

    it("generatorSupportsIteratorLookaheadExhaustionAndReturnVoid") {
        val genFn = DynamoIrBuilder("seq_gen", returnType = DynamoType.Void, isGenerator = true).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val rUnused = allocReg(DynamoType.Dynamic)
            constI64(rA, 10L)
            constI64(rB, 20L)
            yieldValue(rUnused, rA)
            yieldValue(rUnused, rB)
            retVoid()
        }.build()
        verifier.verify(genFn)

        val interpreter = DynamoInterpreter(ModTestHooks())
        val gen1 = interpreter.execute(genFn) as DynamoGenerator
        expect(gen1.finalValue).toBeNull()
        expect(gen1.hasNext()).toBe(true)
        expect(gen1.hasNext()).toBe(true) // lookahead cached
        expect(gen1.next()).toBe(10L)
        // Mix hasNext() lookahead with step()
        expect(gen1.hasNext()).toBe(true)
        expect(gen1.step()).toEqual(DynamoGeneratorStep(20L, done = false))
        expect(gen1.hasNext()).toBe(false)
        expect(gen1.isDone).toBe(true)
        expect(gen1.finalValue).toBe(Unit)
        expect(gen1.step()).toEqual(DynamoGeneratorStep(Unit, done = true))
        expect { gen1.next() }.toThrow(NoSuchElementException::class)
    }

    it("interpreterModuleHandlesTopLevelInitFunctionLookupAndNestedClosures") {
        val hooks = ModTestHooks()
        val interpreter = DynamoInterpreter(hooks)

        val initFn = DynamoIrBuilder("top_init", returnType = DynamoType.Str).apply {
            val rV = allocReg(DynamoType.Str)
            constStr(rV, "initialized")
            defineEnv("status", rV)
            ret(rV)
        }.build()

        val inner = DynamoIrBuilder("leaf", returnType = DynamoType.I64).apply {
            val rCap = allocReg(DynamoType.I64)
            loadParam(rCap, 0) // loads capture when params is empty
            ret(rCap)
        }.build()

        val mid = DynamoIrBuilder("mid", returnType = DynamoType.I64).apply {
            val rCap = allocReg(DynamoType.I64)
            val rFn = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.I64)
            loadParam(rCap, 0)
            makeClosure(rFn, "leaf", intArrayOf(rCap))
            callDynamic(rOut, rFn)
            ret(rOut)
            addNestedFunction(inner)
        }.build()

        val module = DynamoModule(
            name = "mod_a",
            functions = listOf(mid),
            topLevelInit = initFn
        )
        verifier.verifyModule(module)

        val compiledMod = interpreter.compileModule(module)
        expect(compiledMod.tier).toBe(DynamoExecutionTier.INTERPRETER)
        expect(compiledMod.executeTopLevelInit()).toBe("initialized")
        expect(hooks.globals["status"]).toBe("initialized")
        expect(compiledMod.getFunction("mid")).toBeNotNull()
        expect(compiledMod.functions.size).toBe(3)
        expect(compiledMod.getFunction("missing")).toBeNull()
        expect { compiledMod.invokeFunction("missing") }.toThrow(IllegalArgumentException::class)

        // Execute with explicit captures directly on DynamoInterpreter
        expect(interpreter.execute(mid, captures = arrayOf(77L))).toBe(77L)
        expect(interpreter.execute(mid, captures = arrayOf(77L))).toBe(77L)

        // compileFunction identity caching
        expect(interpreter.compileFunction(mid)).toBe(interpreter.compileFunction(mid))

        // Module without topLevelInit returns Unit
        val emptyInitMod = interpreter.compileModule(DynamoModule("no_init", functions = listOf(initFn)))
        expect(emptyInitMod.executeTopLevelInit()).toBe(Unit)
    }

    it("interpreterRunsInternalNonExportedClassConstructorsAndSuperChainOnNewInstance") {
        val fieldsByObj = HashMap<Any, HashMap<String, Any?>>()
        val fieldHooks = object : DynamoRuntimeHooks by ModTestHooks() {
            override fun newObject(className: String?): Any = Any().also { fieldsByObj[it] = HashMap() }
            override fun getProperty(target: Any?, name: String): Any? = fieldsByObj[target]?.get(name)
            override fun setProperty(target: Any?, name: String, value: Any?) {
                fieldsByObj.getOrPut(target ?: return) { HashMap() }[name] = value
            }
        }
        val interpreter = DynamoInterpreter(fieldHooks)
        val baseCtorFn = DynamoIrBuilder("BaseInternal__init", params = listOf(com.nexustools.jitdynamo.ir.DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.Void).apply {
            val rSelf = allocReg(DynamoType.Ref("BaseInternal"))
            val rX = allocReg(DynamoType.I64)
            loadThis(rSelf)
            loadParam(rX, 0)
            setField(rSelf, "baseVal", rX)
            retVoid()
        }.build()
        val subCtorFn = DynamoIrBuilder("SubInternal__init", params = listOf(com.nexustools.jitdynamo.ir.DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.Void).apply {
            val rSelf = allocReg(DynamoType.Ref("SubInternal"))
            val rB = allocReg(DynamoType.I64)
            val rTwo = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            loadThis(rSelf)
            getField(rB, rSelf, "baseVal")
            constI64(rTwo, 2L)
            addI64(rSum, rB, rTwo)
            setField(rSelf, "subVal", rSum)
            retVoid()
        }.build()
        val entryFn = DynamoIrBuilder("runInternal", returnType = DynamoType.I64).apply {
            val rArg = allocReg(DynamoType.I64)
            val rObj = allocReg(DynamoType.Ref("SubInternal"))
            val rOut = allocReg(DynamoType.I64)
            constI64(rArg, 40L)
            newInstance(rObj, "SubInternal", intArrayOf(rArg))
            getField(rOut, rObj, "subVal")
            ret(rOut)
        }.build()
        val baseCls = DynamoClassDecl(
            name = "BaseInternal",
            constructors = listOf(DynamoConstructorDecl(superArgCount = 0, function = baseCtorFn)),
            isExported = false
        )
        val subCls = DynamoClassDecl(
            name = "SubInternal",
            superClass = "BaseInternal",
            constructors = listOf(DynamoConstructorDecl(superArgCount = 1, function = subCtorFn)),
            isExported = false
        )
        val mod = DynamoModule("internal_ctor_mod", classes = listOf(baseCls, subCls), functions = listOf(entryFn))
        verifier.verifyModule(mod)
        val compiled = interpreter.compileModule(mod)
        expect(compiled.invokeFunction("runInternal")).toBe(42L)
        expect(interpreter.evictModule("internal_ctor_mod")).toBe(true)
        interpreter.close()
    }
}
