# IR, Optimization Pipeline, & Backends (`jitdynamo`)

Detailed reference for `:ir`, `:interpreter`, `:jvm`, `:native`, `:aot-java`, `:aot-kotlin`, and `:classwrapper`.

---

## 1. Instruction Set (`DynamoOpcode`)

`DynamoOpcode` defines typed unboxed instructions alongside dynamic runtime-hooked opcodes:

| Category | Representative Opcodes |
| :--- | :--- |
| **Constants & Pools** | `NOP`, `MOVE`, `CONST_I32`, `CONST_I64`, `CONST_F64`, `CONST_BOOL`, `CONST_STR`, `CONST_BYTES`, `CONST_NULL`, `LOAD_PARAM`, `LOAD_THIS`, `LOAD_PRECOMPILED_REGEX`, `LOAD_FORMAT_TEMPLATE`, `LOAD_PRECOMPILED_OBJECT` |
| **Unboxed Arithmetic & Conversions** | `ADD_I64`, `SUB_I64`, `MUL_I64`, `DIV_I64`, `REM_I64`, `NEG_I64`, `AND_I64`, `OR_I64`, `XOR_I64`, `SHL_I64`, `SHR_I64`, `USHR_I64`, `CMP_I64`, `ADD_F64`, `SUB_F64`, `MUL_F64`, `DIV_F64`, `REM_F64`, `NEG_F64`, `CMP_F64`, `CONV_I64_F64`, `CONV_F64_I64`, `CONV_I32_I64`, `CONV_I64_I32`, `BOX`, `UNBOX` |
| **Dynamic Operators & Type Checks** | `DYN_ADD`..`DYN_SPACESHIP`, `DYN_STR_CONCAT` (`STR_CONCAT_N`), `DYN_NEG`, `DYN_POS`, `DYN_BIT_NOT`, `DYN_NOT`, `DYN_TO_BOOL`, `DYN_TYPEOF`, `DYN_INSTANCEOF`, `DYN_CAST` |
| **Objects, Arrays, & IC** | `NEW_OBJECT`, `NEW_ARRAY`, `NEW_INSTANCE`, `CONSTRUCT`, `GET_FIELD`, `SET_FIELD`, `GET_PROP_IC`, `SET_PROP_IC`, `GET_INDEX`, `SET_INDEX`, `DELETE_PROP`, `DELETE_INDEX`, `GET_STATIC`, `SET_STATIC` |
| **Calls & Closures / Cells** | `CALL_DIRECT`, `CALL_VIRTUAL`, `CALL_METHOD_IC`, `CALL_DYNAMIC`, `MAKE_CLOSURE`, `ALLOC_CELL`, `LOAD_CELL`, `STORE_CELL`, `LOAD_ENV`, `STORE_ENV`, `DEFINE_ENV` |
| **Control Flow & Async** | `JUMP`, `BRANCH_IF_TRUE`, `BRANCH_IF_FALSE`, `GUARD_TYPE`, `SWITCH_TABLE`, `RETURN`, `RETURN_VOID`, `THROW`, `CATCH_EXCEPTION`, `YIELD`, `AWAIT` |

Pure instructions (`DynamoOpcode.isPure()`) are safe for compile-time constant folding, GVN/CSE, and LICM hoisting.

---

## 2. 12-Pass Optimization Pipeline (`DynamoOptimizationPipeline`)

Default optimization level across all execution and AOT tiers is **`DynamoOptimizationLevel.O3`**.

| Level | Max Fixed-Point Rounds | Active Built-In Passes |
| :--- | :--- | :--- |
| `O0` | `0` (bypassed) | None |
| `O1` | `2` | `DynamoCfgSimplifierPass`, `DynamoConstantPrecomputerPass`, `DynamoModuleDcePass`, custom phases |
| `O2` | `4` | All 12 built-in passes (`maxInlineInstructions = 35 / 80`) |
| `O3` | `8` | All 12 built-in passes (`maxInlineInstructions = 60 / 140` single/hot) |

### Pass Ordering & Pluggable SPI
1. `DynamoEffectAnalyzer`
2. `DynamoCfgSimplifierPass`
3. `DynamoIpsccpPass`
4. `DynamoConstantPrecomputerPass`
5. `DynamoTypeSpecializerPass`
6. `DynamoDevirtualizerPass`
7. `DynamoFunctionInlinerPass`
8. `DynamoGvnCsePass`
9. `DynamoLicmPass`
10. `DynamoEscapeAnalysisPass`
11. `DynamoTailCallOptimizerPass`
12. `DynamoCfgSimplifierPass` + `DynamoModuleDcePass`

