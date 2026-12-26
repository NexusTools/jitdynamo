package com.nexustools.jitdynamo.plugin

/**
 * Registry mapping capability namespaces and deterministic numeric `(capId, opId)` pairs to
 * [DynamoCapabilityHandler] instances.
 */
class DynamoCapabilityRegistry {
    private val handlersByNamespace = LinkedHashMap<String, DynamoCapabilityHandler>()
    private val namespaceByCapId = LinkedHashMap<Int, String>()
    private val capIdByNamespace = LinkedHashMap<String, Int>()
    private val operationsById = LinkedHashMap<Long, Pair<String, String>>()
    private val nextCapIdDefault = 1

    private var nextCapId = nextCapIdDefault

    fun register(handler: DynamoCapabilityHandler, capId: Int? = null): Int {
        val ns = handler.capabilityNamespace
        require(ns.isNotBlank()) { "capabilityNamespace must not be blank" }
        val resolvedId = capId ?: capIdByNamespace[ns] ?: allocateCapId()
        require(resolvedId > 0) { "capId must be > 0 (was $resolvedId)" }
        val existingNs = namespaceByCapId[resolvedId]
        if (existingNs != null && existingNs != ns) {
            throw DynamoPluginException(
                "capId $resolvedId is already assigned to namespace '$existingNs' (cannot assign to '$ns')"
            )
        }
        handlersByNamespace[ns] = handler
        namespaceByCapId[resolvedId] = ns
        capIdByNamespace[ns] = resolvedId
        if (resolvedId >= nextCapId) {
            nextCapId = resolvedId + 1
        }
        return resolvedId
    }

    fun registerOperation(namespace: String, operation: String, opId: Int) {
        require(namespace.isNotBlank()) { "namespace must not be blank" }
        require(operation.isNotBlank()) { "operation must not be blank" }
        require(opId >= 0) { "opId must be >= 0 (was $opId)" }
        val capId = capIdByNamespace[namespace]
            ?: throw DynamoPluginException("Capability namespace '$namespace' is not registered")
        val key = packId(capId, opId)
        operationsById[key] = namespace to operation
    }

    fun resolve(namespace: String): DynamoCapabilityHandler? = handlersByNamespace[namespace]

    fun resolveByTarget(target: String): Pair<DynamoCapabilityHandler, String>? {
        val parsed = parseTarget(target) ?: return null
        val handler = handlersByNamespace[parsed.first] ?: return null
        return handler to parsed.second
    }

    fun resolveByIds(capId: Int, opId: Int): Pair<DynamoCapabilityHandler, String>? {
        val entry = operationsById[packId(capId, opId)] ?: return null
        val handler = handlersByNamespace[entry.first] ?: return null
        return handler to entry.second
    }

    fun grantedTargets(): Set<String> {
        val out = LinkedHashSet<String>()
        for (ns in handlersByNamespace.keys) {
            out.add("cap::$ns::*")
        }
        for ((ns, op) in operationsById.values) {
            out.add("cap::$ns::$op")
        }
        return out
    }

    private fun allocateCapId(): Int {
        var id = nextCapId
        while (namespaceByCapId.containsKey(id)) {
            id++
        }
        nextCapId = id + 1
        return id
    }

    private fun packId(capId: Int, opId: Int): Long =
        ((capId.toLong() and 0xFFFFFFFFL) shl 32) or (opId.toLong() and 0xFFFFFFFFL)

    companion object {
        fun parseTarget(target: String): Pair<String, String>? {
            if (!target.startsWith("cap::")) return null
            val rest = target.substring(5)
            val sep = rest.indexOf("::")
            if (sep <= 0 || sep + 2 >= rest.length) return null
            val ns = rest.substring(0, sep)
            val op = rest.substring(sep + 2)
            return ns to op
        }
    }
}
