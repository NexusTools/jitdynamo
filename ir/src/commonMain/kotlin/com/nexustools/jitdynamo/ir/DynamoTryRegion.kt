package com.nexustools.jitdynamo.ir

/**
 * Structured try/catch/finally region spanning inclusive basic-block IDs [tryStartBlock..tryEndBlock].
 */
data class DynamoTryRegion(
    val tryStartBlock: Int,
    val tryEndBlock: Int,
    val catchBlock: Int,
    val finallyBlock: Int = -1,
    val catchReg: Int = -1,
    val catchTypeFqn: String? = null
)
