# `@nexustools/jitdynamo`

Multi-tier `O3` IR optimizer, WebAssembly JIT, automatic JavaScript codegen fallback, and portable `.dynbc` bytecode runtime.

## Features

- **12-pass `O3` IR optimization pipeline** (`JsDynamoOptimizationPipeline`, `JsDynamoOptimizationLevel`)
- **Structural IR builder & verifier** (`JsDynamoIrBuilder`, `JsDynamoIrVerifier`, `JsDynamoModule`)
- **Tier 0 register-window interpreter** (`JsDynamoInterpreter`, `JsDynamoDefaultRuntimeHooks`)
- **Portable `.dynbc` bytecode codec** (`JsDynamoBytecodeCodec`)
- **JavaScript AOT code generator & engine** (`JsJsSourceEmitter`, `JsJsDynamoEngine`)
- **Adaptive WebAssembly JIT with automatic JS fallback** (`JsWebDynamoEngine`, `JsWebWasmCapabilityStatus`)
- **Zero `knode` runtime dependencies** (`autoInstallKNodeRuntime = false`)

## Quick Start

```ts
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

const builder = new JsDynamoIrBuilder("math");
const module = builder.buildAddI64Function("add");

const optimized = new JsDynamoOptimizationPipeline(JsDynamoOptimizationLevel.O3).optimize(module);
new JsDynamoIrVerifier().verify(optimized);

const jsSource = new JsJsSourceEmitter(JsDynamoOptimizationLevel.O3).emit(optimized);

const hooks = new JsDynamoDefaultRuntimeHooks();
const engine = new JsWebDynamoEngine(JsDynamoOptimizationLevel.O3);
const compiled = engine.compile(optimized, hooks);
const result = compiled.invoke("add", [20, 22]); // 42
```

## License

Apache-2.0
