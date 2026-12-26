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
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val nativeIrCompilerArchitectureTestSuite = jestSuite("NativeIrCompilerArchitectureTest") {
    fun buildRichModule(): DynamoModule {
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

    fun buildWave2AllOpcodesAndTypesModule(): DynamoModule {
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

    it("compilesModuleToX86_64Win64AndSysV") {
        val module = buildRichModule()

        for (abi in listOf(NativeCallingConvention.Win64Abi, NativeCallingConvention.SysVAmd64Abi)) {
            val compiler = NativeIrCompiler(abi)
            val units = compiler.compileModule(module)
            expect(units.size).toBe(4) // 3 top-level + 1 nested closure
            for (unit in units) {
                expect(unit.architecture).toBe(NativeArchitecture.X86_64)
                expect(unit.machineCode.isNotEmpty()).toBe(true)
                expect(unit.machineCode.contains(0xC3.toByte())).toBe(true)
            }
        }
    }

    it("compilesModuleToAArch64Aapcs64AndDarwinArm64") {
        val module = buildRichModule()

        for (abi in listOf(NativeCallingConvention.Aapcs64Abi, NativeCallingConvention.DarwinArm64Abi)) {
            val compiler = NativeIrCompiler(abi)
            val units = compiler.compileModule(module)
            expect(units.size).toBe(4)
            for (unit in units) {
                expect(unit.architecture).toBe(NativeArchitecture.AArch64)
                expect(unit.machineCode.isNotEmpty()).toBe(true)
                expect(unit.machineCode.size % 4).toBe(0)
                // Last 4 bytes must encode AArch64 RET (0xD65F03C0 LE: C0 03 5F D6)
                val last = unit.machineCode.size - 4
                expect(unit.machineCode[last]).toBe(0xC0.toByte())
                expect(unit.machineCode[last + 1]).toBe(0x03.toByte())
                expect(unit.machineCode[last + 2]).toBe(0x5F.toByte())
                expect(unit.machineCode[last + 3]).toBe(0xD6.toByte())
            }
        }
    }

    it("compilesWave2OpcodesTypesFinallyDirectCallAndPcTablesAcrossAllAbis") {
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
            expect(units.size).toBe(2)
            val showcaseUnit = units.first { it.originalFunction.id == "wave2_showcase" }
            expect(showcaseUnit.machineCode.isNotEmpty()).toBe(true)
            expect(showcaseUnit.pcTable.isNotEmpty()).toBe(true)
            val helperUnit = units.first { it.originalFunction.id == "narrow_helper" }
            expect(helperUnit.moduleCalleeSlot).toBe(0)
            val line = helperUnit.toStackTraceLine(0)
            expect(line.functionName).toBe("narrow_helper")
            expect(line.className).toBe("Math")
            expect(line.namespace).toBe("App")
            expect(line.sourceFile).toBe("math.src")
            expect(line.isStatic).toBe(true)
        }
    }

    it("runsDefaultO3OptimizationPipelineAndCustomPassesBeforeNativeLowering") {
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
        expect(compilerO3.optimizationLevel).toBe(DynamoOptimizationLevel.O3)

        val unitO0 = compilerO0.compile(foldableFn)
        val unitO3 = compilerO3.compile(foldableFn)
        expect(customPassInvocations > 0).toBe(true)
        // Under O3, 19 + 23 folds to CONST_I64 42, shrinking instruction count and machine code size.
        val o0InstrCount = unitO0.compiledFunction.blocks.sumOf { it.instructions.size }
        val o3InstrCount = unitO3.compiledFunction.blocks.sumOf { it.instructions.size }
        expect(o3InstrCount < o0InstrCount).toBe(true)
        expect(unitO3.machineCode.size <= unitO0.machineCode.size).toBe(true)
    }

    it("reusesSpillSlotsForDisjointLiveIntervalsInNativeSpillSlotAllocator") {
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
        expect(result.allocation.spillSlotCount <= 2).toBe(true)
        expect(result.frameRegSlotCount < fn.registerCount).toBe(true)
    }

    it("resolvesTransitiveClassHierarchyAndPcTableEntries") {
        val module = buildWave2AllOpcodesAndTypesModule()
        val table = NativeClassHierarchyTable(module)
        val dogId = table.resolveTypeId("Dog")
        val animalId = table.resolveTypeId("Animal")
        val runnableId = table.resolveTypeId("Runnable")
        expect(dogId).toBeNotNull()
        expect(animalId).toBeNotNull()
        expect(runnableId).toBeNotNull()
        expect(table.isSubtype(dogId!!, animalId!!)).toBe(true)
        expect(table.isSubtype(dogId, runnableId!!)).toBe(true)
        expect(table.isSubtype(animalId, dogId)).toBe(false)
        expect(table.isSubtypeByName("Dog", "Animal")).toBe(true)

        table.recordShapeMatchesType(shapeId = 77, targetTypeId = dogId)
        expect(table.isShapeSubtype(77, animalId)).toBe(true)
        expect(table.isShapeSubtype(77, runnableId)).toBe(true)

        val unit = NativeIrCompiler(NativeCallingConvention.Win64Abi).compileModule(module)
            .first { it.originalFunction.id == "wave2_showcase" }
        val firstPc = unit.pcTable.first()
        val found = unit.findFrameEntryForPc(firstPc.pcOffset + 1)
        expect(found).toBeNotNull()
        expect(found!!.blockId).toBe(firstPc.blockId)
    }

    it("rejectsGeneratorFunctionInNativeIrCompiler") {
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
        expect {
            compiler.compile(genFn)
        }.toThrow(UnsupportedOperationException::class)
    }

    it("neverAssignsOverlappingCrossClassOrStolenSpillsToSameFrameSlot") {
        val fn = DynamoIrBuilder(
            id = "cross_class_and_steal_spills",
            returnType = DynamoType.Str
        ).apply {
            val entry = createBlock("entry")
            switchToBlock(entry)

            // Long-lived INT_GPR intervals + staggered shorter ones to force register stealing + spilling
            val ints = List(9) { allocReg(DynamoType.I64) }
            val fps = List(6) { allocReg(DynamoType.F64) }
            val objs = List(4) { allocReg(DynamoType.Str) }

            ints.forEachIndexed { idx, r -> constI64(r, (idx + 1).toLong()) }
            fps.forEachIndexed { idx, r -> constF64(r, (idx + 1).toDouble()) }
            objs.forEachIndexed { idx, r -> constStr(r, "s$idx") }

            // Consume shorter-lived ints first, keeping earlier ones alive past later ones
            for (i in ints.size - 1 downTo 1) {
                addI64(ints[0], ints[0], ints[i])
            }
            for (i in fps.size - 1 downTo 1) {
                addF64(fps[0], fps[0], fps[i])
            }

            val intStr = allocReg(DynamoType.Str)
            val fpStr = allocReg(DynamoType.Str)
            val out = allocReg(DynamoType.Str)
            box(intStr, ints[0], DynamoType.I64)
            box(fpStr, fps[0], DynamoType.F64)
            strConcatN(out, intArrayOf(objs[0], objs[1], objs[2], objs[3], intStr, fpStr))
            ret(out)
        }.build()

        val result = NativeSpillSlotAllocator(maxIntGprs = 5, maxFpRegs = 4).allocate(fn)
        val allIntervals = result.allocation.intervals
        for (i in allIntervals.indices) {
            val a = allIntervals[i]
            for (j in i + 1 until allIntervals.size) {
                val b = allIntervals[j]
                if (a.virtualReg != b.virtualReg && a.startPos <= b.endPos && b.startPos <= a.endPos) {
                    expect(result.frameSlotMap[a.virtualReg] != result.frameSlotMap[b.virtualReg]).toBe(true)
                }
            }
        }
    }
}
