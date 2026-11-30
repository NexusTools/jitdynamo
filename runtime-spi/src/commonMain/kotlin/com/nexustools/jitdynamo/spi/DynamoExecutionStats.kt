package com.nexustools.jitdynamo.spi

/**
 * Mutable execution counters shared across interpreter and JIT tiers.
 */
class DynamoExecutionStats {
    var interpreterInvocations: Long = 0L
    var jvmInvocations: Long = 0L
    var nativeInvocations: Long = 0L
    var loopBackEdges: Long = 0L
    var tierPromotions: Long = 0L
    var icHits: Long = 0L
    var icMisses: Long = 0L
    var exceptionsThrown: Long = 0L

    fun totalInvocations(): Long = interpreterInvocations + jvmInvocations + nativeInvocations

    fun recordInvocation(tier: DynamoExecutionTier) {
        when (tier) {
            DynamoExecutionTier.INTERPRETER -> interpreterInvocations++
            DynamoExecutionTier.JVM_BYTECODE, DynamoExecutionTier.JVM_JAVAC -> jvmInvocations++
            DynamoExecutionTier.NATIVE_JIT -> nativeInvocations++
        }
    }

    fun reset() {
        interpreterInvocations = 0L
        jvmInvocations = 0L
        nativeInvocations = 0L
        loopBackEdges = 0L
        tierPromotions = 0L
        icHits = 0L
        icMisses = 0L
        exceptionsThrown = 0L
    }
}
