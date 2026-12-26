package com.nexustools.jitdynamo.plugin

/**
 * Host-supplied cryptographic signature verifier for `.jdp` plugin packages.
 */
fun interface DynamoPluginSignatureVerifier {
    fun verify(payloadDigest: ByteArray, signature: ByteArray, signerKeyId: String?): Boolean
}
