# jitdynamo — System Architecture (`ARCHITECTURE.md`)

Language-agnostic multi-tier compiler, 12-pass IR optimizer, Native JIT, direct JVMS bytecode emitter, AOT Java/Kotlin transpilers, polyglot SPI, and 1:1 class-wrapper runtime (`com.nexustools.jitdynamo`). Consumers: `NJS`, `kphp`, standalone apps.

## 1. Module & Target Matrix

| Module | Targets | Responsibility |
| :--- | :--- | :--- |
| `:ir` | Portable (JVM, Android, iOS, Desktop Native, JS, Wasm) | Structural 1:1 IR (`DynamoModule`, `DynamoClassDecl`, `DynamoInterfaceDecl`, `DynamoEnumDecl`, `DynamoNamespaceDecl`, `DynamoExportDecl`, `DynamoReExportDecl`, `DynamoFieldDecl`, `DynamoFunctionDecl`, `DynamoType`, `DynamoConstantPool`, `DynamoFileIrCacheEntry`), `DynamoIrVerifier`, `DynamoLivenessAnalyzer`, `DynamoLinearScanAllocator`, and 12-pass `DynamoOptimizationPipeline` (`DynamoOptimizationLevel.O0`..`O3`, `DynamoPureIntrinsicRegistry`, `DynamoIrOptimizationPass`, `DynamoOptimizationPhase`) |
| `:runtime-spi` | Portable | `DynamoRuntimeHooks`, `DynamoDefaultRuntimeHooks`, `DynamoForeignValue`, `DynamoValueAdapter`, `DynamoShapeObject` + 4-way `DynamoPolymorphicIC`, `DynamoTieringPolicy`, `DynamoExecutionTier`, `DynamoValueCodec`, `DynamoException`, `DynamoCallable` |
| `:interpreter` | Portable | Tier 0 unboxed+boxed register-window VM (`DynamoInterpreter`, `DynamoInterpretedModule`, `DynamoGenerator`) defaulting to `DynamoOptimizationLevel.O3`, IC feedback + call/back-edge hotness counters |
| `:jvm` | JVM (`JvmTarget.JVM_11`) | Direct JVMS v55 `.class` writer (`JvmClassFileWriter`, `JvmConstantPoolBuilder`, `JvmStackMapFrameGenerator`, `JvmMethodCodeEmitter` with native `0xC1 instanceof`), `invokedynamic` 4-way PIC + optional `dexCompatible` lowering (`JvmDynamoBootstrapMethods`), unloadable `DynamoClassLoader` (`AutoCloseable`), `AutoCloseable` `JvmCompiledModule`, `JvmDynamoEngine` (`O3` default, `JvmBytecodeCache`, `evictModule`/`invalidateFile`), optional cached `javac` (`JvmJavaSourceCompiler`) |
| `:native` | Desktop Native ONLY (`mingwX64`, `linuxX64`, `linuxArm64`, `macosArm64`, `macosX64`) | `X86_64Assembler`, `AArch64Assembler`, `NativeCallingConvention` (Win64/SysV/AAPCS64/Darwin64), W^X `NativeExecutableMemory` (+ `linuxArm64` `dynamo_icache` cinterop), `NativeClassHierarchyTable`, `NativeRuntimeTrampoline`, `NativeIrCompiler` (`O3` default), `AutoCloseable` `NativeCompiledModule` & `NativeJitEngine` (`evictModule`/`invalidateFile`) |
| `:aot-java` | Portable | Compilable Java 11+ source emitter (`JavaSourceEmitter`, `JavaCfgStructurer`, `JavaTypeMapper`, `JavaIdentifierSanitizer`) defaulting to `O3` with `setDynamoHooks`/`setStaticDynamoHooks` |
| `:aot-kotlin` | Portable | Compilable KMP Kotlin source emitter (`KotlinSourceEmitter`, `KotlinCfgStructurer`, `KotlinTypeMapper`, `KotlinIdentifierSanitizer`) defaulting to `O3` with `setDynamoHooks`/`setStaticDynamoHooks` |
| `:classwrapper` | Portable (`jvmMain` -> `:jvm`, `desktopNativeMain` -> `:native`) | 1:1 Java/Kotlin class wrappers (`JavaClassWrapperGenerator`, `KotlinClassWrapperGenerator`) defaulting to `O3`, `DynamoWrapperMode` (`COMPILED_BACKED` / `STANDALONE_AOT`), `DynamoClassController`, `DynamoInstanceHandle`, `JvmClassWrapperFactory` |
| `:gradle-plugin` | Gradle JVM (`com.nexustools.jitdynamo`) | `JitDynamoGradlePlugin`, `JitDynamoExtension` (`O3` default), `JitDynamoTranspileTask`, `JitDynamoFrontendProvider` & `JitDynamoLibraryFrontendProvider` (`ServiceLoader` SPI), `JitDynamoBridgeGenerator`, `JitDynamoJarPackager`, `JitDynamoNativeSharedLibraryCatalog`, `JitDynamoBuildNativeSharedLibsTask` |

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
3. **Tier 1 Native (`:native`)**:
   - `NativeIrCompiler` lowers `DynamoModule` via `DynamoLivenessAnalyzer` + `DynamoLinearScanAllocator` into `x86_64` (`X86_64Assembler`) or `AArch64` (`AArch64Assembler`) machine code using `NativeCallingConvention` and `NativeClassHierarchyTable`.
   - `NativeJitEngine` allocates OS W^X `NativeExecutableMemory` pages, tracks `NativeCompiledModule` (`AutoCloseable`), pins the context register (`R12`/`X19`) for `NativeExecutionContext`, and dispatches dynamic ops/exceptions through `staticCFunction` `NativeRuntimeTrampoline`s.
   - **W^X Lifecycle**: `NativeCompiledModule.close()` and `NativeExecutableMemory.close()` atomically drain in-flight calls via refcount guards before releasing OS executable pages (`VirtualFree` / `munmap`), and `NativeJitEngine.evictModule(key)` / `invalidateFile(path)` deterministically reclaim superseded modules.
