package com.nexustools.jitdynamo.wasm

/**
 * Host-side resolver for capability syscalls yielded by cooperatively suspended WebAssembly plugins.
 */
fun interface WasmHostSyscallHandler {
    suspend fun handle(request: WasmHostSyscallRequest): WasmHostSyscallReply
}
