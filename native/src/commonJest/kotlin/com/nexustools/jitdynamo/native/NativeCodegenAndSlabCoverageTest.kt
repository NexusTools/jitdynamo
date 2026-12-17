package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val nativeCodegenAndSlabCoverageTestSuite = jestSuite("NativeCodegenAndSlabCoverageTest") {
    fun strictNativePolicy() = DynamoTieringPolicy(
        invocationThreshold = 0,
        loopBackEdgeThreshold = 0,
        allowInterpreterFallback = false,
        forceTier = DynamoExecutionTier.NATIVE_JIT
    )

    val allAbis = listOf(
        NativeCallingConvention.Win64Abi,
        NativeCallingConvention.SysVAmd64Abi,
        NativeCallingConvention.Aapcs64Abi,
        NativeCallingConvention.DarwinArm64Abi
    )

    it("allocatesMultipleChunksBeyond64KbInNativeCodeSlabAndReclaimsAllOnClose") {
        val baseRegions = NativeExecutableMemory.activeRegionCount
        val baseBytes = NativeExecutableMemory.activeAllocatedBytes

        // Build enough non-inlined functions so total compiled machine code exceeds 64KB (65536 bytes).
        val functions = (0 until 60).map { fnIdx ->
            DynamoIrBuilder(
                id = "slab_fn_$fnIdx",
                params = listOf(DynamoParamDecl("x", DynamoType.I64)),
                returnType = DynamoType.I64,
                effects = DynamoFunctionEffects(isNeverInline = true)
            ).apply {
                val rX = allocReg(DynamoType.I64)
                val rAcc = allocReg(DynamoType.I64)
                val entry = createBlock("entry")
                switchToBlock(entry)
                loadParam(rX, 0)
                constI64(rAcc, fnIdx.toLong())
                for (step in 1..120) {
                    val rConst = allocReg(DynamoType.I64)
                    val rMul = allocReg(DynamoType.I64)
                    constI64(rConst, (step * 17 + fnIdx).toLong())
                    addI64(rAcc, rAcc, rConst)
                    xorI64(rMul, rAcc, rX)
                    addI64(rAcc, rAcc, rMul)
                }
                ret(rAcc)
            }.build()
        }

        val module = DynamoModule("MultiChunkSlabMod", functions = functions)
        NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O0).use { engine ->
            val mod = engine.compileModule(module, DynamoDefaultRuntimeHooks())
            val totalCodeBytes = functions.sumOf { fn ->
                (mod.getFunction(fn.id) as NativeCompiledFunction).compiledCodeSizeBytes
            }
            expect(totalCodeBytes > 65536).toBe(true)
            expect(NativeExecutableMemory.activeRegionCount >= baseRegions + 2).toBe(true)
            expect(NativeExecutableMemory.activeAllocatedBytes >= baseBytes + 65536L).toBe(true)

            val interp = com.nexustools.jitdynamo.interpreter.DynamoInterpreter(DynamoDefaultRuntimeHooks()).compileModule(module)
            val firstExpected = interp.invokeFunction("slab_fn_0", arrayOf(7L))
            val lastExpected = interp.invokeFunction("slab_fn_59", arrayOf(13L))
            expect(mod.invokeFunction("slab_fn_0", arrayOf(7L))).toBe(firstExpected)
            expect(mod.invokeFunction("slab_fn_59", arrayOf(13L))).toBe(lastExpected)
            expect(engine.stats.nativeInvocations).toBe(2L)
            expect(engine.stats.interpreterInvocations).toBe(0L)

            mod.close()
            expect(NativeExecutableMemory.activeRegionCount).toBe(baseRegions)
            expect(NativeExecutableMemory.activeAllocatedBytes).toBe(baseBytes)
        }

        // Also test lazy per-function promotion path (deferSlabSeal = false -> allocateAndSealSlice) across >64KB.
        val tieredPolicy = DynamoTieringPolicy(
            invocationThreshold = 1,
            loopBackEdgeThreshold = 512,
            allowInterpreterFallback = false
        )
        NativeJitEngine(policy = tieredPolicy, optimizationLevel = DynamoOptimizationLevel.O0).use { engine ->
            val mod = engine.compileModule(module, DynamoDefaultRuntimeHooks())
            for (fn in functions) {
                mod.invokeFunction(fn.id, arrayOf(3L))
                mod.invokeFunction(fn.id, arrayOf(3L))
            }
            expect(NativeExecutableMemory.activeRegionCount >= baseRegions + 2).toBe(true)
            expect(engine.stats.nativeInvocations >= functions.size.toLong()).toBe(true)
            mod.close()
            expect(NativeExecutableMemory.activeRegionCount).toBe(baseRegions)
            expect(NativeExecutableMemory.activeAllocatedBytes).toBe(baseBytes)
        }

        // Verify NativeCodeSlab direct validation and closed-state guards.
        val slab = NativeCodeSlab(initialCapacityBytes = 4096)
        expect { slab.allocateSliceDeferred(ByteArray(0)) }.toThrow(IllegalArgumentException::class)
        expect { slab.allocateAndSealSlice(ByteArray(0)) }.toThrow(IllegalArgumentException::class)
        val slice1 = slab.allocateSliceDeferred(ByteArray(3000) { 0x90.toByte() })
        val slice2 = slab.allocateSliceDeferred(ByteArray(3000) { 0x90.toByte() })
        expect(slice1.sizeBytes).toBe(3000)
        expect(slice2.sizeBytes).toBe(3000)
        slab.sealPendingChunks()
        val slice3 = slab.allocateAndSealSlice(ByteArray(5000) { 0x90.toByte() })
        expect(slice3.sizeBytes).toBe(5000)
        slab.close()
        slab.close()
        expect { slab.allocateSliceDeferred(byteArrayOf(1)) }.toThrow(DynamoException::class)
        expect { slab.allocateAndSealSlice(byteArrayOf(1)) }.toThrow(DynamoException::class)
        expect(NativeExecutableMemory.activeRegionCount).toBe(baseRegions)
        expect(NativeExecutableMemory.activeAllocatedBytes).toBe(baseBytes)
    }

    it("handlesMultiLevelNamespacesTraitsNegativeSubtypesAndShapeCacheInHierarchyTable") {
        val nestedLeaf = DynamoClassDecl(
            name = "InnerWidget",
            packageName = "L1.L2.L3",
            superClass = "L1.L2.L3.Widget",
            traits = listOf("Serializable")
        )
        val widget = DynamoClassDecl(
            name = "Widget",
            packageName = "L1.L2.L3",
            interfaces = listOf("L1.L2.L3.Clickable"),
            nestedClasses = listOf(nestedLeaf)
        )
        val mod = DynamoModule(
            name = "DeepNsMod",
            interfaces = listOf(
                DynamoInterfaceDecl(name = "BaseMarker"),
                DynamoInterfaceDecl(name = "Serializable", superInterfaces = listOf("BaseMarker"))
            ),
            namespaces = listOf(
                DynamoNamespaceDecl(
                    name = "L1",
                    namespaces = listOf(
                        DynamoNamespaceDecl(
                            name = "L2",
                            namespaces = listOf(
                                DynamoNamespaceDecl(
                                    name = "L3",
                                    interfaces = listOf(
                                        DynamoInterfaceDecl(
                                            name = "Clickable",
                                            packageName = "L1.L2.L3",
                                            superInterfaces = listOf("BaseMarker")
                                        )
                                    ),
                                    classes = listOf(widget)
                                )
                            )
                        )
                    )
                )
            )
        )

        val table = NativeClassHierarchyTable(mod)
        expect(table.knownTypeCount >= 5).toBe(true)

        val innerId = table.resolveTypeId("L1.L2.L3.InnerWidget")!!
        val widgetId = table.resolveTypeId("Widget")!!
        val clickableId = table.resolveTypeId("L1.L2.L3.Clickable")!!
        val markerId = table.resolveTypeId("BaseMarker")!!
        val serialId = table.resolveTypeId("Serializable")!!

        // Positive transitive closures across class -> nested class -> superClass -> interface -> superInterface -> trait
        expect(table.isSubtype(innerId, widgetId)).toBe(true)
        expect(table.isSubtype(innerId, clickableId)).toBe(true)
        expect(table.isSubtype(innerId, markerId)).toBe(true)
        expect(table.isSubtype(innerId, serialId)).toBe(true)
        expect(table.isSubtypeByName("L1.L2.L3.InnerWidget", "BaseMarker")).toBe(true)

        // Negative subtypes, unknown types, and invalid IDs
        expect(table.isSubtype(widgetId, innerId)).toBe(false)
        expect(table.isSubtype(markerId, serialId)).toBe(false)
        expect(table.isSubtype(-1, widgetId)).toBe(false)
        expect(table.isSubtype(innerId, -1)).toBe(false)
        expect(table.isSubtype(innerId, 9999)).toBe(false)
        expect(table.resolveTypeId(null)).toBeNull()
        expect(table.resolveTypeId("")).toBeNull()
        expect(table.resolveTypeId("NoSuchType")).toBeNull()
        expect(table.isSubtypeByName("NoSuchType", "Widget")).toBe(false)
        expect(table.isSubtypeByName("Widget", "NoSuchType")).toBe(false)

        // Shape cache queries
        expect(table.isShapeSubtype(555, markerId)).toBeNull()
        table.recordShapeMatchesType(-1, widgetId)
        table.recordShapeMatchesType(555, 9999)
        expect(table.isShapeSubtype(555, markerId)).toBeNull()
        table.recordShapeMatchesType(555, widgetId)
        expect(table.isShapeSubtype(555, clickableId)).toBe(true)
        expect(table.isShapeSubtype(555, markerId)).toBe(true)
        expect(table.isShapeSubtype(555, innerId)).toBe(false)

        table.clear()
        expect(table.isShapeSubtype(555, clickableId)).toBeNull()
        expect(table.resolveTypeId("Widget")).toBeNull()
    }

    it("resolvesUniqueAmbiguousGeneratorAndLeafDescriptorsInNativeModuleCompileContext") {
        val pureLeaf = DynamoIrBuilder(
            id = "pure_leaf",
            name = "pure_leaf",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val rExtra = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rX, 0)
            loadParam(rExtra, 1) // extra undeclared param inferred as F64
            addI64(rOut, rX, rX)
            ret(rOut)
        }.build()

        val objFn = DynamoIrBuilder(
            id = "obj_fn",
            name = "obj_fn",
            returnType = DynamoType.Str
        ).apply {
            val rS = allocReg(DynamoType.Str)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constStr(rS, "hi")
            ret(rS)
        }.build()

        val dupA = DynamoIrBuilder(id = "nsA::dup", name = "dup", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); switchToBlock(createBlock("e")); constI64(r, 1L); ret(r)
        }.build()
        val dupB = DynamoIrBuilder(id = "nsB::dup", name = "dup", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); switchToBlock(createBlock("e")); constI64(r, 2L); ret(r)
        }.build()
        val capFn = DynamoIrBuilder(
            id = "cap_fn",
            name = "cap_fn",
            returnType = DynamoType.I64,
            captureNames = listOf("env0")
        ).apply {
            val r = allocReg(DynamoType.I64); switchToBlock(createBlock("e")); constI64(r, 3L); ret(r)
        }.build()
        val genFn = DynamoIrBuilder(
            id = "gen_fn",
            name = "gen_fn",
            isGenerator = true,
            returnType = DynamoType.I64
        ).apply {
            val r = allocReg(DynamoType.I64); switchToBlock(createBlock("e")); constI64(r, 4L); ret(r)
        }.build()

        val ctx = NativeModuleCompileContext(
            DynamoModule("CtxMod", functions = listOf(pureLeaf, objFn, dupA, dupB, capFn, genFn))
        )
        expect(ctx.functionCount).toBe(6)
        expect(ctx.slotOf("pure_leaf")).toBe(0)
        expect(ctx.slotOf("dup")).toBeNull()
        expect(ctx.slotOf("nsA::dup")).toBe(2)
        expect(ctx.slotOf("nsB::dup")).toBe(3)
        expect(ctx.resolveDirectCallee("dup")).toBeNull()
        expect(ctx.resolveDirectCallee("cap_fn")).toBeNull()
        expect(ctx.resolveDirectCallee("gen_fn")).toBeNull()

        val leafDesc = ctx.resolveDirectCallee("pure_leaf")
        expect(leafDesc).toBeNotNull()
        expect(leafDesc!!.isLeafNoThrowNoAlloc).toBe(true)
        expect(leafDesc.paramSlotTypes.toList()).toEqual(listOf(DynamoType.I64, DynamoType.F64))

        val objDesc = ctx.resolveDirectCallee("obj_fn")
        expect(objDesc).toBeNotNull()
        expect(objDesc!!.isLeafNoThrowNoAlloc).toBe(false)
    }

    it("compilesAndExecutesDivRemShiftsFpBranchingTryFinallyAndCrossTypeDirectCallsAcrossAllAbis") {
        // 1. DIV_I64 / REM_I64 including Long.MIN_VALUE / -1 and / 0 exception
        val divRemFn = DynamoIrBuilder(
            id = "div_rem_ops",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64), DynamoParamDecl("isRem", DynamoType.Bool)),
            returnType = DynamoType.I64
        ).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val rIsRem = allocReg(DynamoType.Bool)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            val remBlk = createBlock("rem")
            val divBlk = createBlock("div")
            switchToBlock(entry)
            loadParam(rA, 0)
            loadParam(rB, 1)
            loadParam(rIsRem, 2)
            branchIfTrue(rIsRem, remBlk, divBlk)
            switchToBlock(remBlk)
            remI64(rOut, rA, rB)
            ret(rOut)
            switchToBlock(divBlk)
            divI64(rOut, rA, rB)
            ret(rOut)
        }.build()

        // 2. Integer bitwise, shifts, narrow normalization, FP arithmetic, F32 rounding, and cross-class MOVE
        val arithAndMovesFn = DynamoIrBuilder(
            id = "arith_and_moves",
            params = listOf(DynamoParamDecl("x", DynamoType.I64), DynamoParamDecl("y", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val rY = allocReg(DynamoType.F64)
            val rShift = allocReg(DynamoType.I64)
            val rTmp = allocReg(DynamoType.I64)
            val rNeg = allocReg(DynamoType.I64)
            val rI8 = allocReg(DynamoType.I8)
            val rU8 = allocReg(DynamoType.U8)
            val rI16 = allocReg(DynamoType.I16)
            val rI32 = allocReg(DynamoType.I32)
            val rF32 = allocReg(DynamoType.F32)
            val rF64a = allocReg(DynamoType.F64)
            val rF64b = allocReg(DynamoType.F64)
            val rObj = allocReg(DynamoType.Dynamic)
            val rUnboxed = allocReg(DynamoType.F64)
            val rCond = allocReg(DynamoType.Bool)
            val entry = createBlock("entry")
            val truthy = createBlock("truthy")
            val falsy = createBlock("falsy")
            switchToBlock(entry)
            loadParam(rX, 0)
            loadParam(rY, 1)
            constI64(rShift, 2L)
            shlI64(rTmp, rX, rShift)
            shrI64(rTmp, rTmp, rShift)
            ushrI64(rTmp, rTmp, rShift)
            negI64(rNeg, rTmp)
            move(rI8, rNeg)
            move(rU8, rX)
            move(rI16, rI8)
            convI64ToI32(rI32, rU8)
            convI32ToI64(rTmp, rI16)
            addI64(rTmp, rTmp, rI32)
            move(rF64a, rTmp) // INT -> FP move
            move(rF32, rY) // F64 -> F32 move
            subF64(rF64b, rF64a, rF32)
            divF64(rF64b, rF64b, rY)
            remF64(rF64b, rF64b, rY)
            negF64(rF64b, rF64b)
            move(rObj, rF64b) // FP -> OBJ box move
            move(rUnboxed, rObj) // OBJ -> FP unbox move
            cmpF64(rCond, rUnboxed, rY, DynamoCmpPredicate.LT)
            branchIfFalse(rCond, falsy, truthy)
            switchToBlock(truthy)
            // Also test FP branchIfTrue with rUnboxed
            branchIfTrue(rUnboxed, falsy, falsy)
            switchToBlock(falsy)
            ret(rUnboxed)
        }.build()

        // 3. Cross-type CALL_DIRECT marshaling (INT->FP, FP->INT, INT->OBJ, omitted default arg, Void->Dynamic, callee throw caught)
        val crossCallee = DynamoIrBuilder(
            id = "cross_callee",
            params = listOf(DynamoParamDecl("fp", DynamoType.F64), DynamoParamDecl("i", DynamoType.I64), DynamoParamDecl("dyn", DynamoType.Dynamic)),
            returnType = DynamoType.I64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rFp = allocReg(DynamoType.F64)
            val rI = allocReg(DynamoType.I64)
            val rDyn = allocReg(DynamoType.Dynamic)
            val rFpI = allocReg(DynamoType.I64)
            val rDynI = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val rTempStr = allocReg(DynamoType.Str)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rFp, 0)
            loadParam(rI, 1)
            loadParam(rDyn, 2)
            constStr(rTempStr, "temp_handle_cleanup")
            convF64ToI64(rFpI, rFp)
            unbox(rDynI, rDyn, DynamoType.I64)
            addI64(rSum, rFpI, rI)
            addI64(rSum, rSum, rDynI)
            ret(rSum)
        }.build()

        val voidCallee = DynamoIrBuilder(
            id = "void_callee",
            returnType = DynamoType.Void,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            switchToBlock(createBlock("entry"))
            retVoid()
        }.build()

        val throwingCallee = DynamoIrBuilder(
            id = "throw_callee",
            returnType = DynamoType.I64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rErr = allocReg(DynamoType.Str)
            switchToBlock(createBlock("entry"))
            constStr(rErr, "callee_boom")
            throwEx(rErr)
        }.build()

        val crossCaller = DynamoIrBuilder(
            id = "cross_caller",
            params = listOf(DynamoParamDecl("iArg", DynamoType.I64), DynamoParamDecl("fArg", DynamoType.F64)),
            returnType = DynamoType.I64
        ).apply {
            val rI = allocReg(DynamoType.I64)
            val rF = allocReg(DynamoType.F64)
            val rRes = allocReg(DynamoType.I64)
            val rVoidDyn = allocReg(DynamoType.Dynamic)
            val rCaught = allocReg(DynamoType.Dynamic)
            val rTen = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            val tryBlk = createBlock("tryBlk")
            val catchBlk = createBlock("catchBlk")
            switchToBlock(entry)
            loadParam(rI, 0)
            loadParam(rF, 1)
            // INT->FP, FP->INT, INT->OBJ marshaling in CALL_DIRECT
            callDirect(rRes, "cross_callee", intArrayOf(rI, rF, rI))
            // Void callee -> Dynamic return boxing
            callDirect(rVoidDyn, "void_callee")
            jump(tryBlk)
            switchToBlock(tryBlk)
            callDirect(rTen, "throw_callee")
            ret(rTen)
            switchToBlock(catchBlk)
            catchException(rCaught)
            constI64(rTen, 100L)
            addI64(rRes, rRes, rTen)
            ret(rRes)
            addTryRegion(tryStartBlock = tryBlk, tryEndBlock = tryBlk, catchBlock = catchBlk)
        }.build()

        // 4. GUARD_TYPE fast primitive/Dynamic path + try/finally return & branch
        val guardAndFinallyFn = DynamoIrBuilder(
            id = "guard_and_finally",
            params = listOf(DynamoParamDecl("v", DynamoType.I64), DynamoParamDecl("flag", DynamoType.Dynamic)),
            returnType = DynamoType.I64
        ).apply {
            val rV = allocReg(DynamoType.I64)
            val rFlag = allocReg(DynamoType.Dynamic)
            val rZero = allocReg(DynamoType.I64)
            val rTwo = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            val tryBlk = createBlock("tryBlk")
            val primPass = createBlock("primPass")
            val strPass = createBlock("strPass")
            val strFail = createBlock("strFail")
            val finBlk = createBlock("finBlk")
            switchToBlock(entry)
            loadParam(rV, 0)
            loadParam(rFlag, 1)
            constI64(rZero, 0L)
            constI64(rTwo, 2L)
            move(rOut, rV)
            jump(tryBlk)
            switchToBlock(tryBlk)
            guardType(rV, DynamoType.I64, primPass, strFail)
            switchToBlock(primPass)
            guardType(rFlag, DynamoType.Str, strPass, strFail)
            switchToBlock(strPass)
            addI64(rOut, rOut, rTwo)
            ret(rOut)
            switchToBlock(strFail)
            ret(rV)
            switchToBlock(finBlk)
            retVoid()
            addTryRegion(tryStartBlock = tryBlk, tryEndBlock = strFail, catchBlock = finBlk, finallyBlock = finBlk)
        }.build()

        // 5. Large frame on AArch64 + x86_64
        val bigCallee = DynamoIrBuilder(
            id = "big_callee_all",
            params = List(600) { idx -> DynamoParamDecl("p$idx", DynamoType.I64) },
            returnType = DynamoType.I64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val r = allocReg(DynamoType.I64)
            switchToBlock(createBlock("e"))
            loadParam(r, 0)
            ret(r)
        }.build()
        val bigCaller = DynamoIrBuilder(
            id = "big_caller_all",
            returnType = DynamoType.I64
        ).apply {
            val rOne = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            switchToBlock(createBlock("e"))
            constI64(rOne, 9L)
            callDirect(rOut, "big_callee_all", IntArray(600) { rOne })
            ret(rOut)
        }.build()

        val module = DynamoModule(
            "CodegenCoverageMod",
            functions = listOf(divRemFn, arithAndMovesFn, crossCallee, voidCallee, throwingCallee, crossCaller, guardAndFinallyFn, bigCallee, bigCaller)
        )

        // Compile across all 4 ABIs (x86_64 Win64/SysV + AArch64 Aapcs64/DarwinArm64)
        for (abi in allAbis) {
            val units = NativeIrCompiler(abi, optimizationLevel = DynamoOptimizationLevel.O0).compileModule(module)
            expect(units.size).toBe(module.functions.size)
            for (u in units) {
                expect(u.machineCode.isNotEmpty()).toBe(true)
            }
        }

        // Execute on host NativeJitEngine with fallback disabled
        NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O0).use { engine ->
            val mod = engine.compileModule(module, DynamoDefaultRuntimeHooks())

            expect(mod.invokeFunction("div_rem_ops", arrayOf(43L, 5L, false))).toBe(8L)
            expect(mod.invokeFunction("div_rem_ops", arrayOf(43L, 5L, true))).toBe(3L)
            expect(mod.invokeFunction("div_rem_ops", arrayOf(Long.MIN_VALUE, -1L, false))).toBe(Long.MIN_VALUE)
            expect(mod.invokeFunction("div_rem_ops", arrayOf(Long.MIN_VALUE, -1L, true))).toBe(0L)
            expect { mod.invokeFunction("div_rem_ops", arrayOf(10L, 0L, false)) }.toThrow(DynamoException::class)

            val arithRes = mod.invokeFunction("arith_and_moves", arrayOf(25L, 4.0)) as Double
            expect(arithRes).toBe(-3.75)

            // cross_caller(10, 5.7) -> cross_callee(10.0, 5, 10) = 25 + 100 from catch = 125
            expect(mod.invokeFunction("cross_caller", arrayOf(10L, 5.7))).toBe(125L)

            expect(mod.invokeFunction("guard_and_finally", arrayOf(10L, "yes"))).toBe(12L)
            expect(mod.invokeFunction("guard_and_finally", arrayOf(10L, 999L))).toBe(10L)
            expect(mod.invokeFunction("big_caller_all")).toBe(9L)

            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("preservesLiveStringsAndIntsAcrossRegisterSpillsDuringStrConcatN") {
        val spillConcatFn = DynamoIrBuilder(
            id = "spill_concat_live",
            returnType = DynamoType.Str
        ).apply {
            val entry = createBlock("entry")
            switchToBlock(entry)

            val ints = List(8) { allocReg(DynamoType.I64) }
            val strs = List(4) { allocReg(DynamoType.Str) }

            for (i in ints.indices) {
                constI64(ints[i], (i + 1).toLong() * 10L)
            }
            strs.forEachIndexed { idx, r -> constStr(r, "seg$idx:") }

            // Sum in reverse so earlier ints stay live across later defs and spills
            for (i in ints.indices.reversed()) {
                if (i > 0) addI64(ints[0], ints[0], ints[i])
            }
            val boxedSum = allocReg(DynamoType.Str)
            val result = allocReg(DynamoType.Str)
            box(boxedSum, ints[0], DynamoType.I64)
            strConcatN(result, intArrayOf(strs[0], strs[1], strs[2], strs[3], boxedSum))
            ret(result)
        }.build()

        val module = DynamoModule("SpillConcatMod", functions = listOf(spillConcatFn))
        NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O0).use { engine ->
            val mod = engine.compileModule(module, DynamoDefaultRuntimeHooks())
            expect(mod.invokeFunction("spill_concat_live")).toBe("seg0:seg1:seg2:seg3:360")
        }
    }
}
