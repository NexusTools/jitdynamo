package com.nexustools.jitdynamo.gradle

import org.gradle.api.GradleException
import java.io.File
import java.util.Locale
import java.util.PriorityQueue

/**
 * Classifies `com.nexustools.jitdynamo:*` and Kotlin/Native runtime `.klib` dependencies into
 * desktop-native shared library groups (`jitdynamo.dll` + `jitdynamo.dll.a` on Windows,
 * `libjitdynamo.so` on Linux, `libjitdynamo.dylib` on macOS) and generates single-artifact
 * embedding plans for JVM, Android, iOS, and Web.
 */
open class JitDynamoNativeSharedLibraryCatalog {
    private data class GroupMeta(
        val stem: String,
        val tierOrder: Int,
        val isCoreRuntime: Boolean,
        val isFrontendPlugin: Boolean
    )

    open fun classifyKlibGroup(
        manifest: JitDynamoKlibManifestInfo,
        konanTarget: String
    ): Pair<String, Int>? {
        if (!isNativeDesktopKonanTarget(toKonanTargetName(konanTarget))) return null
        val meta = classifyGroupMeta(manifest) ?: return null
        return meta.stem to meta.tierOrder
    }

    private fun classifyGroupMeta(manifest: JitDynamoKlibManifestInfo): GroupMeta? {
        val unique = manifest.uniqueName.trim().lowercase(Locale.ROOT)
        val shortName = manifest.libraryShortName.trim().lowercase(Locale.ROOT)

        if (isFrontendPluginKlib(unique, shortName)) {
            val stem = frontendStem(unique, shortName)
            return GroupMeta(
                stem = stem,
                tierOrder = TIER_FRONTENDS,
                isCoreRuntime = false,
                isFrontendPlugin = true
            )
        }

        if (isKonanRuntimeKlib(unique, shortName)) {
            return GroupMeta(
                stem = KLIB_STEM,
                tierOrder = TIER_KLIB,
                isCoreRuntime = true,
                isFrontendPlugin = false
            )
        }

        if (isJitDynamoCoreKlib(unique, shortName)) {
            return GroupMeta(
                stem = CORE_STEM,
                tierOrder = TIER_CORE,
                isCoreRuntime = true,
                isFrontendPlugin = false
            )
        }

        return null
    }

