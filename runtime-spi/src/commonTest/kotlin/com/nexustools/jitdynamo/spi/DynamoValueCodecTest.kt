package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DynamoValueCodecTest {
    @Test
    fun convertsPrimitivesAndBoxesByDynamoType() {
        assertEquals(42L, DynamoValueCodec.toLong(42))
        assertEquals(1L, DynamoValueCodec.toLong(true))
        assertEquals(99L, DynamoValueCodec.toLong(" 99 "))
        assertEquals(3.5, DynamoValueCodec.toDouble("3.5"))
        assertFalse(DynamoValueCodec.toBoolean(0))
        assertFalse(DynamoValueCodec.toBoolean(0.0))
        assertFalse(DynamoValueCodec.toBoolean(""))
        assertTrue(DynamoValueCodec.toBoolean("ok"))

        assertEquals(true, DynamoValueCodec.boxTyped(1L, 0.0, null, DynamoType.Bool))
        assertEquals(7, DynamoValueCodec.boxTyped(7L, 0.0, null, DynamoType.I32))
        assertEquals(7L, DynamoValueCodec.boxTyped(7L, 0.0, null, DynamoType.I64))
        assertEquals(2.5, DynamoValueCodec.boxTyped(0L, 2.5, null, DynamoType.F64))
        assertEquals(Unit, DynamoValueCodec.boxTyped(0L, 0.0, null, DynamoType.Void))

        assertNull(DynamoValueCodec.coerceToType(null, DynamoType.Nullable(DynamoType.Str)))
        assertFailsWith<DynamoException> {
            DynamoValueCodec.coerceToType(null, DynamoType.Str)
        }
    }

    @Test
    fun tracksExecutionStatsAndTieringDefaults() {
        val policy = DynamoTieringPolicy()
        assertEquals(32, policy.invocationThreshold)
        assertEquals(512, policy.loopBackEdgeThreshold)
        assertTrue(policy.allowInterpreterFallback)
        assertNull(policy.forceTier)

        val stats = DynamoExecutionStats()
        stats.recordInvocation(DynamoExecutionTier.INTERPRETER)
        stats.recordInvocation(DynamoExecutionTier.JVM_BYTECODE)
        stats.recordInvocation(DynamoExecutionTier.NATIVE_JIT)
        assertEquals(1L, stats.interpreterInvocations)
        assertEquals(1L, stats.jvmInvocations)
        assertEquals(1L, stats.nativeInvocations)
        assertEquals(3L, stats.totalInvocations())

        stats.reset()
        assertEquals(0L, stats.totalInvocations())
    }
}
