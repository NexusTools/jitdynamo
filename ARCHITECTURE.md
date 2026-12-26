# jitdynamo — System Architecture (`ARCHITECTURE.md`)

Language-agnostic multi-tier compiler, 12-pass IR optimizer, Native JIT, direct JVMS bytecode emitter, AOT Java/Kotlin transpilers, polyglot SPI, and 1:1 class-wrapper runtime (`com.nexustools.jitdynamo`). Consumers: `NJS`, `kphp`, standalone apps.

## 1. Module & Target Matrix

| Module | Targets | Responsibility |
| :--- | :--- | :--- |
| `:ir` | Portable (JVM, Android, iOS, Desktop Native, JS, Wasm) | Structural 1:1 IR (`DynamoModule`, `DynamoClassDecl`, `DynamoInterfaceDecl`, `DynamoEnumDecl`, `DynamoNamespaceDecl`, `DynamoExportDecl`, `DynamoReExportDecl`, `DynamoFieldDecl`, `DynamoFunctionDecl`, `DynamoType`, `DynamoConstantPool`, `DynamoFileIrCacheEntry`), `DynamoIrVerifier`, `DynamoLivenessAnalyzer`, `DynamoLinearScanAllocator`, and 12-pass `DynamoOptimizationPipeline` (`DynamoOptimizationLevel.O0`..`O3`, `DynamoPureIntrinsicRegistry`, `DynamoIrOptimizationPass`, `DynamoOptimizationPhase`) |
| `:runtime-spi` | Portable | `DynamoRuntimeHooks`, `DynamoDefaultRuntimeHooks`, `DynamoForeignValue`, `DynamoValueAdapter`, `DynamoShapeObject` + 4-way `DynamoPolymorphicIC`, `DynamoTieringPolicy`, `DynamoExecutionTier`, `DynamoValueCodec`, `DynamoException`, `DynamoCallable`, `DynamoLinearArena` (off-heap on Native, direct `ByteBuffer` on Android), `DynamoNumericKernel` |
| `:interpreter` | Portable | Tier 0 unboxed+boxed register-window VM (`DynamoInterpreter`, `DynamoInterpretedModule`, `DynamoGenerator`) defaulting to `DynamoOptimizationLevel.O3`, IC feedback + call/back-edge hotness counters |
| `:jvm` | JVM (`JvmTarget.JVM_11`) | Direct JVMS v55 `.class` writer (`JvmClassFileWriter`, `JvmConstantPoolBuilder`, `JvmStackMapFrameGenerator`, `JvmMethodCodeEmitter` with native `0xC1 instanceof`), `invokedynamic` 4-way PIC + optional `dexCompatible` lowering (`JvmDynamoBootstrapMethods`), unloadable `DynamoClassLoader` (`AutoCloseable`), `AutoCloseable` `JvmCompiledModule`, `JvmDynamoEngine` (`O3` default, `JvmBytecodeCache`, `evictModule`/`invalidateFile`), optional cached `javac` (`JvmJavaSourceCompiler`) |
| `:native-codegen` | Portable (JVM, Android, iOS, Desktop Native, JS, Wasm) | Pure-Kotlin machine-code assemblers (`X86_64Assembler`, `AArch64Assembler`, `Arm32Assembler`, `X86Assembler`), `NativeArchitecture` (`X86_64`, `AArch64`, `Arm32`, `X86` + Android ABI mapping), `NativeCallingConvention` (Win64/SysV/AAPCS64/Darwin64/AndroidArm64/AndroidArm32/AndroidX86), `NativeFrameLayout`, `NativeClassHierarchyTable`, `NativeModuleCompileContext`, `NativeIrCompiler` (`O3` default), `NativeCompiledUnit` |
| `:native` | Desktop Native ONLY (`mingwX64`, `linuxX64`, `linuxArm64`, `macosArm64`) | Consumes `:native-codegen`; W^X `NativeExecutableMemory` / `NativeCodeSlab` (+ `linuxArm64` `dynamo_icache` cinterop), `NativeRuntimeTrampoline`, `AutoCloseable` `NativeCompiledModule` & `NativeJitEngine` (`evictModule`/`invalidateFile`) |
| `:android-jit` | Android ONLY (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`) | Consumes `:native-codegen`; C11 per-ABI JNI W^X runtime (`jitdynamo_android`, 16 KB page-size compliant), `AndroidJitCapabilityStatus`, zero-copy direct `ByteBuffer` `DynamoLinearArena` integration, `AutoCloseable` `AndroidNativeCompiledModule` & `AndroidNativeJitEngine` (`O3` default, `evictModule`/`invalidateFile`, policy-gated Tier 0 fallback) |
| `:wasm` | Portable (`js`, `wasmJs`, `ios`, `jvm`, `android`, `native`) | `WasmBinaryWriter`, `WasmCfgStructurer`, `WasmIrCompiler` (`O3` default), `WasmModuleArtifact`, `WasmPoolsJsonWriter`, `WasmMathIntrinsics`, `WasmHostTransport`, single-origin `dynamo-wasm://host` `WKWebView` bridge with cooperative `HOST_SYSCALL` suspension and trap-free `$fuel` watchdog (`WkWebViewBootstrapScript` / `WkWebViewWasmAvailability` on `ios`), and `js`/`wasmJs` runtime (`WasmDynamoEngine`, `WasmCompiledModule`, `WasmLinearMemory`, `WasmNumericKernel`) |
| `:bytecode` | Portable (JVM, Android, iOS, Desktop Native, JS, Wasm) | Portable `.dynbc` binary IR codec (`DynamoOpcodeWireTable`, `DynamoBytecodeWriter`, `DynamoBytecodeReader`, `DynamoBytecodeVerifier`), `DynamoIrProfile` versioning, and cross-tier cache serialization (including JVM cache unification) |
| `:plugin` | Portable (JVM, Android, iOS, Desktop Native, JS, Wasm) | Sandboxed `.jdp` plugin container (`HOST_SYSCALL` Mode A named & Mode B zero-copy arena frames), SHA-256 + cryptographic signature verification, deny-by-default `DynamoCapabilityRegistry`, and `DynamoPluginEngine` lifecycle management |
| `:aot-java` | Portable | Compilable Java 11+ source emitter (`JavaSourceEmitter`, `JavaCfgStructurer`, `JavaTypeMapper`, `JavaIdentifierSanitizer`) defaulting to `O3` with `setDynamoHooks`/`setStaticDynamoHooks` |
| `:aot-kotlin` | Portable | Compilable KMP Kotlin source emitter (`KotlinSourceEmitter`, `KotlinCfgStructurer`, `KotlinTypeMapper`, `KotlinIdentifierSanitizer`) defaulting to `O3` with `setDynamoHooks`/`setStaticDynamoHooks` |
| `:aot-js` | Portable (`js`/`wasmJs` runtime) | Compilable JavaScript source emitter (`JsSourceEmitter`) and `DynamoExecutionTier.JS_JIT` fallback engine (`JsDynamoEngine`) defaulting to `O3` |
| `:npm` | `js`, `wasmJs` (`@nexustools/jitdynamo`) | Standalone `@JsExport` npm package (`knodeNpm` with `autoInstallKNodeRuntime = false`) exposing IR builder, `O3` optimizer, verifier, interpreter, `.dynbc` codec, `JsSourceEmitter`, `JsDynamoEngine`, and adaptive `WebDynamoEngine` |
| `:classwrapper` | Portable (`jvmMain` -> `:jvm`, `desktopNativeMain` -> `:native`) | 1:1 Java/Kotlin class wrappers (`JavaClassWrapperGenerator`, `KotlinClassWrapperGenerator`) defaulting to `O3`, `DynamoWrapperMode` (`COMPILED_BACKED` / `STANDALONE_AOT`), `DynamoClassController`, `DynamoInstanceHandle`, `JvmClassWrapperFactory` |
| `:gradle-plugin` | Gradle JVM (`com.nexustools.jitdynamo`) | `JitDynamoGradlePlugin`, `JitDynamoExtension` (`O3` default), `JitDynamoTranspileTask`, `JitDynamoPackagePluginTask`, `JitDynamoFrontendProvider` & `JitDynamoLibraryFrontendProvider` (`ServiceLoader` SPI), `JitDynamoBridgeGenerator`, `JitDynamoJarPackager`, `JitDynamoNativeSharedLibraryCatalog`, `JitDynamoBuildNativeSharedLibsTask` |

---

## 2. Structural 1:1 IR Extensions (`:ir`)

`DynamoModule` preserves full language structure alongside executable CFG/SSA basic blocks:
- **Type & Namespace Hierarchy**: `DynamoClassDecl` (inheritance, interfaces, traits, nested classes, constructors, instance/static methods, instance/static fields, constants, modifiers, visibility, reflection metadata), `DynamoInterfaceDecl` (super-interfaces, methods, properties as `DynamoFieldDecl`, constants), `DynamoEnumDecl` (unit or `backingType`-backed enums with `DynamoEnumEntryDecl`s, methods, static methods), `DynamoNamespaceDecl` (nested namespaces, classes, interfaces, enums, functions, constants, properties as `DynamoFieldDecl`, exports, re-exports).
- **Module Exports & Metadata**: `DynamoExportDecl` (`DynamoExportKind`), `DynamoReExportDecl`, `DynamoReflectionMetadata`, `defaultHooksFactoryFqn`, `sourceLanguage`, `moduleFormat`, and `DynamoSourceSpan` diagnostics.
- **Typed Registers, Fields, & Constant Pools**: `DynamoFieldDecl` models typed fields and property getter/setter hook function IDs (`getterFunctionId`, `setterFunctionId`, `initialValue`, `hasExplicitInitializer`). `DynamoFunctionDecl` carries per-register `DynamoType` tables (`Void`, `Bool`, `I8`, `U8`, `I16`, `I32`, `I64`, `F32`, `F64`, `Str`, `Dynamic`, `Ref`, `GenericRef`, `Union`, `ArrayOf`, `MapOf`, `Tuple`, `Nullable`, `ByRef`, `TypeVar`, `FunctionType`) and a deduplicated `DynamoConstantPool` (`ints`, `doubles`, `strings`, `symbols`, `byteBlobs`, `regexDescriptors`, `formatTemplates`, `precompiledArtifacts`). Module-level shared pools (`compiledRegexPool`, `formatTemplatePool`, `byteBlobs`, `precompiledArtifactPool`) enable once-per-module materialization.
- **Incremental IR Cache Descriptor**: `DynamoFileIrCacheEntry` stores `(canonicalPath, contentHash, mtimeMs, byteLength, stage1IrModule, declaredSymbols, dependencyPaths)` for frontend per-file Stage-1 IR caches.

---

## 3. 12-Pass IR Optimization Pipeline & SPI (`:ir`)

`DynamoOptimizationPipeline` runs up to `8` rounds at `O3` (`4` at `O2`, `2` at `O1`, bypassed at `O0`) and defaults to **`DynamoOptimizationLevel.O3`** across `DynamoInterpreter`, `JvmDynamoEngine`, `NativeIrCompiler`, `NativeJitEngine`, `JavaSourceEmitter`, `KotlinSourceEmitter`, `JavaClassWrapperGenerator`, `KotlinClassWrapperGenerator`, and `JitDynamoExtension`/`JitDynamoTranspileTask`.

### Built-In Passes (per round at `O2`/`O3`)
1. `DynamoEffectAnalyzer` — purity, throw, and side-effect inference over call graphs.
2. `DynamoCfgSimplifierPass` — unreachable block removal, jump threading, block merging, identical-branch folding.
3. `DynamoIpsccpPass` — interprocedural sparse conditional constant propagation.
4. `DynamoConstantPrecomputerPass` — compile-time function evaluation (CTFE) using `DynamoPureIntrinsicRegistry`.
5. `DynamoTypeSpecializerPass` — narrows `Dynamic` registers/ops to unboxed primitives and typed `Ref`s.
6. `DynamoDevirtualizerPass` — lowers monomorphic `CALL_VIRTUAL` / `*_IC` sites to `CALL_DIRECT`.
7. `DynamoFunctionInlinerPass` — call-site inlining (`maxInlineInstructions = 60` / `140` single/hot at `O3`; `35` / `80` at `O2`).
8. `DynamoGvnCsePass` — global value numbering, common subexpression elimination, and algebraic strength reduction.
9. `DynamoLicmPass` — loop-invariant code motion (hoisting pure computations and `LOAD_PRECOMPILED_OBJECT` out of loops).
10. `DynamoEscapeAnalysisPass` — scalar replacement for non-escaping cells, objects, and arrays.
11. `DynamoTailCallOptimizerPass` — self-recursive tail-call elimination into loop back-edges.
12. `DynamoCfgSimplifierPass` + `DynamoModuleDcePass` — final CFG cleanup and whole-module dead-function/code pruning.

*(At `O1`, only CFG simplification, constant precomputation, module DCE, and custom phases run.)*

### Pure Intrinsics & Custom Pass SPI
- **`DynamoPureIntrinsicRegistry` (`DynamoPureIntrinsicEvaluator`)**: Thread-safe, immutable-friendly registry mapping canonical intrinsic names (e.g., `math.*`, `str.*`, `utf8.*`, `bytes.length` built in) to purity flags and compile-time evaluators returning `DynamoConstantEvalResult` (`Value` / `Leave`). Frontends augment it via `registerPureIntrinsic` / `withIntrinsic`.
- **`DynamoIrOptimizationPass` (`DynamoOptimizationPhase`)**: Pluggable module passes invoked at `PRE_SIMPLIFY`, `POST_IPSCCP`, `PRE_INLINE`, `POST_INLINE`, `POST_SPECIALIZE`, `POST_LICM`, and `FINAL_CLEANUP`, ordered deterministically by `(priority, id)` and receiving `DynamoOptimizationPassContext` (known IPSCCP constants, inferred types, call graph metadata).
- **Cross-Tier Wiring**: `JvmDynamoEngine`, `NativeIrCompiler`/`NativeJitEngine`, `JavaSourceEmitter`, and `KotlinSourceEmitter` all accept `(optimizationLevel, intrinsicRegistry, customPasses)` with `DynamoOptimizationLevel.O3` as default; `DynamoInterpreter` accepts `optimizationLevel = DynamoOptimizationLevel.O3`.

---

## 4. Zero-Copy Polyglot SPI (`:runtime-spi`)

- **`DynamoForeignValue`**: Implemented by guest runtime values (such as NJS `BaseObject` bridges or KPHP `PhpValue`) with a `foreignLanguageTag` and typed zero-copy accessors (`unwrapPrimitiveOrNull`, `asForeignBool`, `asForeignLong`, `asForeignDouble`, `asForeignString`, `asForeignBytes`, `asForeignList`, `asForeignMap`, `asForeignShapeObject`, `asForeignCallable`).
- **`DynamoValueAdapter`**: Recursively unwraps `DynamoForeignValue` (depth-bounded) into host Kotlin primitives, `ByteArray`, `List<Any?>`, `Map<String, Any?>`, `DynamoShapeObject`, or `DynamoCallable` without eager serialization.

---

## 5. Execution Backends & Class Wrappers

1. **Tier 0 (`:interpreter`)**: Cold execution on `LongArray`/`DoubleArray`/`Array<Any?>` register windows in `DynamoInterpreter`; populates `DynamoPolymorphicIC` (4-entry shape slots); triggers Tier 1 promotion on threshold (`32` calls / `512` back-edges, or `0` eager).
2. **Tier 1 JVM (`:jvm`)**:
   - `JvmDynamoEngine` optimizes at `O3` (with SHA-256 `JvmBytecodeCache`) and emits JVMS v55 `.class` bytes directly via `JvmClassFileWriter` + `JvmMethodCodeEmitter` (`StackMapTable`, `LineNumberTable`, unboxed primitives) without `javac`.
   - Emits native JVM `0xC1 instanceof` (`emitInstanceof`) when `DYN_INSTANCEOF` / type checks resolve to a known JVM class/interface, and `invokedynamic` `MutableCallSite` 4-way `guardWithTest` PIC (`JvmDynamoBootstrapMethods`) for dynamic ops (or static helpers when `dexCompatible = true`).
   - **Unloadability & Eviction**: Every compiled module runs inside an isolated, `AutoCloseable` `DynamoClassLoader` owned by an `AutoCloseable` `JvmCompiledModule`. Calling `JvmCompiledModule.close()`, `JvmDynamoEngine.evictModule(key)`, or `JvmDynamoEngine.invalidateFile(path)` clears class maps, module contexts, and `JvmHooksContext` registrations so unloaded classes can be GC'd.
3. **Tier 1 Native (`:native-codegen` + `:native` + `:android-jit`)**:
   - `:native-codegen` lowers `DynamoModule` via `DynamoLivenessAnalyzer` + `DynamoLinearScanAllocator` into `x86_64` (`X86_64Assembler`), `AArch64` (`AArch64Assembler`), `Arm32` (`Arm32Assembler`), or `x86` (`X86Assembler`) machine code using `NativeCallingConvention` and `NativeClassHierarchyTable`.
   - `:native` (Desktop Native) allocates OS W^X `NativeExecutableMemory` / `NativeCodeSlab` pages, tracks `NativeCompiledModule` (`AutoCloseable`), pins the context register (`R12`/`X19`) for `NativeExecutionContext`, and dispatches dynamic ops/exceptions through `staticCFunction` `NativeRuntimeTrampoline`s.
   - `:android-jit` (Android) probes `AndroidJitCapabilityStatus` (`AVAILABLE`, `UNAVAILABLE_UNSUPPORTED_ABI`, `UNAVAILABLE_WX_EXECMEM_DENIED`, `UNAVAILABLE_JNI_NOT_LOADED`), compiles at `O3` for the active Android ABI (`arm64-v8a` -> `AndroidArm64Abi`, `armeabi-v7a` -> `AndroidArm32Abi`, `x86_64` -> `SysVAmd64Abi`, `x86` -> `AndroidX86Abi`), seals code via strict `mmap(RW)` -> `mprotect(RX)` + icache flush in C11 per-ABI JNI bridges (`libjitdynamo_android.so`), passes zero-copy direct `ByteBuffer` `DynamoLinearArena` addresses via `GetDirectBufferAddress`, and drains active calls deterministically on `evictModule` / `invalidateFile` / `close()`.
   - **W^X Lifecycle**: `NativeCompiledModule.close()`, `NativeExecutableMemory.close()`, and `AndroidNativeCompiledModule.close()` drain in-flight calls via lock/condvar guards before releasing OS executable pages (`VirtualFree` / `munmap`), and `NativeJitEngine` / `AndroidNativeJitEngine` `evictModule(key)` / `invalidateFile(path)` deterministically reclaim superseded modules.
4. **Tier 1 Wasm (`:wasm`)**:
   - `WasmIrCompiler` lowers `DynamoModule` at `O3` via `WasmCfgStructurer` and `WasmBinaryWriter` into standalone `.wasm` module artifacts (`WasmModuleArtifact`), backed by `WasmDynamoEngine` / `WasmCompiledModule` / `WasmLinearMemory` / `WasmNumericKernel` on `js`/`wasmJs` and `WkWebViewBootstrapScript` / `WkWebViewWasmAvailability` on iOS (`WKWebView`).
5. **AOT Source Emitters & JS Fallback (`:aot-java`, `:aot-kotlin`, `:aot-js`, `:npm`)**:
   - `JavaSourceEmitter`, `KotlinSourceEmitter`, and `JsSourceEmitter` default to `O3`, reconstruct structured control flow, and emit full classes/interfaces/enums/namespaces/generators/`suspend` methods.
   - `JsDynamoEngine` provides `DynamoExecutionTier.JS_JIT` execution for environments where WebAssembly is disabled or unavailable, and `:npm` packages `@nexustools/jitdynamo` with `autoInstallKNodeRuntime = false`.
6. **1:1 Class Wrappers (`:classwrapper`)**:
   - `JavaClassWrapperGenerator` and `KotlinClassWrapperGenerator` default to `O3` and emit either:
     - **`DynamoWrapperMode.COMPILED_BACKED`**: 1:1 Kotlin/Java facade classes backed by `DynamoClassController` and `<Lib>Runtime` for live JVM/Native/Interpreter execution, tier switching, and hot-reload.
     - **`DynamoWrapperMode.STANDALONE_AOT`**: Pure self-contained Kotlin/Java classes targeting consumer runtimes directly (including Android/iOS).
7. **Gradle Plugin & Packaging (`:gradle-plugin`)**:
   - `JitDynamoGradlePlugin` configures `jitdynamo { ... }` (`JitDynamoExtension`, `O3` default) and `JitDynamoTranspileTask`, discovering both per-file **`JitDynamoFrontendProvider`** and whole-library/package-graph **`JitDynamoLibraryFrontendProvider`** (e.g., `NjsNpmFrontendProvider`, `KphpComposerFrontendProvider`) via `ServiceLoader`.
   - `JitDynamoBuildNativeSharedLibsTask` builds `jitdynamo.dll`/`libjitdynamo.so`/`libjitdynamo.dylib` via Stage A/B Konan `dynamic_cache` compilation; JVM and mobile/web targets bundle portable modules into a single JAR/APK/framework/bundle.

---

## 6. Portable Bytecode Format (`.dynbc`, `:bytecode`)

- **Wire Encoding & Stability**: `DynamoOpcodeWireTable` maps IR opcodes to a stable, versioned binary wire table so `.dynbc` artifacts remain portable across JVM, Android, iOS, Desktop Native, JS, and Wasm targets.
- **Serialization & Verification**: `DynamoBytecodeWriter` and `DynamoBytecodeReader` serialize/deserialize `DynamoModule` declarations, constant pools, typed register tables, and CFG basic blocks; `DynamoBytecodeVerifier` validates structural integrity, opcode/operand bounds, and version headers before execution or compilation.
- **IR Profiles & JVM Cache Unification**: `DynamoIrProfile` identifies the IR schema and feature profile embedded in each `.dynbc` container. `JvmBytecodeCache` unifies cache storage around `.dynbc` envelopes so compiled JVM `.class` artifacts and portable IR share consistent hashing, invalidation, and reload semantics.

---

## 7. Sandboxed Plugin Container & Capability Membrane (`.jdp`, `:plugin`)

- **Container Packaging**: `JitDynamoPackagePluginTask` (`:gradle-plugin`) packages compiled modules, manifests, metadata, and optional signature material into `.jdp` plugin containers consumable across host platforms via `DynamoPluginEngine`.
- **Integrity & Deny-by-Default Security**: Loading a `.jdp` archive verifies SHA-256 content digests and cryptographic signatures before instantiation. Host capabilities are gated by a deny-by-default `DynamoCapabilityRegistry`—plugins receive only explicitly granted capabilities.
- **`HOST_SYSCALL` Membrane**: Guest-to-host calls cross a strict syscall boundary supporting **Mode A (named)** symbolic dispatch and **Mode B (zero-copy arena)** framed calls backed by `DynamoLinearArena` to avoid unnecessary buffer copying.

---

## 8. iOS `WKWebView` Cooperative Wasm Bridge (`:wasm`)

- **Single-Origin Hosting**: On iOS, plugins execute inside a dedicated `WKWebView` served from the single-origin `dynamo-wasm://host` custom URL scheme, isolating module assets and eliminating cross-origin restrictions.
- **Full Intra-Plugin JS Runtime & Async Dispatch**: `WkWebViewBootstrapScript` installs a self-contained intra-plugin JavaScript runtime with serialized constant pools emitted by `WasmPoolsJsonWriter` and exposes `invokeExportAsync` for promise-based host-to-guest invocation.
- **Cooperative Suspension & `$fuel` Watchdog**: To keep the WebView thread responsive without blocking OS threads, Wasm lowering supports cooperative block splitting/spilling across `HOST_SYSCALL` suspension points and a trap-free `$fuel` watchdog that yields control deterministically when the execution budget expires.

---

## 9. Unified `knode:jest` Testing (`lib/knode`)

- `lib/knode` (`jitdynamo-knode-jest-gradle-plugin`) is wired solely for testing while core modules retain zero `knode`/`GenericUI` runtime dependencies.
- Author `@JestSuite` + `jestSuite(...)` suites in `src/commonJest/kotlin`, `src/<target>Jest/kotlin`, or `src/jest/kotlin` (zero JUnit/`kotlin.test`, enforced by `verifyKNodeJestOnlyTests`); run `jest(Platform)(Arch)?` and `jestCoverageReport -PkjestCoverage=true` with `-Xverify:all`, `allowInterpreterFallback = false`, and `nativeExecutions > 0`.