    open fun planSharedLibraries(
        manifests: List<JitDynamoKlibManifestInfo>,
        konanTarget: String,
        platformKlibsRootDir: File? = null
    ): List<JitDynamoSharedLibraryPlan> {
        val normTarget = toKonanTargetName(konanTarget)
        if (!isNativeDesktopKonanTarget(normTarget)) {
            return emptyList()
        }

        val deduplicated = linkedMapOf<String, JitDynamoKlibManifestInfo>()
        for (manifest in manifests) {
            deduplicated.putIfAbsent(manifest.uniqueName.lowercase(Locale.ROOT), manifest)
        }

        val groupMetaByStem = linkedMapOf<String, GroupMeta>()
        val manifestsByStem = linkedMapOf<String, MutableList<JitDynamoKlibManifestInfo>>()
        val stemByUniqueName = linkedMapOf<String, String>()

        for (manifest in deduplicated.values) {
            if (isPlatformKlibUniqueName(manifest.uniqueName)) continue
            val group = classifyGroupMeta(manifest) ?: continue
            groupMetaByStem.putIfAbsent(group.stem, group)
            manifestsByStem.getOrPut(group.stem) { mutableListOf() }.add(manifest)
            stemByUniqueName[manifest.uniqueName.lowercase(Locale.ROOT)] = group.stem
        }

        if (manifestsByStem.isEmpty() && platformKlibsRootDir == null) return emptyList()

        val platformByUnique = linkedMapOf<String, JitDynamoKlibManifestInfo>()
        for (manifest in deduplicated.values) {
            if (isPlatformKlibUniqueName(manifest.uniqueName)) {
                platformByUnique[manifest.uniqueName.lowercase(Locale.ROOT)] = manifest
            }
        }
        if (platformKlibsRootDir != null && platformKlibsRootDir.isDirectory) {
            val queue = ArrayDeque<String>()
            val visitedPlat = HashSet<String>()
            for (groupList in manifestsByStem.values) {
                for (m in groupList) {
                    for (dep in m.depends) {
                        val lowerDep = dep.lowercase(Locale.ROOT)
                        if (isPlatformKlibUniqueName(dep) && visitedPlat.add(lowerDep)) {
                            queue.addLast(dep)
                        }
                    }
                }
            }
            for (plat in platformByUnique.values) {
                if (visitedPlat.add(plat.uniqueName.lowercase(Locale.ROOT))) {
                    queue.addLast(plat.uniqueName)
                }
            }
            while (queue.isNotEmpty()) {
                val platName = queue.removeFirst()
                val lowerPlat = platName.lowercase(Locale.ROOT)
                val info = platformByUnique[lowerPlat] ?: run {
                    val platDir = File(platformKlibsRootDir, platName)
                    JitDynamoKlibManifestInfo.readOrNull(platDir, normTarget)?.also {
                        platformByUnique[lowerPlat] = it
                    }
                } ?: continue
                for (dep in info.depends) {
                    val lowerDep = dep.lowercase(Locale.ROOT)
                    if (isPlatformKlibUniqueName(dep) && visitedPlat.add(lowerDep)) {
                        queue.addLast(dep)
                    }
                }
            }
        }

        if (platformByUnique.isNotEmpty()) {
            val klibTargetStem = KLIB_STEM
            groupMetaByStem.putIfAbsent(
                klibTargetStem,
                GroupMeta(
                    stem = klibTargetStem,
                    tierOrder = TIER_KLIB,
                    isCoreRuntime = true,
                    isFrontendPlugin = false
                )
            )
            val targetList = manifestsByStem.getOrPut(klibTargetStem) { mutableListOf() }
            val existingUnique = targetList.mapTo(HashSet()) { it.uniqueName.lowercase(Locale.ROOT) }
            for ((lowerPlat, info) in platformByUnique) {
                if (existingUnique.add(lowerPlat)) {
                    targetList.add(info)
                }
                stemByUniqueName[lowerPlat] = klibTargetStem
            }
        }

        if (manifestsByStem.isEmpty()) return emptyList()

        val depsByStem = linkedMapOf<String, LinkedHashSet<String>>()
        val dependentsByStem = linkedMapOf<String, LinkedHashSet<String>>()
        for (stem in manifestsByStem.keys) {
            depsByStem[stem] = linkedSetOf()
            dependentsByStem[stem] = linkedSetOf()
        }

        for ((stem, groupManifests) in manifestsByStem) {
            for (manifest in groupManifests) {
                for (depUnique in manifest.depends) {
                    val targetStem = stemByUniqueName[depUnique.lowercase(Locale.ROOT)] ?: continue
                    if (targetStem != stem) {
                        depsByStem.getValue(stem).add(targetStem)
                        dependentsByStem.getValue(targetStem).add(stem)
                    }
                }
            }
            val meta = groupMetaByStem.getValue(stem)
            if (stem != KLIB_STEM && KLIB_STEM in manifestsByStem) {
                depsByStem.getValue(stem).add(KLIB_STEM)
                dependentsByStem.getValue(KLIB_STEM).add(stem)
            }
            if (stem != KLIB_STEM && stem != CORE_STEM && CORE_STEM in manifestsByStem && !meta.isCoreRuntime) {
                depsByStem.getValue(stem).add(CORE_STEM)
                dependentsByStem.getValue(CORE_STEM).add(stem)
            }
        }

        val inDegree = linkedMapOf<String, Int>()
        for (stem in manifestsByStem.keys) {
            inDegree[stem] = depsByStem.getValue(stem).size
        }

        val ready = PriorityQueue<String>(
            compareBy<String> { groupMetaByStem.getValue(it).tierOrder }.thenBy { it }
        )
        for ((stem, deg) in inDegree) {
            if (deg == 0) ready.add(stem)
        }

        val orderedStems = mutableListOf<String>()
        while (ready.isNotEmpty()) {
            val current = ready.poll()
            orderedStems.add(current)
            for (dependent in dependentsByStem.getValue(current)) {
                val nextDeg = inDegree.getValue(dependent) - 1
                inDegree[dependent] = nextDeg
                if (nextDeg == 0) ready.add(dependent)
            }
        }

        if (orderedStems.size != manifestsByStem.size) {
            val cyclic = manifestsByStem.keys.filter { it !in orderedStems }
            throw GradleException(
                "Circular shared-library dependency detected among jitdynamo klib groups: ${cyclic.joinToString(", ")}"
            )
        }

        return orderedStems.map { stem ->
            val meta = groupMetaByStem.getValue(stem)
            val sortedManifests = sortGroupManifestsTopologically(manifestsByStem.getValue(stem))
            val orderedDeps = depsByStem.getValue(stem)
                .sortedWith(compareBy<String> { groupMetaByStem.getValue(it).tierOrder }.thenBy { it })

            JitDynamoSharedLibraryPlan(
                stem = stem,
                tierOrder = meta.tierOrder,
                sharedLibraryFileName = formatSharedLibraryFileName(stem, normTarget),
                importLibraryFileName = formatImportLibraryFileName(stem, normTarget),
                konanTarget = normTarget,
                klibFiles = sortedManifests.map { it.klibFile },
                uniqueNames = sortedManifests.map { it.uniqueName },
                dependencyStems = orderedDeps,
                isCoreRuntime = meta.isCoreRuntime,
                isFrontendPlugin = meta.isFrontendPlugin,
                linkDirectlyIntoConsumer = true,
                stageBesideExecutable = true
            )
        }
    }

