package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.LocalDecl
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.Opcodes
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.ValueType

/**
 * WebAssembly floating-point math lowering helper mapping [DynamoOpcode] math instructions to
 * native WASM instructions, unboxed JS `Math.*` imports, or pure-WASM Cody-Waite / minimax
 * polynomial helpers (`exp`, `expm1`, `log`, `tanh`, `erf`, `fma`) with IEEE-754 edge-case parity.
 */
object WasmMathIntrinsics {
    enum class Strategy {
        /** Native WASM instructions + JS `Math.*` imports + pure-WASM `erf` & `fma` matching interpreter. */
        HYBRID_HOST_AND_PURE,
        /** Native WASM instructions + pure-WASM Cody-Waite/minimax helpers (`exp`, `expm1`, `log`, `tanh`, `erf`, `fma`). */
        PURE_WASM_INLINED,
        /** Native WASM instructions + unboxed host imports for all transcendentals (`erf`, `fma` inclusive). */
        HOST_IMPORTS_ONLY
    }

    enum class HelperKind {
        EXP,
        EXPM1,
        LOG,
        TANH,
        ERF,
        FMA
    }

    fun isNativeWasmOp(opcode: DynamoOpcode): Boolean = when (opcode) {
        DynamoOpcode.SQRT_F64,
        DynamoOpcode.ABS_F64,
        DynamoOpcode.NEG_F64,
        DynamoOpcode.MIN_F64,
        DynamoOpcode.MAX_F64,
        DynamoOpcode.FLOOR_F64,
        DynamoOpcode.CEIL_F64,
        DynamoOpcode.TRUNC_F64,
        DynamoOpcode.COPYSIGN_F64,
        DynamoOpcode.F64_TO_BITS_I64,
        DynamoOpcode.I64_BITS_TO_F64 -> true
        else -> false
    }

    fun nativeWasmByte(opcode: DynamoOpcode): Int = when (opcode) {
        DynamoOpcode.SQRT_F64 -> Opcodes.F64_SQRT
        DynamoOpcode.ABS_F64 -> Opcodes.F64_ABS
        DynamoOpcode.NEG_F64 -> Opcodes.F64_NEG
        DynamoOpcode.MIN_F64 -> Opcodes.F64_MIN
        DynamoOpcode.MAX_F64 -> Opcodes.F64_MAX
        DynamoOpcode.FLOOR_F64 -> Opcodes.F64_FLOOR
        DynamoOpcode.CEIL_F64 -> Opcodes.F64_CEIL
        DynamoOpcode.TRUNC_F64 -> Opcodes.F64_TRUNC
        DynamoOpcode.COPYSIGN_F64 -> Opcodes.F64_COPYSIGN
        DynamoOpcode.F64_TO_BITS_I64 -> Opcodes.I64_REINTERPRET_F64
        DynamoOpcode.I64_BITS_TO_F64 -> Opcodes.F64_REINTERPRET_I64
        else -> throw IllegalArgumentException("Not a native WASM math opcode: $opcode")
    }

    fun hostMathImportName(opcode: DynamoOpcode): String? = when (opcode) {
        DynamoOpcode.REM_F64 -> "rem"
        DynamoOpcode.EXP_F64 -> "exp"
        DynamoOpcode.EXPM1_F64 -> "expm1"
        DynamoOpcode.LOG_F64 -> "log"
        DynamoOpcode.LOG1P_F64 -> "log1p"
        DynamoOpcode.POW_F64 -> "pow"
        DynamoOpcode.SIN_F64 -> "sin"
        DynamoOpcode.COS_F64 -> "cos"
        DynamoOpcode.TANH_F64 -> "tanh"
        DynamoOpcode.SINH_F64 -> "sinh"
        DynamoOpcode.COSH_F64 -> "cosh"
        DynamoOpcode.ATAN2_F64 -> "atan2"
        DynamoOpcode.HYPOT_F64 -> "hypot"
        DynamoOpcode.ERF_F64 -> "erf"
        DynamoOpcode.FMA_F64 -> "fma"
        else -> null
    }

    fun mathArity(opcode: DynamoOpcode): Int = when (opcode) {
        DynamoOpcode.REM_F64,
        DynamoOpcode.MIN_F64,
        DynamoOpcode.MAX_F64,
        DynamoOpcode.COPYSIGN_F64,
        DynamoOpcode.POW_F64,
        DynamoOpcode.ATAN2_F64,
        DynamoOpcode.HYPOT_F64 -> 2
        DynamoOpcode.FMA_F64 -> 3
        else -> 1
    }

