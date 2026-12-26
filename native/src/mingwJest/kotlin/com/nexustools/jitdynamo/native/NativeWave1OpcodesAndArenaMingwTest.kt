package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val nativeWave1OpcodesAndArenaMingwTestSuite = jestSuite("NativeWave1OpcodesAndArenaMingwTest") {
    fun strictNativePolicy() = DynamoTieringPolicy(
        invocationThreshold = 0,
        loopBackEdgeThreshold = 0,
        allowInterpreterFallback = false,
        forceTier = DynamoExecutionTier.NATIVE_JIT
    )

    fun assertDoubleBitsEqual(actual: Any?, expected: Any?) {
        val a = actual as Double
        val e = expected as Double
        expect(a.toRawBits()).toBe(e.toRawBits())
    }

    it("executesI32ArithmeticBitwiseShiftsComparesAndConversionsWithInterpreterParity") {
        val fn = DynamoIrBuilder(
            id = "i32_matrix",
            params = listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)),
            returnType = DynamoType.I64
        ).apply {
            val rA = allocReg(DynamoType.I32)
            val rB = allocReg(DynamoType.I32)
            val rAdd = allocReg(DynamoType.I32)
            val rSub = allocReg(DynamoType.I32)
            val rMul = allocReg(DynamoType.I32)
            val rDiv = allocReg(DynamoType.I32)
            val rRem = allocReg(DynamoType.I32)
            val rNeg = allocReg(DynamoType.I32)
            val rAnd = allocReg(DynamoType.I32)
            val rOr = allocReg(DynamoType.I32)
            val rXor = allocReg(DynamoType.I32)
            val rShl = allocReg(DynamoType.I32)
            val rShr = allocReg(DynamoType.I32)
            val rUshr = allocReg(DynamoType.I32)
            val rLt = allocReg(DynamoType.Bool)
            val rSel = allocReg(DynamoType.I32)
            val rF = allocReg(DynamoType.F64)
            val rBack = allocReg(DynamoType.I32)
            val rOut = allocReg(DynamoType.I64)
            val rTmp = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rA, 0)
            loadParam(rB, 1)
            addI32(rAdd, rA, rB)
            subI32(rSub, rA, rB)
            mulI32(rMul, rA, rB)
            divI32(rDiv, rA, rB)
            remI32(rRem, rA, rB)
            negI32(rNeg, rA)
            andI32(rAnd, rA, rB)
            orI32(rOr, rA, rB)
            xorI32(rXor, rA, rB)
            shlI32(rShl, rA, rB)
            shrI32(rShr, rA, rB)
            ushrI32(rUshr, rA, rB)
            cmpI32(rLt, rA, rB, DynamoCmpPredicate.LT)
            selectI32(rSel, rAdd, rSub, rLt)
            convI32ToF64(rF, rSel)
            convF64ToI32(rBack, rF)
            convI32ToI64(rOut, rBack)
            for (r in intArrayOf(rMul, rDiv, rRem, rNeg, rAnd, rOr, rXor, rShl, rShr, rUshr)) {
                convI32ToI64(rTmp, r)
                addI64(rOut, rOut, rTmp)
            }
            ret(rOut)
        }.build()

        val divZeroFn = DynamoIrBuilder(
            id = "i32_div_fn",
            params = listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rA = allocReg(DynamoType.I32)
            val rB = allocReg(DynamoType.I32)
            val rOut = allocReg(DynamoType.I32)
            switchToBlock(createBlock("entry"))
            loadParam(rA, 0)
            loadParam(rB, 1)
            divI32(rOut, rA, rB)
            ret(rOut)
        }.build()

        val mod = DynamoModule("I32Mod", functions = listOf(fn, divZeroFn))
        val interp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O0)
        val interpMod = interp.compileModule(mod)

        NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O0).use { engine ->
            val nativeMod = engine.compileModule(mod, DynamoDefaultRuntimeHooks())
            val pairs = listOf(
                15 to 4,
                -100 to 7,
                Int.MAX_VALUE to 1,
                Int.MIN_VALUE to -1,
                -1 to 3
            )
            for ((a, b) in pairs) {
                val args = arrayOf<Any?>(a, b)
                expect(nativeMod.invokeFunction("i32_matrix", args)).toBe(interpMod.invokeFunction("i32_matrix", args))
            }
            expect(nativeMod.invokeFunction("i32_div_fn", arrayOf<Any?>(Int.MIN_VALUE, -1))).toBe(Int.MIN_VALUE)
            expect { nativeMod.invokeFunction("i32_div_fn", arrayOf<Any?>(10, 0)) }.toThrow(DynamoException::class)
            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)
            nativeMod.close()
        }
    }

    it("executesBitcastsSelectAndHardwareFpMathWithIeee754Parity") {
        val bitsRoundTripFn = DynamoIrBuilder(
            id = "bits_roundtrip",
            params = listOf(DynamoParamDecl("x", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rBits = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.F64)
            switchToBlock(createBlock("entry"))
            loadParam(rX, 0)
            f64ToBitsI64(rBits, rX)
            i64BitsToF64(rOut, rBits)
            ret(rOut)
        }.build()

        val selectAllFn = DynamoIrBuilder(
            id = "select_all",
            params = listOf(
                DynamoParamDecl("cond", DynamoType.Bool),
                DynamoParamDecl("t", DynamoType.F64),
                DynamoParamDecl("f", DynamoType.F64)
            ),
            returnType = DynamoType.F64
        ).apply {
            val rC = allocReg(DynamoType.Bool)
            val rT = allocReg(DynamoType.F64)
            val rF = allocReg(DynamoType.F64)
            val rTi = allocReg(DynamoType.I64)
            val rFi = allocReg(DynamoType.I64)
            val rSi = allocReg(DynamoType.I64)
            val rSf = allocReg(DynamoType.F64)
            val rSif = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.F64)
            switchToBlock(createBlock("entry"))
            loadParam(rC, 0)
            loadParam(rT, 1)
            loadParam(rF, 2)
            convF64ToI64(rTi, rT)
            convF64ToI64(rFi, rF)
            selectI64(rSi, rTi, rFi, rC)
            selectF64(rSf, rT, rF, rC)
            convI64ToF64(rSif, rSi)
            addF64(rOut, rSf, rSif)
            ret(rOut)
        }.build()

        val fpUnaryFn = { id: String, emitOp: DynamoIrBuilder.(Int, Int) -> Unit ->
            DynamoIrBuilder(id = id, params = listOf(DynamoParamDecl("x", DynamoType.F64)), returnType = DynamoType.F64).apply {
                val rX = allocReg(DynamoType.F64)
                val rOut = allocReg(DynamoType.F64)
                switchToBlock(createBlock("entry"))
                loadParam(rX, 0)
                emitOp(rOut, rX)
                ret(rOut)
            }.build()
        }
        val fpBinaryFn = { id: String, emitOp: DynamoIrBuilder.(Int, Int, Int) -> Unit ->
            DynamoIrBuilder(
                id = id,
                params = listOf(DynamoParamDecl("a", DynamoType.F64), DynamoParamDecl("b", DynamoType.F64)),
                returnType = DynamoType.F64
            ).apply {
                val rA = allocReg(DynamoType.F64)
                val rB = allocReg(DynamoType.F64)
                val rOut = allocReg(DynamoType.F64)
                switchToBlock(createBlock("entry"))
                loadParam(rA, 0)
                loadParam(rB, 1)
                emitOp(rOut, rA, rB)
                ret(rOut)
            }.build()
        }
        val fmaFn = DynamoIrBuilder(
            id = "op_fma",
            params = listOf(
                DynamoParamDecl("a", DynamoType.F64),
                DynamoParamDecl("b", DynamoType.F64),
                DynamoParamDecl("c", DynamoType.F64)
            ),
            returnType = DynamoType.F64
        ).apply {
            val rA = allocReg(DynamoType.F64)
            val rB = allocReg(DynamoType.F64)
            val rC = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.F64)
            switchToBlock(createBlock("entry"))
            loadParam(rA, 0)
            loadParam(rB, 1)
            loadParam(rC, 2)
            fmaF64(rOut, rA, rB, rC)
            ret(rOut)
        }.build()

        val mod = DynamoModule(
            "HwFpMod",
            functions = listOf(
                bitsRoundTripFn,
                selectAllFn,
                fpUnaryFn("op_sqrt") { d, s -> sqrtF64(d, s) },
                fpUnaryFn("op_abs") { d, s -> absF64(d, s) },
                fpUnaryFn("op_neg") { d, s -> negF64(d, s) },
                fpUnaryFn("op_floor") { d, s -> floorF64(d, s) },
                fpUnaryFn("op_ceil") { d, s -> ceilF64(d, s) },
                fpUnaryFn("op_trunc") { d, s -> truncF64(d, s) },
                fpBinaryFn("op_min") { d, a, b -> minF64(d, a, b) },
                fpBinaryFn("op_max") { d, a, b -> maxF64(d, a, b) },
                fpBinaryFn("op_copysign") { d, a, b -> copysignF64(d, a, b) },
                fmaFn
            )
        )

        val interpMod = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O0).compileModule(mod)
        NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O0).use { engine ->
            val nativeMod = engine.compileModule(mod, DynamoDefaultRuntimeHooks())

            // Negative zero and NaN bitcast preservation
            assertDoubleBitsEqual(nativeMod.invokeFunction("bits_roundtrip", arrayOf(-0.0)), -0.0)
            assertDoubleBitsEqual(nativeMod.invokeFunction("bits_roundtrip", arrayOf(Double.NaN)), Double.NaN)
            assertDoubleBitsEqual(nativeMod.invokeFunction("select_all", arrayOf(true, 10.5, -3.5)), 20.5)
            assertDoubleBitsEqual(nativeMod.invokeFunction("select_all", arrayOf(false, 10.5, -3.5)), -6.5)

            val unaryInputs = doubleArrayOf(0.0, -0.0, 2.25, -2.75, 0.5, -0.5, 9.0, Double.POSITIVE_INFINITY, Double.NaN)
            for (v in unaryInputs) {
                for (fnName in listOf("op_sqrt", "op_abs", "op_neg", "op_floor", "op_ceil", "op_trunc")) {
                    assertDoubleBitsEqual(
                        nativeMod.invokeFunction(fnName, arrayOf(v)),
                        interpMod.invokeFunction(fnName, arrayOf(v))
                    )
                }
            }

            val pairInputs = listOf(
                0.0 to -0.0,
                -0.0 to 0.0,
                Double.NaN to 1.5,
                1.5 to Double.NaN,
                -4.2 to 3.8,
                Double.NEGATIVE_INFINITY to Double.POSITIVE_INFINITY
            )
            for ((a, b) in pairInputs) {
                for (fnName in listOf("op_min", "op_max", "op_copysign")) {
                    assertDoubleBitsEqual(
                        nativeMod.invokeFunction(fnName, arrayOf(a, b)),
                        interpMod.invokeFunction(fnName, arrayOf(a, b))
                    )
                }
            }

            // FMA cancellation precision check: (1 + 2^-27) * (1 - 2^-27) - 1 = -2^-54
            val a = 1.0 + 7.450580596923828e-9
            val b = 1.0 - 7.450580596923828e-9
            assertDoubleBitsEqual(
                nativeMod.invokeFunction("op_fma", arrayOf(a, b, -1.0)),
                interpMod.invokeFunction("op_fma", arrayOf(a, b, -1.0))
            )
            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)
            nativeMod.close()
        }
    }

    it("executesDirectLibmTranscendentalsWithExactInterpreterParity") {
        val unaryTransFn = { id: String, emitOp: DynamoIrBuilder.(Int, Int) -> Unit ->
            DynamoIrBuilder(id = id, params = listOf(DynamoParamDecl("x", DynamoType.F64)), returnType = DynamoType.F64).apply {
                val rX = allocReg(DynamoType.F64)
                val rOut = allocReg(DynamoType.F64)
                switchToBlock(createBlock("entry"))
                loadParam(rX, 0)
                emitOp(rOut, rX)
                ret(rOut)
            }.build()
        }
        val binaryTransFn = { id: String, emitOp: DynamoIrBuilder.(Int, Int, Int) -> Unit ->
            DynamoIrBuilder(
                id = id,
                params = listOf(DynamoParamDecl("a", DynamoType.F64), DynamoParamDecl("b", DynamoType.F64)),
                returnType = DynamoType.F64
            ).apply {
                val rA = allocReg(DynamoType.F64)
                val rB = allocReg(DynamoType.F64)
                val rOut = allocReg(DynamoType.F64)
                switchToBlock(createBlock("entry"))
                loadParam(rA, 0)
                loadParam(rB, 1)
                emitOp(rOut, rA, rB)
                ret(rOut)
            }.build()
        }

        // Also verify caller-saved XMM live values survive across direct libm call!
        val chainWithLiveRegsFn = DynamoIrBuilder(
            id = "trans_live_chain",
            params = listOf(DynamoParamDecl("x", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val r1 = allocReg(DynamoType.F64)
            val r2 = allocReg(DynamoType.F64)
            val r3 = allocReg(DynamoType.F64)
            val r4 = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.F64)
            switchToBlock(createBlock("entry"))
            loadParam(rX, 0)
            sinF64(r1, rX)
            cosF64(r2, rX)
            expF64(r3, rX)
            tanhF64(r4, rX)
            addF64(rOut, r1, r2)
            addF64(rOut, rOut, r3)
            addF64(rOut, rOut, r4)
            ret(rOut)
        }.build()

        val mod = DynamoModule(
            "LibmMod",
            functions = listOf(
                unaryTransFn("t_exp") { d, s -> expF64(d, s) },
                unaryTransFn("t_expm1") { d, s -> expm1F64(d, s) },
                unaryTransFn("t_log") { d, s -> logF64(d, s) },
                unaryTransFn("t_log1p") { d, s -> log1pF64(d, s) },
                unaryTransFn("t_sin") { d, s -> sinF64(d, s) },
                unaryTransFn("t_cos") { d, s -> cosF64(d, s) },
                unaryTransFn("t_tanh") { d, s -> tanhF64(d, s) },
                unaryTransFn("t_sinh") { d, s -> sinhF64(d, s) },
                unaryTransFn("t_cosh") { d, s -> coshF64(d, s) },
                unaryTransFn("t_erf") { d, s -> erfF64(d, s) },
                binaryTransFn("t_pow") { d, a, b -> powF64(d, a, b) },
                binaryTransFn("t_atan2") { d, a, b -> atan2F64(d, a, b) },
                binaryTransFn("t_hypot") { d, a, b -> hypotF64(d, a, b) },
                binaryTransFn("t_fmod") { d, a, b -> remF64(d, a, b) },
                chainWithLiveRegsFn
            )
        )

        val interpMod = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O0).compileModule(mod)
        NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O0).use { engine ->
            val nativeMod = engine.compileModule(mod, DynamoDefaultRuntimeHooks())

            for (v in doubleArrayOf(0.0, 0.5, 1.25, 3.5)) {
                for (name in listOf("t_exp", "t_expm1", "t_log", "t_log1p", "t_sin", "t_cos", "t_tanh", "t_sinh", "t_cosh", "t_erf", "trans_live_chain")) {
                    if ((name == "t_log") && v == 0.0) continue
                    assertDoubleBitsEqual(
                        nativeMod.invokeFunction(name, arrayOf(v)),
                        interpMod.invokeFunction(name, arrayOf(v))
                    )
                }
            }
            for ((a, b) in listOf(2.5 to 3.0, -3.0 to 4.0, 7.5 to 2.25)) {
                for (name in listOf("t_pow", "t_atan2", "t_hypot", "t_fmod")) {
                    if (name == "t_pow" && a < 0.0) continue
                    assertDoubleBitsEqual(
                        nativeMod.invokeFunction(name, arrayOf(a, b)),
                        interpMod.invokeFunction(name, arrayOf(a, b))
                    )
                }
            }
            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)
            nativeMod.close()
        }
    }

    it("executesDynamoLinearArenaMemoryOpsAndResolveNumericKernelWithZeroBoxing") {
        // Kernel 1: explicit arena parameter + loop scaling F64 elements in place via MEM_LOAD_F64 / MEM_STORE_F64.
        val scaleKernel = DynamoIrBuilder(
            id = "scale_arena",
            params = listOf(
                DynamoParamDecl("arena", DynamoType.Dynamic),
                DynamoParamDecl("n", DynamoType.I32),
                DynamoParamDecl("offset", DynamoType.I32),
                DynamoParamDecl("factor", DynamoType.F64)
            ),
            returnType = DynamoType.I32
        ).apply {
            val rArena = allocReg(DynamoType.Dynamic)
            val rN = allocReg(DynamoType.I32)
            val rOff = allocReg(DynamoType.I32)
            val rFactor = allocReg(DynamoType.F64)
            val rI = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rIdx = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rVal = allocReg(DynamoType.F64)
            val rLen = allocReg(DynamoType.I32)

            val entry = createBlock("entry")
            val header = createBlock("header")
            val body = createBlock("body")
            val exit = createBlock("exit")

            switchToBlock(entry)
            loadParam(rArena, 0)
            loadParam(rN, 1)
            loadParam(rOff, 2)
            loadParam(rFactor, 3)
            constI32(rI, 0)
            constI32(rOne, 1)
            jump(header)

            switchToBlock(header)
            cmpI32(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, body, exit)

            switchToBlock(body)
            addI32(rIdx, rOff, rI)
            memLoadF64(rVal, rIdx, baseReg = rArena, byteScale = 8)
            mulF64(rVal, rVal, rFactor)
            memStoreF64(rIdx, rVal, baseReg = rArena, byteScale = 8)
            addI32(rI, rI, rOne)
            jump(header)

            switchToBlock(exit)
            memLen(rLen, baseReg = rArena, byteScale = 8)
            ret(rLen)
        }.build()

        // Kernel 2: implicit active arena (baseReg = -1) + I32/I64/U8/MEM_COPY/MEM_FILL + direct callee sharing arena.
        val helperReadF64 = DynamoIrBuilder(
            id = "helper_read_f64",
            params = listOf(DynamoParamDecl("idx", DynamoType.I64)),
            returnType = DynamoType.F64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rIdx = allocReg(DynamoType.I64)
            val rVal = allocReg(DynamoType.F64)
            switchToBlock(createBlock("entry"))
            loadParam(rIdx, 0)
            memLoadF64(rVal, rIdx, baseReg = -1, byteScale = 8)
            ret(rVal)
        }.build()

        val implicitArenaKernel = DynamoIrBuilder(
            id = "implicit_arena_ops",
            params = listOf(
                DynamoParamDecl("i0", DynamoType.I32),
                DynamoParamDecl("i1", DynamoType.I32),
                DynamoParamDecl("f0", DynamoType.F64)
            ),
            returnType = DynamoType.I32
        ).apply {
            val rI0 = allocReg(DynamoType.I32)
            val rI1 = allocReg(DynamoType.I32)
            val rF0 = allocReg(DynamoType.F64)
            val rReadF = allocReg(DynamoType.F64)
            val rI32Val = allocReg(DynamoType.I32)
            val rI64Val = allocReg(DynamoType.I64)
            val rU8Val = allocReg(DynamoType.I32)
            val rByteOff = allocReg(DynamoType.I64)
            val rSrcOff = allocReg(DynamoType.I64)
            val rCopyLen = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I32)

            switchToBlock(createBlock("entry"))
            loadParam(rI0, 0)
            loadParam(rI1, 1)
            loadParam(rF0, 2)

            // Write F64 at element 0, read back via CALL_DIRECT helper_read_f64, store at element 1.
            constI64(rByteOff, 0L)
            memStoreF64(rByteOff, rF0, baseReg = -1, byteScale = 8)
            callDirect(rReadF, "helper_read_f64", intArrayOf(rByteOff))
            constI64(rSrcOff, 1L)
            memStoreF64(rSrcOff, rReadF, baseReg = -1, byteScale = 8)

            // Write I32 at byte offset 64, I64 at byte offset 72, U8 at byte offset 80.
            constI64(rByteOff, 16L) // 16 * 4 = 64
            memStoreI32(rByteOff, rI0, baseReg = -1, byteScale = 4)
            memLoadI32(rI32Val, rByteOff, baseReg = -1, byteScale = 4)

            constI64(rByteOff, 9L) // 9 * 8 = 72
            convI32ToI64(rI64Val, rI1)
            memStoreI64(rByteOff, rI64Val, baseReg = -1, byteScale = 8)
            memLoadI64(rI64Val, rByteOff, baseReg = -1, byteScale = 8)

            constI64(rByteOff, 80L)
            memFill(rByteOff, rCopyLen.also { constI64(it, 4L) }, immFillByte = 0xAB)
            memLoadU8(rU8Val, rByteOff, baseReg = -1, byteScale = 1)

            // MEM_COPY 8 bytes from byte offset 0 to byte offset 16 (element 2).
            constI64(rByteOff, 16L)
            constI64(rSrcOff, 0L)
            constI64(rCopyLen, 8L)
            memCopy(rByteOff, rSrcOff, rCopyLen)

            convI64ToI32(rOut, rI64Val)
            addI32(rOut, rOut, rI32Val)
            addI32(rOut, rOut, rU8Val)
            ret(rOut)
        }.build()

        val oobKernel = DynamoIrBuilder(
            id = "oob_load",
            params = listOf(DynamoParamDecl("arena", DynamoType.Dynamic), DynamoParamDecl("idx", DynamoType.I32)),
            returnType = DynamoType.F64
        ).apply {
            val rA = allocReg(DynamoType.Dynamic)
            val rIdx = allocReg(DynamoType.I32)
            val rOut = allocReg(DynamoType.F64)
            switchToBlock(createBlock("entry"))
            loadParam(rA, 0)
            loadParam(rIdx, 1)
            memLoadF64(rOut, rIdx, baseReg = rA, byteScale = 8)
            ret(rOut)
        }.build()

        val mod = DynamoModule("ArenaMod", functions = listOf(scaleKernel, helperReadF64, implicitArenaKernel, oobKernel))
        val arena = DynamoLinearArena(256)
        try {
            for (i in 0 until 8) {
                arena.writeF64At(i, (i + 1).toDouble())
            }

            NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O0).use { engine ->
                val nativeMod = engine.compileModule(mod, DynamoDefaultRuntimeHooks())
                val kernel = nativeMod.resolveNumericKernel("scale_arena")!!
                val f64Count = kernel.invokeArena(arena, iArg0 = 4, iArg1 = 2, fArg0 = 3.0)
                expect(f64Count).toBe(32)
                expect(arena.readF64At(0)).toBe(1.0)
                expect(arena.readF64At(1)).toBe(2.0)
                expect(arena.readF64At(2)).toBe(9.0)
                expect(arena.readF64At(3)).toBe(12.0)
                expect(arena.readF64At(4)).toBe(15.0)
                expect(arena.readF64At(5)).toBe(18.0)
                expect(arena.readF64At(6)).toBe(7.0)

                val compiledScaleFn = nativeMod.getFunction("scale_arena") as NativeCompiledFunction
                // Direct kernel execution via raw I64 pointer must not intern any object handles!
                expect(compiledScaleFn.lastCallPeakObjectHandles <= 1).toBe(true)

                // Verify implicit active arena kernel + MEM_COPY + MEM_FILL + CALL_DIRECT propagation
                val implicitKernel = nativeMod.resolveNumericKernel("implicit_arena_ops")!!
                val sumRes = implicitKernel.invokeArena(arena, iArg0 = 100, iArg1 = 23, fArg0 = 42.5)
                expect(sumRes).toBe(100 + 23 + 0xAB)
                expect(arena.readF64At(0)).toBe(42.5)
                expect(arena.readF64At(1)).toBe(42.5)
                expect(arena.readF64At(2)).toBe(42.5)
                expect(arena.readI32(64)).toBe(100)
                expect(arena.readI64(72)).toBe(23L)
                expect(arena.readU8(80)).toBe(0xAB)

                // Verify DoubleArray slow-path compatibility via invokeFunction
                val dblArr = doubleArrayOf(2.0, 4.0, 6.0)
                expect(nativeMod.invokeFunction("oob_load", arrayOf(dblArr, 1))).toBe(4.0)

                // Verify bounds-check throws DynamoException cleanly for negative & OOB index
                expect { kernel.invokeArena(arena, iArg0 = 1, iArg1 = -1, fArg0 = 1.0) }.toThrow(DynamoException::class)
                expect { nativeMod.invokeFunction("oob_load", arrayOf(arena, 32)) }.toThrow(DynamoException::class)

                expect(engine.stats.nativeInvocations > 0L).toBe(true)
                expect(engine.stats.interpreterInvocations).toBe(0L)
                nativeMod.close()
            }
        } finally {
            arena.close()
        }
    }
}
