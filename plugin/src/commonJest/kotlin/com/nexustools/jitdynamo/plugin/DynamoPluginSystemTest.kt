package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.bytecode.DynamoBytecodeOptions
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeWriter
import com.nexustools.jitdynamo.bytecode.DynamoIrProfile
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCapabilityDeniedException
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private fun buildAddPluginModule(constantOffset: Int): DynamoModule {
    val fn = DynamoIrBuilder(
        id = "compute",
        params = listOf(DynamoParamDecl("x", DynamoType.I32)),
        returnType = DynamoType.I32
    ).apply {
        val rX = allocReg(DynamoType.I32)
        val rOff = allocReg(DynamoType.I32)
        val rSum = allocReg(DynamoType.I32)
        loadParam(rX, 0)
        constI32(rOff, constantOffset)
        addI32(rSum, rX, rOff)
        ret(rSum)
    }.build()
    return DynamoModule(
        name = "main",
        packageName = "test.plugin",
        functions = listOf(fn),
        exports = listOf("compute")
    )
}

private fun buildSyscallPluginModule(): DynamoModule {
    val fn = DynamoIrBuilder(
        id = "invoke_cap",
        params = listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)),
        returnType = DynamoType.I32
    ).apply {
        val rA = allocReg(DynamoType.I32)
        val rB = allocReg(DynamoType.I32)
        val rRes = allocReg(DynamoType.I32)
        loadParam(rA, 0)
        loadParam(rB, 1)
        hostSyscall(rRes, "cap::math::scale", intArrayOf(rA, rB), capId = 1, opId = 1)
        ret(rRes)
    }.build()
    return DynamoModule(
        name = "main",
        packageName = "test.plugin",
        functions = listOf(fn),
        exports = listOf("invoke_cap")
    )
}

private fun buildLoopModule(): DynamoModule {
    val fn = DynamoIrBuilder(
        id = "spin",
        params = listOf(DynamoParamDecl("n", DynamoType.I32)),
        returnType = DynamoType.I32
    ).apply {
        val rN = allocReg(DynamoType.I32)
        val rI = allocReg(DynamoType.I32)
        val rOne = allocReg(DynamoType.I32)
        val rCond = allocReg(DynamoType.Bool)
        val bEntry = createBlock("entry")
        val bHead = createBlock("loop_head")
        val bBody = createBlock("loop_body")
        val bExit = createBlock("loop_exit")
        switchToBlock(bEntry)
        loadParam(rN, 0)
        constI32(rI, 0)
        constI32(rOne, 1)
        jump(bHead)

        switchToBlock(bHead)
        cmpI32(rCond, rI, rN, DynamoCmpPredicate.LT)
        branchIfTrue(rCond, bBody, bExit)

        switchToBlock(bBody)
        addI32(rI, rI, rOne)
        jump(bHead)

        switchToBlock(bExit)
        ret(rI)
    }.build()
    return DynamoModule(
        name = "main",
        packageName = "test.plugin",
        functions = listOf(fn),
        exports = listOf("spin")
    )
}

private fun buildRecursiveModule(): DynamoModule {
    val fn = DynamoIrBuilder(
        id = "recurse",
        params = listOf(DynamoParamDecl("depth", DynamoType.I32)),
        returnType = DynamoType.I32
    ).apply {
        val rDepth = allocReg(DynamoType.I32)
        val rZero = allocReg(DynamoType.I32)
        val rOne = allocReg(DynamoType.I32)
        val rNext = allocReg(DynamoType.I32)
        val rCond = allocReg(DynamoType.Bool)
        val rOut = allocReg(DynamoType.I32)
        val bEntry = createBlock("entry")
        val bBase = createBlock("base")
        val bStep = createBlock("step")
        switchToBlock(bEntry)
        loadParam(rDepth, 0)
        constI32(rZero, 0)
        cmpI32(rCond, rDepth, rZero, DynamoCmpPredicate.LE)
        branchIfTrue(rCond, bBase, bStep)

        switchToBlock(bBase)
        ret(rZero)

        switchToBlock(bStep)
        constI32(rOne, 1)
        subI32(rNext, rDepth, rOne)
        callDirect(rOut, "recurse", intArrayOf(rNext))
        addI32(rOut, rOut, rOne)
        ret(rOut)
    }.build()
    return DynamoModule(
        name = "main",
        packageName = "test.plugin",
        functions = listOf(fn),
        exports = listOf("recurse")
    )
}