    fun pureHelperForOpcode(opcode: DynamoOpcode, strategy: Strategy): HelperKind? = when (strategy) {
        Strategy.HOST_IMPORTS_ONLY -> null
        Strategy.HYBRID_HOST_AND_PURE -> when (opcode) {
            DynamoOpcode.ERF_F64 -> HelperKind.ERF
            DynamoOpcode.FMA_F64 -> HelperKind.FMA
            else -> null
        }
        Strategy.PURE_WASM_INLINED -> when (opcode) {
            DynamoOpcode.EXP_F64 -> HelperKind.EXP
            DynamoOpcode.EXPM1_F64 -> HelperKind.EXPM1
            DynamoOpcode.LOG_F64 -> HelperKind.LOG
            DynamoOpcode.TANH_F64 -> HelperKind.TANH
            DynamoOpcode.ERF_F64 -> HelperKind.ERF
            DynamoOpcode.FMA_F64 -> HelperKind.FMA
            else -> null
        }
    }

    /**
     * Emits pure-WASM `fma(a: f64, b: f64, c: f64) -> f64` using Veltkamp splitting and
     * TwoProd/TwoSum error-free transformations matching `DynamoFma.fma` bit-for-bit.
     */
    fun buildFmaHelperBody(): WasmBinaryWriter.CodeBody {
        val w = WasmBinaryWriter()
        // Params: 0=a, 1=b, 2=c (f64)
        // Locals: 3=absA, 4=absB, 5=absC, 6=sa, 7=sb, 8=sc, 9=res, 10=p, 11=ca/aHi, 12=aLo, 13=cb/bHi, 14=bLo, 15=pErr, 16=s, 17=v (f64); 18=shiftExp (i32)
        val locals = listOf(LocalDecl(15, ValueType.F64), LocalDecl(1, ValueType.I32))

        fun get(idx: Int) {
            w.writeByte(Opcodes.LOCAL_GET)
            w.writeU32(idx)
        }
        fun set(idx: Int) {
            w.writeByte(Opcodes.LOCAL_SET)
            w.writeU32(idx)
        }
        fun tee(idx: Int) {
            w.writeByte(Opcodes.LOCAL_TEE)
            w.writeU32(idx)
        }
        fun f64c(v: Double) {
            w.writeByte(Opcodes.F64_CONST)
            w.writeF64(v)
        }
        fun i32c(v: Int) {
            w.writeByte(Opcodes.I32_CONST)
            w.writeS32(v)
        }

        // Check NaN: a != a || b != b || c != c
        get(0); get(0); w.writeByte(Opcodes.F64_NE)
        get(1); get(1); w.writeByte(Opcodes.F64_NE); w.writeByte(Opcodes.I32_OR)
        get(2); get(2); w.writeByte(Opcodes.F64_NE); w.writeByte(Opcodes.I32_OR)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        f64c(Double.NaN); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        get(0); w.writeByte(Opcodes.F64_ABS); tee(3)
        f64c(Double.POSITIVE_INFINITY); w.writeByte(Opcodes.F64_EQ)
        get(1); w.writeByte(Opcodes.F64_ABS); tee(4)
        f64c(Double.POSITIVE_INFINITY); w.writeByte(Opcodes.F64_EQ)
        w.writeByte(Opcodes.I32_OR)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(0); get(1); w.writeByte(Opcodes.F64_MUL); get(2); w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        get(2); w.writeByte(Opcodes.F64_ABS); tee(5)
        f64c(Double.POSITIVE_INFINITY); w.writeByte(Opcodes.F64_EQ)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(2); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        get(0); f64c(0.0); w.writeByte(Opcodes.F64_EQ)
        get(1); f64c(0.0); w.writeByte(Opcodes.F64_EQ)
        w.writeByte(Opcodes.I32_OR)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(0); get(1); w.writeByte(Opcodes.F64_MUL); get(2); w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        get(0); set(6)
        get(1); set(7)
        get(2); set(8)
        i32c(0); set(18)

        // needsScale = absA > 1e150 || absB > 1e150 || absC > 1e290 || absA < 1e-150 || absB < 1e-150
        get(3); f64c(1e150); w.writeByte(Opcodes.F64_GT)
        get(4); f64c(1e150); w.writeByte(Opcodes.F64_GT); w.writeByte(Opcodes.I32_OR)
        get(5); f64c(1e290); w.writeByte(Opcodes.F64_GT); w.writeByte(Opcodes.I32_OR)
        get(3); f64c(1e-150); w.writeByte(Opcodes.F64_LT); w.writeByte(Opcodes.I32_OR)
        get(4); f64c(1e-150); w.writeByte(Opcodes.F64_LT); w.writeByte(Opcodes.I32_OR)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        run {
            val scaleUp = 1.3407807929942597e154
            val scaleDown = 7.458340731200207e-155
            // Scale A
            get(3); f64c(1e150); w.writeByte(Opcodes.F64_GT)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(6); f64c(scaleDown); w.writeByte(Opcodes.F64_MUL); set(6)
            get(18); i32c(512); w.writeByte(Opcodes.I32_ADD); set(18)
            w.writeByte(Opcodes.ELSE)
            get(3); f64c(1e-150); w.writeByte(Opcodes.F64_LT)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(6); f64c(scaleUp); w.writeByte(Opcodes.F64_MUL); set(6)
            get(18); i32c(512); w.writeByte(Opcodes.I32_SUB); set(18)
            w.writeByte(Opcodes.END)
            w.writeByte(Opcodes.END)

            // Scale B
            get(4); f64c(1e150); w.writeByte(Opcodes.F64_GT)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(7); f64c(scaleDown); w.writeByte(Opcodes.F64_MUL); set(7)
            get(18); i32c(512); w.writeByte(Opcodes.I32_ADD); set(18)
            w.writeByte(Opcodes.ELSE)
            get(4); f64c(1e-150); w.writeByte(Opcodes.F64_LT)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(7); f64c(scaleUp); w.writeByte(Opcodes.F64_MUL); set(7)
            get(18); i32c(512); w.writeByte(Opcodes.I32_SUB); set(18)
            w.writeByte(Opcodes.END)
            w.writeByte(Opcodes.END)

            // Scale C
            get(18); i32c(0); w.writeByte(Opcodes.I32_GT_S)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(8); f64c(scaleDown); w.writeByte(Opcodes.F64_MUL); set(8)
            get(18); i32c(512); w.writeByte(Opcodes.I32_GT_S)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(8); f64c(scaleDown); w.writeByte(Opcodes.F64_MUL); set(8)
            w.writeByte(Opcodes.END)
            w.writeByte(Opcodes.ELSE)
            get(18); i32c(0); w.writeByte(Opcodes.I32_LT_S)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(5); f64c(1e150); w.writeByte(Opcodes.F64_LT)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(8); f64c(scaleUp); w.writeByte(Opcodes.F64_MUL); set(8)
            get(18); i32c(-512); w.writeByte(Opcodes.I32_LT_S)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(8); w.writeByte(Opcodes.F64_ABS); f64c(1e150); w.writeByte(Opcodes.F64_LT)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(8); f64c(scaleUp); w.writeByte(Opcodes.F64_MUL); set(8)
            w.writeByte(Opcodes.ELSE)
            get(2); w.writeByte(Opcodes.RETURN)
            w.writeByte(Opcodes.END)
            w.writeByte(Opcodes.END)
            w.writeByte(Opcodes.ELSE)
            get(2); w.writeByte(Opcodes.RETURN)
            w.writeByte(Opcodes.END)
            w.writeByte(Opcodes.END)
            w.writeByte(Opcodes.END)
        }
        w.writeByte(Opcodes.END)

        // fmaUnscaled(sa=6, sb=7, sc=8) -> res=9
        // p = sa * sb
        get(6); get(7); w.writeByte(Opcodes.F64_MUL); set(10)
        // ca = split * sa; aHi = ca - (ca - sa); aLo = sa - aHi
        f64c(134217729.0); get(6); w.writeByte(Opcodes.F64_MUL); tee(11)
        get(11); get(6); w.writeByte(Opcodes.F64_SUB); w.writeByte(Opcodes.F64_SUB); set(11) // aHi in 11
        get(6); get(11); w.writeByte(Opcodes.F64_SUB); set(12) // aLo in 12
        // cb = split * sb; bHi = cb - (cb - sb); bLo = sb - bHi
        f64c(134217729.0); get(7); w.writeByte(Opcodes.F64_MUL); tee(13)
        get(13); get(7); w.writeByte(Opcodes.F64_SUB); w.writeByte(Opcodes.F64_SUB); set(13) // bHi in 13
        get(7); get(13); w.writeByte(Opcodes.F64_SUB); set(14) // bLo in 14
        // pErr = ((aHi * bHi - p) + aHi * bLo + aLo * bHi) + aLo * bLo
        get(11); get(13); w.writeByte(Opcodes.F64_MUL); get(10); w.writeByte(Opcodes.F64_SUB)
        get(11); get(14); w.writeByte(Opcodes.F64_MUL); w.writeByte(Opcodes.F64_ADD)
        get(12); get(13); w.writeByte(Opcodes.F64_MUL); w.writeByte(Opcodes.F64_ADD)
        get(12); get(14); w.writeByte(Opcodes.F64_MUL); w.writeByte(Opcodes.F64_ADD); set(15)
        // s = p + sc; v = s - p; sErr = (p - (s - v)) + (sc - v)
        get(10); get(8); w.writeByte(Opcodes.F64_ADD); tee(16)
        get(10); w.writeByte(Opcodes.F64_SUB); set(17) // v in 17
        // res = s + (pErr + ((p - (s - v)) + (sc - v)))
        get(16)
        get(15)
        get(10); get(16); get(17); w.writeByte(Opcodes.F64_SUB); w.writeByte(Opcodes.F64_SUB)
        get(8); get(17); w.writeByte(Opcodes.F64_SUB); w.writeByte(Opcodes.F64_ADD)
        w.writeByte(Opcodes.F64_ADD)
        w.writeByte(Opcodes.F64_ADD); set(9)

        // Rescale by shiftExp (18)
        val scaleUp = 1.3407807929942597e154
        val scaleDown = 7.458340731200207e-155
        w.writeByte(Opcodes.BLOCK); w.writeByte(ValueType.VOID_BLOCK)
        w.writeByte(Opcodes.LOOP); w.writeByte(ValueType.VOID_BLOCK)
        get(18); i32c(512); w.writeByte(Opcodes.I32_LT_S); w.writeByte(Opcodes.BR_IF); w.writeU32(1)
        get(9); f64c(scaleUp); w.writeByte(Opcodes.F64_MUL); set(9)
        get(18); i32c(512); w.writeByte(Opcodes.I32_SUB); set(18)
        w.writeByte(Opcodes.BR); w.writeU32(0)
        w.writeByte(Opcodes.END); w.writeByte(Opcodes.END)

        w.writeByte(Opcodes.BLOCK); w.writeByte(ValueType.VOID_BLOCK)
        w.writeByte(Opcodes.LOOP); w.writeByte(ValueType.VOID_BLOCK)
        get(18); i32c(-512); w.writeByte(Opcodes.I32_GT_S); w.writeByte(Opcodes.BR_IF); w.writeU32(1)
        get(9); f64c(scaleDown); w.writeByte(Opcodes.F64_MUL); set(9)
        get(18); i32c(512); w.writeByte(Opcodes.I32_ADD); set(18)
        w.writeByte(Opcodes.BR); w.writeU32(0)
        w.writeByte(Opcodes.END); w.writeByte(Opcodes.END)

        get(9)
        return WasmBinaryWriter.CodeBody(locals, w.toByteArray())
    }

