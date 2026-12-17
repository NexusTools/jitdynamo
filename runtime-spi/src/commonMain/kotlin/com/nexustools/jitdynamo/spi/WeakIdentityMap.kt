package com.nexustools.jitdynamo.spi

/**
 * Identity-keyed weak map storing per-object dynamic properties or indices without pinning
 * target objects or colliding on structural `equals`/`hashCode`.
 */
internal expect class WeakIdentityMap<K : Any, V : Any>() {
    operator fun get(key: K): V?
    fun getOrPut(key: K, defaultValue: () -> V): V
}