    open fun planTargetPackaging(targetId: String): JitDynamoPackagingPlan {
        val norm = targetId.trim().lowercase(Locale.ROOT)
        return when {
            norm == "jvm" || norm.startsWith("desktopjvm") -> JitDynamoPackagingPlan(
                targetId = targetId,
                kind = JitDynamoPackagingKind.SINGLE_JAR,
                singleArtifact = true,
                embeddedModules = PORTABLE_MODULES + "jvm",
                sharedLibraries = emptyList(),
                includesNativeJitModule = false
            )
            norm == "android" || norm.startsWith("android") -> JitDynamoPackagingPlan(
                targetId = targetId,
                kind = JitDynamoPackagingKind.SINGLE_ANDROID_PACKAGE,
                singleArtifact = true,
                embeddedModules = PORTABLE_MODULES,
                sharedLibraries = emptyList(),
                includesNativeJitModule = false
            )
            isIosKonanTarget(norm) -> JitDynamoPackagingPlan(
                targetId = targetId,
                kind = JitDynamoPackagingKind.SINGLE_IOS_FRAMEWORK,
                singleArtifact = true,
                embeddedModules = PORTABLE_MODULES,
                sharedLibraries = emptyList(),
                includesNativeJitModule = false
            )
            norm == "js" || norm == "wasmjs" || norm == "wasm" || norm.startsWith("web") -> JitDynamoPackagingPlan(
                targetId = targetId,
                kind = JitDynamoPackagingKind.SINGLE_WEB_BUNDLE,
                singleArtifact = true,
                embeddedModules = PORTABLE_MODULES + "wasm",
                sharedLibraries = emptyList(),
                includesNativeJitModule = false
            )
            isNativeDesktopKonanTarget(norm) -> {
                val manifests = buildCanonicalManifestSet(norm)
                val sharedLibs = planSharedLibraries(manifests, norm)
                JitDynamoPackagingPlan(
                    targetId = targetId,
                    kind = JitDynamoPackagingKind.DESKTOP_NATIVE_SHARED_LIBS,
                    singleArtifact = false,
                    embeddedModules = PORTABLE_MODULES + "native",
                    sharedLibraries = sharedLibs,
                    includesNativeJitModule = true
                )
            }
            else -> throw GradleException("Unsupported JitDynamo target '$targetId'")
        }
    }

