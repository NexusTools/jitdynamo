package com.nexustools.jitdynamo.plugin.compiler

import com.nexustools.jitdynamo.plugin.DynamoCapabilityHandler
import com.nexustools.jitdynamo.plugin.DynamoCapabilityRegistry
import com.nexustools.jitdynamo.plugin.DynamoPluginEngine
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val endToEndPluginExecutionTestSuite = jestSuite("EndToEndPluginExecution") {
    val compiler = UnifiedPluginCompiler()

    fun createEngine(): Pair<DynamoPluginEngine, MutableList<String>> {
        val calls = ArrayList<String>()
        val registry = DynamoCapabilityRegistry()
        registry.register(
            object : DynamoCapabilityHandler {
                override val capabilityNamespace: String = "math"
                override fun invoke(operation: String, args: Array<Any?>): Any? {
                    calls.add("$operation(${args.joinToString(",")})")
                    return when (operation) {
                        "scale" -> {
                            val v = (args.getOrNull(0) as? Number)?.toLong() ?: 0L
                            val f = (args.getOrNull(1) as? Number)?.toLong() ?: 1L
                            v * f
                        }
                        else -> throw IllegalArgumentException("Unknown op: $operation")
                    }
                }
            }
        )
        return DynamoPluginEngine(capabilityRegistry = registry) to calls
    }

    it("compiles and executes TypeScript plugin with params and host capability call") {
        val result = compiler.compile(
            PluginCompileRequest(
                pluginId = "ts-e2e",
                languageId = "typescript",
                sources = mapOf(
                    "main.ts" to """
                        export function compute(x: i64): i64 {
                            const scaled = host.math.scale(x, 3);
                            return scaled + 1;
                        }
                    """.trimIndent()
                )
            )
        )
        expect(result.diagnostics.joinToString { "${it.severity}:${it.message}" }).toBe("")
        expect(result.success).toBe(true)
        expect(result.pluginPackage?.manifest?.requiredCapabilities?.contains("cap::math::scale")).toBe(true)
        val (engine, calls) = createEngine()
        engine.use {
            val instance = it.loadPlugin(
                result.jdpBytes!!,
                grantedCapabilities = setOf("cap::math::scale")
            )
            val output = instance.invokeEntrypoint("compute", arrayOf(7L))
            expect((output as Number).toLong()).toBe(22L)
            expect(calls).toEqual(listOf("scale(7,3)"))
        }
    }

    it("compiles and executes Python plugin with params and host capability call") {
        val result = compiler.compile(
            PluginCompileRequest(
                pluginId = "py-e2e",
                languageId = "python",
                sources = mapOf(
                    "main.py" to """
                        def compute(x: int) -> int:
                            return host.math.scale(x, 4) + 2
                    """.trimIndent()
                )
            )
        )
        expect(result.diagnostics.joinToString { "${it.severity}:${it.message}" }).toBe("")
        expect(result.success).toBe(true)
        expect(result.pluginPackage?.manifest?.requiredCapabilities?.contains("cap::math::scale")).toBe(true)
        val (engine, calls) = createEngine()
        engine.use {
            val instance = it.loadPlugin(
                result.jdpBytes!!,
                grantedCapabilities = setOf("cap::math::scale")
            )
            val output = instance.invokeEntrypoint("compute", arrayOf(5L))
            expect((output as Number).toLong()).toBe(22L)
            expect(calls).toEqual(listOf("scale(5,4)"))
        }
    }

    it("compiles and executes C plugin with params and host capability call") {
        val result = compiler.compile(
            PluginCompileRequest(
                pluginId = "c-e2e",
                languageId = "c",
                sources = mapOf(
                    "main.c" to """
                        long long compute(long long x) {
                            return host_math_scale(x, 5) + 3;
                        }
                    """.trimIndent()
                )
            )
        )
        expect(result.diagnostics.joinToString { "${it.severity}:${it.message}" }).toBe("")
        expect(result.success).toBe(true)
        expect(result.pluginPackage?.manifest?.requiredCapabilities?.contains("cap::math::scale")).toBe(true)
        val (engine, calls) = createEngine()
        engine.use {
            val instance = it.loadPlugin(
                result.jdpBytes!!,
                grantedCapabilities = setOf("cap::math::scale")
            )
            val output = instance.invokeEntrypoint("compute", arrayOf(4L))
            expect((output as Number).toLong()).toBe(23L)
            expect(calls).toEqual(listOf("scale(4,5)"))
        }
    }

    it("compiles and executes C++ plugin with params and host capability call") {
        val result = compiler.compile(
            PluginCompileRequest(
                pluginId = "cpp-e2e",
                languageId = "cpp",
                sources = mapOf(
                    "main.cpp" to """
                        long long compute(long long x) {
                            return host::math::scale(x, 6) + 4;
                        }
                    """.trimIndent()
                )
            )
        )
        expect(result.diagnostics.joinToString { "${it.severity}:${it.message}" }).toBe("")
        expect(result.success).toBe(true)
        expect(result.pluginPackage?.manifest?.requiredCapabilities?.contains("cap::math::scale")).toBe(true)
        val (engine, calls) = createEngine()
        engine.use {
            val instance = it.loadPlugin(
                result.jdpBytes!!,
                grantedCapabilities = setOf("cap::math::scale")
            )
            val output = instance.invokeEntrypoint("compute", arrayOf(3L))
            expect((output as Number).toLong()).toBe(22L)
            expect(calls).toEqual(listOf("scale(3,6)"))
        }
    }

    it("compiles and executes C# plugin with params and host capability call") {
        val result = compiler.compile(
            PluginCompileRequest(
                pluginId = "cs-e2e",
                languageId = "csharp",
                sources = mapOf(
                    "Plugin.cs" to """
                        public class Plugin {
                            public static long Compute(long x) {
                                return Host.Math.scale(x, 7);
                            }
                        }
                    """.trimIndent()
                )
            )
        )
        expect(result.diagnostics.joinToString { "${it.severity}:${it.message}" }).toBe("")
        expect(result.success).toBe(true)
        expect(result.pluginPackage?.manifest?.requiredCapabilities?.contains("cap::math::scale")).toBe(true)
        val (engine, calls) = createEngine()
        engine.use {
            val instance = it.loadPlugin(
                result.jdpBytes!!,
                grantedCapabilities = setOf("cap::math::scale")
            )
            val output = instance.invokeEntrypoint("Compute", arrayOf(2L))
            expect((output as Number).toLong()).toBe(14L)
            expect(calls).toEqual(listOf("scale(2,7)"))
        }
    }
}
