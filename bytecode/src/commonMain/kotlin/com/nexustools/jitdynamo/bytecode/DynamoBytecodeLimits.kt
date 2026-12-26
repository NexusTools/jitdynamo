package com.nexustools.jitdynamo.bytecode

/**
 * Bounded resource limits enforced pre-materialization by [DynamoBytecodeReader] and [DynamoBytecodeVerifier].
 */
data class DynamoBytecodeLimits(
    val maxBytes: Int = 64 * 1024 * 1024,
    val maxFunctions: Int = 65_536,
    val maxBlocksPerFunction: Int = 65_536,
    val maxInstructionsPerFunction: Int = 1_000_000,
    val maxRegisters: Int = 65_536,
    val maxPoolEntries: Int = 1_000_000,
    val maxTypeNestingDepth: Int = 64,
    val maxSwitchCases: Int = 65_536,
    val maxArgRegs: Int = 4_096,
    val maxDeclarations: Int = 65_536,
    val maxConstantBytes: Int = 32 * 1024 * 1024
)