    open fun buildCanonicalManifestSet(konanTarget: String): List<JitDynamoKlibManifestInfo> {
        val normTarget = toKonanTargetName(konanTarget)
        val result = mutableListOf<JitDynamoKlibManifestInfo>()
        result.add(JitDynamoKlibManifestInfo(File("stdlib.klib"), "stdlib"))
        result.add(
            JitDynamoKlibManifestInfo(
                klibFile = File("jitdynamo-ir.klib"),
                uniqueName = "com.nexustools.jitdynamo:ir",
                depends = listOf("stdlib")
            )
        )
        result.add(
            JitDynamoKlibManifestInfo(
                klibFile = File("jitdynamo-runtime-spi.klib"),
                uniqueName = "com.nexustools.jitdynamo:runtime-spi",
                depends = listOf("stdlib", "com.nexustools.jitdynamo:ir")
            )
        )
        result.add(
            JitDynamoKlibManifestInfo(
                klibFile = File("jitdynamo-interpreter.klib"),
                uniqueName = "com.nexustools.jitdynamo:interpreter",
                depends = listOf("stdlib", "com.nexustools.jitdynamo:ir", "com.nexustools.jitdynamo:runtime-spi")
            )
        )
        result.add(
            JitDynamoKlibManifestInfo(
                klibFile = File("jitdynamo-aot-java.klib"),
                uniqueName = "com.nexustools.jitdynamo:aot-java",
                depends = listOf("stdlib", "com.nexustools.jitdynamo:ir", "com.nexustools.jitdynamo:runtime-spi")
            )
        )
        result.add(
            JitDynamoKlibManifestInfo(
                klibFile = File("jitdynamo-aot-kotlin.klib"),
                uniqueName = "com.nexustools.jitdynamo:aot-kotlin",
                depends = listOf("stdlib", "com.nexustools.jitdynamo:ir", "com.nexustools.jitdynamo:runtime-spi")
            )
        )
        if (isNativeDesktopKonanTarget(normTarget)) {
            result.add(
                JitDynamoKlibManifestInfo(
                    klibFile = File("jitdynamo-native.klib"),
                    uniqueName = "com.nexustools.jitdynamo:native",
                    depends = listOf(
                        "stdlib",
                        "com.nexustools.jitdynamo:ir",
                        "com.nexustools.jitdynamo:runtime-spi",
                        "com.nexustools.jitdynamo:interpreter"
                    )
                )
            )
        }
        result.add(
            JitDynamoKlibManifestInfo(
                klibFile = File("jitdynamo-classwrapper.klib"),
                uniqueName = "com.nexustools.jitdynamo:classwrapper",
                depends = buildList {
                    add("stdlib")
                    add("com.nexustools.jitdynamo:ir")
                    add("com.nexustools.jitdynamo:runtime-spi")
                    add("com.nexustools.jitdynamo:interpreter")
                    add("com.nexustools.jitdynamo:aot-java")
                    add("com.nexustools.jitdynamo:aot-kotlin")
                    if (isNativeDesktopKonanTarget(normTarget)) {
                        add("com.nexustools.jitdynamo:native")
                    }
                }
            )
        )
        return result
    }

    open fun formatSharedLibraryFileName(stem: String, konanTarget: String): String =
        when {
            isWindowsKonanTarget(konanTarget) -> "$stem.dll"
            isMacOsKonanTarget(konanTarget) || isAppleKonanTarget(konanTarget) -> "lib$stem.dylib"
            else -> "lib$stem.so"
        }

    open fun formatImportLibraryFileName(stem: String, konanTarget: String): String? =
        if (isWindowsKonanTarget(konanTarget)) "$stem.dll.a" else null

