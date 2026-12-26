package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCapabilityDeniedException
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class CooperativeFakeTransport : WasmHostTransport {
    var registeredSyscallHandler: WasmHostSyscallHandler? = null
    var lastInvokedExport: String? = null
    var lastInvokedArgs: List<Any?> = emptyList()
    var lastFuelLimit: Long = -1L
    var asyncReturnValue: Any? = 123
    var disposedModules = mutableListOf<String>()
    private var terminatedListener: (() -> Unit)? = null

    override suspend fun probeAvailability(): WkWebViewWasmAvailability =
        WkWebViewWasmAvailability(
            status = WkWebViewWasmAvailability.Status.AVAILABLE,
            supportsSimd = true,
            supportsWorker = false,
            detail = "fake-coop-host"
        )

    override suspend fun instantiateModule(
        moduleId: String,
        artifact: WasmModuleArtifact,
        initialMemoryPages: Int,
        maxMemoryPages: Int
    ) {
        // No-op in fake transport
    }

    override suspend fun uploadArenaSlice(moduleId: String, byteOffset: Int, bytes: ByteArray) {
        // No-op in fake transport
    }

    override suspend fun downloadArenaSlice(moduleId: String, byteOffset: Int, byteLength: Int): ByteArray =
        ByteArray(byteLength)

    override suspend fun invokeExportBatch(
        moduleId: String,
        exportName: String,
        steps: Int,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double,
        inputSlices: List<WasmHostTransport.DirtySlice>,
        outputRangeOffset: Int,
        outputRangeLength: Int
    ): WasmHostTransport.BatchInvokeResult =
        WasmHostTransport.BatchInvokeResult(0, emptyList())

    override suspend fun invokeExportAsync(
        moduleId: String,
        exportName: String,
        args: List<Any?>,
        fuelLimit: Long
    ): Any? {
        lastInvokedExport = exportName
        lastInvokedArgs = args
        lastFuelLimit = fuelLimit
        return asyncReturnValue
    }

    override fun setSyscallHandler(handler: WasmHostSyscallHandler?) {
        registeredSyscallHandler = handler
    }

    override suspend fun disposeModule(moduleId: String) {
        disposedModules.add(moduleId)
    }

    override fun setProcessTerminatedListener(listener: (() -> Unit)?) {
        terminatedListener = listener
    }

    override fun close() {
        registeredSyscallHandler = null
        terminatedListener = null
    }
}

private class CooperativeTestHooks : DynamoDefaultRuntimeHooks() {
    val namedCalls = mutableListOf<String>()
    val arenaCalls = mutableListOf<Pair<Int, Int>>()
    var denyNamedTarget: String? = null

    override fun hostSyscall(target: String, args: Array<Any?>): Any? {
        namedCalls.add(target)
        if (target == denyNamedTarget) {
            throw DynamoCapabilityDeniedException("denied:$target")
        }
        return "ok:$target:${args.size}"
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
        arenaCalls.add(capId to opId)
        arena.writeU8(respOffset, 0x0A)
        arena.writeU8(respOffset + 1, 0x0B)
        arena.writeU8(respOffset + 2, 0x0C)
        return 3
    }
}

