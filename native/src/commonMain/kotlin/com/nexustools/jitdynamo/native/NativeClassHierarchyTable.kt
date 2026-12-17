package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl

/**
 * Native class-hierarchy and type-tag table built from a [DynamoModule]'s classes and interfaces
 * (including declarations inside nested [DynamoNamespaceDecl]s).
 * Enables fast O(1) type-tag / transitive-supertype checks for `DYN_INSTANCEOF` and `GUARD_TYPE`
 * before falling back to dynamic runtime hooks.
 */
class NativeClassHierarchyTable(module: DynamoModule) {
    private val typeNameToId = LinkedHashMap<String, Int>()
    private val supertypeSets = ArrayList<Set<Int>>()
    private val shapeIdToTypeIds = LinkedHashMap<Int, MutableSet<Int>>()
    private val shapeLock = NativeConditionLock()
    private val typeCount: Int

    init {
        val collectedClasses = ArrayList<DynamoClassDecl>()
        val collectedInterfaces = ArrayList<DynamoInterfaceDecl>()

        fun collectClassRecursive(cls: DynamoClassDecl) {
            collectedClasses.add(cls)
            for (nested in cls.nestedClasses) {
                collectClassRecursive(nested)
            }
        }

        fun collectNamespaceRecursive(ns: DynamoNamespaceDecl) {
            for (iface in ns.interfaces) {
                collectedInterfaces.add(iface)
            }
            for (cls in ns.classes) {
                collectClassRecursive(cls)
            }
            for (childNs in ns.namespaces) {
                collectNamespaceRecursive(childNs)
            }
        }

        for (iface in module.interfaces) {
            collectedInterfaces.add(iface)
        }
        for (cls in module.classes) {
            collectClassRecursive(cls)
        }
        for (ns in module.namespaces) {
            collectNamespaceRecursive(ns)
        }

        fun registerTypeName(name: String): Int =
            typeNameToId.getOrPut(name) {
                val id = supertypeSets.size
                supertypeSets.add(linkedSetOf(id))
                id
            }

        for (iface in collectedInterfaces) {
            val fullId = registerTypeName(iface.qualifiedName)
            if (iface.name !in typeNameToId) {
                typeNameToId[iface.name] = fullId
            }
            for (superIface in iface.superInterfaces) registerTypeName(superIface)
        }
        for (cls in collectedClasses) {
            val fullId = registerTypeName(cls.qualifiedName)
            val shortId = typeNameToId.getOrPut(cls.name) { fullId }
            if (shortId != fullId) {
                // Keep both qualified and unqualified lookup pointing to canonical type IDs.
                typeNameToId[cls.name] = fullId
            }
            cls.superClass?.let { registerTypeName(it) }
            for (iface in cls.interfaces) registerTypeName(iface)
            for (trait in cls.traits) registerTypeName(trait)
        }

        val directParents = Array(supertypeSets.size) { LinkedHashSet<Int>() }

        for (iface in collectedInterfaces) {
            val selfId = typeNameToId[iface.qualifiedName] ?: continue
            for (superIface in iface.superInterfaces) {
                resolveTypeId(superIface)?.let { directParents[selfId].add(it) }
            }
        }
        for (cls in collectedClasses) {
            val selfId = typeNameToId[cls.qualifiedName] ?: continue
            cls.superClass?.let { sup ->
                resolveTypeId(sup)?.let { directParents[selfId].add(it) }
            }
            for (iface in cls.interfaces) {
                resolveTypeId(iface)?.let { directParents[selfId].add(it) }
            }
            for (trait in cls.traits) {
                resolveTypeId(trait)?.let { directParents[selfId].add(it) }
            }
        }

        // Compute transitive supertype closure for every registered type ID.
        for (id in directParents.indices) {
            val closure = LinkedHashSet<Int>()
            val queue = ArrayDeque<Int>()
            closure.add(id)
            queue.addLast(id)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                for (parent in directParents[cur]) {
                    if (closure.add(parent)) {
                        queue.addLast(parent)
                    }
                }
            }
            supertypeSets[id] = closure
        }
        typeCount = supertypeSets.size
    }

    val knownTypeCount: Int
        get() = typeCount

    fun resolveTypeId(typeName: String?): Int? {
        if (typeName.isNullOrEmpty()) return null
        typeNameToId[typeName]?.let { return it }
        val shortName = typeName.substringAfterLast('.')
        return typeNameToId[shortName]
    }

    fun isSubtype(subTypeId: Int, targetTypeId: Int): Boolean {
        if (subTypeId !in supertypeSets.indices || targetTypeId < 0) return false
        return targetTypeId in supertypeSets[subTypeId]
    }

    fun isSubtypeByName(subTypeName: String?, targetTypeName: String?): Boolean {
        val subId = resolveTypeId(subTypeName) ?: return false
        val targetId = resolveTypeId(targetTypeName) ?: return false
        return isSubtype(subId, targetId)
    }

    fun isShapeSubtype(shapeId: Int, targetTypeId: Int): Boolean? {
        return shapeLock.withLock {
            val typeIds = shapeIdToTypeIds[shapeId] ?: return null
            for (id in typeIds) {
                if (isSubtype(id, targetTypeId)) return true
            }
            false
        }
    }

    fun recordShapeMatchesType(shapeId: Int, targetTypeId: Int) {
        if (shapeId <= 0 || targetTypeId !in supertypeSets.indices) return
        shapeLock.withLock {
            shapeIdToTypeIds.getOrPut(shapeId) { LinkedHashSet() }.add(targetTypeId)
        }
    }

    fun clear() {
        shapeLock.withLock {
            typeNameToId.clear()
            supertypeSets.clear()
            shapeIdToTypeIds.clear()
        }
    }
}
