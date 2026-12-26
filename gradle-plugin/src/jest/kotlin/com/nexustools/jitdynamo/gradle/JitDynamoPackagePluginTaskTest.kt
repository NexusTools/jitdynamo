package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.bytecode.DynamoBytecodeOptions
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeReader
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeWriter
import com.nexustools.jitdynamo.bytecode.DynamoIrProfile
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.plugin.DynamoPluginCodec
import com.nexustools.jitdynamo.plugin.DynamoPluginEngine
import com.nexustools.jitdynamo.plugin.DynamoPluginSha256
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files

@JestSuite
val jitDynamoPackagePluginTaskTestSuite = jestSuite("JitDynamoPackagePluginTaskTest") {
    it("packagesVerifiedStrippedJdpFromBytecodeAndExecutesInPluginEngine") {
        val tempDir = Files.createTempDirectory("jitdynamo-jdp-bc").toFile()
        try {
            val fn = DynamoIrBuilder(
                id = "doubleAdd",
                params = listOf(DynamoParamDecl("x", DynamoType.I32)),
                returnType = DynamoType.I32
            ).apply {
                val rX = allocReg(DynamoType.I32)
                val rTwo = allocReg(DynamoType.I32)
                val rThree = allocReg(DynamoType.I32)
                val rProd = allocReg(DynamoType.I32)
                val rRes = allocReg(DynamoType.I32)
                loadParam(rX, 0)
                constI32(rTwo, 2)
                constI32(rThree, 3)
                mulI32(rProd, rX, rTwo)
                addI32(rRes, rProd, rThree)
                ret(rRes)
            }.build()
            val module = DynamoModule(
                name = "main",
                packageName = "com.example.plug",
                sourceFile = "debug/secret/source.kt",
                functions = listOf(fn),
                exports = listOf("doubleAdd")
            )
            val bcWithDebug = DynamoBytecodeWriter.writeModule(
                module,
                DynamoBytecodeOptions(includeDebugInfo = true)
            )
            val bcFile = File(tempDir, "main.dynbc")
            bcFile.writeBytes(bcWithDebug)

            val assetsDir = File(tempDir, "assets").apply { mkdirs() }
            File(assetsDir, "manifest-note.txt").writeText("asset-ok", Charsets.UTF_8)

            val outFile = File(tempDir, "out/sample.jdp")

            val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
            project.plugins.apply(JitDynamoGradlePlugin::class.java)
            val task = project.tasks.named(
                JitDynamoGradlePlugin.TASK_PACKAGE_PLUGIN,
                JitDynamoPackagePluginTask::class.java
            ).get()
            task.pluginId.set("com.example.sample")
            task.displayName.set("Sample Plugin")
            task.pluginVersion.set("0.1.0")
            task.entryModule.set("main")
            task.irProfile.set(DynamoIrProfile.SANDBOXED_PLUGIN)
            task.stripDebugInfo.set(true)
            task.optimizationLevel.set(DynamoOptimizationLevel.O3)
            task.bytecodeFiles.from(bcFile)
            task.assetsDir.set(assetsDir)
            task.outputFile.set(outFile)

            task.packagePlugin()

            expect(outFile.isFile).toBe(true)
            val jdpBytes = outFile.readBytes()
            val decoded = DynamoPluginCodec.decode(jdpBytes)
            expect(decoded.manifest.pluginId).toBe("com.example.sample")
            expect(decoded.manifest.version).toBe("0.1.0")
            expect(decoded.manifest.entryModule).toBe("main")
            expect(decoded.sha256Digest.size).toBe(32)
            expect(decoded.assets["manifest-note.txt"]?.decodeToString()).toBe("asset-ok")

            val packagedMainBc = decoded.modules["main"]
            expect(packagedMainBc).not.toBeNull()
            val roundTrippedModule = DynamoBytecodeReader.readModule(packagedMainBc!!)
            expect(roundTrippedModule.sourceFile).toBe("<unknown>")
            expect(DynamoPluginSha256.digestHex(jdpBytes).length).toBe(64)

            val engine = DynamoPluginEngine()
            try {
                val inst = engine.loadPlugin(jdpBytes)
                expect(inst.invokeEntrypoint("doubleAdd", arrayOf(10))).toBe(23)
                expect(inst.readAsset("manifest-note.txt")?.decodeToString()).toBe("asset-ok")
            } finally {
                engine.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    it("packagesFrontendProviderSourceModulesIntoJdp") {
        val tempDir = Files.createTempDirectory("jitdynamo-jdp-src").toFile()
        try {
            val srcDir = File(tempDir, "src").apply { mkdirs() }
            File(srcDir, "entry.toy").writeText("40+2", Charsets.UTF_8)
            val outFile = File(tempDir, "toy.jdp")

            val provider = object : JitDynamoFrontendProvider {
                override val id: String = "toy-frontend"
                override val fileExtensions: Set<String> = setOf("toy")
                override fun parseAndLower(sourceFile: File, basePackage: String): DynamoModule {
                    val fn = DynamoIrBuilder(
                        id = "answer",
                        params = emptyList(),
                        returnType = DynamoType.I32
                    ).apply {
                        val rOut = allocReg(DynamoType.I32)
                        constI32(rOut, 42)
                        ret(rOut)
                    }.build()
                    return DynamoModule(
                        name = "main",
                        packageName = basePackage,
                        functions = listOf(fn),
                        exports = listOf("answer")
                    )
                }
            }

            val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
            project.plugins.apply(JitDynamoGradlePlugin::class.java)
            val task = project.tasks.named(
                JitDynamoGradlePlugin.TASK_PACKAGE_PLUGIN,
                JitDynamoPackagePluginTask::class.java
            ).get()
            task.pluginId.set("com.example.toy")
            task.pluginVersion.set("2.0.0")
            task.entryModule.set("main")
            task.sourceDirs.from(srcDir)
            task.frontendProviders.set(listOf(provider))
            task.outputFile.set(outFile)

            task.packagePlugin()

            val engine = DynamoPluginEngine()
            try {
                val inst = engine.loadPlugin(outFile.readBytes())
                expect(inst.invokeEntrypoint("answer")).toBe(42)
            } finally {
                engine.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