External frontends and extensions attach:
- **`DynamoPureIntrinsicRegistry`** (`DynamoPureIntrinsicEvaluator` returning `DynamoConstantEvalResult`) to fold domain-specific pure functions at compile time (e.g. `math.*`, `str.*`, `utf8.*`, `bytes.length` built-in plus extension evaluators like `PCRE`, `JSON`, `Hash`).
- **`DynamoIrOptimizationPass`** registered at any `DynamoOptimizationPhase` (`PRE_SIMPLIFY`, `POST_IPSCCP`, `PRE_INLINE`, `POST_INLINE`, `POST_SPECIALIZE`, `POST_LICM`, `FINAL_CLEANUP`) sorted deterministically by `(priority, id)`.

---

## 3. Execution & Compilation Backends

### `:interpreter` (Tier 0 Portable VM)
- `DynamoInterpreter` + `DynamoInterpretedModule` execute unboxed primitive and boxed reference register windows without codegen latency.
- Supports ES/PHP generators (`DynamoGenerator`, `DynamoGeneratorStep`) and populates 4-slot `DynamoPolymorphicIC` entries during warm-up.

### `:jvm` (Tier 1 Direct JVMS v55 Bytecode)
- **`JvmDynamoEngine`** (`O3` default) hashes IR modules via `JvmBytecodeCache` (SHA-256) and invokes **`JvmClassFileWriter`**, **`JvmConstantPoolBuilder`**, **`JvmMethodCodeEmitter`**, and **`JvmStackMapFrameGenerator`** to produce JVMS v55 classfiles directly—never shelling out to `javac` unless explicitly using `JvmJavaSourceCompiler`.
- Emits native `0xC1 instanceof` for resolved `DYN_INSTANCEOF` targets.
- Supports `invokedynamic` `MutableCallSite` 4-way `guardWithTest` polymorphic inline caches via **`JvmDynamoBootstrapMethods`**, with an optional **`dexCompatible`** lowering flag targeting Android Dalvik/ART environments without `invokedynamic`.
- Returns `AutoCloseable` **`JvmCompiledModule`** handles backed by unloadable **`DynamoClassLoader`** instances.

### `:native` (Tier 1 Desktop Native JIT)
- Supported exclusively on desktop native Kotlin targets: `mingwX64`, `linuxX64`, `linuxArm64`, `macosX64`, and `macosArm64`.
- **`NativeIrCompiler`** (`O3` default) runs `DynamoLivenessAnalyzer` and `DynamoLinearScanAllocator` (`:ir`) before emitting machine code with **`X86_64Assembler`** or **`AArch64Assembler`**.
- Respects target ABI rules via **`NativeCallingConvention`** (Win64, System V AMD64, AAPCS64, Darwin ARM64) and maintains `NativeClassHierarchyTable` for fast subtype/instanceof checks and `NativeRuntimeTrampoline` (`staticCFunction`) slow-path bridges.
- **`NativeJitEngine`** allocates OS W^X pages (`NativeExecutableMemory`), pins the execution context register (`R12` on `x86_64`, `X19` on `AArch64`), flushes instruction caches on ARM64 Linux (`dynamo_icache` cinterop), and provides safe refcount-drained `evictModule` / `invalidateFile`.

### `:aot-java` & `:aot-kotlin` (Readable Source AOT)
- **`JavaSourceEmitter`** and **`KotlinSourceEmitter`** reconstruct structured `if`/`else`/`while`/`for`/`try`/`catch`/`switch` control flow via **`JavaCfgStructurer`** and **`KotlinCfgStructurer`**.
- Map IR types (`JavaTypeMapper` / `KotlinTypeMapper`) and sanitize identifiers (`JavaIdentifierSanitizer` / `KotlinIdentifierSanitizer`).
- Emit full classes, interfaces, enums, namespaces, generators, and `suspend` functions, automatically generating `setDynamoHooks` / `setStaticDynamoHooks` (with `__DEFAULT_DYNAMO_HOOKS` fallback when `defaultHooksFactoryFqn` is present).

### `:classwrapper` (1:1 Facade Generators)
- **`KotlinClassWrapperGenerator`** and **`JavaClassWrapperGenerator`** (`O3` default) emit 1:1 strongly typed Kotlin/Java classes over compiled `DynamoModule` declarations.
- Two modes via **`DynamoWrapperMode`**:
  - **`COMPILED_BACKED`**: Delegates to `DynamoClassController`, `DynamoInstanceHandle`, and `DynamoBackendBridge` (or `JvmClassWrapperFactory`) so strongly typed Kotlin/Java code calls live JVM/Native/Interpreter modules with tier switching and hot-reload.
  - **`STANDALONE_AOT`**: Emits self-contained Kotlin/Java classes directly via `:aot-kotlin` / `:aot-java` with zero JIT/controller runtime overhead (ideal for Android, iOS, Wasm, and JS targets).
