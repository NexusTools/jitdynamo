@file:OptIn(ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.spi

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Thread-safe execution counters shared across interpreter and JIT tiers.
 */
class DynamoExecutionStats {
    private val interpreterInvocationsRef = AtomicLong(0L)
    private val jvmInvocationsRef = AtomicLong(0L)
    private val nativeInvocationsRef = AtomicLong(0L)
    private val wasmInvocationsRef = AtomicLong(0L)
    private val jsInvocationsRef = AtomicLong(0L)
    private val loopBackEdgesRef = AtomicLong(0L)
    private val tierPromotionsRef = AtomicLong(0L)
    private val icHitsRef = AtomicLong(0L)
    private val icMissesRef = AtomicLong(0L)
    private val exceptionsThrownRef = AtomicLong(0L)
    private val promotionFailuresRef = AtomicLong(0L)

    var interpreterInvocations: Long
        get() = interpreterInvocationsRef.load()
        set(value) {
            interpreterInvocationsRef.store(value)
        }

    var jvmInvocations: Long
        get() = jvmInvocationsRef.load()
        set(value) {
            jvmInvocationsRef.store(value)
        }

    var nativeInvocations: Long
        get() = nativeInvocationsRef.load()
        set(value) {
            nativeInvocationsRef.store(value)
        }

    var wasmInvocations: Long
        get() = wasmInvocationsRef.load()
        set(value) {
            wasmInvocationsRef.store(value)
        }

    var jsInvocations: Long
        get() = jsInvocationsRef.load()
        set(value) {
            jsInvocationsRef.store(value)
        }

    var loopBackEdges: Long
        get() = loopBackEdgesRef.load()
        set(value) {
            loopBackEdgesRef.store(value)
        }

    var tierPromotions: Long
        get() = tierPromotionsRef.load()
        set(value) {
            tierPromotionsRef.store(value)
        }

    var icHits: Long
        get() = icHitsRef.load()
        set(value) {
            icHitsRef.store(value)
        }

    var icMisses: Long
        get() = icMissesRef.load()
        set(value) {
            icMissesRef.store(value)
        }

    var exceptionsThrown: Long
        get() = exceptionsThrownRef.load()
        set(value) {
            exceptionsThrownRef.store(value)
        }

    val promotionFailures: Long
        get() = promotionFailuresRef.load()

    fun totalInvocations(): Long =
        interpreterInvocationsRef.load() +
            jvmInvocationsRef.load() +
            nativeInvocationsRef.load() +
            wasmInvocationsRef.load() +
            jsInvocationsRef.load()

    fun recordInvocation(tier: DynamoExecutionTier) {
        when (tier) {
            DynamoExecutionTier.INTERPRETER -> interpreterInvocationsRef.fetchAndAdd(1L)
            DynamoExecutionTier.JVM_BYTECODE, DynamoExecutionTier.JVM_JAVAC -> jvmInvocationsRef.fetchAndAdd(1L)
            DynamoExecutionTier.NATIVE_JIT -> nativeInvocationsRef.fetchAndAdd(1L)
            DynamoExecutionTier.WASM_JIT -> wasmInvocationsRef.fetchAndAdd(1L)
            DynamoExecutionTier.JS_JIT -> jsInvocationsRef.fetchAndAdd(1L)
        }
    }

    fun recordLoopBackEdge() {
        loopBackEdgesRef.fetchAndAdd(1L)
    }

    fun recordLoopBackEdges(delta: Long) {
        if (delta > 0L) {
            loopBackEdgesRef.fetchAndAdd(delta)
        }
    }

    fun recordTierPromotion() {
        tierPromotionsRef.fetchAndAdd(1L)
    }

    fun recordIcHit() {
        icHitsRef.fetchAndAdd(1L)
    }

    fun recordIcMiss() {
        icMissesRef.fetchAndAdd(1L)
    }

    fun recordExceptionThrown() {
        exceptionsThrownRef.fetchAndAdd(1L)
    }

    fun recordPromotionFailure() {
        promotionFailuresRef.fetchAndAdd(1L)
    }

    fun reset() {
        interpreterInvocationsRef.store(0L)
        jvmInvocationsRef.store(0L)
        nativeInvocationsRef.store(0L)
        wasmInvocationsRef.store(0L)
        jsInvocationsRef.store(0L)
        loopBackEdgesRef.store(0L)
        tierPromotionsRef.store(0L)
        icHitsRef.store(0L)
        icMissesRef.store(0L)
        exceptionsThrownRef.store(0L)
        promotionFailuresRef.store(0L)
    }

    override fun toString(): String =
        "DynamoExecutionStats(interpreterInvocations=${interpreterInvocationsRef.load()}, " +
            "jvmInvocations=${jvmInvocationsRef.load()}, " +
            "nativeInvocations=${nativeInvocationsRef.load()}, " +
            "wasmInvocations=${wasmInvocationsRef.load()}, " +
            "jsInvocations=${jsInvocationsRef.load()}, " +
            "loopBackEdges=${loopBackEdgesRef.load()}, " +
            "tierPromotions=${tierPromotionsRef.load()}, " +
            "icHits=${icHitsRef.load()}, " +
            "icMisses=${icMissesRef.load()}, " +
            "exceptionsThrown=${exceptionsThrownRef.load()}, " +
            "promotionFailures=${promotionFailuresRef.load()})"
}
