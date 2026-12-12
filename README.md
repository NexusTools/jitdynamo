# jitdynamo

**jitdynamo** (`com.nexustools.jitdynamo`) is a Kotlin Multiplatform language-agnostic multi-tier compiler, 12-pass IR optimizer, Native JIT, direct JVMS v55 `.class` bytecode emitter, AOT Java/Kotlin transpiler, zero-copy polyglot SPI, and 1:1 class-wrapper code generator.

It powers both dynamic runtime execution and ahead-of-time (AOT) compilation for frontends such as **NJS** (JavaScript / TypeScript) and **kphp** (PHP 8.5), as well as standalone JVM, Android, iOS, Desktop Native, and Web applications.

---

## Documentation Index

- [Architecture Overview (`ARCHITECTURE.md`)](ARCHITECTURE.md)
- [Detailed System Architecture (`docs/architecture.md`)](docs/architecture.md)
- [Structural IR, Opcodes, Optimization Passes & Backends (`docs/ir-and-backends.md`)](docs/ir-and-backends.md)
- [Gradle Plugin, Frontend SPI & Tier 0 `klib` Native Packaging (`docs/gradle-plugin-and-packaging.md`)](docs/gradle-plugin-and-packaging.md)

---

## Architecture Pipeline

```mermaid
flowchart LR
    FE["Frontend (NJS, kphp, Custom SPI)"] --> IR["Structural + SSA/CFG IR (:ir)"]
    IR --> OPT["12-Pass Optimizer O0..O3 (:ir)"]
    OPT --> T0["Tier 0 Register VM (:interpreter)"]
    OPT --> T1J["Tier 1 Direct JVMS v55 (.class) (:jvm)"]
    OPT --> T1N["Tier 1 x86_64 / AArch64 W^X JIT (:native)"]
    OPT --> AOTJ["AOT Java 11+ Emitter (:aot-java)"]
    OPT --> AOTK["AOT Kotlin KMP Emitter (:aot-kotlin)"]
    OPT --> CW["1:1 Class Wrappers (:classwrapper)"]
    T0 -. "Hotness (32 calls / 512 back-edges)" .-> T1J
    T0 -. "Hotness (desktop native)" .-> T1N
```

---

## Module Matrix

| Module | Group / Coordinate | Targets | Purpose |
| :--- | :--- | :--- | :--- |
| `:ir` | `com.nexustools.jitdynamo` | Portable (JVM, Android, iOS, Desktop Native, JS, Wasm) | Structural 1:1 IR (`DynamoModule`, classes, interfaces, enums, namespaces, exports), `DynamoOpcode`, `DynamoType`, `DynamoIrVerifier`, 12-pass `DynamoOptimizationPipeline`, `DynamoPureIntrinsicRegistry` |
| `:runtime-spi` | `com.nexustools.jitdynamo` | Portable | `DynamoRuntimeHooks`, `DynamoDefaultRuntimeHooks`, zero-copy `DynamoForeignValue` & `DynamoValueAdapter`, `DynamoShapeObject` + 4-way `DynamoPolymorphicIC`, `DynamoTieringPolicy`, `DynamoExecutionTier` |
| `:interpreter` | `com.nexustools.jitdynamo` | Portable | Tier 0 register-window VM (`DynamoInterpreter`, `DynamoInterpretedModule`, `DynamoGenerator`) defaulting to `DynamoOptimizationLevel.O3` |
| `:jvm` | `com.nexustools.jitdynamo` | JVM (`JvmTarget.JVM_11`) | Direct JVMS v55 `.class` emitter (`JvmClassFileWriter`, `JvmMethodCodeEmitter`, `invokedynamic` PIC, optional `dexCompatible` lowering), unloadable `DynamoClassLoader`, `JvmDynamoEngine`, SHA-256 `JvmBytecodeCache` |
| `:native` | `com.nexustools.jitdynamo` | Desktop Native (`mingwX64`, `linuxX64`, `linuxArm64`, `macosX64`, `macosArm64`) | `X86_64Assembler`, `AArch64Assembler`, Win64/SysV/AAPCS64/Darwin64 calling conventions, W^X `NativeExecutableMemory`, `NativeIrCompiler`, `NativeJitEngine` |
| `:aot-java` | `com.nexustools.jitdynamo` | Portable | Structured Java 11+ source emitter (`JavaSourceEmitter`, `JavaCfgStructurer`, `JavaTypeMapper`) |
| `:aot-kotlin` | `com.nexustools.jitdynamo` | Portable | Structured KMP Kotlin source emitter (`KotlinSourceEmitter`, `KotlinCfgStructurer`, `KotlinTypeMapper`) |
| `:classwrapper` | `com.nexustools.jitdynamo` | Portable (`jvmMain` -> `:jvm`, `desktopNativeMain` -> `:native`) | 1:1 Java/Kotlin class wrappers (`JavaClassWrapperGenerator`, `KotlinClassWrapperGenerator`) in `COMPILED_BACKED` or `STANDALONE_AOT` mode |
| `:gradle-plugin` | `id("com.nexustools.jitdynamo")` | Gradle JVM | `jitdynamo { ... }` DSL (`JitDynamoExtension`), `JitDynamoTranspileTask`, `ServiceLoader` frontend/library SPI, and desktop-native Tier 0 `klib` + Tier 1 `jitdynamo` shared library packaging |

