package com.nexustools.jitdynamo.wasm

/**
 * Capability syscall raised by a WebAssembly plugin running inside a remote host (such as iOS
 * `WKWebView`) while cooperatively suspended at a `HOST_SYSCALL` continuation point.
 *
 * Named syscalls ([isArena] = `false`) carry already-materialized [args]; zero-copy arena syscalls
 * ([isArena] = `true`) reference a request/response binary frame inside the module's linear memory.
 */
data class WasmHostSyscallRequest(
    val moduleId: String,
    val isArena: Boolean,
    val target: String,
    val capId: Int = 0,
    val opId: Int = 0,
    val args: List<Any?> = emptyList(),
    val reqOffset: Int = 0,
    val reqLength: Int = 0,
    val respOffset: Int = 0,
    val respCapacity: Int = 0
)
