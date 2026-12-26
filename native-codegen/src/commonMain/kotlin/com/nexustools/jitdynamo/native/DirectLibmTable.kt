package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoOpcode

/**
 * Maps transcendental / IEEE-754 floating-point IR opcodes to their direct C-ABI `libm`
 * function-table indices in [NativeFrameLayout] (`callTable`).
 */
internal object DirectLibmTable {
    fun tableIndexOrNull(opcode: DynamoOpcode): Int? = when (opcode) {
        DynamoOpcode.EXP_F64 -> NativeFrameLayout.FN_LIBM_EXP
        DynamoOpcode.EXPM1_F64 -> NativeFrameLayout.FN_LIBM_EXPM1
        DynamoOpcode.LOG_F64 -> NativeFrameLayout.FN_LIBM_LOG
        DynamoOpcode.LOG1P_F64 -> NativeFrameLayout.FN_LIBM_LOG1P
        DynamoOpcode.POW_F64 -> NativeFrameLayout.FN_LIBM_POW
        DynamoOpcode.SIN_F64 -> NativeFrameLayout.FN_LIBM_SIN
        DynamoOpcode.COS_F64 -> NativeFrameLayout.FN_LIBM_COS
        DynamoOpcode.TANH_F64 -> NativeFrameLayout.FN_LIBM_TANH
        DynamoOpcode.SINH_F64 -> NativeFrameLayout.FN_LIBM_SINH
        DynamoOpcode.COSH_F64 -> NativeFrameLayout.FN_LIBM_COSH
        DynamoOpcode.ATAN2_F64 -> NativeFrameLayout.FN_LIBM_ATAN2
        DynamoOpcode.ERF_F64 -> NativeFrameLayout.FN_LIBM_ERF
        DynamoOpcode.HYPOT_F64 -> NativeFrameLayout.FN_LIBM_HYPOT
        DynamoOpcode.FMA_F64 -> NativeFrameLayout.FN_LIBM_FMA
        DynamoOpcode.REM_F64 -> NativeFrameLayout.FN_LIBM_FMOD
        else -> null
    }

    fun arityOf(opcode: DynamoOpcode): Int = when (opcode) {
        DynamoOpcode.POW_F64,
        DynamoOpcode.ATAN2_F64,
        DynamoOpcode.HYPOT_F64,
        DynamoOpcode.REM_F64 -> 2
        DynamoOpcode.FMA_F64 -> 3
        else -> 1
    }
}