4. **AOT Source Emitters (`:aot-java`, `:aot-kotlin`)**:
   - `JavaSourceEmitter` and `KotlinSourceEmitter` default to `O3`, reconstruct structured control flow (`JavaCfgStructurer` / `KotlinCfgStructurer`), emit full classes/interfaces/enums/namespaces/generators/`suspend` methods, and generate `setDynamoHooks` / `setStaticDynamoHooks` (with `__DEFAULT_DYNAMO_HOOKS` fallback) on emitted classes requiring `DynamoRuntimeHooks`.
5. **1:1 Class Wrappers (`:classwrapper`)**:
   - `JavaClassWrapperGenerator` and `KotlinClassWrapperGenerator` default to `O3` and emit either:
     - **`DynamoWrapperMode.COMPILED_BACKED`**: 1:1 Kotlin/Java facade classes backed by `DynamoClassController` and `<Lib>Runtime` for live JVM/Native/Interpreter execution, tier switching, and hot-reload.
     - **`DynamoWrapperMode.STANDALONE_AOT`**: Pure self-contained Kotlin/Java classes targeting consumer runtimes directly (including Android/iOS).
6. **Gradle Plugin & Packaging (`:gradle-plugin`)**:
   - `JitDynamoGradlePlugin` configures `jitdynamo { ... }` (`JitDynamoExtension`, `O3` default) and `JitDynamoTranspileTask`, discovering both per-file **`JitDynamoFrontendProvider`** and whole-library/package-graph **`JitDynamoLibraryFrontendProvider`** (e.g., `NjsNpmFrontendProvider`, `KphpComposerFrontendProvider`) via `ServiceLoader`.
   - `JitDynamoBuildNativeSharedLibsTask` builds `jitdynamo.dll`/`libjitdynamo.so`/`libjitdynamo.dylib` via Stage A/B Konan `dynamic_cache` compilation; JVM and mobile/web targets bundle portable modules into a single JAR/APK/framework/bundle.

---

## 6. Unified `knode:jest` Testing (`lib/knode`)

- `lib/knode` (`jitdynamo-knode-jest-gradle-plugin`) is wired solely for testing while core modules retain zero `knode`/`GenericUI` runtime dependencies.
- Author `@JestSuite` + `jestSuite(...)` suites in `src/commonJest/kotlin`, `src/<target>Jest/kotlin`, or `src/jest/kotlin` (zero JUnit/`kotlin.test`, enforced by `verifyKNodeJestOnlyTests`); run `jest(Platform)(Arch)?` and `jestCoverageReport -PkjestCoverage=true` with `-Xverify:all`, `allowInterpreterFallback = false`, and `nativeExecutions > 0`.
