package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.jitdynamo.wrapper.JavaClassWrapperGenerator
import com.nexustools.jitdynamo.wrapper.KotlinClassWrapperGenerator
import org.gradle.api.GradleException
import java.io.File
import java.nio.file.Files
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JitDynamoMultiModuleBridgePackagingTest {
    @Test
    fun emitsNonCollidingMultiModuleBridgesAndPackagesJavaSourcesToJar() {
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
                assertTrue(ktAll.put(path, src) == null, "Collision on $path")
            }
            val bridge = bridgeGen.generateBridge(mod, DynamoWrapperMode.COMPILED_BACKED, ktAll)
            assertNotNull(bridge)
            assertTrue(ktAll.put(bridge.first, bridge.second) == null, "Collision on bridge ${bridge.first}")
            bridgePairs.add(bridge)
        }

        assertEquals("com/acme/alpha/AlphaKitBridge.kt", bridgePairs[0].first)
        assertEquals("com/acme/beta/BetaKitBridge.kt", bridgePairs[1].first)
        assertTrue(bridgePairs[0].second.contains("fun toPair(): Pair<String, Any>"))
        assertTrue(bridgePairs[0].second.contains("fun toPairs(): List<Pair<String, Any>>"))
        assertTrue(bridgePairs[0].second.contains("fun functionPairs(): List<Pair<String, Any>>"))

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
            assertTrue(outJar.isFile)
            JarFile(outJar).use { jf ->
                assertNotNull(jf.getJarEntry("com/acme/alpha/AlphaKitModule.class"))
                assertNotNull(jf.getJarEntry("com/acme/beta/BetaKitModule.class"))
            }

            assertFailsWith<GradleException> {
                packager.packageJavaDirectoryToJar(File(tmpDir, "nonexistent"), outJar)
            }
            val emptyDir = File(tmpDir, "empty").apply { mkdirs() }
            assertFailsWith<GradleException> {
                packager.packageJavaDirectoryToJar(emptyDir, outJar)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
