package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private annotation class Wave2Marker(
    val tag: String,
    val count: Int = 1,
    val enabled: Boolean = true,
    val items: IntArray = []
)

private annotation class Wave2ParamMarker(val role: String)

private class Wave2Hooks : DynamoDefaultRuntimeHooks() {
    var regexResolveCount = 0
    var formatResolveCount = 0
    var artifactResolveCount = 0
    var hooksInstanceOfCalls = 0
    val traceLog = ArrayList<String>()

    override fun resolvePrecompiledRegex(descriptor: DynamoRegexDescriptor): Any {
        regexResolveCount++
        return Regex(descriptor.pattern)
    }

    override fun resolveFormatTemplate(descriptor: DynamoFormatTemplateDescriptor): Any {
        formatResolveCount++
        return "FMT(${descriptor.rawPattern})"
    }

    override fun resolvePrecompiledArtifact(descriptor: DynamoPrecompiledArtifactDescriptor): Any {
        artifactResolveCount++
        return super.resolvePrecompiledArtifact(descriptor)
    }

    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean {
        hooksInstanceOfCalls++
        if (typeName == "DynamicTag" && value is Map<*, *>) {
            return value["__tag"] == "DynamicTag"
        }
        return super.instanceOf(value, target, typeName)
    }

    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        if (functionName == "logEvent") {
            traceLog.add(args.firstOrNull()?.toString() ?: "null")
            return Unit
        }
        return super.callDirect(functionName, args)
    }
}

private class Wave2Shape(
    override val dynamoShapeId: Int,
    private val slotMap: Map<String, Int>,
    private val slots: Array<Any?>
) : DynamoShapeObject {
    var resolveCalls = 0
    override fun readDynamoSlot(slot: Int): Any? = slots[slot]
    override fun writeDynamoSlot(slot: Int, value: Any?) { slots[slot] = value }
    override fun resolveDynamoSlot(name: String): Int {
        resolveCalls++
        return slotMap[name] ?: -1
    }
}

private class Wave2ReflectiveBean(var label: String) {
    var score: Long = 10L
}

private class ClassFileInspector(bytes: ByteArray) {
    val utf8Entries = HashMap<Int, String>()
    val classEntries = HashMap<Int, String>()
    val methodRefNames = HashSet<String>()
    val classAttrNames = HashSet<String>()
    val methodInfo = HashMap<String, InspectedMethod>()

    data class ExceptionTableEntry(val startPc: Int, val endPc: Int, val handlerPc: Int, val catchClassName: String?)
    data class InspectedMethod(
        val name: String,
        val maxStack: Int,
        val maxLocals: Int,
        val opcodes: List<Int>,
        val exceptions: List<ExceptionTableEntry>
    )

    init {
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val magic = dis.readInt()
        require(magic == 0xCAFEBABE.toInt()) { "Bad magic" }
        dis.readUnsignedShort() // minor
        dis.readUnsignedShort() // major
        val cpCount = dis.readUnsignedShort()
        val classNameIndices = HashMap<Int, Int>()
        val natIndices = HashMap<Int, Pair<Int, Int>>()
        val methodRefRaw = ArrayList<Pair<Int, Int>>()

        var i = 1
        while (i < cpCount) {
            val tag = dis.readUnsignedByte()
            when (tag) {
                1 -> utf8Entries[i] = dis.readUTF()
                3, 4 -> dis.readInt()
                5, 6 -> { dis.readLong(); i++ }
                7 -> classNameIndices[i] = dis.readUnsignedShort()
                8, 16, 19, 20 -> dis.readUnsignedShort()
                9, 10, 11 -> {
                    val clsIdx = dis.readUnsignedShort()
                    val natIdx = dis.readUnsignedShort()
                    if (tag == 10 || tag == 11) methodRefRaw.add(clsIdx to natIdx)
                }
                12 -> natIndices[i] = dis.readUnsignedShort() to dis.readUnsignedShort()
                15 -> { dis.readUnsignedByte(); dis.readUnsignedShort() }
                17, 18 -> { dis.readUnsignedShort(); dis.readUnsignedShort() }
                else -> error("Unknown CP tag $tag")
            }
            i++
        }
        for ((idx, nameIdx) in classNameIndices) {
            classEntries[idx] = utf8Entries[nameIdx] ?: ""
        }
        for ((clsIdx, natIdx) in methodRefRaw) {
            val clsName = classEntries[clsIdx] ?: ""
            val (nIdx, _) = natIndices[natIdx] ?: (0 to 0)
            val mName = utf8Entries[nIdx] ?: ""
            methodRefNames.add("$clsName.$mName")
        }

        dis.readUnsignedShort() // access
        dis.readUnsignedShort() // this
        dis.readUnsignedShort() // super
        val ifaces = dis.readUnsignedShort()
        repeat(ifaces) { dis.readUnsignedShort() }
        val fieldsCount = dis.readUnsignedShort()
        repeat(fieldsCount) {
            dis.readUnsignedShort(); dis.readUnsignedShort(); dis.readUnsignedShort()
            val attrCount = dis.readUnsignedShort()
            repeat(attrCount) {
                dis.readUnsignedShort()
                val len = dis.readInt()
                dis.skipBytes(len)
            }
        }
        val methodsCount = dis.readUnsignedShort()
        repeat(methodsCount) {
            dis.readUnsignedShort() // access
            val nameIdx = dis.readUnsignedShort()
            dis.readUnsignedShort() // desc
            val mName = utf8Entries[nameIdx] ?: ""
            val attrCount = dis.readUnsignedShort()
            repeat(attrCount) {
                val attrName = utf8Entries[dis.readUnsignedShort()] ?: ""
                val len = dis.readInt()
                val attrBytes = ByteArray(len)
                dis.readFully(attrBytes)
                if (attrName == "Code") {
                    val cdis = DataInputStream(ByteArrayInputStream(attrBytes))
                    val maxStack = cdis.readUnsignedShort()
                    val maxLocals = cdis.readUnsignedShort()
                    val codeLen = cdis.readInt()
                    val code = ByteArray(codeLen)
                    cdis.readFully(code)
                    val exCount = cdis.readUnsignedShort()
                    val exs = ArrayList<ExceptionTableEntry>(exCount)
                    repeat(exCount) {
                        val s = cdis.readUnsignedShort()
                        val e = cdis.readUnsignedShort()
                        val h = cdis.readUnsignedShort()
                        val cIdx = cdis.readUnsignedShort()
                        exs.add(ExceptionTableEntry(s, e, h, if (cIdx == 0) null else classEntries[cIdx]))
                    }
                    methodInfo[mName] = InspectedMethod(mName, maxStack, maxLocals, decodeOpcodes(code), exs)
                }
            }
        }
        val clsAttrCount = dis.readUnsignedShort()
        repeat(clsAttrCount) {
            val attrName = utf8Entries[dis.readUnsignedShort()] ?: ""
            classAttrNames.add(attrName)
            val len = dis.readInt()
            dis.skipBytes(len)
        }
    }

