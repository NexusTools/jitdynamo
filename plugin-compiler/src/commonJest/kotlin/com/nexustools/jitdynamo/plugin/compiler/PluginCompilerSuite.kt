package com.nexustools.jitdynamo.plugin.compiler

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.plugin.DynamoPluginCodec
import com.nexustools.jitdynamo.plugin.DynamoPluginEntrypoint
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.opc.OpcPackage

@JestSuite
val pluginCompilerSuite = jestSuite("PluginCompilerCore") {
    val sampleSdk = HostSdkDescriptor(
        sdkId = "demo.host",
        sdkVersion = "2.1.0",
        displayName = "Demo Host",
        description = "Sample plugin SDK for testing",
        types = listOf(
            HostTypeDescriptor(
                name = "Point",
                description = "2D point",
                fields = linkedMapOf("x" to DynamoType.F64, "y" to DynamoType.F64)
            ),
            HostTypeDescriptor(
                name = "BlendMode",
                enumValues = listOf("normal", "multiply")
            )
        ),
        capabilities = listOf(
            HostCapabilityDescriptor(
                capabilityId = "host.log",
                description = "Logging capability",
                operations = listOf(
                    HostOperationDescriptor(
                        name = "info",
                        paramTypes = linkedMapOf("message" to DynamoType.Str),
                        returnType = DynamoType.Void
                    )
                )
            )
        ),
        entrypoints = listOf(
            HostEntrypointContract(
                name = "apply",
                paramTypes = linkedMapOf("value" to DynamoType.I32),
                returnType = DynamoType.I32,
                required = true
            )
        )
    )

    val testFrontend = object : PluginLanguageFrontend {
        override val languageId: String = "typescript"
        override val fileExtensions: Set<String> = setOf("ts")
        override val astPluginId: String = "test.ts"

        override fun compileToIr(request: PluginCompileRequest): PluginFrontendIrResult {
            val entryBlock = DynamoBasicBlock(
                id = 0,
                label = "entry",
                instructions = listOf(
                    DynamoInstruction(
                        opcode = DynamoOpcode.CONST_I32,
                        dst = 0,
                        immLong = 42L
                    ),
                    DynamoInstruction(
                        opcode = DynamoOpcode.RETURN,
                        srcA = 0
                    )
                )
            )
            val fn = DynamoFunctionDecl(
                id = "apply",
                name = "apply",
                returnType = DynamoType.I32,
                blocks = listOf(entryBlock),
                registerCount = 1,
                registerTypes = listOf(DynamoType.I32)
            )
            val module = DynamoModule(
                name = request.entryModule,
                packageName = "plugins.${request.pluginId}",
                functions = listOf(fn),
                exports = listOf("apply")
            )
            return PluginFrontendIrResult(
                modules = listOf(module),
                entrypoints = listOf(
                    DynamoPluginEntrypoint(
                        name = "apply",
                        moduleName = module.name,
                        functionId = fn.id,
                        returnType = DynamoType.I32
                    )
                ),
                discoveredCapabilities = setOf("host.log")
            )
        }
    }

    it("resolves host SDK descriptors") {
        expect(sampleSdk.findCapability("host.log")?.findOperation("info") != null).toBe(true)
        expect(sampleSdk.findEntrypoint("apply")?.required).toBe(true)
        expect(sampleSdk.findType("BlendMode")?.isEnum).toBe(true)
        expect(sampleSdk.findType("Point")?.isEnum).toBe(false)
    }

    it("generates TypeScript, Python, C++, C#, and starter stubs") {
        val dts = PluginSdkStubGenerator.generateTypeScriptDts(sampleSdk)
        expect(dts.contains("export interface Point")).toBe(true)
        expect(dts.contains("export interface HostLogCapability")).toBe(true)
        expect(dts.contains("apply(value: number): number;")).toBe(true)

        val pyi = PluginSdkStubGenerator.generatePythonPyi(sampleSdk)
        expect(pyi.contains("class Point:")).toBe(true)
        expect(pyi.contains("def apply(value: int) -> int: ...")).toBe(true)

        val hpp = PluginSdkStubGenerator.generateCppHeader(sampleSdk)
        expect(hpp.contains("struct Point")).toBe(true)
        expect(hpp.contains("extern \"C\" std::int32_t apply(std::int32_t value);")).toBe(true)

        val cs = PluginSdkStubGenerator.generateCSharpStub(sampleSdk)
        expect(cs.contains("public sealed class Point")).toBe(true)
        expect(cs.contains("public interface IHostLogCapability")).toBe(true)

        val tsTemplate = PluginSdkStubGenerator.generateStarterTemplate(sampleSdk, PluginSourceLanguage.TYPESCRIPT)
        expect(tsTemplate.contains("export function apply(value: number): number")).toBe(true)
    }

    it("registers and looks up frontends in PluginCompilerRegistry") {
        val registry = PluginCompilerRegistry(listOf(testFrontend))
        expect(registry.findByLanguageId("TypeScript")).toBe(testFrontend)
        expect(registry.findByExtension(".ts")).toBe(testFrontend)
        expect(registry.findForFileName("plugin.ts")).toBe(testFrontend)
        expect(registry.registeredLanguages()).toEqual(listOf("typescript"))
    }

    it("compiles, verifies, and encodes a valid plugin to JDP") {
        val compiler = UnifiedPluginCompiler(PluginCompilerRegistry(listOf(testFrontend)))
        val result = compiler.compile(
            PluginCompileRequest(
                pluginId = "sample-plugin",
                displayName = "Sample Plugin",
                languageId = "typescript",
                sources = mapOf("index.ts" to "export function apply(value: number): number { return 42; }"),
                hostSdk = sampleSdk
            )
        )
        expect(result.success).toBe(true)
        expect(result.errors.isEmpty()).toBe(true)
        expect(result.jdpBytes.isNotEmpty()).toBe(true)

        val decoded = DynamoPluginCodec.decode(result.jdpBytes)
        expect(decoded.manifest.pluginId).toBe("sample-plugin")
        expect(decoded.manifest.hostSdkId).toBe("demo.host")
        expect(decoded.manifest.requiredCapabilities.contains("host.log")).toBe(true)
    }

    it("reports errors for missing frontend and undeclared capability") {
        val compiler = UnifiedPluginCompiler(PluginCompilerRegistry(listOf(testFrontend)))

        val missingFrontend = compiler.compile(
            PluginCompileRequest(
                pluginId = "missing",
                languageId = "rust",
                sources = mapOf("lib.rs" to "")
            )
        )
        expect(missingFrontend.success).toBe(false)
        expect(missingFrontend.errors.first().code).toBe("NO_FRONTEND")

        val badCap = compiler.compile(
            PluginCompileRequest(
                pluginId = "bad-cap",
                languageId = "typescript",
                sources = mapOf("index.ts" to ""),
                hostSdk = sampleSdk,
                requestedCapabilities = setOf("host.forbidden")
            )
        )
        expect(badCap.success).toBe(false)
        expect(badCap.errors.any { it.code == "UNKNOWN_CAPABILITY" }).toBe(true)
    }

    it("embeds, lists, extracts, and removes plugins in an OPC package") {
        val opc = OpcPackage()
        val payload = byteArrayOf(1, 2, 3, 4)
        PluginOpcContainerBridge.embedPlugin(
            opcPackage = opc,
            pluginId = "alpha",
            jdpBytes = payload,
            sources = mapOf("src/index.ts" to "export const x = 1;")
        )
        expect(PluginOpcContainerBridge.listEmbeddedPlugins(opc)).toEqual(listOf("alpha"))
        expect(PluginOpcContainerBridge.extractPlugin(opc, "alpha").contentEquals(payload)).toBe(true)
        expect(PluginOpcContainerBridge.removePlugin(opc, "alpha")).toBe(true)
        expect(PluginOpcContainerBridge.listEmbeddedPlugins(opc).isEmpty()).toBe(true)
    }
}