@JestSuite
val wasmCooperativeAndPoolsSuite = jestSuite("WasmCooperativeAndPoolsTest") {
    it("emitsFuelWatchdogAndCooperativeSyscallMetadata") {
        val fn = DynamoIrBuilder(
            id = "coop_fn",
            params = listOf(DynamoParamDecl("x", DynamoType.I32)),
            returnType = DynamoType.Dynamic,
            effects = DynamoFunctionEffects(isNoThrow = false)
        ).apply {
            val rX = allocReg(DynamoType.I32)
            val rTag = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.Dynamic)
            val bEntry = createBlock("entry")
            switchToBlock(bEntry)
            loadParam(rX, 0)
            constStr(rTag, "ping")
            hostSyscall(rOut, "host.ping", intArrayOf(rTag))
            ret(rOut)
        }.build()

        val mod = DynamoModule("coop_meta_mod", functions = listOf(fn))
        DynamoIrVerifier().verifyModule(mod)

        val artifact = WasmIrCompiler(
            enableFuelWatchdog = true,
            enableCooperativeSyscalls = true
        ).compileModule(mod)

        expect(artifact.wasmBytes.size > 8).toBe(true)
        expect(artifact.wasmBytes[0]).toBe(0x00.toByte())
        expect(artifact.wasmBytes[1]).toBe(0x61.toByte())
        expect(artifact.wasmBytes[2]).toBe(0x73.toByte())
        expect(artifact.wasmBytes[3]).toBe(0x6D.toByte())
        expect(artifact.usesFuelGlobal).toBe(true)
        expect(artifact.usesCooperativeSyscalls).toBe(true)
        val meta = artifact.findFunction("coop_fn")
        expect(meta).not.toBeNull()
        expect(meta!!.hasSuspendedSyscalls).toBe(true)
    }

    it("buildsPoolsJsonWithStringsSymbolsBlobsIcDescriptorsAndFunctionMetadata") {
        val fn = DynamoIrBuilder(
            id = "pools_fn",
            params = listOf(DynamoParamDecl("a", DynamoType.I32)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rStr = allocReg(DynamoType.Str)
            val rBytes = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            val bEntry = createBlock("entry")
            switchToBlock(bEntry)
            constStr(rStr, "hello_pool")
            constBytes(rBytes, byteArrayOf(0x01, 0x02, 0x03))
            hostSyscall(rOut, "sym.pool", intArrayOf(rStr, rBytes))
            ret(rOut)
        }.build()

        val mod = DynamoModule("pools_json_mod", functions = listOf(fn))
        DynamoIrVerifier().verifyModule(mod)

        val artifact = WasmIrCompiler(
            enableFuelWatchdog = true,
            enableCooperativeSyscalls = true
        ).compileModule(mod)

        val json = WkWebViewBootstrapScript.buildPoolsJson(artifact)
        expect(json.startsWith("{")).toBe(true)
        expect(json.endsWith("}")).toBe(true)
        expect(json.contains("\"stringPool\"")).toBe(true)
        expect(json.contains("\"hello_pool\"")).toBe(true)
        expect(json.contains("\"symbolPool\"")).toBe(true)
        expect(json.contains("\"sym.pool\"")).toBe(true)
        expect(json.contains("\"byteBlobPool\"")).toBe(true)
        expect(json.contains("\"AQID\"")).toBe(true)
        expect(json.contains("\"icDescriptors\"")).toBe(true)
        expect(json.contains("\"functions\"")).toBe(true)
        expect(json.contains("\"pools_fn\"")).toBe(true)
        expect(json.contains("\"usesFuelGlobal\":true")).toBe(true)
        expect(json.contains("\"usesCooperativeSyscalls\":true")).toBe(true)
    }

    it("wiresRemoteWasmDynamoEngineSyscallHandlerAndInvokeExportAsync") {
        val fn = DynamoIrBuilder(
            id = "engine_async_fn",
            params = listOf(DynamoParamDecl("x", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rX = allocReg(DynamoType.I32)
            val bEntry = createBlock("entry")
            switchToBlock(bEntry)
            loadParam(rX, 0)
            ret(rX)
        }.build()

        val mod = DynamoModule("engine_coop_mod", functions = listOf(fn))
        DynamoIrVerifier().verifyModule(mod)

        val transport = CooperativeFakeTransport()
        val hooks = CooperativeTestHooks()
        val engine = RemoteWasmDynamoEngine(
            transport = transport,
            enableFuelWatchdog = true,
            enableCooperativeSyscalls = true
        )
        try {
            val compiled = engine.compileModuleAsync(mod, hooks = hooks, moduleKey = "mod_coop")
            val handler = transport.registeredSyscallHandler
            expect(handler).not.toBeNull()

            // Mode A named syscall
            val namedReply = handler!!.handle(
                WasmHostSyscallRequest(
                    moduleId = "mod_coop",
                    isArena = false,
                    target = "host.echo",
                    args = listOf("a", "b")
                )
            )
            expect(namedReply.isError).toBe(false)
            expect(namedReply.value).toBe("ok:host.echo:2")
            expect(hooks.namedCalls).toEqual(listOf("host.echo"))

            // Mode B arena syscall
            val arenaReply = handler.handle(
                WasmHostSyscallRequest(
                    moduleId = "mod_coop",
                    isArena = true,
                    target = "",
                    capId = 4,
                    opId = 9,
                    reqOffset = 0,
                    reqLength = 4,
                    respOffset = 4,
                    respCapacity = 16
                )
            )
            expect(arenaReply.isError).toBe(false)
            expect(arenaReply.replyLength).toBe(3)
            expect(arenaReply.replyBytes.toList()).toEqual(listOf(0x0A.toByte(), 0x0B.toByte(), 0x0C.toByte()))
            expect(hooks.arenaCalls).toEqual(listOf(4 to 9))

            // Denied capability error reply
            hooks.denyNamedTarget = "host.forbidden"
            val deniedReply = handler.handle(
                WasmHostSyscallRequest(
                    moduleId = "mod_coop",
                    isArena = false,
                    target = "host.forbidden",
                    args = emptyList()
                )
            )
            expect(deniedReply.isError).toBe(true)
            expect(deniedReply.errorType).toBe("DynamoCapabilityDeniedException")

            // Route RemoteWasmCompiledModule.invokeExportAsync(...)
            val invokeResult = compiled.invokeExportAsync("engine_async_fn", listOf(7), fuelLimit = 5000L)
            expect(invokeResult).toBe(123)
            expect(transport.lastInvokedExport).not.toBeNull()
            expect(transport.lastInvokedArgs).toEqual(listOf(7))
            expect(transport.lastFuelLimit).toBe(5000L)
        } finally {
            engine.closeAsync()
        }
    }
}
