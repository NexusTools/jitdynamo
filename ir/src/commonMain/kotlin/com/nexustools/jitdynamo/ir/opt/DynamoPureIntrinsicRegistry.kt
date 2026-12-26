@file:OptIn(ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoFma
import com.nexustools.jitdynamo.ir.DynamoPlatformNumbers
import com.nexustools.jitdynamo.ir.ErfApproximation
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh
import kotlin.math.truncate
import kotlin.math.withSign

private data class IntrinsicRegistration(
    val isPure: Boolean,
    val evaluator: DynamoPureIntrinsicEvaluator
)

/**
 * Thread-safe, immutable-friendly registry mapping canonical intrinsic names to purity flags and
 * compile-time constant evaluators.
 */
class DynamoPureIntrinsicRegistry private constructor(
    initialEntries: Map<String, IntrinsicRegistration>,
    private val isImmutable: Boolean = false
) {
    constructor(includeBuiltins: Boolean = true) : this(
        initialEntries = if (includeBuiltins) DEFAULT_ENTRIES else emptyMap(),
        isImmutable = false
    )

    private val entriesRef: AtomicReference<Map<String, IntrinsicRegistration>> =
        AtomicReference(initialEntries)

    fun register(
        functionName: String,
        isPure: Boolean = true,
        evaluator: DynamoPureIntrinsicEvaluator
    ): DynamoPureIntrinsicRegistry {
        if (isImmutable) {
            throw UnsupportedOperationException(
                "DynamoPureIntrinsicRegistry.DEFAULT is immutable; use withIntrinsic(...) or a new DynamoPureIntrinsicRegistry()"
            )
        }
        val registration = IntrinsicRegistration(isPure = isPure, evaluator = evaluator)
        while (true) {
            val current = entriesRef.load()
            val next = current + (functionName to registration)
            if (entriesRef.compareAndSet(current, next)) {
                return this
            }
        }
    }

    fun registerPure(
        functionName: String,
        evaluator: DynamoPureIntrinsicEvaluator
    ): DynamoPureIntrinsicRegistry = register(functionName, isPure = true, evaluator = evaluator)

    fun unregister(functionName: String): Boolean {
        if (isImmutable) {
            throw UnsupportedOperationException(
                "DynamoPureIntrinsicRegistry.DEFAULT is immutable; use withIntrinsic(...) or a new DynamoPureIntrinsicRegistry()"
            )
        }
        while (true) {
            val current = entriesRef.load()
            if (!current.containsKey(functionName)) {
                return false
            }
            val next = current - functionName
            if (entriesRef.compareAndSet(current, next)) {
                return true
            }
        }
    }

    fun withIntrinsic(
        functionName: String,
        isPure: Boolean = true,
        evaluator: DynamoPureIntrinsicEvaluator
    ): DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry(
        initialEntries = entriesRef.load() + (functionName to IntrinsicRegistration(isPure = isPure, evaluator = evaluator)),
        isImmutable = false
    )

    fun isPure(functionName: String): Boolean = entriesRef.load()[functionName]?.isPure == true

    fun hasEvaluator(functionName: String): Boolean = entriesRef.load().containsKey(functionName)

    fun evaluate(functionName: String, args: List<Any?>): DynamoConstantEvalResult {
        val entry = entriesRef.load()[functionName] ?: return DynamoConstantEvalResult.Leave
        if (!entry.isPure) return DynamoConstantEvalResult.Leave
        return entry.evaluator.evaluate(functionName, args)
    }

    companion object {
        private val DEFAULT_ENTRIES: Map<String, IntrinsicRegistration> = buildDefaultEntries()

        val DEFAULT: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry(
            initialEntries = DEFAULT_ENTRIES,
            isImmutable = true
        )

        private fun buildDefaultEntries(): Map<String, IntrinsicRegistration> {
            val map = LinkedHashMap<String, IntrinsicRegistration>()

            fun pure(name: String, fn: (List<Any?>) -> DynamoConstantEvalResult) {
                map[name] = IntrinsicRegistration(
                    isPure = true,
                    evaluator = DynamoPureIntrinsicEvaluator { _, args -> fn(args) }
                )
            }

            pure("math.abs") { args ->
                if (args.size != 1) return@pure DynamoConstantEvalResult.Leave
                val x = args[0]
                when {
                    DynamoPlatformNumbers.isFloatingPoint(x) -> DynamoConstantEvalResult.Value(abs((x as Number).toDouble()))
                    x is Long -> DynamoConstantEvalResult.Value(if (x == Long.MIN_VALUE) return@pure DynamoConstantEvalResult.Leave else abs(x))
                    x is Int -> DynamoConstantEvalResult.Value(if (x == Int.MIN_VALUE) return@pure DynamoConstantEvalResult.Leave else abs(x))
                    else -> DynamoConstantEvalResult.Leave
                }
            }
            pure("math.min") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val a = args[0]
                val b = args[1]
                when {
                    a is Long && b is Long -> DynamoConstantEvalResult.Value(min(a, b))
                    a is Number && b is Number && (DynamoPlatformNumbers.isFloatingPoint(a) || DynamoPlatformNumbers.isFloatingPoint(b)) ->
                        DynamoConstantEvalResult.Value(min(a.toDouble(), b.toDouble()))
                    a is Int && b is Int -> DynamoConstantEvalResult.Value(min(a, b))
                    a is Number && b is Number -> DynamoConstantEvalResult.Value(min(a.toLong(), b.toLong()))
                    else -> DynamoConstantEvalResult.Leave
                }
            }
            pure("math.max") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val a = args[0]
                val b = args[1]
                when {
                    a is Long && b is Long -> DynamoConstantEvalResult.Value(max(a, b))
                    a is Number && b is Number && (DynamoPlatformNumbers.isFloatingPoint(a) || DynamoPlatformNumbers.isFloatingPoint(b)) ->
                        DynamoConstantEvalResult.Value(max(a.toDouble(), b.toDouble()))
                    a is Int && b is Int -> DynamoConstantEvalResult.Value(max(a, b))
                    a is Number && b is Number -> DynamoConstantEvalResult.Value(max(a.toLong(), b.toLong()))
                    else -> DynamoConstantEvalResult.Leave
                }
            }
            pure("math.floor") { args -> evalDouble1(args) { floor(it) } }
            pure("math.ceil") { args -> evalDouble1(args) { ceil(it) } }
            pure("math.round") { args -> evalDouble1(args) { round(it) } }
            pure("math.trunc") { args -> evalDouble1(args) { truncate(it) } }
            pure("math.sqrt") { args -> evalDouble1(args) { sqrt(it) } }
            pure("math.sin") { args -> evalDouble1(args) { sin(it) } }
            pure("math.cos") { args -> evalDouble1(args) { cos(it) } }
            pure("math.tan") { args -> evalDouble1(args) { tan(it) } }
            pure("math.log") { args -> evalDouble1(args) { ln(it) } }
            pure("math.exp") { args -> evalDouble1(args) { exp(it) } }
            pure("math.pow") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val a = asDoubleOrNull(args[0]) ?: return@pure DynamoConstantEvalResult.Leave
                val b = asDoubleOrNull(args[1]) ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(a.pow(b))
            }
            pure("math.expm1") { args -> evalDouble1(args) { expm1(it) } }
            pure("math.log1p") { args -> evalDouble1(args) { ln1p(it) } }
            pure("math.tanh") { args -> evalDouble1(args) { tanh(it) } }
            pure("math.sinh") { args -> evalDouble1(args) { sinh(it) } }
            pure("math.cosh") { args -> evalDouble1(args) { cosh(it) } }
            pure("math.atan2") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val y = asDoubleOrNull(args[0]) ?: return@pure DynamoConstantEvalResult.Leave
                val x = asDoubleOrNull(args[1]) ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(atan2(y, x))
            }
            pure("math.hypot") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val x = asDoubleOrNull(args[0]) ?: return@pure DynamoConstantEvalResult.Leave
                val y = asDoubleOrNull(args[1]) ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(hypot(x, y))
            }
            pure("math.erf") { args -> evalDouble1(args) { ErfApproximation.erf(it) } }
            pure("math.cbrt") { args -> evalDouble1(args) { cbrt(it) } }
            pure("math.fma") { args ->
                if (args.size != 3) return@pure DynamoConstantEvalResult.Leave
                val a = asDoubleOrNull(args[0]) ?: return@pure DynamoConstantEvalResult.Leave
                val b = asDoubleOrNull(args[1]) ?: return@pure DynamoConstantEvalResult.Leave
                val c = asDoubleOrNull(args[2]) ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(DynamoFma.fma(a, b, c))
            }
            pure("math.copysign") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val mag = asDoubleOrNull(args[0]) ?: return@pure DynamoConstantEvalResult.Leave
                val sign = asDoubleOrNull(args[1]) ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(mag.withSign(sign))
            }

            pure("str.length") { args ->
                if (args.size != 1) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s.length.toLong())
            }
            pure("str.trim") { args ->
                if (args.size != 1) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s.trim())
            }
            pure("str.toUpperCase") { args ->
                if (args.size != 1) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s.uppercase())
            }
            pure("str.toLowerCase") { args ->
                if (args.size != 1) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s.lowercase())
            }
            pure("str.contains") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                val sub = args[1] as? String ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s.contains(sub))
            }
            pure("str.startsWith") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                val prefix = args[1] as? String ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s.startsWith(prefix))
            }
            pure("str.endsWith") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                val suffix = args[1] as? String ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s.endsWith(suffix))
            }
            pure("str.indexOf") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                val sub = args[1] as? String ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s.indexOf(sub).toLong())
            }
            pure("str.substring") { args ->
                if (args.size !in 2..3) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                val start = (args[1] as? Number)?.toInt() ?: return@pure DynamoConstantEvalResult.Leave
                if (start < 0 || start > s.length) return@pure DynamoConstantEvalResult.Leave
                val end = if (args.size == 3) {
                    (args[2] as? Number)?.toInt() ?: return@pure DynamoConstantEvalResult.Leave
                } else {
                    s.length
                }
                if (end < start || end > s.length) return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s.substring(start, end))
            }
            pure("str.concat") { args ->
                val sb = StringBuilder()
                for (arg in args) {
                    when {
                        arg is String -> sb.append(arg)
                        DynamoPlatformNumbers.isFloatingPoint(arg) -> sb.append(DynamoPlatformNumbers.formatF64Canonical((arg as Number).toDouble()))
                        arg is Int || arg is Long || arg is Boolean -> sb.append(arg.toString())
                        arg == null -> sb.append("null")
                        else -> return@pure DynamoConstantEvalResult.Leave
                    }
                }
                DynamoConstantEvalResult.Value(sb.toString())
            }
            pure("str.charCodeAt") { args ->
                if (args.size != 2) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                val idx = (args[1] as? Number)?.toInt() ?: return@pure DynamoConstantEvalResult.Leave
                if (idx !in s.indices) return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s[idx].code.toLong())
            }

            pure("utf8.encode") { args ->
                if (args.size != 1) return@pure DynamoConstantEvalResult.Leave
                val s = args[0] as? String ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(s.encodeToByteArray())
            }
            pure("utf8.decode") { args ->
                if (args.size != 1) return@pure DynamoConstantEvalResult.Leave
                val bytes = args[0] as? ByteArray ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(bytes.decodeToString())
            }
            pure("bytes.length") { args ->
                if (args.size != 1) return@pure DynamoConstantEvalResult.Leave
                val bytes = args[0] as? ByteArray ?: return@pure DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(bytes.size.toLong())
            }

            return map
        }

        private inline fun evalDouble1(args: List<Any?>, fn: (Double) -> Double): DynamoConstantEvalResult {
            if (args.size != 1) return DynamoConstantEvalResult.Leave
            val d = asDoubleOrNull(args[0]) ?: return DynamoConstantEvalResult.Leave
            return DynamoConstantEvalResult.Value(fn(d))
        }

        private fun asDoubleOrNull(v: Any?): Double? = when (v) {
            is Double -> v
            is Float -> v.toDouble()
            is Long -> v.toDouble()
            is Int -> v.toDouble()
            is Short -> v.toDouble()
            is Byte -> v.toDouble()
            else -> null
        }
    }
}
