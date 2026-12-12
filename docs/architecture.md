# Architecture Overview (`jitdynamo`)

> *Human developer architecture guide complementing the concise root [`ARCHITECTURE.md`](../ARCHITECTURE.md) specification (built on Kotlin `2.5.0`, Gradle `9.9.3`, AGP `9.5.3`, and JaCoCo `0.8.16` under `D:\Projects\jitdynamo`).*

This document describes the core architectural layers of `jitdynamo` across IR representation, optimization, runtime SPI, memory/classloader lifecycle, and target backends.

---

## 1. Execution Model & Tiering

`jitdynamo` separates **language-specific frontends** from **language-agnostic optimization and execution**:

1. **Frontend Lowering**: Frontends (such as `NJS` for JS/TS and `kphp` for PHP 8.5, or custom providers via `JitDynamoFrontendProvider` / `JitDynamoLibraryFrontendProvider`) lower parsed ASTs directly into a `DynamoModule`.
2. **Whole-Module IR Verification & Optimization (`:ir`)**:
   - `DynamoIrVerifier` validates CFG reachability, terminator invariants (`DynamoOpcode.isTerminator()`), register types, and module integrity.
   - `DynamoOptimizationPipeline` transforms the module according to `DynamoOptimizationLevel` (`O0`, `O1`, `O2`, `O3`, defaulting to **`O3`**).
3. **Multi-Tier Execution**:
   - **Tier 0 (`:interpreter`)**: `DynamoInterpreter` executes register-window bytecode (`LongArray`, `DoubleArray`, `Array<Any?>`) immediately on cold code while collecting polymorphic inline cache (`DynamoPolymorphicIC`) shape feedback and invocation/back-edge counts.
   - **Tier 1 Promotion (`DynamoTieringPolicy`)**: Controlled by `DynamoExecutionTier`, hot functions promote after `32` calls or `512` loop back-edges (or eagerly at `0`) into either:
     - **`:jvm`** (`JvmDynamoEngine`): In-memory JVMS v55 `.class` generation loaded into an isolated, unloadable `DynamoClassLoader`.
     - **`:native`** (`NativeJitEngine`): Native `x86_64` or `AArch64` machine code mapped into W^X `NativeExecutableMemory` on desktop native targets.
   - **Ahead-of-Time Source & Wrappers (`:aot-java`, `:aot-kotlin`, `:classwrapper`)**: Emits readable, structured Java 11+ or KMP Kotlin sources and 1:1 strongly typed class wrappers (`DynamoWrapperMode.COMPILED_BACKED` or `DynamoWrapperMode.STANDALONE_AOT`).

---

## 2. Structural 1:1 IR Design (`:ir`)

Unlike low-level bytecode IRs that erase object-model declarations, `DynamoModule` preserves both **top-level structural declarations** and **SSA/CFG instruction bodies**:

- **Declarations**: `DynamoClassDecl` (inheritance, interfaces, traits, constructors, instance/static fields and methods, visibility, modifiers, reflection metadata), `DynamoInterfaceDecl`, `DynamoEnumDecl` (unit or `backingType`-backed enums with `DynamoEnumEntryDecl`s), `DynamoNamespaceDecl`, `DynamoExportDecl` (`DynamoExportKind`), and `DynamoReExportDecl`.
- **Type System (`DynamoType`)**: Unboxed primitives (`Void`, `Bool`, `I8`, `U8`, `I16`, `I32`, `I64`, `F32`, `F64`), strings (`Str`), boxed dynamic (`Dynamic`), typed references (`Ref`, `GenericRef`), containers (`ArrayOf`, `MapOf`, `Tuple`, `Union`, `Nullable`, `ByRef`), type variables (`TypeVar`), and first-class function types (`FunctionType`).
- **Shared Constant & Precompiled Pools**:
  - Per-function `DynamoConstantPool` deduplicates integer, double, string, symbol, byte-blob, regex (`DynamoRegexDescriptor`), format-template (`DynamoFormatTemplateDescriptor`), and precompiled artifact (`DynamoPrecompiledArtifactDescriptor`) entries.
  - Module-wide pools (`compiledRegexPool`, `formatTemplatePool`, `byteBlobs`, `precompiledArtifactPool`) let backends materialize immutable regexes, format plans, or extension artifacts once per module load (`LOAD_PRECOMPILED_REGEX`, `LOAD_FORMAT_TEMPLATE`, `LOAD_PRECOMPILED_OBJECT`).
- **Incremental Stage-1 Cache Descriptor**: `DynamoFileIrCacheEntry` records `(canonicalPath, contentHash, mtimeMs, byteLength, stage1IrModule, declaredSymbols, dependencyPaths)` for frontend incremental file caching.

---

## 3. Zero-Copy Polyglot SPI (`:runtime-spi`)

Guest runtimes integrate without wrapping every scalar or collection at FFI boundaries:

- **`DynamoRuntimeHooks` / `DynamoDefaultRuntimeHooks`**: Provides dynamic operator dispatch, property/index access helpers, exception unwinding, object/array allocation, and host call bridging.
- **`DynamoForeignValue` & `DynamoValueAdapter`**: Language objects (`NJS` `BaseObject`, `kphp` `PhpValue`) implement `DynamoForeignValue` with a `foreignLanguageTag` (`"js"`, `"php"`, etc.) and direct typed extractors (`unwrapPrimitiveOrNull`, `asForeignBool`, `asForeignLong`, `asForeignDouble`, `asForeignString`, `asForeignBytes`, `asForeignList`, `asForeignMap`, `asForeignShapeObject`, `asForeignCallable`). `DynamoValueAdapter` performs depth-bounded recursive unwrapping into host Kotlin types.
- **`DynamoShapeObject` & `DynamoPolymorphicIC`**: Enables 4-way shape-guarded property/method inline caching across interpreter, JVM `invokedynamic`, and native JIT trampolines.

---

## 4. Lifecycle, Eviction, & Memory Reclamation

Both Tier 1 JIT engines guarantee deterministic reclamation for hot-reload, dynamic `eval`, and long-lived server processes:

| Engine | Compiled Unit | Isolation Mechanism | Reclamation APIs |
| :--- | :--- | :--- | :--- |
| `JvmDynamoEngine` (`:jvm`) | `JvmCompiledModule` (`AutoCloseable`) | Dedicated `DynamoClassLoader` (`AutoCloseable`) per module + scoped `JvmHooksContext` | `module.close()`, `evictModule(key)`, `invalidateFile(path)` |
| `NativeJitEngine` (`:native`) | `NativeCompiledModule` (`AutoCloseable`) | Refcount-guarded W^X `NativeExecutableMemory` (`VirtualFree` on Windows / `munmap` on POSIX) | `module.close()`, `evictModule(key)`, `invalidateFile(path)` |

Closing or evicting a native module waits atomically for active call refcounts to reach zero before unmapping executable pages, while closing/evicting a JVM module drops all `DynamoClassLoader` and `JvmHooksContext` references so unloaded classes become eligible for GC.

---

## 5. Build & Unified `knode:jest` Testing

`jitdynamo` builds with Kotlin `2.5.0`, Gradle `9.9.3`, and AGP `9.5.3`, linking `lib/knode` (`D:\Projects\knode`) via `includeBuild(realBuildDir(...))` solely for test execution (`src/commonJest/kotlin`, `src/<target>Jest/kotlin`, `src/jest/kotlin`). Verify via `jest(Platform)(Arch)?`, `verifyKNodeJestOnlyTests`, and `jestCoverageReport` / `jestCoverageReportMerged -PkjestCoverage=true` (JaCoCo `0.8.16`).