private class MathCapabilityHandler : DynamoCapabilityHandler {
    override val capabilityNamespace: String = "math"

    override fun invoke(operation: String, args: Array<Any?>): Any? = when (operation) {
        "scale" -> ((args[0] as Number).toInt() * 10) + (args[1] as Number).toInt()
        "add" -> (args[0] as Number).toLong() + (args[1] as Number).toLong()
        else -> throw DynamoCapabilityDeniedException("cap::math::$operation")
    }
}

@JestSuite
val dynamoPluginSystemSuite = jestSuite("DynamoPluginSystemTest") {
    it("computesNistSha256Vectors") {
        expect(DynamoPluginSha256.digestHex(ByteArray(0)))
            .toBe("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
        expect(DynamoPluginSha256.digestHex("abc".encodeToByteArray()))
            .toBe("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        val twoBlock = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()
        expect(DynamoPluginSha256.digestHex(twoBlock))
            .toBe("248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1")
    }

    it("roundTripsJdpPackageAndRejectsTamperingAndSignatures") {
        val manifest = DynamoPluginManifest(
            pluginId = "com.example.calc",
            displayName = "Calc Plugin",
            version = "1.2.3",
            entryModule = "main",
            entrypoints = listOf(
                DynamoPluginEntrypoint(
                    name = "compute",
                    moduleName = "main",
                    functionId = "compute",
                    paramTypes = listOf(DynamoType.I32),
                    returnType = DynamoType.I32
                )
            ),
            requiredCapabilities = setOf("cap::math::scale"),
            optionalCapabilities = setOf("cap::math::add"),
            contributionJson = "{\"commands\":[\"compute\"]}",
            resourceLimits = DynamoPluginResourceLimits(
                maxLinearMemoryBytes = 1024,
                maxLoopFuel = 5_000L,
                maxCallDepth = 32,
                maxExecutionTimeMs = 1_000L
            ),
            irProfile = DynamoIrProfile.SANDBOXED_PLUGIN,
            sourceLanguage = "dynamo-ir"
        )
        val modBytes = DynamoBytecodeWriter.writeModule(buildAddPluginModule(7), DynamoBytecodeOptions(includeDebugInfo = false))
        val pkg = DynamoPluginPackage(
            manifest = manifest,
            modules = mapOf("main" to modBytes),
            assets = mapOf("readme.txt" to "hello".encodeToByteArray())
        )

        val expectedSig = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val encoded = DynamoPluginCodec.encode(pkg) { digest ->
            "key-1" to (expectedSig + digest.copyOfRange(0, 4))
        }

        val acceptingVerifier = DynamoPluginSignatureVerifier { digest, sig, keyId ->
            keyId == "key-1" && sig.contentEquals(expectedSig + digest.copyOfRange(0, 4))
        }
        val rejectingVerifier = DynamoPluginSignatureVerifier { _, _, _ -> false }

        val decoded = DynamoPluginCodec.decode(
            bytes = encoded,
            signatureVerifier = acceptingVerifier,
            requireSignature = true
        )
        expect(decoded.manifest).toEqual(manifest)
        expect(decoded.signerKeyId).toBe("key-1")
        expect(decoded.assets["readme.txt"]?.decodeToString()).toBe("hello")
        expect(decoded.modules["main"]?.contentEquals(modBytes)).toBe(true)

        expect {
            DynamoPluginCodec.decode(encoded, signatureVerifier = rejectingVerifier, requireSignature = true)
        }.toThrow(DynamoPluginException::class)

        val unsignedBytes = DynamoPluginCodec.encode(pkg)
        expect {
            DynamoPluginCodec.decode(unsignedBytes, signatureVerifier = acceptingVerifier, requireSignature = true)
        }.toThrow(DynamoPluginException::class)

        val tampered = encoded.copyOf()
        tampered[24] = (tampered[24].toInt() xor 0xFF).toByte()
        expect {
            DynamoPluginCodec.decode(tampered)
        }.toThrow(DynamoPluginException::class)
    }

    it("roundTripsBinaryFramesAndEnforcesBoundsAndDepth") {
        val sample = mapOf(
            "null" to null,
            "bool" to true,
            "i64" to 42_000_000_000L,
            "f64" to 3.14159,
            "utf8" to "jitdynamo-plugin",
            "bytes" to byteArrayOf(9, 8, 7),
            "list" to listOf(1L, "two", false, null)
        )
        val encoded = DynamoBinaryFrameCodec.encodeToBytes(sample)
        val decoded = DynamoBinaryFrameCodec.decodeFromBytes(encoded) as Map<*, *>
        expect(decoded["null"]).toBe(null)
        expect(decoded["bool"]).toBe(true)
        expect(decoded["i64"]).toBe(42_000_000_000L)
        expect(decoded["f64"]).toBe(3.14159)
        expect(decoded["utf8"]).toBe("jitdynamo-plugin")
        expect((decoded["bytes"] as ByteArray).contentEquals(byteArrayOf(9, 8, 7))).toBe(true)
        expect(decoded["list"]).toEqual(listOf(1L, "two", false, null))

        val arena = DynamoLinearArena(256)
        try {
            val written = DynamoBinaryFrameCodec.encodeToArena(arena, 8, 200, sample)
            val fromArena = DynamoBinaryFrameCodec.decodeFromArena(arena, 8, written) as Map<*, *>
            expect(fromArena["utf8"]).toBe("jitdynamo-plugin")

            expect {
                DynamoBinaryFrameCodec.encodeToArena(arena, 0, 4, "too-large-payload")
            }.toThrow(DynamoPluginException::class)
        } finally {
            arena.close()
        }

        // Truncated frame rejection
        expect {
            DynamoBinaryFrameCodec.decodeFromBytes(encoded.copyOf(encoded.size - 1))
        }.toThrow(DynamoPluginException::class)

        // Nesting depth rejection
        var deep: Any = "leaf"
        for (i in 0 until 40) {
            deep = listOf(deep)
        }
        expect {
            DynamoBinaryFrameCodec.encodeToBytes(deep)
        }.toThrow(DynamoPluginException::class)
    }

    it("enforcesCapabilityGrantDenialArenaIpcAndStaticIsolation") {
        val registry = DynamoCapabilityRegistry()
        val capId = registry.register(MathCapabilityHandler())
        registry.registerOperation("math", "add", opId = 7)

        val modBytes = DynamoBytecodeWriter.writeModule(buildSyscallPluginModule())
        val manifest = DynamoPluginManifest(
            pluginId = "com.example.caps",
            displayName = "Caps Plugin",
            version = "1.0.0",
            entryModule = "main",
            entrypoints = listOf(
                DynamoPluginEntrypoint("invoke_cap", "main", "invoke_cap", listOf(DynamoType.I32, DynamoType.I32), DynamoType.I32)
            ),
            requiredCapabilities = setOf("cap::math::scale")
        )
        val jdp = DynamoPluginCodec.encode(DynamoPluginPackage(manifest, mapOf("main" to modBytes)))

        val engine = DynamoPluginEngine(capabilityRegistry = registry)
        try {
            // Granted execution
            val granted = engine.loadPlugin(jdp, grantedCapabilities = setOf("cap::math::scale", "cap::math::add"))
            expect(granted.invokeEntrypoint("invoke_cap", arrayOf(4, 5))).toBe(45)
            expect(granted.hooks.callDirect("cap::math::scale", arrayOf(2, 3))).toBe(23)

            // Mode B arena binary frame syscall via registry numeric IDs
            val arena = granted.hooks.arena
            val reqLen = DynamoBinaryFrameCodec.encodeToArena(arena, 0, 128, listOf(10L, 32L))
            val respLen = granted.hooks.hostSyscallArena("", capId, 7, arena, 0, reqLen, 128, 128)
            val reply = DynamoBinaryFrameCodec.decodeFromArena(arena, 128, respLen)
            expect(reply).toBe(42L)
            expect(granted.telemetry.syscallCount).toBe(3L)

            // Static access denied
            expect { granted.hooks.getStatic("Host::secret") }.toThrow(DynamoCapabilityDeniedException::class)
            expect { granted.hooks.setStatic("Host::secret", 123) }.toThrow(DynamoCapabilityDeniedException::class)

            // Host env isolation
            granted.hooks.defineEnv("plugin_key", "isolated")
            expect(granted.hooks.loadEnv("plugin_key")).toBe("isolated")
            val denied = engine.reloadPlugin("com.example.caps", jdp, grantedCapabilities = emptySet())
            expect(denied.hooks.loadEnv("plugin_key")).toBe(null)
            expect { denied.invokeEntrypoint("invoke_cap", arrayOf(4, 5)) }
                .toThrow(DynamoCapabilityDeniedException::class)
            expect(denied.telemetry.deniedSyscalls).toBe(1L)
        } finally {
            engine.close()
        }
    }

    it("enforcesLoopFuelCallDepthAndHotReloadDisposal") {
        val engine = DynamoPluginEngine()
        try {
            val loopManifest = DynamoPluginManifest(
                pluginId = "com.example.loop",
                displayName = "Loop Plugin",
                version = "1.0.0",
                entryModule = "main",
                entrypoints = listOf(DynamoPluginEntrypoint("spin", "main", "spin")),
                resourceLimits = DynamoPluginResourceLimits(maxLoopFuel = 2L, maxCallDepth = 8)
            )
            val loopJdp = DynamoPluginCodec.encode(
                DynamoPluginPackage(loopManifest, mapOf("main" to DynamoBytecodeWriter.writeModule(buildLoopModule())))
            )
            val loopInst = engine.loadPlugin(loopJdp)
            expect { loopInst.invokeEntrypoint("spin", arrayOf(1_000)) }
                .toThrow(DynamoExecutionLimitException::class)
            expect(loopInst.telemetry.fuelExhaustions).toBe(1L)

            val recManifest = DynamoPluginManifest(
                pluginId = "com.example.rec",
                displayName = "Rec Plugin",
                version = "1.0.0",
                entryModule = "main",
                entrypoints = listOf(DynamoPluginEntrypoint("recurse", "main", "recurse")),
                resourceLimits = DynamoPluginResourceLimits(maxLoopFuel = 10_000L, maxCallDepth = 5)
            )
            val recJdp = DynamoPluginCodec.encode(
                DynamoPluginPackage(recManifest, mapOf("main" to DynamoBytecodeWriter.writeModule(buildRecursiveModule())))
            )
            val recInst = engine.loadPlugin(recJdp)
            expect { recInst.invokeEntrypoint("recurse", arrayOf(20)) }
                .toThrow(DynamoExecutionLimitException::class)

            // Hot reload increments generation and disposes previous instance
            val v1Manifest = DynamoPluginManifest(
                pluginId = "com.example.reload",
                displayName = "Reload",
                version = "1.0.0",
                entryModule = "main",
                entrypoints = listOf(DynamoPluginEntrypoint("compute", "main", "compute"))
            )
            val v1 = DynamoPluginCodec.encode(
                DynamoPluginPackage(v1Manifest, mapOf("main" to DynamoBytecodeWriter.writeModule(buildAddPluginModule(10))))
            )
            val v2 = DynamoPluginCodec.encode(
                DynamoPluginPackage(v1Manifest.copy(version = "2.0.0"), mapOf("main" to DynamoBytecodeWriter.writeModule(buildAddPluginModule(100))))
            )
            val inst1 = engine.loadPlugin(v1)
            expect(inst1.generation).toBe(1L)
            expect(inst1.invokeEntrypoint("compute", arrayOf(5))).toBe(15)

            val inst2 = engine.reloadPlugin("com.example.reload", v2)
            expect(inst2.generation).toBe(2L)
            expect(inst2.invokeEntrypoint("compute", arrayOf(5))).toBe(105)
            expect(inst1.isClosed).toBe(true)
            expect { inst1.invokeEntrypoint("compute", arrayOf(5)) }.toThrow(DynamoPluginException::class)
            expect(engine.unloadPlugin("com.example.reload")).toBe(true)
            expect(inst2.isClosed).toBe(true)
        } finally {
            engine.close()
        }
    }

    it("roundTripsV11ManifestFieldsAndSupportsAsyncAndGate") {
        val manifest = DynamoPluginManifest(
            pluginId = "com.example.v11",
            displayName = "V1.1 Plugin",
            version = "1.1.0",
            entryModule = "main",
            entrypoints = listOf(DynamoPluginEntrypoint("compute", "main", "compute")),
            pluginKind = "audio-effect",
            hostSdkId = "episode-caster",
            hostSdkVersion = "2.0.0",
            parameterSchemaJson = "{\"gain\":{\"type\":\"number\"}}"
        )
        val modBytes = DynamoBytecodeWriter.writeModule(buildAddPluginModule(5))
        val encoded = DynamoPluginCodec.encode(DynamoPluginPackage(manifest, mapOf("main" to modBytes)))
        val decoded = DynamoPluginCodec.decode(encoded)
        expect(decoded.manifest.pluginKind).toBe("audio-effect")
        expect(decoded.manifest.hostSdkId).toBe("episode-caster")
        expect(decoded.manifest.hostSdkVersion).toBe("2.0.0")
        expect(decoded.manifest.parameterSchemaJson).toBe("{\"gain\":{\"type\":\"number\"}}")

        val engine = DynamoPluginEngine()
        try {
            val inst = engine.loadPlugin(encoded)
            expect(inst.invokeEntrypointAsync("compute", arrayOf(7))).toBe(12)
            expect(inst.invokeFunctionAsync("main", "compute", arrayOf(10))).toBe(15)
        } finally {
            engine.close()
        }

        val gate = PluginInvocationGate()
        expect(gate.isClosed).toBe(false)
        expect(gate.tryEnter()).toBe(true)
        expect(gate.inFlightCount).toBe(1)
        gate.exit()
        expect(gate.inFlightCount).toBe(0)
        gate.closeAndAwaitDrain()
        expect(gate.isClosed).toBe(true)
        expect(gate.tryEnter()).toBe(false)
    }

    it("enforcesMaxExecutionTimeLimit") {
        val hooks = SandboxedPluginRuntimeHooks(
            capabilityRegistry = DynamoCapabilityRegistry(),
            grantedCapabilities = emptySet(),
            limits = DynamoPluginResourceLimits(
                maxLoopFuel = 1_000_000_000L,
                maxCallDepth = 64,
                maxExecutionTimeMs = 1L
            ),
            telemetry = DynamoPluginTelemetry(generation = 1L, backendName = "test")
        )
        try {
            hooks.resetInvocationBudget()
            // Burn a small busy loop until >1ms has elapsed on monotonic clock.
            var acc = 0L
            while (acc < 5_000_000L) {
                acc++
                if (acc % 100_000L == 0L) {
                    hooks.onLoopBackEdge()
                }
            }
            expect(hooks.telemetry.fuelExhaustions >= 1L).toBe(true)
        } catch (_: DynamoExecutionLimitException) {
            expect(hooks.telemetry.fuelExhaustions).toBe(1L)
        } finally {
            hooks.close()
        }
    }
}
