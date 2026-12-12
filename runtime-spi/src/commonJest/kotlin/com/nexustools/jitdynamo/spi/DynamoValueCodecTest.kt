package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoValueCodecTestSuite = jestSuite("DynamoValueCodecTest") {
    it("convertsPrimitivesAndBoxesByDynamoType") {
        expect(DynamoValueCodec.toLong(42)).toBe(42L)
        expect(DynamoValueCodec.toLong(true)).toBe(1L)
        expect(DynamoValueCodec.toLong(" 99 ")).toBe(99L)
        expect(DynamoValueCodec.toDouble("3.5")).toBe(3.5)
        expect(DynamoValueCodec.toBoolean(0)).toBe(false)
        expect(DynamoValueCodec.toBoolean(0.0)).toBe(false)
        expect(DynamoValueCodec.toBoolean("")).toBe(false)
        expect(DynamoValueCodec.toBoolean("ok")).toBe(true)

        expect(DynamoValueCodec.boxTyped(1L, 0.0, null, DynamoType.Bool)).toBe(true)
        expect(DynamoValueCodec.boxTyped(7L, 0.0, null, DynamoType.I32)).toBe(7)
        expect(DynamoValueCodec.boxTyped(7L, 0.0, null, DynamoType.I64)).toBe(7L)
        expect(DynamoValueCodec.boxTyped(0L, 2.5, null, DynamoType.F64)).toBe(2.5)
        expect(DynamoValueCodec.boxTyped(0L, 0.0, null, DynamoType.Void)).toBe(Unit)

        expect(DynamoValueCodec.coerceToType(null, DynamoType.Nullable(DynamoType.Str))).toBeNull()
        expect {
            DynamoValueCodec.coerceToType(null, DynamoType.Str)
        }.toThrow(DynamoException::class)
    }

    it("tracksExecutionStatsAndTieringDefaults") {
        val policy = DynamoTieringPolicy()
        expect(policy.invocationThreshold).toBe(32)
        expect(policy.loopBackEdgeThreshold).toBe(512)
        expect(policy.allowInterpreterFallback).toBe(true)
        expect(policy.forceTier).toBeNull()

        val stats = DynamoExecutionStats()
        stats.recordInvocation(DynamoExecutionTier.INTERPRETER)
        stats.recordInvocation(DynamoExecutionTier.JVM_BYTECODE)
        stats.recordInvocation(DynamoExecutionTier.NATIVE_JIT)
        expect(stats.interpreterInvocations).toBe(1L)
        expect(stats.jvmInvocations).toBe(1L)
        expect(stats.nativeInvocations).toBe(1L)
        expect(stats.totalInvocations()).toBe(3L)

        stats.reset()
        expect(stats.totalInvocations()).toBe(0L)
    }
}
