package com.nexustools.jitdynamo.ir

/**
 * Target-independent physical register bank classification derived from [DynamoType].
 */
enum class DynamoRegisterClass {
    INT_GPR,
    FP_REG,
    OBJ_REF;

    companion object {
        fun fromType(type: DynamoType): DynamoRegisterClass = when (type) {
            DynamoType.Bool,
            DynamoType.I8,
            DynamoType.U8,
            DynamoType.I16,
            DynamoType.I32,
            DynamoType.I64 -> INT_GPR
            DynamoType.F32,
            DynamoType.F64 -> FP_REG
            else -> OBJ_REF
        }
    }
}
