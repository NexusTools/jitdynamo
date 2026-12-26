package com.nexustools.jitdynamo.plugin.compiler.typescript

import com.nexustools.jitdynamo.plugin.DynamoCapabilityHandler
import com.nexustools.jitdynamo.plugin.DynamoCapabilityRegistry
import com.nexustools.jitdynamo.plugin.DynamoPluginEngine
import com.nexustools.jitdynamo.plugin.compiler.PluginCompileRequest
import com.nexustools.jitdynamo.plugin.compiler.UnifiedPluginCompiler
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val typeScriptPixelFilterEndToEndTest = jestSuite("TypeScriptPixelFilterEndToEnd") {
    val compiler = UnifiedPluginCompiler()

    it("compiles and executes a TypeScript RGBA filter using arena, host.param.getNumber, Math, bitwise, and for loop") {
        val result = compiler.compile(
            PluginCompileRequest(
                pluginId = "ts-rgba-filter",
                languageId = "typescript",
                sources = mapOf(
                    "filter.ts" to """
                        export function applyFilter(pixelCount: i32): i32 {
                            const delta: f64 = host.param.getNumber("delta");
                            const byteCount: i32 = pixelCount * 4;
                            for (let i: i32 = 0; i < byteCount; i += 4) {
                                const r: f64 = f64(arena.readU8(i)) + delta;
                                const g: f64 = f64(arena.readU8(i + 1)) + delta;
                                const b: f64 = f64(arena.readU8(i + 2)) + delta;
                                const rc: i32 = i32(Math.floor(Math.min(255.0, Math.max(0.0, r)))) & 255;
                                const gc: i32 = i32(Math.floor(Math.min(255.0, Math.max(0.0, g)))) & 255;
                                const bc: i32 = i32(Math.floor(Math.min(255.0, Math.max(0.0, b)))) & 255;
                                arena.writeU8(i, rc);
                                arena.writeU8(i + 1, gc);
                                arena.writeU8(i + 2, bc);
                            }
                            return pixelCount;
                        }
                    """.trimIndent()
                )
            )
        )
        expect(result.success).toBe(true)
        expect(result.pluginPackage?.manifest?.requiredCapabilities?.contains("cap::param::getNumber")).toBe(true)

        val registry = DynamoCapabilityRegistry()
        registry.register(
            object : DynamoCapabilityHandler {
                override val capabilityNamespace: String = "param"
                override fun invoke(operation: String, args: Array<Any?>): Any? = when (operation) {
                    "getNumber" -> 20.0
                    else -> throw IllegalArgumentException("Unknown param op: $operation")
                }
            }
        )

        DynamoPluginEngine(capabilityRegistry = registry).use { engine ->
            val instance = engine.loadPlugin(
                result.jdpBytes!!,
                grantedCapabilities = setOf("cap::param::getNumber")
            )
            val arena = instance.hooks.arena
            val input = byteArrayOf(
                10, 20, 250.toByte(), 255.toByte(),
                0, 100, 200.toByte(), 128.toByte()
            )
            for (i in input.indices) {
                arena.writeU8(i, input[i].toInt() and 0xFF)
            }

            val processed = instance.invokeEntrypoint("applyFilter", arrayOf(2))
            expect((processed as Number).toInt()).toBe(2)

            val output = List(input.size) { i -> arena.readU8(i) }
            expect(output).toEqual(
                listOf(
                    30, 40, 255, 255,
                    20, 120, 220, 128
                )
            )
        }
    }
}