    private fun sortGroupManifestsTopologically(
        groupManifests: List<JitDynamoKlibManifestInfo>
    ): List<JitDynamoKlibManifestInfo> {
        if (groupManifests.size <= 1) return groupManifests
        val byKey = linkedMapOf<String, JitDynamoKlibManifestInfo>()
        for (m in groupManifests) {
            byKey[m.uniqueName.lowercase(Locale.ROOT)] = m
        }
        val inDegree = linkedMapOf<String, Int>()
        val dependents = linkedMapOf<String, MutableList<String>>()
        for (key in byKey.keys) {
            inDegree[key] = 0
            dependents[key] = mutableListOf()
        }
        for ((key, info) in byKey) {
            val uniqueDeps = LinkedHashSet<String>()
            for (dep in info.depends) {
                val depKey = dep.lowercase(Locale.ROOT)
                if (depKey != key && depKey in byKey && uniqueDeps.add(depKey)) {
                    dependents.getValue(depKey).add(key)
                    inDegree[key] = inDegree.getValue(key) + 1
                }
            }
        }
        val ready = PriorityQueue<String>(
            compareBy<String> { intraGroupRank(byKey.getValue(it).uniqueName) }.thenBy { it }
        )
        for ((key, deg) in inDegree) {
            if (deg == 0) ready.add(key)
        }
        val result = ArrayList<JitDynamoKlibManifestInfo>(byKey.size)
        while (ready.isNotEmpty()) {
            val current = ready.poll()
            result.add(byKey.getValue(current))
            for (child in dependents.getValue(current)) {
                val updated = inDegree.getValue(child) - 1
                inDegree[child] = updated
                if (updated == 0) ready.add(child)
            }
        }
        if (result.size < byKey.size) {
            val remaining = byKey.keys.filter { k -> result.none { it.uniqueName.lowercase(Locale.ROOT) == k } }
                .sortedBy { intraGroupRank(byKey.getValue(it).uniqueName) }
            for (k in remaining) result.add(byKey.getValue(k))
        }
        return result
    }

    private fun intraGroupRank(uniqueName: String): Int {
        val lower = uniqueName.lowercase(Locale.ROOT)
        return when {
            lower == "stdlib" || lower == "org.jetbrains.kotlin.native.stdlib" -> 0
            isPlatformKlibUniqueName(lower) -> 1
            lower.startsWith("org.jetbrains.kotlinx:atomicfu") -> 2
            lower.startsWith("org.jetbrains.kotlinx:kotlinx-coroutines") -> 3
            lower.endsWith(":ir") || lower == "jitdynamo-ir" -> 4
            lower.endsWith(":runtime-spi") || lower == "jitdynamo-runtime-spi" -> 5
            lower.endsWith(":interpreter") || lower == "jitdynamo-interpreter" -> 6
            lower.endsWith(":aot-java") || lower == "jitdynamo-aot-java" -> 7
            lower.endsWith(":aot-kotlin") || lower == "jitdynamo-aot-kotlin" -> 8
            lower.endsWith(":native") || lower == "jitdynamo-native" -> 9
            lower.endsWith(":classwrapper") || lower == "jitdynamo-classwrapper" -> 10
            else -> 15
        }
    }

    protected open fun isKonanRuntimeKlib(lowerUnique: String, lowerShort: String): Boolean =
        lowerUnique == "stdlib" ||
            lowerUnique == "org.jetbrains.kotlin.native.stdlib" ||
            lowerUnique.startsWith("org.jetbrains.kotlin:kotlin-stdlib") ||
            isPlatformKlibUniqueName(lowerUnique) ||
            lowerUnique.startsWith("org.jetbrains.kotlinx:atomicfu") ||
            lowerUnique.startsWith("org.jetbrains.kotlinx:kotlinx-atomicfu") ||
            lowerUnique.startsWith("org.jetbrains.kotlinx:kotlinx-coroutines") ||
            lowerShort == "stdlib" ||
            lowerShort == "atomicfu" ||
            lowerShort == "kotlinx-coroutines-core"

