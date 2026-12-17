package com.nexustools.jitdynamo.spi

/**
 * Thread-safe [MutableMap] backing dynamic environments, statics, property expandos, and caches.
 */
internal expect class ConcurrentMutableMap<K, V>() : MutableMap<K, V>
