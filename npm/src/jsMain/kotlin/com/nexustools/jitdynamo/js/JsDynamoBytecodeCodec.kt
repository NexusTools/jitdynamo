@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.bytecode.DynamoBytecodeReader
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeVerifier
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeWriter
import org.khronos.webgl.Int8Array
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported facade for encoding, verifying, and decoding portable `.dynbc` bytecode.
 */
@JsExport
class JsDynamoBytecodeCodec {
    private val verifier = DynamoBytecodeVerifier()

    fun encode(module: JsDynamoModule): Int8Array {
        val bytes = DynamoBytecodeWriter.writeModule(module.core)
        return bytes.unsafeCast<Int8Array>()
    }

    fun decode(bytes: Int8Array): JsDynamoModule {
        val byteArray = bytes.unsafeCast<ByteArray>()
        val module = DynamoBytecodeReader.readModule(byteArray)
        verifier.verifyModule(module)
        return JsDynamoModule(module)
    }
}
