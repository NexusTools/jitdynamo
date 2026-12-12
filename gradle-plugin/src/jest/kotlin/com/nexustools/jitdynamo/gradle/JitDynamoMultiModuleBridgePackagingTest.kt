package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.jitdynamo.wrapper.JavaClassWrapperGenerator
import com.nexustools.jitdynamo.wrapper.KotlinClassWrapperGenerator
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import org.gradle.api.GradleException
import java.io.File
import java.nio.file.Files
import java.util.jar.JarFile

@JestSuite
val jitDynamoMultiModuleBridgePackagingTestSuite = jestSuite("JitDynamoMultiModuleBridgePackagingTest") {
    it("emitsNonCollidingMultiModuleBridgesAndPackagesJavaSourcesToJar") {
        val mod1 = DynamoModule(
            name = "AlphaKit",
            packageName = "com.acme.alpha",
            functions = listOf(
                DynamoIrBuilder("alphaAdd", "alphaAdd", listOf(DynamoParamDecl("x", DynamoType.I64)), DynamoType.I64).apply {
                    createBlock("entry")
                    val r0 = allocReg(DynamoType.I64)
                    loadParam(r0, 0)
                    ret(r0)
                }.build()
            ),
            constants = mapOf("TAG" to "alpha")
        )
        val mod2 = DynamoModule(
            name = "BetaKit",
            packageName = "com.acme.beta",
            functions = listOf(
                DynamoIrBuilder("betaEcho", "betaEcho", listOf(DynamoParamDecl("s", DynamoType.Str)), DynamoType.Str).apply {
                    createBlock("entry")
                    val r0 = allocReg(DynamoType.Str)
                    loadParam(r0, 0)
                    ret(r0)
                }.build()
            ),
            constants = mapOf("TAG" to "beta")
        )

        val ktGen = KotlinClassWrapperGenerator()
        val bridgeGen = JitDynamoBridgeGenerator()
        val ktAll = LinkedHashMap<String, String>()
        val bridgePairs = ArrayList<Pair<String, String>>()

        for (mod in listOf(mod1, mod2)) {
            val files = ktGen.generate(mod, DynamoWrapperMode.COMPILED_BACKED)
            for ((path, src) in files) {
                expect(ktAll.put(path, src)).toBeNull()
            }
            val bridge = bridgeGen.generateBridge(mod, DynamoWrapperMode.COMPILED_BACKED, ktAll)
            expect(bridge).toBeNotNull()
            expect(ktAll.put(bridge!!.first, bridge.second)).toBeNull()
            bridgePairs.add(bridge)
        }

        expect(bridgePairs[0].first).toBe("com/acme/alpha/AlphaKitBridge.kt")
        expect(bridgePairs[1].first).toBe("com/acme/beta/BetaKitBridge.kt")
        expect(bridgePairs[0].second).toContain("fun toPair(): Pair<String, Any>")
        expect(bridgePairs[0].second).toContain("fun toPairs(): List<Pair<String, Any>>")
        expect(bridgePairs[0].second).toContain("fun functionPairs(): List<Pair<String, Any>>")

        val tmpDir = Files.createTempDirectory("jitdynamo-multimod-jar").toFile()
        try {
            val javaSrcDir = File(tmpDir, "java-src").apply { mkdirs() }
            val javaGen = JavaClassWrapperGenerator()
            for (mod in listOf(mod1, mod2)) {
                val javaFiles = javaGen.generate(mod, DynamoWrapperMode.STANDALONE_AOT)
                for ((rel, src) in javaFiles) {
                    File(javaSrcDir, rel).apply {
                        parentFile?.mkdirs()
                        writeText(src, Charsets.UTF_8)
                    }
                }
            }
            val outJar = File(tmpDir, "poly-modules.jar")
            val packager = JitDynamoJarPackager()
            packager.packageJavaDirectoryToJar(javaSrcDir, outJar)
            expect(outJar.isFile).toBe(true)
            JarFile(outJar).use { jf ->
                expect(jf.getJarEntry("com/acme/alpha/AlphaKitModule.class")).toBeNotNull()
                expect(jf.getJarEntry("com/acme/beta/BetaKitModule.class")).toBeNotNull()
            }

            expect {
                packager.packageJavaDirectoryToJar(File(tmpDir, "nonexistent"), outJar)
            }.toThrow(GradleException::class)
            val emptyDir = File(tmpDir, "empty").apply { mkdirs() }
            expect {
                packager.packageJavaDirectoryToJar(emptyDir, outJar)
            }.toThrow(GradleException::class)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