---

## Key Capabilities

- **Default `O3` Multi-Pass Optimization**: Up to 8 fixed-point rounds across 12 passes (effect analysis, CFG simplification, IPSCCP, CTFE via `DynamoPureIntrinsicRegistry`, type specialization, devirtualization, inlining, GVN/CSE, LICM, escape analysis, tail-call optimization, whole-module DCE) plus pluggable `DynamoIrOptimizationPass` hooks.
- **No `javac` Required on JVM Tier**: `:jvm` emits verifiable JVMS v55 `.class` files directly in memory (`JvmClassFileWriter` + `JvmStackMapFrameGenerator`), supporting `0xC1 instanceof`, `invokedynamic` 4-way polymorphic inline caches, and deterministic module eviction via `AutoCloseable` `DynamoClassLoader` (`JvmCompiledModule.close()`, `evictModule`, `invalidateFile`).
- **True W^X Native JIT**: `:native` performs liveness analysis and linear-scan register allocation (`DynamoLivenessAnalyzer`, `DynamoLinearScanAllocator`) down to `x86_64` and `AArch64` machine code in OS W^X pages (`VirtualFree` / `munmap`), with atomic refcount-drained eviction.
- **Desktop Native Tiered Shared Libraries**: On desktop native targets (`mingwX64`, `linuxX64`, `linuxArm64`, `macosX64`, `macosArm64`), `:gradle-plugin` coordinates with `knode` and downstream runtimes (`NJS`, `kphp`, `GenericUI`) to place Konan runtime + `platform.*` klibs in a shared Tier 0 `klib` library (`klib.dll` / `libklib.so` / `libklib.dylib`) underneath Tier 1 `jitdynamo` (`jitdynamo.dll` / `libjitdynamo.so` / `libjitdynamo.dylib`). Non-desktop targets (JVM, Android, iOS, Web) stay single-artifact / statically linked.

---

## Quick Start (Gradle Plugin)

```kotlin
plugins {
    id("com.nexustools.jitdynamo")
}

jitdynamo {
    basePackage.set("com.example.generated")
    targetLanguage.set("kotlin") // "kotlin", "java", or "both"
    wrapperMode.set(com.nexustools.jitdynamo.wrapper.DynamoWrapperMode.COMPILED_BACKED)
    optimizationLevel.set(com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel.O3)
    emitGenericUiBridge.set(true)
    autoWireSourceSets.set(true)
    enableNativeSharedLibraries.set(true)
}
```

Run verification across `jitdynamo` modules:

```powershell
.\gradlew.bat :ir:jvmTest :runtime-spi:jvmTest :interpreter:jvmTest :jvm:jvmTest :aot-java:jvmTest :aot-kotlin:jvmTest :classwrapper:jvmTest :gradle-plugin:test
```
