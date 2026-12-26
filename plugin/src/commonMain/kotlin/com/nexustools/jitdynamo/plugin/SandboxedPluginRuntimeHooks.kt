package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.spi.DynamoCapabilityDeniedException
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import kotlin.time.TimeSource

/**
 * Isolated deny-by-default [DynamoDefaultRuntimeHooks] for sandboxed plugin execution.
 *
 * Enforces capability grants on `hostSyscall` / `hostSyscallArena` / `callDirect("cap::*")`,
 * denies static host access, owns a plugin-private environment and bounded [DynamoLinearArena],
 * and deterministically enforces loop-fuel and call-depth limits.
 */
class SandboxedPluginRuntimeHooks(
    val capabilityRegistry: DynamoCapabilityRegistry,
    val grantedCapabilities: Set<String>,
    val limits: DynamoPluginResourceLimits,
    val telemetry: DynamoPluginTelemetry
) : DynamoDefaultRuntimeHooks(), AutoCloseable {
    var remainingLoopFuel: Long = limits.maxLoopFuel
        private set

    private var startTimeMark = TimeSource.Monotonic.markNow()

    val arena: DynamoLinearArena = DynamoLinearArena(limits.maxLinearMemoryBytes.coerceAtLeast(0))

    fun resetInvocationBudget() {
        remainingLoopFuel = limits.maxLoopFuel
        startTimeMark = TimeSource.Monotonic.markNow()
    }

    override fun hostSyscall(target: String, args: Array<Any?>): Any? {
        if (!isCapabilityGranted(target)) {
            telemetry.deniedSyscalls++
            throw DynamoCapabilityDeniedException(target)
        }
        val resolved = capabilityRegistry.resolveByTarget(target)
        if (resolved == null) {
            telemetry.deniedSyscalls++
            throw DynamoCapabilityDeniedException(target, "Capability handler not registered: $target")
        }
        telemetry.syscallCount++
        return resolved.first.invoke(resolved.second, args)
    }

    override fun hostSyscallArena(
        target: String,
        capId: Int,
        opId: Int,
        arena: DynamoLinearArena,
        reqOffset: Int,
        reqLength: Int,
        respOffset: Int,
        respCapacity: Int
    ): Int {
        val resolved = if (target.isNotEmpty()) {
            if (!isCapabilityGranted(target)) {
                telemetry.deniedSyscalls++
                throw DynamoCapabilityDeniedException(target)
            }
            capabilityRegistry.resolveByTarget(target)
        } else {
            val byId = capabilityRegistry.resolveByIds(capId, opId)
            if (byId != null) {
                val canonical = "cap::${byId.first.capabilityNamespace}::${byId.second}"
                if (!isCapabilityGranted(canonical)) {
                    telemetry.deniedSyscalls++
                    throw DynamoCapabilityDeniedException(canonical)
                }
            }
            byId
        }
        if (resolved == null) {
            val label = target.ifEmpty { "cap::$capId::$opId" }
            telemetry.deniedSyscalls++
            throw DynamoCapabilityDeniedException(label, "Capability handler not registered: $label")
        }
        telemetry.syscallCount++
        return resolved.first.invokeArena(
            operation = resolved.second,
            opId = opId,
            arena = arena,
            reqOffset = reqOffset,
            reqLength = reqLength,
            respOffset = respOffset,
            respCapacity = respCapacity
        )
    }

    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        if (functionName.startsWith("cap::")) {
            return hostSyscall(functionName, args)
        }
        return super.callDirect(functionName, args)
    }

    override fun getStatic(ownerAndMember: String): Any? {
        telemetry.deniedSyscalls++
        throw DynamoCapabilityDeniedException("static::$ownerAndMember")
    }

    override fun setStatic(ownerAndMember: String, value: Any?) {
        telemetry.deniedSyscalls++
        throw DynamoCapabilityDeniedException("static::$ownerAndMember")
    }

    override fun onLoopBackEdge() {
        remainingLoopFuel--
        if (remainingLoopFuel <= 0L) {
            telemetry.fuelExhaustions++
            throw DynamoExecutionLimitException("loop_fuel")
        }
        checkExecutionTime()
    }

    override fun onCallEnter(depth: Int) {
        if (depth > limits.maxCallDepth) {
            throw DynamoExecutionLimitException("call_depth")
        }
        checkExecutionTime()
    }

    private fun checkExecutionTime() {
        if (limits.maxExecutionTimeMs > 0 && startTimeMark.elapsedNow().inWholeMilliseconds > limits.maxExecutionTimeMs) {
            telemetry.fuelExhaustions++
            throw DynamoExecutionLimitException("execution_time")
        }
    }

    override fun close() {
        arena.close()
        env.clear()
        statics.clear()
    }

    private fun isCapabilityGranted(target: String): Boolean {
        if (target in grantedCapabilities) return true
        val parsed = DynamoCapabilityRegistry.parseTarget(target) ?: return false
        val ns = parsed.first
        return "cap::$ns::*" in grantedCapabilities || ns in grantedCapabilities
    }
}
