# jitdynamo — Agent Rules (`AGENTS.md`)

`com.nexustools.jitdynamo` — see [`ARCHITECTURE.md`](ARCHITECTURE.md) for module/target topology, IR optimization passes, polyglot SPI, and backend contracts.

## 1. File & Dependency Discipline
1. **1 Public Type / `.kt` File**: Max 1 public top-level `class`/`interface`/`object`/`enum class` per file (`<TypeName>.kt`). File-private helpers are permitted.
2. **Zero `knode`/`GenericUI` Runtime Deps**: Core modules (`:ir`, `:runtime-spi`, `:interpreter`, `:jvm`, `:native`, `:aot-java`, `:aot-kotlin`, `:classwrapper`) stay self-contained.
3. **Target Isolation**: `:native` = Desktop Native ONLY (`mingwX64`, `linuxX64`, `linuxArm64`, `macosArm64`, `macosX64`); `:jvm` = `jvm()` ONLY; portable modules (`:ir`, `:runtime-spi`, `:interpreter`, `:aot-java`, `:aot-kotlin`, `:classwrapper` `commonMain`) = `jvm`, `android`, `ios*`, `mingw*`, `linux*`, `macos*`, `js`, `wasmJs`. Never add W^X/native JIT to mobile/web.
4. **Packaging Parity**: Desktop Native emits `jitdynamo.dll` (`+ jitdynamo.dll.a`), `libjitdynamo.so`, `libjitdynamo.dylib` via Stage A/B Konan `dynamic_cache` linking (`JitDynamoBuildNativeSharedLibsTask`); JVM embeds into 1 JAR; Android/iOS/Web embed portable modules into 1 package.

## 2. Optimizer, Lifecycle, & SPI Rules
1. **`O3` Default Optimization**: `DynamoOptimizationPipeline` and all backends (`DynamoInterpreter`, `JvmDynamoEngine`, `NativeIrCompiler`, `NativeJitEngine`, `JavaSourceEmitter`, `KotlinSourceEmitter`, `JavaClassWrapperGenerator`, `KotlinClassWrapperGenerator`, `JitDynamoExtension`/`JitDynamoTranspileTask`) default to `DynamoOptimizationLevel.O3` (`O0`..`O3`).
2. **Extensible Optimization SPI**: Language frontends and extensions plug into `DynamoOptimizationPipeline` via `DynamoIrOptimizationPass` (`DynamoOptimizationPhase`) and `DynamoPureIntrinsicRegistry` (`DynamoPureIntrinsicEvaluator`) rather than hardcoding consumer semantics inside `:ir`.
3. **Zero-Copy Polyglot SPI**: Cross-runtime interoperability goes through `DynamoForeignValue`, `DynamoValueAdapter`, and `DynamoShapeObject` without coupling guest runtimes.
4. **Deterministic Reclamation**: `DynamoClassLoader`, `JvmCompiledModule`, `NativeCompiledModule`, `NativeExecutableMemory`, and `NativeJitEngine` implement `AutoCloseable` and support `evictModule` / `invalidateFile` so superseded bytecode and W^X pages are cleanly released.

## 3. Anti-Gaming, Anti-Speedrun, Anti-Cheat Mandate
1. **Zero Stubs**:
   - `:native` MUST encode real operands/displacements/ABI frames/branch relocations, allocate OS W^X pages (`VirtualAlloc`/`VirtualProtect`/`FlushInstructionCache`, `mmap`/`mprotect`/`icache`, `mmap(MAP_JIT)`/`pthread_jit_write_protect_np`/`sys_icache_invalidate`), drain in-flight calls on `close()`, and invoke via `CFunction`. `HashMap` page stubs and dummy bytes are forbidden.
   - `:jvm` MUST emit real JVMS v55 `.class` bytes (`StackMapTable`, `LineNumberTable`, native `0xC1 instanceof`, `invokedynamic` 4-way PIC via `JvmDynamoBootstrapMethods`) working on JRE 11+ without `javac`.
   - `:aot-java`, `:aot-kotlin`, `:classwrapper` MUST emit real compilable classes/interfaces/enums/namespaces/methods/fields (with `setDynamoHooks` / `setStaticDynamoHooks` where hooks are needed) — never comment-only or metadata stubs.
2. **Zero App/Consumer Fast-Paths**: Strictly language/consumer-agnostic (`DynamoModule` IR only). Forbidden: `hacanvas`, `GimpFilterPreset`, `RasterBlendPreset`, `AbstractAiTool`, `wordpress`, `wp_*`.
3. **Fail-Fast & Honest Tests**: Zero empty `catch` blocks or silent fallback. Native/JVM tests MUST assert `allowInterpreterFallback = false`, `nativeExecutions > 0`, and JVM `-Xverify:all`, targeting `>= 90%` line coverage.
