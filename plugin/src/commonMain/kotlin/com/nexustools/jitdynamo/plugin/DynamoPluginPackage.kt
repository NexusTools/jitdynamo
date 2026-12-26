package com.nexustools.jitdynamo.plugin

/**
 * In-memory representation of a `.jdp` plugin archive containing manifest, `.dynbc` modules, assets,
 * SHA-256 digest, and optional cryptographic signature.
 */
class DynamoPluginPackage(
    val manifest: DynamoPluginManifest,
    modules: Map<String, ByteArray>,
    assets: Map<String, ByteArray> = emptyMap(),
    sha256Digest: ByteArray = ByteArray(0),
    signature: ByteArray = ByteArray(0),
    val signerKeyId: String? = null
) {
    val modules: Map<String, ByteArray> = modules.mapValues { (_, v) -> v.copyOf() }
    val assets: Map<String, ByteArray> = assets.mapValues { (_, v) -> v.copyOf() }
    val sha256Digest: ByteArray = sha256Digest.copyOf()
    val signature: ByteArray = signature.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DynamoPluginPackage) return false
        if (manifest != other.manifest) return false
        if (signerKeyId != other.signerKeyId) return false
        if (!sha256Digest.contentEquals(other.sha256Digest)) return false
        if (!signature.contentEquals(other.signature)) return false
        if (!byteMapEquals(modules, other.modules)) return false
        if (!byteMapEquals(assets, other.assets)) return false
        return true
    }

    override fun hashCode(): Int {
        var result = manifest.hashCode()
        result = 31 * result + (signerKeyId?.hashCode() ?: 0)
        result = 31 * result + sha256Digest.contentHashCode()
        result = 31 * result + signature.contentHashCode()
        result = 31 * result + byteMapHashCode(modules)
        result = 31 * result + byteMapHashCode(assets)
        return result
    }

    private fun byteMapEquals(a: Map<String, ByteArray>, b: Map<String, ByteArray>): Boolean {
        if (a.size != b.size) return false
        for ((k, v) in a) {
            val other = b[k] ?: return false
            if (!v.contentEquals(other)) return false
        }
        return true
    }

    private fun byteMapHashCode(map: Map<String, ByteArray>): Int {
        var hash = 0
        for ((k, v) in map) {
            hash += k.hashCode() xor v.contentHashCode()
        }
        return hash
    }
}