    /**
     * Emits pure-WASM `erf(x: f64) -> f64` using the fdlibm/Sun rational Chebyshev polynomial
     * matching `ErfApproximation.erf` bit-for-bit, calling [expFuncIdx] for the tail exponential.
     */
    fun buildErfHelperBody(expFuncIdx: Int): WasmBinaryWriter.CodeBody {
        val w = WasmBinaryWriter()
        // Param 0 = x
        // Locals: 1=ax, 2=z, 3=r, 4=s, 5=y, 6=rPoly, 7=sPoly (f64)
        val locals = listOf(LocalDecl(7, ValueType.F64))

        fun get(idx: Int) { w.writeByte(Opcodes.LOCAL_GET); w.writeU32(idx) }
        fun set(idx: Int) { w.writeByte(Opcodes.LOCAL_SET); w.writeU32(idx) }
        fun tee(idx: Int) { w.writeByte(Opcodes.LOCAL_TEE); w.writeU32(idx) }
        fun f64c(v: Double) { w.writeByte(Opcodes.F64_CONST); w.writeF64(v) }
        fun horner(vIdx: Int, coeffs: DoubleArray) {
            // Evaluates coeffs[0] + v * (coeffs[1] + v * (...))
            f64c(coeffs[coeffs.lastIndex])
            for (i in coeffs.lastIndex - 1 downTo 0) {
                get(vIdx)
                w.writeByte(Opcodes.F64_MUL)
                f64c(coeffs[i])
                w.writeByte(Opcodes.F64_ADD)
            }
        }
        fun applySignAndReturn(valIdx: Int) {
            get(valIdx)
            get(0)
            w.writeByte(Opcodes.F64_COPYSIGN)
            w.writeByte(Opcodes.RETURN)
        }

        // if (x.isNaN() || x == 0.0) return x
        get(0); get(0); w.writeByte(Opcodes.F64_NE)
        get(0); f64c(0.0); w.writeByte(Opcodes.F64_EQ)
        w.writeByte(Opcodes.I32_OR)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(0); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        get(0); w.writeByte(Opcodes.F64_ABS); tee(1)
        f64c(0.84375); w.writeByte(Opcodes.F64_LT)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        run {
            get(1); f64c(3.725290298461914e-9); w.writeByte(Opcodes.F64_LT)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            get(1); f64c(1.3877787807814457e-17); w.writeByte(Opcodes.F64_LT)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            f64c(0.125); f64c(8.0); get(0); w.writeByte(Opcodes.F64_MUL)
            f64c(1.02703333676410069053e+00); get(0); w.writeByte(Opcodes.F64_MUL)
            w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL); w.writeByte(Opcodes.RETURN)
            w.writeByte(Opcodes.END)
            get(0); f64c(1.28379167095512586316e-01); get(0); w.writeByte(Opcodes.F64_MUL)
            w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.RETURN)
            w.writeByte(Opcodes.END)