    protected open fun isJitDynamoCoreKlib(lowerUnique: String, lowerShort: String): Boolean =
        lowerUnique.startsWith("com.nexustools.jitdynamo:") ||
            lowerUnique.startsWith("jitdynamo:") ||
            lowerUnique == "jitdynamo" ||
            lowerUnique.startsWith("jitdynamo-") ||
            lowerShort.startsWith("jitdynamo")

    protected open fun isFrontendPluginKlib(lowerUnique: String, lowerShort: String): Boolean =
        lowerUnique.startsWith("com.nexustools.jitdynamo.frontends:") ||
            lowerUnique.startsWith("com.nexustools.jitdynamo.frontend.") ||
            lowerShort.startsWith("jitdynamo-frontend-")

    protected open fun frontendStem(lowerUnique: String, lowerShort: String): String {
        return when {
            lowerUnique.startsWith("com.nexustools.jitdynamo.frontends:") ->
                "jitdynamo-frontend-" + lowerUnique.removePrefix("com.nexustools.jitdynamo.frontends:").replace(':', '-').replace('.', '-')
            lowerUnique.startsWith("com.nexustools.jitdynamo.frontend.") ->
                "jitdynamo-frontend-" + lowerUnique.removePrefix("com.nexustools.jitdynamo.frontend.").replace(':', '-').replace('.', '-')
            else -> lowerShort.ifEmpty { "jitdynamo-frontend" }
        }
    }

    companion object {
        const val KLIB_STEM = "klib"
        const val CORE_STEM = "jitdynamo"
        const val TIER_KLIB = 0
        const val TIER_CORE = 10
        const val TIER_FRONTENDS = 20

        val PORTABLE_MODULES: List<String> = listOf(
            "ir",
            "runtime-spi",
            "interpreter",
            "aot-java",
            "aot-kotlin",
            "classwrapper"
        )

        fun toKonanTargetName(rawTarget: String): String = when (val trimmed = rawTarget.trim()) {
            "mingwX64" -> "mingw_x64"
            "mingwArm64" -> "mingw_arm64"
            "mingwX86" -> "mingw_x86"
            "linuxX64" -> "linux_x64"
            "linuxArm64" -> "linux_arm64"
            "macosArm64" -> "macos_arm64"
            "macosX64" -> "macos_x64"
            "iosArm64" -> "ios_arm64"
            "iosSimulatorArm64" -> "ios_simulator_arm64"
            "iosX64" -> "ios_x64"
            else -> trimmed
        }

        fun isPlatformKlibUniqueName(uniqueName: String): Boolean =
            uniqueName.lowercase(Locale.ROOT).startsWith("org.jetbrains.kotlin.native.platform.")

        fun cacheStem(uniqueName: String): String =
            uniqueName.replace(':', '_')

        fun isWindowsKonanTarget(konanTarget: String): Boolean {
            val lower = konanTarget.lowercase(Locale.ROOT)
            return lower.startsWith("mingw") || lower.startsWith("windows")
        }

        fun isMacOsKonanTarget(konanTarget: String): Boolean =
            konanTarget.lowercase(Locale.ROOT).startsWith("macos")

        fun isLinuxKonanTarget(konanTarget: String): Boolean =
            konanTarget.lowercase(Locale.ROOT).startsWith("linux")

        fun isIosKonanTarget(konanTarget: String): Boolean =
            konanTarget.lowercase(Locale.ROOT).startsWith("ios")

        fun isAppleKonanTarget(konanTarget: String): Boolean {
            val lower = konanTarget.lowercase(Locale.ROOT)
            return lower.startsWith("macos") || lower.startsWith("ios") ||
                lower.startsWith("tvos") || lower.startsWith("watchos")
        }

        fun isNativeDesktopKonanTarget(konanTarget: String): Boolean =
            isWindowsKonanTarget(konanTarget) ||
                isMacOsKonanTarget(konanTarget) ||
                isLinuxKonanTarget(konanTarget)
    }
}
