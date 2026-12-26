@file:OptIn(ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.nexustools.knode.jest")
    id("com.nexustools.knode.npm")
}

kotlin {
    js {
        browser()
        nodejs()
    }

    wasmJs {
        browser()
        nodejs()
    }

    sourceSets {
        commonMain {
            dependencies {
                api(project(":ir"))
                api(project(":runtime-spi"))
                api(project(":interpreter"))
                api(project(":bytecode"))
                api(project(":wasm"))
                api(project(":aot-js"))
                api(project(":plugin"))
            }
        }
    }
}

knodeNpm {
    packageName = "@nexustools/jitdynamo"
    packageVersion = "0.1.0"
    description = "Multi-tier O3 IR optimizer, WebAssembly JIT, automatic JS codegen fallback, and bytecode runtime"
    license = "Apache-2.0"
    publishAccess = "public"
    moduleFormat = ESM
    autoInstallKNodeRuntime = false
    requiredNodeBuiltins = mutableListOf()
    readmeFile = file("README.md")
    typeCheckConsumerSnippet = """
        import {
          JsDynamoOptimizationLevel,
          JsDynamoExecutionTier,
          JsDynamoIrBuilder,
          JsDynamoOptimizationPipeline,
          JsDynamoIrVerifier,
          JsDynamoDefaultRuntimeHooks,
          JsDynamoInterpreter,
          JsJsSourceEmitter,
          JsJsDynamoEngine,
          JsWebDynamoEngine,
          JsDynamoBytecodeCodec,
          JsWebWasmCapabilityStatus,
        } from "@nexustools/jitdynamo";

        const builder = new JsDynamoIrBuilder("typecheck_mod");
        const module = builder.build();
        const pipeline = new JsDynamoOptimizationPipeline(JsDynamoOptimizationLevel.O3);
        const optimized = pipeline.optimize(module);
        new JsDynamoIrVerifier().verify(optimized);
        const source = new JsJsSourceEmitter().emit(optimized);
        const hooks = new JsDynamoDefaultRuntimeHooks();
        const interp = new JsDynamoInterpreter(optimized, hooks);
        const jsEngine = new JsJsDynamoEngine(JsDynamoOptimizationLevel.O3);
        const webEngine = new JsWebDynamoEngine(JsDynamoOptimizationLevel.O3);
        const encoded = new JsDynamoBytecodeCodec().encode(optimized);
        const decoded = new JsDynamoBytecodeCodec().decode(encoded);
        const tier: JsDynamoExecutionTier = JsDynamoExecutionTier.JS_JIT;
        const status: JsWebWasmCapabilityStatus = webEngine.wasmCapabilityStatus();
        void source; void interp; void jsEngine; void decoded; void tier; void status;
    """.trimIndent()
    smokeTestScript = """
        import assert from "node:assert/strict";
        import {
          JsDynamoOptimizationLevel,
          JsDynamoIrBuilder,
          JsDynamoOptimizationPipeline,
          JsDynamoIrVerifier,
          JsJsSourceEmitter,
          JsJsDynamoEngine,
          JsWebDynamoEngine,
          JsDynamoDefaultRuntimeHooks,
        } from "@nexustools/jitdynamo";

        const builder = new JsDynamoIrBuilder("smoke_mod");
        const mod = builder.buildAddI64Function("add");
        const pipeline = new JsDynamoOptimizationPipeline(JsDynamoOptimizationLevel.O3);
        const optimized = pipeline.optimize(mod);
        new JsDynamoIrVerifier().verify(optimized);

        const emitter = new JsJsSourceEmitter(JsDynamoOptimizationLevel.O3);
        const jsCode = emitter.emit(optimized);
        assert.ok(jsCode.includes("function add"), "JsSourceEmitter must emit add function");

        const hooks = new JsDynamoDefaultRuntimeHooks();

        const jsEngine = new JsJsDynamoEngine(JsDynamoOptimizationLevel.O3);
        const jsMod = jsEngine.compile(optimized, hooks);
        assert.equal(jsMod.invoke("add", [20, 22]), 42);
        assert.ok(jsEngine.stats.jsInvocations > 0, "Expected jsInvocations > 0 from JsJsDynamoEngine");

        const webEngineWasm = new JsWebDynamoEngine(JsDynamoOptimizationLevel.O3, true);
        const wasmMod = webEngineWasm.compile(optimized, hooks);
        assert.equal(wasmMod.invoke("add", [10, 32]), 42);

        const webEngineFallback = new JsWebDynamoEngine(JsDynamoOptimizationLevel.O3, false);
        const fbMod = webEngineFallback.compile(optimized, hooks);
        assert.equal(fbMod.invoke("add", [19, 23]), 42);
        assert.ok(
          webEngineFallback.stats.jsInvocations > 0,
          "Expected jsInvocations > 0 from forced non-Wasm WebDynamoEngine fallback"
        );
    """.trimIndent()
}
