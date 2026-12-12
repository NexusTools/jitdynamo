package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.File
import java.io.StringWriter
import java.net.URLClassLoader
import java.nio.file.Files
import javax.tools.ToolProvider

private class BiasRuntimeHooks(private val addBias: Long) : DynamoDefaultRuntimeHooks() {
    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        if (opcode == DynamoOpcode.DYN_ADD) {
            return DynamoValueCodec.toLong(left) + DynamoValueCodec.toLong(right) + addBias
        }
        return super.dynamicBinary(opcode, left, right)
    }
}

@JestSuite
val javaStaticHooksFallbackVerificationTestSuite = jestSuite("JavaStaticHooksFallbackVerificationTest") {
    it("generatedJavaClassExposesSetStaticDynamoHooksCompilesWithJavacAndEnforcesFallbackChain") {
        val instDynAdd = DynamoIrBuilder(
            id = "HookedCalc_dynAdd",
            name = "dynAdd",
            params = listOf(DynamoParamDecl("a", DynamoType.Dynamic), DynamoParamDecl("b", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val rA = allocReg(DynamoType.Dynamic)
            val rB = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            loadParam(rA, 0)
            loadParam(rB, 1)
            dynBinary(DynamoOpcode.DYN_ADD, rOut, rA, rB)
            ret(rOut)
        }.build()

        val staticDynAdd = DynamoIrBuilder(
            id = "HookedCalc_staticAdd",
            name = "staticAdd",
            params = listOf(DynamoParamDecl("a", DynamoType.Dynamic), DynamoParamDecl("b", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val rA = allocReg(DynamoType.Dynamic)
            val rB = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            loadParam(rA, 0)
            loadParam(rB, 1)
            dynBinary(DynamoOpcode.DYN_ADD, rOut, rA, rB)
            ret(rOut)
        }.build()

        val cls = DynamoClassDecl(
            name = "HookedCalc",
            packageName = "com.example.statichooks",
            methods = listOf(DynamoMethodDecl("dynAdd", function = instDynAdd)),
            staticMethods = listOf(DynamoMethodDecl("staticAdd", function = staticDynAdd))
        )

        val module = DynamoModule(
            name = "StaticHooksVerify",
            packageName = "com.example.statichooks",
            classes = listOf(cls)
        )

        val emitted = JavaSourceEmitter().emitModule(module)
        val javaSource = emitted.getValue("com/example/statichooks/HookedCalc.java")
        expect(javaSource).toContain("public static void setStaticDynamoHooks(com.nexustools.jitdynamo.spi.DynamoRuntimeHooks hooks)")
        expect(javaSource).toContain("protected static com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __resolveStaticDynamoHooks()")
        expect(javaSource).toContain("protected com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __resolveDynamoHooks()")
        expect(javaSource).toContain("return h != null ? h : __resolveStaticDynamoHooks();")
        expect(javaSource).toContain("return h != null ? h : __defaultDynamoHooks();")

        val compiler = ToolProvider.getSystemJavaCompiler()
        expect(compiler).toBeNotNull()

        val tmpDir = Files.createTempDirectory("jitdynamo-static-hooks-java").toFile()
        try {
            val srcDir = File(tmpDir, "src").apply { mkdirs() }
            val outDir = File(tmpDir, "out").apply { mkdirs() }
            val files = emitted.map { (rel, content) ->
                File(srcDir, rel).apply {
                    parentFile?.mkdirs()
                    writeText(content, Charsets.UTF_8)
                }
            }
            val diag = StringWriter()
            compiler.getStandardFileManager(null, null, Charsets.UTF_8).use { fm ->
                val units = fm.getJavaFileObjectsFromFiles(files)
                val opts = listOf("--release", "11", "-classpath", System.getProperty("java.class.path"), "-d", outDir.absolutePath)
                val compiledOk = compiler.getTask(diag, fm, null, opts, null, units).call() == true
                if (!compiledOk) throw AssertionError("javac failed:\n$diag")
                expect(compiledOk).toBe(true)
            }

            URLClassLoader(arrayOf(outDir.toURI().toURL()), DynamoModule::class.java.classLoader).use { loader ->
                val calcCls = loader.loadClass("com.example.statichooks.HookedCalc")
                val setStatic = calcCls.getMethod("setStaticDynamoHooks", DynamoRuntimeHooks::class.java)
                val setInstance = calcCls.getMethod("setDynamoHooks", DynamoRuntimeHooks::class.java)
                val staticAdd = calcCls.getMethod("staticAdd", Any::class.java, Any::class.java)
                val dynAdd = calcCls.getMethod("dynAdd", Any::class.java, Any::class.java)
                val resolveStatic = calcCls.getDeclaredMethod("__resolveStaticDynamoHooks").apply { isAccessible = true }
                val resolveInst = calcCls.getDeclaredMethod("__resolveDynamoHooks").apply { isAccessible = true }
                val resolveDefault = calcCls.getDeclaredMethod("__defaultDynamoHooks").apply { isAccessible = true }

                val inst1 = calcCls.getConstructor().newInstance()
                val inst2 = calcCls.getConstructor().newInstance()
                val defaultHooks = resolveDefault.invoke(null) as DynamoRuntimeHooks

                // 1. Neither instance nor static hooks set -> falls back to __defaultDynamoHooks()
                expect(resolveStatic.invoke(null)).toBe(defaultHooks)
                expect(resolveInst.invoke(inst1)).toBe(defaultHooks)
                expect(staticAdd.invoke(null, 3L, 4L)).toBe(7L)
                expect(dynAdd.invoke(inst1, 3L, 4L)).toBe(7L)

                // 2. setStaticDynamoHooks -> staticAdd & unconfigured instances resolve to __staticDynamoHooks
                val staticHooks = BiasRuntimeHooks(100L)
                setStatic.invoke(null, staticHooks)
                expect(resolveStatic.invoke(null)).toBe(staticHooks)
                expect(resolveInst.invoke(inst1)).toBe(staticHooks)
                expect(resolveInst.invoke(inst2)).toBe(staticHooks)
                expect(staticAdd.invoke(null, 3L, 4L)).toBe(107L)
                expect(dynAdd.invoke(inst1, 3L, 4L)).toBe(107L)

                // 3. setDynamoHooks on inst1 -> inst1 uses this.__dynamoHooks, inst2 & static remain on staticHooks
                val instHooks = BiasRuntimeHooks(1000L)
                setInstance.invoke(inst1, instHooks)
                expect(resolveInst.invoke(inst1)).toBe(instHooks)
                expect(resolveInst.invoke(inst2)).toBe(staticHooks)
                expect(resolveStatic.invoke(null)).toBe(staticHooks)
                expect(dynAdd.invoke(inst1, 3L, 4L)).toBe(1007L)
                expect(dynAdd.invoke(inst2, 3L, 4L)).toBe(107L)
                expect(staticAdd.invoke(null, 3L, 4L)).toBe(107L)

                // 4. Clearing instance hooks falls back to staticHooks; clearing static falls back to defaultHooks
                setInstance.invoke(inst1, null)
                expect(resolveInst.invoke(inst1)).toBe(staticHooks)
                expect(dynAdd.invoke(inst1, 3L, 4L)).toBe(107L)

                setStatic.invoke(null, null)
                expect(resolveStatic.invoke(null)).toBe(defaultHooks)
                expect(resolveInst.invoke(inst1)).toBe(defaultHooks)
                expect(staticAdd.invoke(null, 3L, 4L)).toBe(7L)
                expect(dynAdd.invoke(inst1, 3L, 4L)).toBe(7L)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
