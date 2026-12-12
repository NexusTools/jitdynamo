# Gradle Plugin & Native Packaging (`jitdynamo`)

Reference for `:gradle-plugin` (`id("com.nexustools.jitdynamo")`), custom frontend/library SPI integration, and desktop-native shared library tiering.

---

## 1. Gradle DSL (`jitdynamo { ... }`)

Applied via `id("com.nexustools.jitdynamo")`, handled by `JitDynamoGradlePlugin` and configured through `JitDynamoExtension`:

| Property | Type | Default | Description |
| :--- | :--- | :--- | :--- |
| `basePackage` | `Property<String>` | `"com.example.generated"` | Root JVM/Kotlin package for emitted classes and bridges |
| `targetLanguage` | `Property<String>` | `"kotlin"` | Output target: `"kotlin"`, `"java"`, `"both"`, `"all"`, or `"jar"` |
| `wrapperMode` | `Property<DynamoWrapperMode>` | `COMPILED_BACKED` | Wrapper style: `COMPILED_BACKED` or `STANDALONE_AOT` |
| `optimizationLevel` | `Property<DynamoOptimizationLevel>` | `DynamoOptimizationLevel.O3` | IR optimizer level (`O0`..`O3`) |
| `enableNativeSharedLibraries` | `Property<Boolean>` | `true` | Enables desktop-native split shared library compilation/linking hook (`JitDynamoNativeSharedLinkHook`) |
| `emitGenericUiBridge` | `Property<Boolean>` | `true` | Generates GenericUI companion bridge helpers via `JitDynamoBridgeGenerator` |
| `autoWireSourceSets` | `Property<Boolean>` | `true` | Automatically adds generated Kotlin/Java dirs to `commonMain`/`main` (`jvmMain` for Java) and wires `compileKotlin`/`compileJava` dependencies |
| `emitJar` | `Property<Boolean>` | `false` | Packages compiled/generated JVM artifacts into `jarOutputFile` via `JitDynamoJarPackager` |
| `sourceDirs` | `ConfigurableFileCollection` | empty | Frontend source input directories for `JitDynamoTranspileTask` |
| `outputDir` | `DirectoryProperty` | `build/generated/sources/jitdynamo` | Root output directory (`kotlin/`, `java/`) |
| `jarOutputFile` | `RegularFileProperty` | `build/libs/jitdynamo-generated.jar` | Output path when emitting a portable JAR |
| `frontendProviders` | `ListProperty<JitDynamoFrontendProvider>` | `emptyList()` | Explicit per-file frontend providers (supplementing `ServiceLoader`) |
| `libraryFrontendProviders` | `ListProperty<JitDynamoLibraryFrontendProvider>` | `emptyList()` | Explicit package/manifest frontend providers (supplementing `ServiceLoader`) |
| `nativeSharedLibStagingDirs` | `ListProperty<String>` | `emptyList()` | Additional directories where built desktop native shared libs should be staged |

---

## 2. Pluggable Frontend SPI

`JitDynamoTranspileTask` discovers registered frontends either from `jitdynamo.frontendProviders` / `jitdynamo.libraryFrontendProviders` or standard `java.util.ServiceLoader`:

- **`JitDynamoFrontendProvider`**: Translates individual source files by extension (`.js`, `.ts`, `.php`, etc.) into `DynamoModule`s.
- **`JitDynamoLibraryFrontendProvider`**: Translates whole library graphs declared by manifest files (`package.json`, `composer.json`)—used by `NjsNpmFrontendProvider` (npm/TS packages) and `KphpComposerFrontendProvider` (Composer PSR-4 packages).

---

## 3. Desktop Native Shared Library Architecture (Tier 0 `klib` + Tier 1 `jitdynamo`)

On **desktop native** targets ONLY (`mingwX64`, `linuxX64`, `linuxArm64`, `macosX64`, `macosArm64`), `JitDynamoNativeSharedLibraryCatalog`, `JitDynamoBuildNativeSharedLibsTask`, and `JitDynamoNativeSharedLinkHook` organize Konan dynamic caches into a deduplicated layered hierarchy so multiple plugins (`knode`, `jitdynamo`, `NJS`, `kphp`, `GenericUI`) share common native binaries instead of duplicating runtime symbols:

```
Tier 0: klib       (klib.dll / libklib.so / libklib.dylib)
          Konan runtime (stdlib) + C-interop platform.* libraries
          Built by knode's KNodeBuildNativeSharedLibsTask or standalone by
          JitDynamoBuildNativeSharedLibsTask when knode is absent.

Tier 1: jitdynamo  (jitdynamo.dll / libjitdynamo.so / libjitdynamo.dylib)
          Links Tier 0 klib + all com.nexustools.jitdynamo:* modules.
```

### Cross-Plugin Sharing Semantics
- **Single Tier 0 `klib` Binary**: When `jitdynamo` is used alongside `knode`, `NJS`, `kphp`, or `GenericUI` in the same Gradle project, `JitDynamoNativeSharedLinkHook` discovers sibling `KNodeBuildNativeSharedLibsTask`, `GenericUiBuildNativeSharedLibsTask`, `KphpBuildNativeSharedLibsTask`, or `NjsBuildNativeSharedLibsTask` tasks:
  - If `knode` (or an upstream shared-lib task) already builds Tier 0 `klib`, `jitdynamo` reuses `externalKlibSharedLibsDirPath`, `externalKlibFacadeCacheRootDirPath`, and `externalKlibCachedLibrariesManifestPath` directly during Stage B dynamic cache linking (`stageB-v2`), guaranteeing only **one** `klib` library is produced and linked.
  - If `jitdynamo` is used standalone (without `knode`), `JitDynamoBuildNativeSharedLibsTask` builds Tier 0 `klib` itself (passing `--defsym __cxa_demangle=Konan_cxa_demangle` where needed) before linking Tier 1 `jitdynamo`.
- **Single-Artifact Guarantees Elsewhere**:
  - `JitDynamoNativeSharedLibraryCatalog` limits shared library emission strictly to desktop native targets (`DESKTOP_NATIVE_TARGETS`).
  - **JVM**, **Android**, **iOS** (`iosArm64`, `iosSimulatorArm64`, `iosX64`), and **Web** (`js`, `wasmJs`) always remain **single-artifact / statically embedded** (portable JAR, APK/AAR, single iOS framework, or JS/Wasm bundle).