    private fun decodeOpcodes(code: ByteArray): List<Int> {
        val ops = ArrayList<Int>()
        var pc = 0
        while (pc < code.size) {
            val op = code[pc].toInt() and 0xFF
            ops.add(op)
            val len = when (op) {
                0x10, 0x12, 0x15, 0x16, 0x17, 0x18, 0x19,
                0x36, 0x37, 0x38, 0x39, 0x3A, 0xA9, 0xBC -> 2
                0x11, 0x13, 0x14, 0x84,
                in 0x99..0xA8,
                in 0xB2..0xB8,
                0xBB, 0xBD, 0xC0, 0xC1, 0xC6, 0xC7 -> 3
                0xB9, 0xBA, 0xC8, 0xC9 -> 5
                0xC4 -> if ((code[pc + 1].toInt() and 0xFF) == 0x84) 6 else 4
                0xAA -> {
                    val pad = (4 - ((pc + 1) % 4)) % 4
                    val base = pc + 1 + pad
                    val low = readS4(code, base + 4)
                    val high = readS4(code, base + 8)
                    1 + pad + 12 + (high - low + 1) * 4
                }
                0xAB -> {
                    val pad = (4 - ((pc + 1) % 4)) % 4
                    val base = pc + 1 + pad
                    val npairs = readS4(code, base + 4)
                    1 + pad + 8 + npairs * 8
                }
                else -> 1
            }
            pc += len
        }
        return ops
    }

    private fun readS4(code: ByteArray, idx: Int): Int =
        ((code[idx].toInt() and 0xFF) shl 24) or
            ((code[idx + 1].toInt() and 0xFF) shl 16) or
            ((code[idx + 2].toInt() and 0xFF) shl 8) or
            (code[idx + 3].toInt() and 0xFF)
}

class JvmWave2FeaturesTest {
    private fun strictPolicy() = DynamoTieringPolicy(
        allowInterpreterFallback = false,
        forceTier = DynamoExecutionTier.JVM_BYTECODE
    )

    @Test
    fun testDefaultO3PipelineCustomPassesAndCacheKeying() {
        val defaultEngine = JvmDynamoEngine()
        assertEquals(DynamoOptimizationLevel.O3, defaultEngine.optimizationLevel)
        assertFalse(defaultEngine.dexCompatible)

        // Pure constant expression + dead instructions optimized cleanly by default O3
        val fn = DynamoIrBuilder(
            id = "constFoldTest",
            name = "constFoldTest",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.I64)
            val b = allocReg(DynamoType.I64)
            val dead = allocReg(DynamoType.I64)
            val sum = allocReg(DynamoType.I64)
            constI64(a, 15L)
            constI64(b, 27L)
            mulI64(dead, a, b)
            addI64(sum, a, b)
            ret(sum)
        }.build()

        val mod = DynamoModule(
            name = "O3Mod",
            packageName = "com.example.opt",
            sourceFile = "O3.dyn",
            functions = listOf(fn)
        )
        val hooks = Wave2Hooks()
        val compiledO3 = defaultEngine.compileModule(mod, hooks)
        assertEquals(42L, compiledO3.invokeFunction("constFoldTest"))