            get(0); get(0); w.writeByte(Opcodes.F64_MUL); set(2)
            horner(2, doubleArrayOf(
                1.28379167095512558561e-01, -3.25042107247001499370e-01,
                -2.84817495755985104766e-02, -5.77027029648944159157e-03,
                -2.37630166566501626084e-05
            ))
            set(3)
            horner(2, doubleArrayOf(
                1.0, 3.97917223959155352819e-01, 6.50222499887672944485e-02,
                5.08130628187576562776e-03, 1.32494738004321644526e-04,
                -3.96022827877536812320e-06
            ))
            set(4)
            get(0); get(0); get(3); get(4); w.writeByte(Opcodes.F64_DIV)
            w.writeByte(Opcodes.F64_MUL); w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.RETURN)
        }
        w.writeByte(Opcodes.END)

        get(1); f64c(1.25); w.writeByte(Opcodes.F64_LT)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        run {
            get(1); f64c(1.0); w.writeByte(Opcodes.F64_SUB); set(2) // s2
            horner(2, doubleArrayOf(
                -2.36211856075265944077e-03, 4.14856118683748331666e-01,
                -3.72207876035701323847e-01, 3.18346619901161753674e-01,
                -1.10894694282396677476e-01, 3.54783043256182359371e-02,
                -2.16637559486879084300e-03
            ))
            set(3)
            horner(2, doubleArrayOf(
                1.0, 1.06420880400844228286e-01, 5.40397917702171048935e-01,
                7.18286544141962662868e-02, 1.26171219808761642112e-01,
                1.36370839120290507362e-02, 1.19844998467991074170e-02
            ))
            set(4)
            f64c(8.45062911510467529297e-01)
            get(3); get(4); w.writeByte(Opcodes.F64_DIV); w.writeByte(Opcodes.F64_ADD); set(5)
            applySignAndReturn(5)
        }
        w.writeByte(Opcodes.END)

        get(1); f64c(6.0); w.writeByte(Opcodes.F64_LT)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        run {
            f64c(1.0); get(1); get(1); w.writeByte(Opcodes.F64_MUL); w.writeByte(Opcodes.F64_DIV); set(4) // s
            get(1); f64c(2.857142857142857); w.writeByte(Opcodes.F64_LT)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            horner(4, doubleArrayOf(
                -9.86494403484714822705e-03, -6.93858572707181764372e-01,
                -1.05586262253232909814e+01, -6.23753324503260060396e+01,
                -1.62396669462573470355e+02, -1.84605092906711035994e+02,
                -8.12874355063065934246e+01, -9.81432934416914548592e+00
            ))
            set(6)
            horner(4, doubleArrayOf(
                1.0, 1.96512716674392571292e+01, 1.37657754143519042600e+02,
                4.34565877475229228821e+02, 6.45387271733267880336e+02,
                4.29008140027567833386e+02, 1.08635005541779435134e+02,
                6.57024977031928170135e+00, -6.04244152148580987438e-02
            ))
            set(7)
            w.writeByte(Opcodes.ELSE)
            horner(4, doubleArrayOf(
                -9.86494292470009928597e-03, -7.99283237680523006574e-01,
                -1.77579549177547519889e+01, -1.60636384855821916062e+02,
                -6.37566443368389627722e+02, -1.02509513161107724954e+03,
                -4.83519191608651397019e+02
            ))
            set(6)
            horner(4, doubleArrayOf(
                1.0, 3.03380607434824582924e+01, 3.25792512996573918826e+02,
                1.53672958608443695994e+03, 3.19985821950859553908e+03,
                2.55305040643316442583e+03, 4.74528541206955367215e+02,
                -2.24409524465858183362e+01
            ))
            set(7)
            w.writeByte(Opcodes.END)

            // z = Double.fromBits(ax.toRawBits() and -0x100000000L)
            get(1)
            w.writeByte(Opcodes.I64_REINTERPRET_F64)
            w.writeByte(Opcodes.I64_CONST); w.writeS64(-0x100000000L)
            w.writeByte(Opcodes.I64_AND)
            w.writeByte(Opcodes.F64_REINTERPRET_I64); set(2)

            // r = exp(-z*z - 0.5625) * exp((z - ax)*(z + ax) + rPoly/sPoly)
            get(2); w.writeByte(Opcodes.F64_NEG); get(2); w.writeByte(Opcodes.F64_MUL)
            f64c(0.5625); w.writeByte(Opcodes.F64_SUB)
            w.writeByte(Opcodes.CALL); w.writeU32(expFuncIdx)

            get(2); get(1); w.writeByte(Opcodes.F64_SUB)
            get(2); get(1); w.writeByte(Opcodes.F64_ADD)
            w.writeByte(Opcodes.F64_MUL)
            get(6); get(7); w.writeByte(Opcodes.F64_DIV)
            w.writeByte(Opcodes.F64_ADD)
            w.writeByte(Opcodes.CALL); w.writeU32(expFuncIdx)
            w.writeByte(Opcodes.F64_MUL); set(3)

            f64c(1.0); get(3); get(1); w.writeByte(Opcodes.F64_DIV); w.writeByte(Opcodes.F64_SUB); set(5)
            applySignAndReturn(5)
        }
        w.writeByte(Opcodes.END)

        f64c(1.0); get(0); w.writeByte(Opcodes.F64_COPYSIGN)
        return WasmBinaryWriter.CodeBody(locals, w.toByteArray())
    }

    /**
     * Emits pure-WASM Cody-Waite `exp(x: f64) -> f64` using range reduction `x = k*ln(2) + r`
     * and a degree-5 Remez/fdlibm polynomial on `[-ln2/2, ln2/2]`.
     */
    fun buildPureExpHelperBody(): WasmBinaryWriter.CodeBody {
        val w = WasmBinaryWriter()
        // Param 0 = x
        // Locals: 1=hi, 2=lo, 3=r, 4=t, 5=c (f64); 6=k (i32)
        val locals = listOf(LocalDecl(5, ValueType.F64), LocalDecl(1, ValueType.I32))
        fun get(idx: Int) { w.writeByte(Opcodes.LOCAL_GET); w.writeU32(idx) }
        fun set(idx: Int) { w.writeByte(Opcodes.LOCAL_SET); w.writeU32(idx) }
        fun f64c(v: Double) { w.writeByte(Opcodes.F64_CONST); w.writeF64(v) }
        fun i32c(v: Int) { w.writeByte(Opcodes.I32_CONST); w.writeS32(v) }

        // NaN
        get(0); get(0); w.writeByte(Opcodes.F64_NE)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(0); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        // Overflow -> +Inf
        get(0); f64c(709.782712893384); w.writeByte(Opcodes.F64_GT)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        f64c(Double.POSITIVE_INFINITY); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        // Underflow -> 0.0
        get(0); f64c(-745.1332191019412); w.writeByte(Opcodes.F64_LT)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        f64c(0.0); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        // k = trunc(invLn2 * x + copysign(0.5, x))
        f64c(1.442695040888963387); get(0); w.writeByte(Opcodes.F64_MUL)
        f64c(0.5); get(0); w.writeByte(Opcodes.F64_COPYSIGN)
        w.writeByte(Opcodes.F64_ADD)
        w.writeMiscOp(Opcodes.MISC_I32_TRUNC_SAT_F64_S)
        set(6)

        // hi = x - k * LN2_HI; lo = k * LN2_LO; r = hi - lo
        get(0); get(6); w.writeByte(Opcodes.F64_CONVERT_I32_S); f64c(6.93147180369123816490e-01); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_SUB); set(1)
        get(6); w.writeByte(Opcodes.F64_CONVERT_I32_S); f64c(1.90821492927058770002e-10); w.writeByte(Opcodes.F64_MUL); set(2)
        get(1); get(2); w.writeByte(Opcodes.F64_SUB); set(3)

        // fdlibm exp polynomial: t = r*r; c = r - t*(P1 + t*(P2 + t*(P3 + t*(P4 + t*P5))))
        get(3); get(3); w.writeByte(Opcodes.F64_MUL); set(4)
        get(3)
        get(4)
        f64c(1.66666666666666019037e-01)
        get(4)
        f64c(-2.77777777770155933842e-03)
        get(4)
        f64c(6.61375632143793436117e-05)
        get(4)
        f64c(-1.65339022054652515390e-06)
        get(4); f64c(4.13813679705723846039e-08); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_SUB); set(5)

        // y = 1.0 - ((lo - (r * c) / (2.0 - c)) - hi)
        f64c(1.0)
        get(2)
        get(3); get(5); w.writeByte(Opcodes.F64_MUL)
        f64c(2.0); get(5); w.writeByte(Opcodes.F64_SUB)
        w.writeByte(Opcodes.F64_DIV)
        w.writeByte(Opcodes.F64_SUB)
        get(1); w.writeByte(Opcodes.F64_SUB)
        w.writeByte(Opcodes.F64_SUB)
        set(4) // reuse local 4 = y

        // Scale by 2^k via exponent bits (handle k >= -1021 vs subnormal)
        get(6); i32c(-1021); w.writeByte(Opcodes.I32_GE_S)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(4); w.writeByte(Opcodes.I64_REINTERPRET_F64)
        get(6); w.writeByte(Opcodes.I64_EXTEND_I32_S)
        w.writeByte(Opcodes.I64_CONST); w.writeS64(52L); w.writeByte(Opcodes.I64_SHL)
        w.writeByte(Opcodes.I64_ADD)
        w.writeByte(Opcodes.F64_REINTERPRET_I64); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.ELSE)
        get(4); w.writeByte(Opcodes.I64_REINTERPRET_F64)
        get(6); i32c(1000); w.writeByte(Opcodes.I32_ADD)
        w.writeByte(Opcodes.I64_EXTEND_I32_S)
        w.writeByte(Opcodes.I64_CONST); w.writeS64(52L); w.writeByte(Opcodes.I64_SHL)
        w.writeByte(Opcodes.I64_ADD)
        w.writeByte(Opcodes.F64_REINTERPRET_I64)
        f64c(9.33263618503218878990e-302) // 2^-1000
        w.writeByte(Opcodes.F64_MUL); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        f64c(0.0)
        return WasmBinaryWriter.CodeBody(locals, w.toByteArray())
    }

    /**
     * Emits pure-WASM `expm1(x: f64) -> f64` calling [expFuncIdx] for large arguments and a
     * direct Taylor/minimax polynomial for `|x| < 0.34657359027997264` to prevent cancellation.
     */
    fun buildPureExpm1HelperBody(expFuncIdx: Int): WasmBinaryWriter.CodeBody {
        val w = WasmBinaryWriter()
        // Param 0 = x; Locals: 1=ax, 2=t (f64)
        val locals = listOf(LocalDecl(2, ValueType.F64))
        fun get(idx: Int) { w.writeByte(Opcodes.LOCAL_GET); w.writeU32(idx) }
        fun set(idx: Int) { w.writeByte(Opcodes.LOCAL_SET); w.writeU32(idx) }
        fun f64c(v: Double) { w.writeByte(Opcodes.F64_CONST); w.writeF64(v) }

        get(0); w.writeByte(Opcodes.F64_ABS); set(1)
        get(1); f64c(1e-16); w.writeByte(Opcodes.F64_LT)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(0); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        get(1); f64c(0.34657359027997264); w.writeByte(Opcodes.F64_LT)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        // x + x*x*(0.5 + x*(1/6 + x*(1/24 + x*(1/120 + x*(1/720 + x*(1/5040 + x/40320))))))
        get(0)
        get(0); get(0); w.writeByte(Opcodes.F64_MUL)
        f64c(0.5)
        get(0)
        f64c(1.0 / 6.0)
        get(0)
        f64c(1.0 / 24.0)
        get(0)
        f64c(1.0 / 120.0)
        get(0)
        f64c(1.0 / 720.0)
        get(0)
        f64c(1.0 / 5040.0)
        get(0); f64c(1.0 / 40320.0); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        get(0); w.writeByte(Opcodes.CALL); w.writeU32(expFuncIdx)
        f64c(1.0); w.writeByte(Opcodes.F64_SUB)
        return WasmBinaryWriter.CodeBody(locals, w.toByteArray())
    }

    /**
     * Emits pure-WASM `log(x: f64) -> f64` using IEEE-754 mantissa/exponent normalization and
     * the fdlibm degree-14 odd minimax polynomial in `(m - 1) / (m + 1)`.
     */
    fun buildPureLogHelperBody(): WasmBinaryWriter.CodeBody {
        val w = WasmBinaryWriter()
        // Param 0 = x
        // Locals: 1=bits (i64), 2=k (i32), 3=f, 4=s, 5=hfsq, 6=dk (f64)
        val locals = listOf(
            LocalDecl(1, ValueType.I64),
            LocalDecl(1, ValueType.I32),
            LocalDecl(4, ValueType.F64)
        )
        fun get(idx: Int) { w.writeByte(Opcodes.LOCAL_GET); w.writeU32(idx) }
        fun set(idx: Int) { w.writeByte(Opcodes.LOCAL_SET); w.writeU32(idx) }
        fun f64c(v: Double) { w.writeByte(Opcodes.F64_CONST); w.writeF64(v) }
        fun i64c(v: Long) { w.writeByte(Opcodes.I64_CONST); w.writeS64(v) }

        // NaN or < 0
        get(0); get(0); w.writeByte(Opcodes.F64_NE)
        get(0); f64c(0.0); w.writeByte(Opcodes.F64_LT); w.writeByte(Opcodes.I32_OR)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        f64c(Double.NaN); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        // x == 0 -> -Inf
        get(0); f64c(0.0); w.writeByte(Opcodes.F64_EQ)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        f64c(Double.NEGATIVE_INFINITY); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        // x == +Inf -> +Inf
        get(0); f64c(Double.POSITIVE_INFINITY); w.writeByte(Opcodes.F64_EQ)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        f64c(Double.POSITIVE_INFINITY); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        // Normalize subnormals by multiplying by 2^54 if x < 2^-1022
        get(0); f64c(2.2250738585072014e-308); w.writeByte(Opcodes.F64_LT)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(0); f64c(1.8014398509481984e16); w.writeByte(Opcodes.F64_MUL); set(0)
        w.writeByte(Opcodes.I32_CONST); w.writeS32(-54); set(2)
        w.writeByte(Opcodes.ELSE)
        w.writeByte(Opcodes.I32_CONST); w.writeS32(0); set(2)
        w.writeByte(Opcodes.END)

        get(0); w.writeByte(Opcodes.I64_REINTERPRET_F64); set(1)
        get(2)
        get(1); i64c(52L); w.writeByte(Opcodes.I64_SHR_S); w.writeByte(Opcodes.I32_WRAP_I64)
        w.writeByte(Opcodes.I32_CONST); w.writeS32(1023); w.writeByte(Opcodes.I32_SUB)
        w.writeByte(Opcodes.I32_ADD); set(2)

        // Normalize mantissa into [1, 2) then shift to [sqrt(0.5), sqrt(2))
        get(1); i64c(0x000FFFFFFFFFFFFFL); w.writeByte(Opcodes.I64_AND)
        i64c(0x3FF0000000000000L); w.writeByte(Opcodes.I64_OR)
        w.writeByte(Opcodes.F64_REINTERPRET_I64); set(0) // m in [1, 2)

        get(0); f64c(1.4142135623730951); w.writeByte(Opcodes.F64_GT)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(0); f64c(0.5); w.writeByte(Opcodes.F64_MUL); set(0)
        get(2); w.writeByte(Opcodes.I32_CONST); w.writeS32(1); w.writeByte(Opcodes.I32_ADD); set(2)
        w.writeByte(Opcodes.END)

        // f = m - 1.0 (reuse 3=f); s = f / (2.0 + f) (reuse 4=s); z = s*s (reuse 5=z)
        get(0); f64c(1.0); w.writeByte(Opcodes.F64_SUB); set(3)
        get(3); f64c(2.0); get(3); w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_DIV); set(4)
        get(4); get(4); w.writeByte(Opcodes.F64_MUL); set(5)
        get(2); w.writeByte(Opcodes.F64_CONVERT_I32_S); set(6) // dk

        // fdlibm: R = z * (Lg1 + z*(Lg2 + z*(Lg3 + z*(Lg4 + z*(Lg5 + z*(Lg6 + z*Lg7))))))
        // where t1 = z*(Lg1 + w*(Lg3 + ...)), simplified via standard 7-term minimax in z = s^2:
        val lg = doubleArrayOf(
            6.666666666666735130e-01,
            3.999999999940941908e-01,
            2.857142874366239149e-01,
            2.222219843214978396e-01,
            1.818357216161805012e-01,
            1.531383769920937332e-01,
            1.479819860511658591e-01
        )
        f64c(lg[6])
        for (i in 5 downTo 0) {
            get(5); w.writeByte(Opcodes.F64_MUL)
            f64c(lg[i]); w.writeByte(Opcodes.F64_ADD)
        }
        get(5); w.writeByte(Opcodes.F64_MUL) // R in stack

        // hfsq = 0.5 * f * f; return dk*LN2_HI - ((hfsq - (s*(hfsq + R) + dk*LN2_LO)) - f)
        // Store R temporarily in local 0
        set(0)
        f64c(0.5); get(3); w.writeByte(Opcodes.F64_MUL); get(3); w.writeByte(Opcodes.F64_MUL)
        // hfsq on stack -> save in local 5
        set(5)
        get(6); f64c(6.93147180369123816490e-01); w.writeByte(Opcodes.F64_MUL)
        get(5)
        get(4); get(5); get(0); w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_MUL)
        get(6); f64c(1.90821492927058770002e-10); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.F64_ADD)
        w.writeByte(Opcodes.F64_SUB)
        get(3); w.writeByte(Opcodes.F64_SUB)
        w.writeByte(Opcodes.F64_SUB)
        return WasmBinaryWriter.CodeBody(locals, w.toByteArray())
    }

    /**
     * Emits pure-WASM `tanh(x: f64) -> f64` using [expm1FuncIdx] for small/moderate inputs and
     * exact asymptotic saturation for `|x| >= 22.0`.
     */
    fun buildPureTanhHelperBody(expm1FuncIdx: Int): WasmBinaryWriter.CodeBody {
        val w = WasmBinaryWriter()
        // Param 0 = x; Locals: 1=ax, 2=e2 (f64)
        val locals = listOf(LocalDecl(2, ValueType.F64))
        fun get(idx: Int) { w.writeByte(Opcodes.LOCAL_GET); w.writeU32(idx) }
        fun set(idx: Int) { w.writeByte(Opcodes.LOCAL_SET); w.writeU32(idx) }
        fun f64c(v: Double) { w.writeByte(Opcodes.F64_CONST); w.writeF64(v) }

        get(0); get(0); w.writeByte(Opcodes.F64_NE)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(0); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        get(0); w.writeByte(Opcodes.F64_ABS); set(1)
        get(1); f64c(22.0); w.writeByte(Opcodes.F64_GE)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        f64c(1.0); get(0); w.writeByte(Opcodes.F64_COPYSIGN); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        get(1); f64c(1e-8); w.writeByte(Opcodes.F64_LT)
        w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
        get(0); w.writeByte(Opcodes.RETURN)
        w.writeByte(Opcodes.END)

        f64c(2.0); get(1); w.writeByte(Opcodes.F64_MUL)
        w.writeByte(Opcodes.CALL); w.writeU32(expm1FuncIdx); set(2)
        get(2); get(2); f64c(2.0); w.writeByte(Opcodes.F64_ADD); w.writeByte(Opcodes.F64_DIV)
        get(0); w.writeByte(Opcodes.F64_COPYSIGN)
        return WasmBinaryWriter.CodeBody(locals, w.toByteArray())
    }
}
