package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NativeIrCompilerArchitectureTest {

    private fun buildRichModule(): DynamoModule {
        // Function 1: sum loop + switch + floating point
        val loopFn = DynamoIrBuilder(
            id = "sum_and_scale",
            params = listOf(DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("scale", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rScale = allocReg(DynamoType.F64)
            val rI = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rSumF = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.F64)

            val entry = createBlock("entry")
            val header = createBlock("header")
            val body = createBlock("body")
            val exit = createBlock("exit")

            switchToBlock(entry)
            loadParam(rN, 0)
            loadParam(rScale, 1)
            constI64(rI, 1L)
            constI64(rSum, 0L)
            constI64(rOne, 1L)
            jump(header)

            switchToBlock(header)
            cmpI64(rCond, rI, rN, DynamoCmpPredicate.LE)
            branchIfTrue(rCond, body, exit)

            switchToBlock(body)
            addI64(rSum, rSum, rI)
            addI64(rI, rI, rOne)
            jump(header)

            switchToBlock(exit)
            convI64ToF64(rSumF, rSum)
            mulF64(rOut, rSumF, rScale)
            ret(rOut)
        }.build()

        // Function 2: switch + IC property + try/catch + CALL_DIRECT
        val dispatchFn = DynamoIrBuilder(
            id = "dispatch_ic_try",
            params = listOf(DynamoParamDecl("tag", DynamoType.I64), DynamoParamDecl("obj", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rTag = allocReg(DynamoType.I64)
            val rObj = allocReg(DynamoType.Dynamic)
            val rRes = allocReg(DynamoType.Dynamic)
            val rErr = allocReg(DynamoType.Dynamic)
            val rTen = allocReg(DynamoType.I64)
            val rScale = allocReg(DynamoType.F64)

            val entry = createBlock("entry")
            val case1 = createBlock("case1")
            val case2 = createBlock("case2")
            val defaultBlk = createBlock("default")
            val catchBlk = createBlock("catch")

            switchToBlock(entry)
            loadParam(rTag, 0)
            loadParam(rObj, 1)
            switchTable(rTag, longArrayOf(1L, 2L), intArrayOf(case1, case2), defaultBlk)

            switchToBlock(case1)
            getPropIc(rRes, rObj, "value")
            ret(rRes)

            switchToBlock(case2)
            constI64(rTen, 10L)
            constF64(rScale, 2.5)
            callDirect(rRes, "sum_and_scale", intArrayOf(rTen, rScale))
            ret(rRes)

            switchToBlock(defaultBlk)
            constStr(rErr, "unknown tag")
            throwEx(rErr)

            switchToBlock(catchBlk)
            catchException(rRes)
            ret(rRes)

            addTryRegion(tryStartBlock = case1, tryEndBlock = defaultBlk, catchBlock = catchBlk)
        }.build()

        // Function 3: dynamic binary/unary + closures
        val childFn = DynamoIrBuilder(
            id = "child_fn",
            params = listOf(DynamoParamDecl("x", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic,
            captureNames = listOf("cap"),
            captureIsByRef = booleanArrayOf(false)
        ).apply {
            val rX = allocReg(DynamoType.Dynamic)
            val rCap = allocReg(DynamoType.Dynamic)
            val rSum = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rX, 0)
            loadEnv(rCap, "cap")
            dynBinary(DynamoOpcode.DYN_ADD, rSum, rX, rCap)
            ret(rSum)
        }.build()

        val closureHostFn = DynamoIrBuilder(
            id = "make_adder",
            params = listOf(DynamoParamDecl("base", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rBase = allocReg(DynamoType.Dynamic)
            val rClosure = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rBase, 0)
            makeClosure(rClosure, "child_fn", intArrayOf(rBase))
            ret(rClosure)
            addNestedFunction(childFn)
        }.build()

        return DynamoModule(
            name = "ArchTestModule",
            functions = listOf(loopFn, dispatchFn, closureHostFn)
        )
    }

    private fun buildWave2AllOpcodesAndTypesModule(): DynamoModule {
        val helper = DynamoIrBuilder(
            id = "narrow_helper",
            params = listOf(
                DynamoParamDecl("b", DynamoType.I8),
                DynamoParamDecl("u", DynamoType.U8),
                DynamoParamDecl("s", DynamoType.I16),
                DynamoParamDecl("f", DynamoType.F32)
            ),
            returnType = DynamoType.I16,
            frameDescriptor = DynamoStackFrameDescriptor(
                canonicalId = "App.Math::narrow_helper",
                originalClassName = "Math",
                originalFunctionName = "narrow_helper",
                originalNamespace = "App",
                sourceFile = "math.src",
                isStatic = true,
                callKind = "static_method"
            )
        ).apply {
            val rB = allocReg(DynamoType.I8)
            val rU = allocReg(DynamoType.U8)
            val rS = allocReg(DynamoType.I16)
            val rF = allocReg(DynamoType.F32)
            val rSum = allocReg(DynamoType.I16)
            val rFi = allocReg(DynamoType.I16)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rB, 0, line = 10)
            loadParam(rU, 1, line = 11)
            loadParam(rS, 2, line = 12)
            loadParam(rF, 3, line = 13)
            addI64(rSum, rB, rU, line = 14)
            addI64(rSum, rSum, rS, line = 15)
            convF64ToI64(rFi, rF, line = 16)
            addI64(rSum, rSum, rFi, line = 17)
            ret(rSum, line = 18)
        }.build()

        val showcase = DynamoIrBuilder(
            id = "wave2_showcase",
            params = listOf(
                DynamoParamDecl("dynObj", DynamoType.GenericRef("Box", listOf(DynamoType.Str))),
                DynamoParamDecl("unionVal", DynamoType.Union(listOf(DynamoType.I64, DynamoType.Str))),
                DynamoParamDecl("mapVal", DynamoType.MapOf(DynamoType.Str, DynamoType.I64)),
                DynamoParamDecl("tupleVal", DynamoType.Tuple(listOf(DynamoType.I64, DynamoType.Bool))),
                DynamoParamDecl("tv", DynamoType.TypeVar("T"))
            ),
            returnType = DynamoType.Dynamic
        ).apply {
            val rObj = allocReg(DynamoType.GenericRef("Box", listOf(DynamoType.Str)))
            val rUnion = allocReg(DynamoType.Union(listOf(DynamoType.I64, DynamoType.Str)))
            val rMap = allocReg(DynamoType.MapOf(DynamoType.Str, DynamoType.I64))
            val rTuple = allocReg(DynamoType.Tuple(listOf(DynamoType.I64, DynamoType.Bool)))
            val rTv = allocReg(DynamoType.TypeVar("T"))
            val rBytes = allocReg(DynamoType.Dynamic)
            val rRegex = allocReg(DynamoType.Dynamic)
            val rFmt = allocReg(DynamoType.Dynamic)
            val rArt = allocReg(DynamoType.Dynamic)
            val rStr = allocReg(DynamoType.Str)
            val rInst = allocReg(DynamoType.Bool)
            val rNarrow = allocReg(DynamoType.I16)
            val rB = allocReg(DynamoType.I8)
            val rU = allocReg(DynamoType.U8)
            val rS = allocReg(DynamoType.I16)
            val rF = allocReg(DynamoType.F32)
            val rConcat = allocReg(DynamoType.Str)

            val entry = createBlock("entry")
            val tryBlk = createBlock("tryBlk")
            val passBlk = createBlock("passBlk")
            val failBlk = createBlock("failBlk")
            val finBlk = createBlock("finBlk")
            val exitBlk = createBlock("exitBlk")

            switchToBlock(entry)
            loadParam(rObj, 0, line = 20)
            loadParam(rUnion, 1, line = 21)
            loadParam(rMap, 2, line = 22)
            loadParam(rTuple, 3, line = 23)
            loadParam(rTv, 4, line = 24)
            constBytes(rBytes, byteArrayOf(1, 2, 3, 4), line = 25)
            loadPrecompiledRegex(rRegex, DynamoRegexDescriptor("^[a-z]+$", "i", DynamoRegexDialect.ECMASCRIPT), line = 26)
            loadFormatTemplate(rFmt, DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "v=%d"), line = 27)
            loadPrecompiledObject(rArt, DynamoPrecompiledArtifactDescriptor("table", "k", mapOf("a" to 1)), line = 28)
            constStr(rStr, "ok", line = 29)
            dynInstanceOf(rInst, rObj, typeName = "Dog", line = 30)
            jump(tryBlk, line = 31)

            switchToBlock(tryBlk)
            guardType(rUnion, DynamoType.Str, passBlk, failBlk, line = 32)

            switchToBlock(passBlk)
            constI32(rB, 5, line = 33)
            constI32(rU, 200, line = 34)
            constI32(rS, 10, line = 35)
            constF64(rF, 2.5, line = 36)
            callDirect(rNarrow, "narrow_helper", intArrayOf(rB, rU, rS, rF), line = 37)
            strConcatN(rConcat, intArrayOf(rStr, rNarrow, rInst), line = 38)
            jump(exitBlk, line = 39)

            switchToBlock(failBlk)
            strConcatN(rConcat, intArrayOf(rStr, rMap, rTuple, rTv), line = 40)
            jump(exitBlk, line = 41)

            switchToBlock(finBlk)
            nop(line = 42)
            retVoid(line = 43)

            switchToBlock(exitBlk)
            ret(rConcat, line = 44)

            addTryRegion(
                tryStartBlock = tryBlk,
                tryEndBlock = failBlk,
                catchBlock = finBlk,
                finallyBlock = finBlk
            )
        }.build()

        return DynamoModule(
            name = "Wave2Module",
            classes = listOf(
                DynamoClassDecl(name = "Animal"),
                DynamoClassDecl(name = "Mammal", superClass = "Animal"),
                DynamoClassDecl(name = "Dog", superClass = "Mammal", interfaces = listOf("Runnable"))
            ),
            interfaces = listOf(DynamoInterfaceDecl(name = "Runnable")),
            functions = listOf(helper, showcase)
        )
    }

    @Test
    fun compilesModuleToX86_64Win64AndSysV() {
        val module = buildRichModule()

        for (abi in listOf(NativeCallingConvention.Win64Abi, NativeCallingConvention.SysVAmd64Abi)) {
            val compiler = NativeIrCompiler(abi)
            val units = compiler.compileModule(module)
            assertEquals(4, units.size) // 3 top-level + 1 nested closure
            for (unit in units) {
                assertEquals(NativeArchitecture.X86_64, unit.architecture)
                assertTrue(unit.machineCode.isNotEmpty(), "Expected non-empty x86_64 machine code for ${unit.originalFunction.id}")
                assertTrue(unit.machineCode.contains(0xC3.toByte()), "Expected x86_64 RET (0xC3) in ${unit.originalFunction.id}")
            }
        }
    }

    @Test
    fun compilesModuleToAArch64Aapcs64AndDarwinArm64() {
        val module = buildRichModule()

        for (abi in listOf(NativeCallingConvention.Aapcs64Abi, NativeCallingConvention.DarwinArm64Abi)) {
            val compiler = NativeIrCompiler(abi)
            val units = compiler.compileModule(module)
            assertEquals(4, units.size)
            for (unit in units) {
                assertEquals(NativeArchitecture.AArch64, unit.architecture)
                assertTrue(unit.machineCode.isNotEmpty(), "Expected non-empty AArch64 machine code for ${unit.originalFunction.id}")
                assertEquals(0, unit.machineCode.size % 4, "AArch64 machine code must be 4-byte aligned")
                // Last 4 bytes must encode AArch64 RET (0xD65F03C0 LE: C0 03 5F D6)
                val last = unit.machineCode.size - 4
                assertEquals(0xC0.toByte(), unit.machineCode[last])
                assertEquals(0x03.toByte(), unit.machineCode[last + 1])
                assertEquals(0x5F.toByte(), unit.machineCode[last + 2])
                assertEquals(0xD6.toByte(), unit.machineCode[last + 3])
            }
        }
    }

    @Test
    fun compilesWave2OpcodesTypesFinallyDirectCallAndPcTablesAcrossAllAbis() {
        val module = buildWave2AllOpcodesAndTypesModule()
        val abis = listOf(
            NativeCallingConvention.Win64Abi,
            NativeCallingConvention.SysVAmd64Abi,
            NativeCallingConvention.Aapcs64Abi,
            NativeCallingConvention.DarwinArm64Abi
        )
        for (abi in abis) {
            val compiler = NativeIrCompiler(abi, optimizationLevel = DynamoOptimizationLevel.O0)
            val units = compiler.compileModule(module)
            assertEquals(2, units.size)
            val showcaseUnit = units.first { it.originalFunction.id == "wave2_showcase" }
            assertTrue(showcaseUnit.machineCode.isNotEmpty())
            assertTrue(showcaseUnit.pcTable.isNotEmpty(), "Expected PC-to-frame entries for ${abi.name}")
            val helperUnit = units.first { it.originalFunction.id == "narrow_helper" }
            assertEquals(0, helperUnit.moduleCalleeSlot)
            val line = helperUnit.toStackTraceLine(0)
            assertEquals("narrow_helper", line.functionName)
            assertEquals("Math", line.className)
            assertEquals("App", line.namespace)
            assertEquals("math.src", line.sourceFile)
            assertTrue(line.isStatic)
        }
    }

    @Test
    fun runsDefaultO3OptimizationPipelineAndCustomPassesBeforeNativeLowering() {
        var customPassInvocations = 0
        val customPass = object : DynamoIrOptimizationPass {
            override val id: String = "test_probe_pass"
            override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.PRE_SIMPLIFY
            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                customPassInvocations++
                return module
            }
        }

        val foldableFn = DynamoIrBuilder(
            id = "const_fold_me",
            returnType = DynamoType.I64
        ).apply {
            val a = allocReg(DynamoType.I64)
            val b = allocReg(DynamoType.I64)
            val c = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constI64(a, 19L)
            constI64(b, 23L)
            addI64(c, a, b)
            ret(c)
        }.build()

        val compilerO0 = NativeIrCompiler(
            abi = NativeCallingConvention.Win64Abi,
            optimizationLevel = DynamoOptimizationLevel.O0
        )
        val compilerO3 = NativeIrCompiler(
            abi = NativeCallingConvention.Win64Abi,
            optimizationLevel = DynamoOptimizationLevel.O3,
            intrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
            customPasses = listOf(customPass)
        )
        assertEquals(DynamoOptimizationLevel.O3, compilerO3.optimizationLevel)

        val unitO0 = compilerO0.compile(foldableFn)
        val unitO3 = compilerO3.compile(foldableFn)
        assertTrue(customPassInvocations > 0)
        // Under O3, 19 + 23 folds to CONST_I64 42, shrinking instruction count and machine code size.
        val o0InstrCount = unitO0.compiledFunction.blocks.sumOf { it.instructions.size }
        val o3InstrCount = unitO3.compiledFunction.blocks.sumOf { it.instructions.size }
        assertTrue(o3InstrCount < o0InstrCount, "Expected O3 ($o3InstrCount) < O0 ($o0InstrCount) instructions")
        assertTrue(unitO3.machineCode.size <= unitO0.machineCode.size)
    }

    @Test
    fun reusesSpillSlotsForDisjointLiveIntervalsInNativeSpillSlotAllocator() {
        val fn = DynamoIrBuilder(
            id = "many_sequential_spills",
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            switchToBlock(entry)
            val acc = allocReg(DynamoType.I64)
            constI64(acc, 0L)
            // Create 24 strictly sequential non-overlapping registers.
            for (i in 0 until 24) {
                val t = allocReg(DynamoType.I64)
                constI64(t, (i + 1).toLong())
                addI64(acc, acc, t)
            }
            ret(acc)
        }.build()

        // Force severe register pressure (only 1 physical GPR) so 23+ temps must spill.
        val result = NativeSpillSlotAllocator(maxIntGprs = 1, maxFpRegs = 1).allocate(fn)
        assertTrue(result.allocation.spillSlotCount <= 2, "Expected reused spill slots <= 2, got ${result.allocation.spillSlotCount}")
        assertTrue(result.frameRegSlotCount < fn.registerCount, "Expected compacted frame slots < ${fn.registerCount}, got ${result.frameRegSlotCount}")
    }

    @Test
    fun resolvesTransitiveClassHierarchyAndPcTableEntries() {
        val module = buildWave2AllOpcodesAndTypesModule()
        val table = NativeClassHierarchyTable(module)
        val dogId = table.resolveTypeId("Dog")
        val animalId = table.resolveTypeId("Animal")
        val runnableId = table.resolveTypeId("Runnable")
        assertNotNull(dogId)
        assertNotNull(animalId)
        assertNotNull(runnableId)
        assertTrue(table.isSubtype(dogId, animalId))
        assertTrue(table.isSubtype(dogId, runnableId))
        assertFalse(table.isSubtype(animalId, dogId))
        assertTrue(table.isSubtypeByName("Dog", "Animal"))

        table.recordShapeMatchesType(shapeId = 77, targetTypeId = dogId)
        assertEquals(true, table.isShapeSubtype(77, animalId))
        assertEquals(true, table.isShapeSubtype(77, runnableId))

        val unit = NativeIrCompiler(NativeCallingConvention.Win64Abi).compileModule(module)
            .first { it.originalFunction.id == "wave2_showcase" }
        val firstPc = unit.pcTable.first()
        val found = unit.findFrameEntryForPc(firstPc.pcOffset + 1)
        assertNotNull(found)
        assertEquals(firstPc.blockId, found.blockId)
    }

    @Test
    fun rejectsGeneratorFunctionInNativeIrCompiler() {
        val genFn: DynamoFunctionDecl = DynamoIrBuilder(
            id = "gen",
            isGenerator = true,
            returnType = DynamoType.Dynamic
        ).apply {
            val rVal = allocReg(DynamoType.I64)
            val rRes = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constI64(rVal, 7L)
            yieldValue(rRes, rVal)
            retVoid()
        }.build()

        val compiler = NativeIrCompiler(NativeCallingConvention.Win64Abi)
        assertFailsWith<UnsupportedOperationException> {
            compiler.compile(genFn)
        }
    }
}