        // Custom optimization pass + custom intrinsic registry + cache key differentiation
        var customPassInvoked = 0
        val customPass = object : DynamoIrOptimizationPass {
            override val id: String = "tag-metadata"
            override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_IPSCCP
            override val priority: Int = 10
            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                customPassInvoked++
                return module
            }
        }
        val customRegistry = DynamoPureIntrinsicRegistry(includeBuiltins = true)
            .registerPure("custom.doubleIt") { _, args ->
                val x = (args.firstOrNull() as? Number)?.toLong() ?: return@registerPure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(x * 2L)
            }

        val sharedCache = JvmBytecodeCache()
        val engO0 = JvmDynamoEngine(strictPolicy(), sharedCache, optimizationLevel = DynamoOptimizationLevel.O0)
        val engO3Custom = JvmDynamoEngine(
            strictPolicy(),
            sharedCache,
            optimizationLevel = DynamoOptimizationLevel.O3,
            intrinsicRegistry = customRegistry,
            customPasses = listOf(customPass)
        )
        val engDex = JvmDynamoEngine(strictPolicy(), sharedCache, dexCompatible = true)

        val keyDefault = sharedCache.computeModuleKey(mod)
        val keyO0 = sharedCache.computeModuleKey(mod, optimizationLevel = DynamoOptimizationLevel.O0)
        val keyCustom = sharedCache.computeModuleKey(mod, DynamoOptimizationLevel.O3, listOf("1:10:tag-metadata"), false)
        val keyDex = sharedCache.computeModuleKey(mod, DynamoOptimizationLevel.O3, emptyList(), true)
        assertNotEquals(keyDefault, keyO0)
        assertNotEquals(keyDefault, keyCustom)
        assertNotEquals(keyDefault, keyDex)

        val m0 = engO0.compileModule(mod, hooks)
        val mCustom = engO3Custom.compileModule(mod, hooks)
        val mDex = engDex.compileModule(mod, hooks)
        assertFalse(m0.cacheHit)
        assertFalse(mCustom.cacheHit)
        assertFalse(mDex.cacheHit)
        assertTrue(customPassInvoked > 0)
        assertEquals(42L, m0.invokeFunction("constFoldTest"))
        assertEquals(42L, mCustom.invokeFunction("constFoldTest"))
        assertEquals(42L, mDex.invokeFunction("constFoldTest"))
    }

    @Test
    fun testNamespacesNestedClassesInheritanceNativeInstanceofCheckcastAndNativeCatch() {
        val hooks = Wave2Hooks()
        val engine = JvmDynamoEngine(strictPolicy())

        // Base exception in namespace: com.example.ns.BaseAppError extends java.lang.RuntimeException
        val baseErrCtor = DynamoIrBuilder("BaseAppError.<init>", "<init>", returnType = DynamoType.Void).apply {
            createBlock("entry"); retVoid()
        }.build()
        val baseErrClass = DynamoClassDecl(
            name = "BaseAppError",
            superClass = "java.lang.RuntimeException",
            constructors = listOf(DynamoConstructorDecl(function = baseErrCtor))
        )

        // Marker interface & nested class inside outer class
        val markerIface = DynamoInterfaceDecl(name = "TagApi")
        val nestedInner = DynamoClassDecl(
            name = "InnerItem",
            interfaces = listOf("com.example.ns.TagApi")
        )
        val outerHolder = DynamoClassDecl(
            name = "OuterHolder",
            nestedClasses = listOf(nestedInner)
        )

        // Native DYN_INSTANCEOF (0xC1), GUARD_TYPE (0xC1), DYN_CAST (0xC0), and native exception_table catch
        val typeCheckFn = DynamoIrBuilder(
            id = "checkTypes",
            name = "checkTypes",
            params = listOf(DynamoParamDecl("x", DynamoType.Dynamic)),
            returnType = DynamoType.Str
        ).apply {
            val entry = createBlock("entry")
            val isTagApi = createBlock("isTagApi")
            val notTagApi = createBlock("notTagApi")
            val dynMatch = createBlock("dynMatch")
            val other = createBlock("other")

            val x = allocReg(DynamoType.Dynamic)
            val instFlag = allocReg(DynamoType.Bool)
            val dynInstFlag = allocReg(DynamoType.Bool)
            val castObj = allocReg(DynamoType.Ref("com.example.ns.TagApi"))
            val out = allocReg(DynamoType.Str)

            switchToBlock(entry)
            loadParam(x, 0)
            dynInstanceOf(instFlag, x, typeName = "com.example.ns.TagApi")
            guardType(x, DynamoType.Ref("com.example.ns.TagApi"), isTagApi, notTagApi)

            switchToBlock(isTagApi)
            dynCast(castObj, x, DynamoType.Ref("com.example.ns.TagApi"))
            constStr(out, "tag-api")
            ret(out)

            switchToBlock(notTagApi)
            dynInstanceOf(dynInstFlag, x, typeName = "DynamicTag") // falls back to hooks.instanceOf
            branchIfTrue(dynInstFlag, dynMatch, other)

            switchToBlock(dynMatch)
            constStr(out, "dyn-tag")
            ret(out)

            switchToBlock(other)
            constStr(out, "other")
            ret(out)
        }.build()

        val nativeCatchFn = DynamoIrBuilder(
            id = "nativeCatch",
            name = "nativeCatch",
            params = listOf(DynamoParamDecl("mode", DynamoType.I64)),
            returnType = DynamoType.Str
        ).apply {
            val entry = createBlock("entry")
            val throwApp = createBlock("throwApp")
            val throwIae = createBlock("throwIae")
            val catchApp = createBlock("catchApp")
            val catchIae = createBlock("catchIae")

            val mode = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val isOne = allocReg(DynamoType.Bool)
            val ex = allocReg(DynamoType.Ref("com.example.ns.BaseAppError"))
            val iae = allocReg(DynamoType.Ref("java.lang.IllegalArgumentException"))
            val caughtApp = allocReg(DynamoType.Ref("com.example.ns.BaseAppError"))
            val caughtIae = allocReg(DynamoType.Ref("java.lang.IllegalArgumentException"))
            val out = allocReg(DynamoType.Str)

            switchToBlock(entry)
            loadParam(mode, 0)
            constI64(one, 1L)
            cmpI64(isOne, mode, one, DynamoCmpPredicate.EQ)
            branchIfTrue(isOne, throwApp, throwIae)

            switchToBlock(throwApp)
            newInstance(ex, "com.example.ns.BaseAppError")
            throwEx(ex)

            switchToBlock(throwIae)
            newInstance(iae, "java.lang.IllegalArgumentException")
            throwEx(iae)

            switchToBlock(catchApp)
            catchException(caughtApp)
            constStr(out, "caught-app-err")
            ret(out)

            switchToBlock(catchIae)
            catchException(caughtIae)
            constStr(out, "caught-iae")
            ret(out)

            addTryRegion(entry, throwIae, catchApp, catchReg = caughtApp, catchTypeFqn = "com.example.ns.BaseAppError")
            addTryRegion(entry, throwIae, catchIae, catchReg = caughtIae, catchTypeFqn = "java.lang.IllegalArgumentException")
        }.build()

        val ns = DynamoNamespaceDecl(
            name = "ns",
            canonicalName = "com.example.ns",
            interfaces = listOf(markerIface),
            classes = listOf(baseErrClass, outerHolder),
            functions = listOf(typeCheckFn, nativeCatchFn),
            constants = mapOf("NS_FLAG" to 99)
        )

        val mod = DynamoModule(
            name = "NsMod",
            packageName = "com.example",
            sourceFile = "Ns.dyn",
            namespaces = listOf(ns),
            exports = listOf("checkTypes", "nativeCatch")
        )

        val compiled = engine.compileModule(mod, hooks)
        val innerCls = compiled.loadedClasses.getValue("com.example.ns.OuterHolder\$InnerItem")
        val tagIface = compiled.loadedClasses.getValue("com.example.ns.TagApi")
        assertTrue(tagIface.isAssignableFrom(innerCls))
        val innerInstance = innerCls.getConstructor().newInstance()

        assertEquals("tag-api", compiled.invokeFunction("checkTypes", arrayOf(innerInstance)))
        assertEquals(0, hooks.hooksInstanceOfCalls, "Native TagApi instanceof must NOT call hooks.instanceOf")
        assertEquals("dyn-tag", compiled.invokeFunction("checkTypes", arrayOf(mapOf("__tag" to "DynamicTag"))))
        assertTrue(hooks.hooksInstanceOfCalls > 0)
        assertEquals("other", compiled.invokeFunction("checkTypes", arrayOf("plain")))

        assertEquals("caught-app-err", compiled.invokeFunction("nativeCatch", arrayOf(1L)))
        assertEquals("caught-iae", compiled.invokeFunction("nativeCatch", arrayOf(2L)))

        // Inspect emitted namespace holder .class bytes for native 0xC1, 0xC0, and native exception_table catch classes
        val nsHolderBytes = compiled.classBytes.getValue("com.example.ns.ns\$Namespace")
        val inspector = ClassFileInspector(nsHolderBytes)
        val checkMethod = inspector.methodInfo.getValue("checkTypes")
        assertTrue(0xC1 in checkMethod.opcodes, "Expected native 0xC1 instanceof opcode")
        assertTrue(0xC0 in checkMethod.opcodes, "Expected native 0xC0 checkcast opcode")

        val catchMethod = inspector.methodInfo.getValue("nativeCatch")
        val catchTypes = catchMethod.exceptions.mapNotNull { it.catchClassName }.toSet()
        assertTrue("com/example/ns/BaseAppError" in catchTypes)
        assertTrue("java/lang/IllegalArgumentException" in catchTypes)
    }

    @Test
    fun testNewOpcodesAndNarrowTypesAndDirectUnboxing() {
        val hooks = Wave2Hooks()
        val engine = JvmDynamoEngine(strictPolicy(), optimizationLevel = DynamoOptimizationLevel.O0)

        val regexDesc = DynamoRegexDescriptor("^[a-z]+$", "i", DynamoRegexDialect.ECMASCRIPT)
        val fmtDesc = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s-%d", listOf("%s", "-", "%d"))
        val artDesc = DynamoPrecompiledArtifactDescriptor("tmpl", "k1", mapOf("v" to 7), byteArrayOf(9, 8))
        val smallBlob = byteArrayOf(1, 2, 3, 4)
        val largeBlob = ByteArray(700) { (it and 0x7F).toByte() }

        val newOpsFn = DynamoIrBuilder(
            id = "newOpcodes",
            name = "newOpcodes",
            params = listOf(DynamoParamDecl("input", DynamoType.Dynamic)),
            returnType = DynamoType.Str
        ).apply {
            val entry = createBlock("entry")
            val pass = createBlock("pass")
            val fail = createBlock("fail")
            val unionOk = createBlock("unionOk")
            val unionFail = createBlock("unionFail")

            val rIn = allocReg(DynamoType.Dynamic)
            val rRegex = allocReg(DynamoType.Dynamic)
            val rFmt = allocReg(DynamoType.Dynamic)
            val rArt = allocReg(DynamoType.Dynamic)
            val rSmall = allocReg(DynamoType.Dynamic)
            val rLarge = allocReg(DynamoType.Dynamic)
            val rNullable = allocReg(DynamoType.Nullable(DynamoType.Ref("java.lang.StringBuilder")))
            val rOut = allocReg(DynamoType.Str)

            switchToBlock(entry)
            loadParam(rIn, 0)
            loadPrecompiledRegex(rRegex, regexDesc)
            loadFormatTemplate(rFmt, fmtDesc)
            loadPrecompiledObject(rArt, artDesc)
            constBytes(rSmall, smallBlob)
            constBytes(rLarge, largeBlob)
            constNull(rNullable)
            guardType(rNullable, DynamoType.Nullable(DynamoType.Ref("java.lang.StringBuilder")), pass, fail)

            switchToBlock(pass)
            guardType(rIn, DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str)), unionOk, unionFail)

            switchToBlock(unionOk)
            strConcatN(rOut, intArrayOf(rIn, rFmt))
            ret(rOut)

            switchToBlock(unionFail)
            constStr(rOut, "union-fail")
            ret(rOut)

            switchToBlock(fail)
            constStr(rOut, "null-guard-fail")
            ret(rOut)
        }.build()

        val bytesFn = DynamoIrBuilder("getBytes", "getBytes", returnType = DynamoType.Dynamic).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.Dynamic)
            constBytes(r, smallBlob)
            ret(r)
        }.build()

        val largeBytesFn = DynamoIrBuilder("getLargeBytes", "getLargeBytes", returnType = DynamoType.Dynamic).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.Dynamic)
            constBytes(r, largeBlob)
            ret(r)
        }.build()

        val narrowFn = DynamoIrBuilder(
            id = "narrowTypes",
            name = "narrowTypes",
            params = listOf(
                DynamoParamDecl("b", DynamoType.I8),
                DynamoParamDecl("u", DynamoType.U8),
                DynamoParamDecl("s", DynamoType.I16),
                DynamoParamDecl("f", DynamoType.F32),
                DynamoParamDecl("dynVal", DynamoType.Dynamic)
            ),
            returnType = DynamoType.F32
        ).apply {
            val entry = createBlock("entry")
            val trueBlk = createBlock("t")
            val falseBlk = createBlock("fBlk")
            val b = allocReg(DynamoType.I8)
            val u = allocReg(DynamoType.U8)
            val s = allocReg(DynamoType.I16)
            val f = allocReg(DynamoType.F32)
            val dynVal = allocReg(DynamoType.Dynamic)
            val unboxedB = allocReg(DynamoType.I8)
            val unboxedU = allocReg(DynamoType.U8)
            val unboxedS = allocReg(DynamoType.I16)
            val unboxedF = allocReg(DynamoType.F32)
            val unboxedStr = allocReg(DynamoType.Str)
            val unboxedBool = allocReg(DynamoType.Bool)
            val i64Sum = allocReg(DynamoType.I64)
            val f64Tmp = allocReg(DynamoType.F64)
            val out = allocReg(DynamoType.F32)

            switchToBlock(entry)
            loadParam(b, 0)
            loadParam(u, 1)
            loadParam(s, 2)
            loadParam(f, 3)
            loadParam(dynVal, 4)

            unbox(unboxedB, dynVal, DynamoType.I8)
            unbox(unboxedU, dynVal, DynamoType.U8)
            unbox(unboxedS, dynVal, DynamoType.I16)
            unbox(unboxedF, dynVal, DynamoType.F32)
            unbox(unboxedStr, dynVal, DynamoType.Str)
            unbox(unboxedBool, dynVal, DynamoType.Bool)

            move(i64Sum, b)
            move(f64Tmp, f)
            move(out, f64Tmp)
            branchIfTrue(unboxedBool, trueBlk, falseBlk)

            switchToBlock(trueBlk)
            ret(out)

            switchToBlock(falseBlk)
            ret(unboxedF)
        }.build()

        val mod = DynamoModule(
            name = "NewOpsMod",
            packageName = "com.example.newops",
            functions = listOf(newOpsFn, bytesFn, largeBytesFn, narrowFn)
        )
        val compiled = engine.compileModule(mod, hooks)

        assertEquals("abcFMT(%s-%d)", compiled.invokeFunction("newOpcodes", arrayOf("abc")))
        assertEquals("abcFMT(%s-%d)", compiled.invokeFunction("newOpcodes", arrayOf("abc")))
        assertEquals("union-fail", compiled.invokeFunction("newOpcodes", arrayOf(3.14)))
        assertEquals(1, hooks.regexResolveCount, "Regex must be cached per module")
        assertEquals(1, hooks.formatResolveCount, "Format template must be cached per module")
        assertEquals(1, hooks.artifactResolveCount, "Precompiled artifact must be cached per module")

        // Defensive copy verification on CONST_BYTES (small inline & large pool-backed)
        val gotSmall1 = compiled.invokeFunction("getBytes") as ByteArray
        gotSmall1[0] = 99
        val gotSmall2 = compiled.invokeFunction("getBytes") as ByteArray
        assertEquals(1.toByte(), gotSmall2[0])

        val gotLarge1 = compiled.invokeFunction("getLargeBytes") as ByteArray
        gotLarge1[5] = 99
        val gotLarge2 = compiled.invokeFunction("getLargeBytes") as ByteArray
        assertEquals(5.toByte(), gotLarge2[5])

        val narrowRes = compiled.invokeFunction("narrowTypes", arrayOf((-3).toByte(), 250, 12.toShort(), 2.5f, 7))
        assertEquals(2.5f, narrowRes)
        assertEquals(1.toByte(), JvmDynamoRuntimeSupport.unboxI8(257))
        assertEquals(255, JvmDynamoRuntimeSupport.unboxU8(-1))
        assertEquals((-1).toShort(), JvmDynamoRuntimeSupport.unboxI16(-1))
        assertEquals(3.5f, JvmDynamoRuntimeSupport.unboxF32(3.5))
        assertEquals("42", JvmDynamoRuntimeSupport.unboxStr(42))
        assertTrue(JvmDynamoRuntimeSupport.unboxBool(1))
    }

    @Test
    fun testFinallyBlocksAllControlFlowPathsAndVerification() {
        val hooks = Wave2Hooks()
        val engine = JvmDynamoEngine(strictPolicy(), optimizationLevel = DynamoOptimizationLevel.O0)

        // 1. try { return "from-try" } finally { log("fin") } -> returns "from-try" and logs "fin"
        val returnFromTryFn = DynamoIrBuilder("retFromTry", "retFromTry", returnType = DynamoType.Str).apply {
            val entry = createBlock("entry")
            val tryB = createBlock("tryB")
            val finB = createBlock("finB")
            val rRet = allocReg(DynamoType.Str)
            val rLog = allocReg(DynamoType.Str)
            val rUnused = allocReg(DynamoType.Dynamic)

            switchToBlock(entry)
            jump(tryB)

            switchToBlock(tryB)
            constStr(rRet, "from-try")
            ret(rRet)

            switchToBlock(finB)
            constStr(rLog, "fin-ran")
            callDirect(rUnused, "logEvent", intArrayOf(rLog))
            retVoid()

            addTryRegion(tryB, tryB, finB, finallyBlock = finB)
        }.build()

        // 2. try/catch/finally with normal exit, caught throw, uncaught throw, and catch throwing
        val tryCatchFinallyFn = DynamoIrBuilder(
            id = "tcf",
            name = "tcf",
            params = listOf(DynamoParamDecl("mode", DynamoType.I64)),
            returnType = DynamoType.Str
        ).apply {
            val entry = createBlock("entry")
            val tryB = createBlock("tryB")
            val throwCaught = createBlock("throwCaught")
            val throwUncaught = createBlock("throwUncaught")
            val normalExit = createBlock("normalExit")
            val catchB = createBlock("catchB")
            val finB = createBlock("finB")
            val afterB = createBlock("afterB")

            val mode = allocReg(DynamoType.I64)
            val c1 = allocReg(DynamoType.I64)
            val c2 = allocReg(DynamoType.I64)
            val cmp1 = allocReg(DynamoType.Bool)
            val cmp2 = allocReg(DynamoType.Bool)
            val ex = allocReg(DynamoType.Dynamic)
            val caught = allocReg(DynamoType.Dynamic)
            val res = allocReg(DynamoType.Str)
            val finMsg = allocReg(DynamoType.Str)
            val unused = allocReg(DynamoType.Dynamic)

            switchToBlock(entry)
            loadParam(mode, 0)
            constI64(c1, 1L)
            constI64(c2, 2L)
            jump(tryB)

            switchToBlock(tryB)
            cmpI64(cmp1, mode, c1, DynamoCmpPredicate.EQ)
            branchIfTrue(cmp1, throwCaught, normalExit)

            switchToBlock(normalExit)
            cmpI64(cmp2, mode, c2, DynamoCmpPredicate.EQ)
            branchIfTrue(cmp2, throwUncaught, afterB)

            switchToBlock(throwCaught)
            newInstance(ex, "java.lang.IllegalArgumentException")
            throwEx(ex)

            switchToBlock(throwUncaught)
            newInstance(ex, "java.lang.IllegalStateException")
            throwEx(ex)

            switchToBlock(catchB)
            catchException(caught)
            constStr(res, "caught")
            ret(res)

            switchToBlock(finB)
            constStr(finMsg, "tcf-fin")
            callDirect(unused, "logEvent", intArrayOf(finMsg))
            retVoid()

            switchToBlock(afterB)
            constStr(res, "normal")
            ret(res)

            addTryRegion(
                tryStartBlock = tryB,
                tryEndBlock = normalExit,
                catchBlock = catchB,
                finallyBlock = finB,
                catchReg = caught,
                catchTypeFqn = "java.lang.IllegalArgumentException"
            )
        }.build()

        // 3. Nested try { try { throw IAE } finally { log("inner") } } catch(IAE) { "outer-caught" } finally { log("outer") }
        val nestedFinallyFn = DynamoIrBuilder("nestedFin", "nestedFin", returnType = DynamoType.Str).apply {
            val entry = createBlock("entry")
            val outerTry = createBlock("outerTry")
            val innerTry = createBlock("innerTry")
            val innerFin = createBlock("innerFin")
            val outerCatch = createBlock("outerCatch")
            val outerFin = createBlock("outerFin")

            val ex = allocReg(DynamoType.Ref("java.lang.IllegalArgumentException"))
            val caught = allocReg(DynamoType.Ref("java.lang.IllegalArgumentException"))
            val msg = allocReg(DynamoType.Str)
            val out = allocReg(DynamoType.Str)
            val unused = allocReg(DynamoType.Dynamic)

            switchToBlock(entry)
            jump(outerTry)

            switchToBlock(outerTry)
            jump(innerTry)

            switchToBlock(innerTry)
            newInstance(ex, "java.lang.IllegalArgumentException")
            throwEx(ex)

            switchToBlock(innerFin)
            constStr(msg, "inner-fin")
            callDirect(unused, "logEvent", intArrayOf(msg))
            retVoid()

            switchToBlock(outerCatch)
            catchException(caught)
            constStr(out, "outer-caught")
            ret(out)

            switchToBlock(outerFin)
            constStr(msg, "outer-fin")
            callDirect(unused, "logEvent", intArrayOf(msg))
            retVoid()

            addTryRegion(innerTry, innerTry, innerFin, finallyBlock = innerFin)
            addTryRegion(
                outerTry,
                innerTry,
                outerCatch,
                finallyBlock = outerFin,
                catchReg = caught,
                catchTypeFqn = "java.lang.IllegalArgumentException"
            )
        }.build()

        val mod = DynamoModule(
            name = "FinallyMod",
            packageName = "com.example.fin",
            functions = listOf(returnFromTryFn, tryCatchFinallyFn, nestedFinallyFn)
        )
        val compiled = engine.compileModule(mod, hooks)

        assertEquals("from-try", compiled.invokeFunction("retFromTry"))
        assertEquals(listOf("fin-ran"), hooks.traceLog)

        hooks.traceLog.clear()
        assertEquals("normal", compiled.invokeFunction("tcf", arrayOf(0L)))
        assertEquals(listOf("tcf-fin"), hooks.traceLog)

        hooks.traceLog.clear()
        assertEquals("caught", compiled.invokeFunction("tcf", arrayOf(1L)))
        assertEquals(listOf("tcf-fin"), hooks.traceLog)

        hooks.traceLog.clear()
        assertFailsWith<IllegalStateException> {
            compiled.invokeFunction("tcf", arrayOf(2L))
        }
        assertEquals(listOf("tcf-fin"), hooks.traceLog)

        hooks.traceLog.clear()
        assertEquals("outer-caught", compiled.invokeFunction("nestedFin"))
        assertEquals(listOf("inner-fin", "outer-fin"), hooks.traceLog)
    }

    @Test
    fun testMethodParametersGenericSignatureAndRuntimeVisibleAnnotations() {
        val hooks = Wave2Hooks()
        val engine = JvmDynamoEngine(strictPolicy())

        val methodFn = DynamoIrBuilder(
            id = "BoxedService.transform",
            name = "transform",
            params = listOf(
                DynamoParamDecl(
                    name = "inputKey",
                    type = DynamoType.TypeVar("T"),
                    annotations = listOf(DynamoAnnotation(Wave2ParamMarker::class.java.name, mapOf("role" to "key")))
                ),
                DynamoParamDecl(
                    name = "mapping",
                    type = DynamoType.MapOf(DynamoType.Str, DynamoType.I64)
                )
            ),
            returnType = DynamoType.GenericRef("java.util.List", listOf(DynamoType.TypeVar("T"))),
            typeParameters = listOf("K"),
            annotations = listOf(
                DynamoAnnotation(
                    Wave2Marker::class.java.name,
                    mapOf("tag" to "fn", "count" to 7, "enabled" to false, "items" to intArrayOf(1, 2))
                )
            )
        ).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.GenericRef("java.util.List", listOf(DynamoType.TypeVar("T"))))
            constNull(r)
            ret(r)
        }.build()

        val clsDecl = DynamoClassDecl(
            name = "BoxedService",
            packageName = "com.example.meta",
            typeParameters = listOf("T"),
            annotations = listOf(DynamoAnnotation(Wave2Marker::class.java.name, mapOf("tag" to "cls", "count" to 3))),
            fields = listOf(
                DynamoFieldDecl(
                    name = "entries",
                    type = DynamoType.MapOf(DynamoType.Str, DynamoType.GenericRef("java.util.List", listOf(DynamoType.I32))),
                    annotations = listOf(DynamoAnnotation(Wave2Marker::class.java.name, mapOf("tag" to "fld")))
                )
            ),
            methods = listOf(DynamoMethodDecl("transform", function = methodFn))
        )

        val mod = DynamoModule(
            name = "MetaReflectMod",
            packageName = "com.example.meta",
            classes = listOf(clsDecl)
        )
        val compiled = engine.compileModule(mod, hooks)
        val cls = compiled.loadedClasses.getValue("com.example.meta.BoxedService")

        assertEquals(1, cls.typeParameters.size)
        assertEquals("T", cls.typeParameters[0].name)
        val clsAnn = cls.getAnnotation(Wave2Marker::class.java)
        assertNotNull(clsAnn)
        assertEquals("cls", clsAnn.tag)
        assertEquals(3, clsAnn.count)

        val field = cls.getField("entries")
        assertTrue(field.genericType.typeName.contains("java.util.Map<java.lang.String, java.util.List<java.lang.Integer>>"))
        val fieldAnn = field.getAnnotation(Wave2Marker::class.java)
        assertNotNull(fieldAnn)
        assertEquals("fld", fieldAnn.tag)

        val m = cls.getMethod("transform", Any::class.java, java.util.Map::class.java)
        assertEquals(1, m.typeParameters.size)
        assertEquals("K", m.typeParameters[0].name)
        assertTrue(m.genericReturnType.typeName.contains("java.util.List<T>"))
        assertEquals("inputKey", m.parameters[0].name)
        assertEquals("mapping", m.parameters[1].name)

        val mAnn = m.getAnnotation(Wave2Marker::class.java)
        assertNotNull(mAnn)
        assertEquals("fn", mAnn.tag)
        assertEquals(7, mAnn.count)
        assertFalse(mAnn.enabled)
        assertTrue(intArrayOf(1, 2).contentEquals(mAnn.items))

        val paramAnns = m.parameterAnnotations
        assertEquals(1, paramAnns[0].size)
        assertEquals("key", (paramAnns[0][0] as Wave2ParamMarker).role)
        assertEquals(0, paramAnns[1].size)
    }

    @Test
    fun testDexCompatibleModeEliminatesInvokedynamicAndBootstrapMethods() {
        val hooks = Wave2Hooks()
        val engine = JvmDynamoEngine(strictPolicy(), dexCompatible = true)

        val dexFn = DynamoIrBuilder(
            id = "dexOps",
            name = "dexOps",
            params = listOf(
                DynamoParamDecl("obj", DynamoType.Dynamic),
                DynamoParamDecl("a", DynamoType.Dynamic),
                DynamoParamDecl("b", DynamoType.Dynamic)
            ),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val obj = allocReg(DynamoType.Dynamic)
            val a = allocReg(DynamoType.Dynamic)
            val b = allocReg(DynamoType.Dynamic)
            val sum = allocReg(DynamoType.Dynamic)
            val neg = allocReg(DynamoType.Dynamic)
            val cmp = allocReg(DynamoType.Dynamic)
            val flag = allocReg(DynamoType.Bool)
            val t = allocReg(DynamoType.Str)
            val prop = allocReg(DynamoType.Dynamic)
            val mRes = allocReg(DynamoType.Dynamic)
            val out = allocReg(DynamoType.Dynamic)

            loadParam(obj, 0)
            loadParam(a, 1)
            loadParam(b, 2)
            dynBinary(DynamoOpcode.DYN_ADD, sum, a, b)
            dynUnary(DynamoOpcode.DYN_NEG, neg, sum)
            dynBinary(DynamoOpcode.DYN_LT, cmp, neg, a)
            dynUnary(DynamoOpcode.DYN_TO_BOOL, flag, cmp)
            dynUnary(DynamoOpcode.DYN_TYPEOF, t, a)
            getPropIc(prop, obj, "x")
            setPropIc(obj, "x", sum)
            callMethodIc(mRes, obj, "fn", intArrayOf(b))
            dynBinary(DynamoOpcode.DYN_ADD, out, prop, mRes)
            ret(out)
        }.build()

        val mod = DynamoModule(
            name = "DexMod",
            packageName = "com.example.dex",
            functions = listOf(dexFn)
        )
        val compiled = engine.compileModule(mod, hooks)

        // Verify ZERO invokedynamic (0xBA) and ZERO BootstrapMethods attribute
        for ((_, bytes) in compiled.classBytes) {
            val inspector = ClassFileInspector(bytes)
            assertFalse("BootstrapMethods" in inspector.classAttrNames)
            for ((_, method) in inspector.methodInfo) {
                assertFalse(0xBA in method.opcodes, "invokedynamic 0xBA forbidden in dexCompatible mode")
            }
        }

        val callable = object : com.nexustools.jitdynamo.spi.DynamoCallable {
            override fun call(receiver: Any?, vararg args: Any?): Any? = (args[0] as Long) * 3L
        }
        val shapes = (1..5).map { id ->
            Wave2Shape(id, mapOf("x" to 0, "fn" to 1), arrayOf(10L * id, callable))
        }
        assertEquals(22L, compiled.invokeFunction("dexOps", arrayOf(shapes[0], 5L, 4L)))
        assertEquals(21L, compiled.invokeFunction("dexOps", arrayOf(shapes[0], 5L, 4L)))
        val ic = compiled.getFunction("dexOps")!!.icSlots[0]
        assertEquals(1L, ic.hitCount)
        assertEquals(1L, ic.missCount)

        for (i in 1..4) {
            assertTrue(compiled.invokeFunction("dexOps", arrayOf(shapes[i], 2L, 3L)) is Long)
        }
        assertEquals(DynamoPolymorphicIC.State.MEGAMORPHIC, ic.state)
    }

    @Test
    fun testSpeedupsHooksElisionSlotReuseFieldCacheAndPrimitiveIndy() {
        val hooks = Wave2Hooks()
        val engine = JvmDynamoEngine(strictPolicy(), optimizationLevel = DynamoOptimizationLevel.O0)

        // 1. Pure/direct functions skipping resolveHooks() in prologue
        val helperFn = DynamoIrBuilder(
            id = "helperAdd",
            name = "helperAdd",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val x = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I64)
            loadParam(x, 0)
            constI64(one, 1L)
            addI64(out, x, one)
            ret(out)
        }.build()

        val pureBranchAndReuseFn = DynamoIrBuilder(
            id = "pureBranchAndReuse",
            name = "pureBranchAndReuse",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            val bThen = createBlock("bThen")
            val bElse = createBlock("bElse")

            val n = allocReg(DynamoType.I64)
            // Sequential non-overlapping I64 registers that should reuse JVM local slots!
            val t1 = allocReg(DynamoType.I64)
            val t2 = allocReg(DynamoType.I64)
            val t3 = allocReg(DynamoType.I64)
            val t4 = allocReg(DynamoType.I64)
            val t5 = allocReg(DynamoType.I64)
            val t6 = allocReg(DynamoType.I64)
            val cond = allocReg(DynamoType.Bool)
            val out = allocReg(DynamoType.I64)

            switchToBlock(entry)
            loadParam(n, 0)
            constI64(t1, 10L)
            addI64(t2, n, t1)
            constI64(t3, 20L)
            addI64(t4, t2, t3)
            constI64(t5, 30L)
            addI64(t6, t4, t5)
            cmpI64(cond, t6, n, DynamoCmpPredicate.GT)
            branchIfTrue(cond, bThen, bElse)

            switchToBlock(bThen)
            callDirect(out, "helperAdd", intArrayOf(t6))
            ret(out)

            switchToBlock(bElse)
            ret(n)
        }.build()

        // 2. Primitive-specialized 2-way (Long, Long) / (Double, Double) invokedynamic
        val primIndyFn = DynamoIrBuilder(
            id = "primIndy",
            name = "primIndy",
            params = listOf(DynamoParamDecl("a", DynamoType.Dynamic), DynamoParamDecl("b", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.Dynamic)
            val b = allocReg(DynamoType.Dynamic)
            val iA = allocReg(DynamoType.I64)
            val iB = allocReg(DynamoType.I64)
            val sumDyn = allocReg(DynamoType.Dynamic)
            val cmpDyn = allocReg(DynamoType.Dynamic)
            val typedSum = allocReg(DynamoType.Dynamic)

            loadParam(a, 0)
            loadParam(b, 1)
            dynBinary(DynamoOpcode.DYN_ADD, sumDyn, a, b)
            dynBinary(DynamoOpcode.DYN_LT, cmpDyn, a, b)
            constI64(iA, 10L)
            constI64(iB, 20L)
            dynBinary(DynamoOpcode.DYN_MUL, typedSum, iA, iB)
            ret(sumDyn)
        }.build()

        val mod = DynamoModule(
            name = "SpeedupMod",
            packageName = "com.example.speed",
            functions = listOf(helperFn, pureBranchAndReuseFn, primIndyFn)
        )
        val compiled = engine.compileModule(mod, hooks)

        assertEquals(66L, compiled.invokeFunction("pureBranchAndReuse", arrayOf(5L)))
        assertEquals(15L, compiled.invokeFunction("primIndy", arrayOf(7L, 8L)))
        assertEquals(5.5, compiled.invokeFunction("primIndy", arrayOf(2.0, 3.5)))
        assertEquals(12L, compiled.invokeFunction("primIndy", arrayOf(7, 5))) // fallback slow path

        val holderBytes = compiled.classBytes.values.first()
        val inspector = ClassFileInspector(holderBytes)
        // Neither helperAdd nor pureBranchAndReuse uses hooks, and primIndy uses invokedynamic (no hooksSlot)!
        assertFalse("${JvmDynamoRuntimeSupport.INTERNAL_NAME}.resolveHooks" in inspector.methodRefNames)

        val reuseInfo = inspector.methodInfo.getValue("pureBranchAndReuse")
        // Naive slots = 2 (param) + 8*2 (I64 regs) + 1 (Bool) = 19; with reuse must be strictly smaller!
        assertTrue(reuseInfo.maxLocals < 16, "Expected local slot reuse, got maxLocals=${reuseInfo.maxLocals}")

        // ClassValue reflection Field caching
        val bean = Wave2ReflectiveBean("v1")
        assertEquals("v1", JvmDynamoRuntimeSupport.getFieldOrProperty(hooks, bean, "label"))
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, bean, "score", 77)
        assertEquals(77L, JvmDynamoRuntimeSupport.getFieldOrProperty(hooks, bean, "score"))
    }

    @Test
    fun testHierarchicalUnloadableClassLoaderEvictionAndGcReclamation() {
        val hooks = Wave2Hooks()
        val engine = JvmDynamoEngine(strictPolicy())

        val parentErrCtor = DynamoIrBuilder("ParentErr.<init>", "<init>", returnType = DynamoType.Void).apply {
            createBlock("entry"); retVoid()
        }.build()
        val parentErr = DynamoClassDecl(
            name = "ParentErr",
            packageName = "com.example.hiergc",
            superClass = "java.lang.RuntimeException",
            constructors = listOf(DynamoConstructorDecl(function = parentErrCtor))
        )
        val parentIface = DynamoInterfaceDecl(
            name = "ParentApi",
            packageName = "com.example.hiergc"
        )
        val parentMod = DynamoModule(
            name = "ParentMod",
            packageName = "com.example.hiergc",
            sourceFile = "src/Parent.dyn",
            interfaces = listOf(parentIface),
            classes = listOf(parentErr)
        )
        val parentCompiled = engine.compileModule(parentMod, hooks)

        // Child module compiled with parentClassLoader = parentCompiled.classLoader
        val childClass = DynamoClassDecl(
            name = "ChildImpl",
            packageName = "com.example.hiergc",
            interfaces = listOf("com.example.hiergc.ParentApi")
        )
        val childFn = DynamoIrBuilder(
            id = "childCheck",
            name = "childCheck",
            params = listOf(DynamoParamDecl("obj", DynamoType.Dynamic)),
            returnType = DynamoType.Bool
        ).apply {
            val entry = createBlock("entry")
            val tryB = createBlock("tryB")
            val catchB = createBlock("catchB")
            val obj = allocReg(DynamoType.Dynamic)
            val res = allocReg(DynamoType.Bool)
            val ex = allocReg(DynamoType.Ref("com.example.hiergc.ParentErr"))
            val caught = allocReg(DynamoType.Ref("com.example.hiergc.ParentErr"))

            switchToBlock(entry)
            loadParam(obj, 0)
            dynInstanceOf(res, obj, typeName = "com.example.hiergc.ParentApi")
            branchIfTrue(res, catchB, tryB)

            switchToBlock(tryB)
            newInstance(ex, "com.example.hiergc.ParentErr")
            throwEx(ex)

            switchToBlock(catchB)
            catchException(caught)
            ret(res)

            addTryRegion(tryB, tryB, catchB, catchReg = caught, catchTypeFqn = "com.example.hiergc.ParentErr")
        }.build()

        val childMod = DynamoModule(
            name = "ChildMod",
            packageName = "com.example.hiergc",
            sourceFile = "src/Child.dyn",
            classes = listOf(childClass),
            functions = listOf(childFn)
        )

        fun compileUseAndEvictChild(): Pair<WeakReference<DynamoClassLoader>, WeakReference<Class<*>>> {
            val childCompiled = engine.compileModule(
                childMod,
                hooks,
                parentClassLoader = parentCompiled.classLoader
            )
            val childImplCls = childCompiled.loadedClasses.getValue("com.example.hiergc.ChildImpl")
            val parentApiCls = parentCompiled.loadedClasses.getValue("com.example.hiergc.ParentApi")
            assertTrue(parentApiCls.isAssignableFrom(childImplCls))
            val childInst = childImplCls.getConstructor().newInstance()
            assertEquals(true, childCompiled.invokeFunction("childCheck", arrayOf(childInst)))
            assertEquals(false, childCompiled.invokeFunction("childCheck", arrayOf("not-parent-api")))

            val weakLoader = WeakReference(childCompiled.classLoader)
            val weakClass = WeakReference(childImplCls)
            val childCacheKey = childCompiled.cacheKey!!
            assertEquals(1, engine.invalidateFile("src/Child.dyn"))
            assertFalse(engine.evictModule(childCacheKey))
            assertTrue(childCompiled.isClosed)
            assertTrue(childCompiled.classLoader.isClosed)
            assertNull(JvmHooksContext.getModuleContext(weakLoader.get()))
            return weakLoader to weakClass
        }

        val (weakChildLoader, weakChildClass) = compileUseAndEvictChild()
        var childReclaimed = false
        for (attempt in 0 until 50) {
            System.gc()
            if (weakChildLoader.get() == null && weakChildClass.get() == null) {
                childReclaimed = true
                break
            }
            Thread.sleep(30)
        }
        assertTrue(childReclaimed, "Expected hierarchical child DynamoClassLoader and Class<?> to be GC reclaimed")

        parentCompiled.close()
        assertTrue(parentCompiled.isClosed)
    }

    @Test
    fun testIsolatedGcReclamationOfClosedDynamoClassLoader() {
        val hooks = Wave2Hooks()
        val engine = JvmDynamoEngine(strictPolicy())

        fun compileAndDrop(): Pair<WeakReference<DynamoClassLoader>, WeakReference<Class<*>>> {
            val clsDecl = DynamoClassDecl(name = "EphemeralBean", packageName = "com.example.gc")
            val fn = DynamoIrBuilder("ephemeralFn", "ephemeralFn", returnType = DynamoType.I64).apply {
                createBlock("entry")
                val r = allocReg(DynamoType.I64)
                constI64(r, 123L)
                ret(r)
            }.build()
            val mod = DynamoModule(
                name = "GcMod",
                packageName = "com.example.gc",
                sourceFile = "src/Gc.dyn",
                classes = listOf(clsDecl),
                functions = listOf(fn)
            )
            val compiled = engine.compileModule(mod, hooks)
            assertEquals(123L, compiled.invokeFunction("ephemeralFn"))
            val loaderRef = WeakReference(compiled.classLoader)
            val classRef = WeakReference(compiled.loadedClasses.getValue("com.example.gc.EphemeralBean"))
            compiled.close()
            engine.evictModule(compiled.cacheKey!!)
            return loaderRef to classRef
        }

        val (loaderRef, classRef) = compileAndDrop()
        var reclaimed = false
        for (attempt in 0 until 50) {
            System.gc()
            if (loaderRef.get() == null && classRef.get() == null) {
                reclaimed = true
                break
            }
            Thread.sleep(30)
        }
        assertTrue(reclaimed, "Expected closed DynamoClassLoader and emitted Class<?> to be GC reclaimed")
    }
}
