package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.File
import java.io.StringWriter
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import javax.tools.ToolProvider

@JestSuite
val javaSourceCompilerVerificationTestSuite = jestSuite("JavaSourceCompilerVerificationTest") {
    it("emittedComplexModuleCompilesWithJavacAndExecutesRealLogic") {
        val iface = DynamoInterfaceDecl(
            name = "Evaluatable",
            packageName = "com.example.aotcheck",
            constants = mapOf("TAG" to "eval"),
            methods = listOf(
                DynamoMethodDecl(
                    "eval",
                    function = DynamoIrBuilder("eval", "eval", listOf(DynamoParamDecl("x", DynamoType.I64)), DynamoType.I64).apply {
                        createBlock("entry")
                        val r0 = allocReg(DynamoType.I64)
                        loadParam(r0, 0)
                        ret(r0)
                    }.build()
                )
            )
        )

        val unitEnum = DynamoEnumDecl(
            name = "Color",
            packageName = "com.example.aotcheck",
            entries = listOf(DynamoEnumEntryDecl("RED"), DynamoEnumEntryDecl("GREEN"))
        )

        val strEnum = DynamoEnumDecl(
            name = "Tag",
            packageName = "com.example.aotcheck",
            backingType = DynamoType.Str,
            entries = listOf(DynamoEnumEntryDecl("FAST", "fast"), DynamoEnumEntryDecl("SAFE", "safe"))
        )

        val nestedAdd = DynamoIrBuilder(
            id = "addCap",
            name = "addCap",
            params = listOf(DynamoParamDecl("x", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic,
            captureNames = listOf("bias"),
            captureIsByRef = booleanArrayOf(false)
        ).apply {
            createBlock("entry")
            val rX = allocReg(DynamoType.Dynamic)
            val rCap = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            loadParam(rX, 0)
            loadEnv(rCap, "bias")
            dynBinary(DynamoOpcode.DYN_ADD, rOut, rX, rCap)
            ret(rOut)
        }.build()

        val evalFn = DynamoIrBuilder(
            id = "Processor_eval",
            name = "eval",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val b0 = createBlock("entry")
            val b1 = createBlock("one")
            val b2 = createBlock("other")
            val rX = allocReg(DynamoType.I64)
            val rBase = allocReg(DynamoType.I64)
            val rRes = allocReg(DynamoType.I64)
            val rThis = allocReg(DynamoType.Ref("com.example.aotcheck.Processor"))
            switchToBlock(b0)
            loadThis(rThis)
            loadParam(rX, 0)
            getField(rBase, rThis, "base")
            switchTable(rX, longArrayOf(1L), intArrayOf(b1), b2)

            switchToBlock(b1)
            addI64(rRes, rBase, rX)
            ret(rRes)

            switchToBlock(b2)
            mulI64(rRes, rBase, rX)
            ret(rRes)
        }.build()

        val dynClosureFn = DynamoIrBuilder(
            id = "Processor_runClosure",
            name = "runClosure",
            params = listOf(DynamoParamDecl("x", DynamoType.Dynamic), DynamoParamDecl("bias", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            addNestedFunction(nestedAdd)
            createBlock("entry")
            val rX = allocReg(DynamoType.Dynamic)
            val rBias = allocReg(DynamoType.Dynamic)
            val rClos = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            loadParam(rX, 0)
            loadParam(rBias, 1)
            makeClosure(rClos, "addCap", intArrayOf(rBias))
            callDynamic(rOut, rClos, intArrayOf(rX))
            ret(rOut)
        }.build()

        val tryCatchFn = DynamoIrBuilder(
            id = "Processor_safeDivide",
            name = "safeDivide",
            params = listOf(DynamoParamDecl("a", DynamoType.Dynamic), DynamoParamDecl("b", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            val bTry = createBlock("tryBlk")
            val bCatch = createBlock("catchBlk")
            val rA = allocReg(DynamoType.Dynamic)
            val rB = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            val rEx = allocReg(DynamoType.Dynamic)
            addTryRegion(bTry, bTry, bCatch, catchReg = 3)

            switchToBlock(bTry)
            loadParam(rA, 0)
            loadParam(rB, 1)
            dynBinary(DynamoOpcode.DYN_DIV, rOut, rA, rB)
            ret(rOut)

            switchToBlock(bCatch)
            catchException(rEx)
            constI64(rOut, -1L)
            ret(rOut)
        }.build()

        val cls = DynamoClassDecl(
            name = "Processor",
            packageName = "com.example.aotcheck",
            interfaces = listOf("com.example.aotcheck.Evaluatable"),
            fields = listOf(
                DynamoFieldDecl("base", DynamoType.I64, DynamoVisibility.PUBLIC, initialValue = 10L, hasExplicitInitializer = true)
            ),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("Processor_init", "<init>", listOf(DynamoParamDecl("b", DynamoType.I64)), DynamoType.Void).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("com.example.aotcheck.Processor"))
                        val rB = allocReg(DynamoType.I64)
                        loadThis(rThis)
                        loadParam(rB, 0)
                        setField(rThis, "base", rB)
                        retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl("eval", function = evalFn),
                DynamoMethodDecl("runClosure", function = dynClosureFn),
                DynamoMethodDecl("safeDivide", function = tryCatchFn)
            )
        )

        val topAdd = DynamoIrBuilder(
            id = "topAdd",
            name = "topAdd",
            params = listOf(DynamoParamDecl("x", DynamoType.I64), DynamoParamDecl("y", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I64)
            val r1 = allocReg(DynamoType.I64)
            val r2 = allocReg(DynamoType.I64)
            loadParam(r0, 0)
            loadParam(r1, 1)
            addI64(r2, r0, r1)
            ret(r2)
        }.build()

        val module = DynamoModule(
            name = "AotCheck",
            packageName = "com.example.aotcheck",
            interfaces = listOf(iface),
            enums = listOf(unitEnum, strEnum),
            classes = listOf(cls),
            functions = listOf(topAdd),
            constants = mapOf("LIMIT" to 100L)
        )

        val emitted = JavaSourceEmitter().emitModule(module)
        val compiler = ToolProvider.getSystemJavaCompiler()
        expect(compiler).toBeNotNull()

        val tmpDir = Files.createTempDirectory("jitdynamo-aotjava-verify").toFile()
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
                val procCls = loader.loadClass("com.example.aotcheck.Processor")
                val proc = procCls.getConstructor(Long::class.javaPrimitiveType).newInstance(10L)
                val evalM = procCls.getMethod("eval", Long::class.javaPrimitiveType)
                expect(evalM.invoke(proc, 1L)).toBe(11L)
                expect(evalM.invoke(proc, 5L)).toBe(50L)

                val runClosM = procCls.getMethod("runClosure", Any::class.java, Any::class.java)
                expect(runClosM.invoke(proc, 10L, 5L)).toBe(15L)

                val safeDivM = procCls.getMethod("safeDivide", Any::class.java, Any::class.java)
                expect(safeDivM.invoke(proc, 20L, 5L)).toBe(4L)
                expect(safeDivM.invoke(proc, 20L, 0L)).toBe(-1L)

                val colorCls = loader.loadClass("com.example.aotcheck.Color")
                expect((colorCls.getMethod("from", String::class.java).invoke(null, "RED") as Enum<*>).name).toBe("RED")
                expect(colorCls.getMethod("tryFrom", String::class.java).invoke(null, null)).toBeNull()

                val tagCls = loader.loadClass("com.example.aotcheck.Tag")
                expect((tagCls.getMethod("from", String::class.java).invoke(null, "fast") as Enum<*>).name).toBe("FAST")
                expect(tagCls.getMethod("tryFrom", String::class.java).invoke(null, "missing")).toBeNull()

                val modCls = loader.loadClass("com.example.aotcheck.AotCheckModule")
                expect(modCls.getMethod("topAdd", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(null, 4L, 5L)).toBe(9L)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("wave2StructuredFlowGeneratorsAsyncAwaitNamespacesAndOpcodesCompileAndExecute") {
        val itemCls = DynamoClassDecl(
            name = "Item",
            packageName = "com.example.w2exec",
            fields = listOf(DynamoFieldDecl("label", DynamoType.Str, DynamoVisibility.PUBLIC, initialValue = "ok", hasExplicitInitializer = true))
        )

        val loopAndTryFinallyFn = DynamoIrBuilder(
            id = "sumWithFinally",
            name = "sumWithFinally",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val bEntry = createBlock("entry")
            val bCond = createBlock("cond")
            val bBody = createBlock("body")
            val bDone = createBlock("done")
            val bCatch = createBlock("catch")
            val bFin = createBlock("fin")

            val rN = allocReg(DynamoType.I64)
            val rI = allocReg(DynamoType.I64)
            val rAcc = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rZero = allocReg(DynamoType.I64)
            val rEx = allocReg(DynamoType.Dynamic)
            val rThis = allocReg(DynamoType.Ref("com.example.w2exec.Runner"))

            addTryRegion(bEntry, bDone, bCatch, finallyBlock = bFin, catchReg = rEx, catchTypeFqn = "java.lang.IllegalStateException")

            switchToBlock(bEntry)
            loadThis(rThis)
            loadParam(rN, 0)
            constI64(rZero, 0L)
            constI64(rI, 1L)
            constI64(rOne, 1L)
            constI64(rAcc, 0L)
            jump(bCond)

            switchToBlock(bCond)
            cmpI64(rCond, rI, rN, DynamoCmpPredicate.LE)
            branchIfTrue(rCond, bBody, bDone)

            switchToBlock(bBody)
            addI64(rAcc, rAcc, rI)
            addI64(rI, rI, rOne)
            jump(bCond)

            switchToBlock(bDone)
            ret(rAcc)

            switchToBlock(bCatch)
            catchException(rEx)
            ret(rZero)

            switchToBlock(bFin)
            constI64(rZero, 99L)
            setField(rThis, "cleanupMark", rZero)
            retVoid()
        }.build()

        val genItemsFn = DynamoIrBuilder(
            id = "emitItems",
            name = "emitItems",
            returnType = DynamoType.Str,
            isGenerator = true
        ).apply {
            val b0 = createBlock("b0")
            val rS = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.Dynamic)
            switchToBlock(b0)
            constStr(rS, "first")
            yieldValue(rOut, rS)
            constStr(rS, "second")
            yieldValue(rOut, rS)
            retVoid()
        }.build()

        val asyncAwaitFn = DynamoIrBuilder(
            id = "awaitDouble",
            name = "awaitDouble",
            params = listOf(DynamoParamDecl("future", DynamoType.Dynamic)),
            returnType = DynamoType.I64,
            isAsync = true
        ).apply {
            createBlock("entry")
            val rIn = allocReg(DynamoType.Dynamic)
            val rAwaited = allocReg(DynamoType.Dynamic)
            val rTwo = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            loadParam(rIn, 0)
            awaitValue(rAwaited, rIn)
            constI64(rTwo, 2L)
            dynBinary(DynamoOpcode.DYN_MUL, rOut, rAwaited, rTwo)
            ret(rOut)
        }.build()

        val concatAndGuardFn = DynamoIrBuilder(
            id = "inspectValue",
            name = "inspectValue",
            params = listOf(
                DynamoParamDecl("candidate", DynamoType.Dynamic),
                DynamoParamDecl("prefix", DynamoType.Str, defaultValue = "pfx", hasDefaultValue = true)
            ),
            returnType = DynamoType.Str
        ).apply {
            val bEntry = createBlock("entry")
            val bIsItem = createBlock("isItem")
            val bNotItem = createBlock("notItem")
            val rCand = allocReg(DynamoType.Dynamic)
            val rPrefix = allocReg(DynamoType.Str)
            val rBytes = allocReg(DynamoType.Dynamic)
            val rRegex = allocReg(DynamoType.Dynamic)
            val rFmt = allocReg(DynamoType.Dynamic)
            val rArt = allocReg(DynamoType.Dynamic)
            val rColon = allocReg(DynamoType.Str)
            val rYes = allocReg(DynamoType.Str)
            val rNo = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.Str)
            val rCheck = allocReg(DynamoType.Bool)

            switchToBlock(bEntry)
            loadParam(rCand, 0)
            loadParam(rPrefix, 1)
            constBytes(rBytes, byteArrayOf(7, 8))
            loadPrecompiledRegex(rRegex, DynamoRegexDescriptor("abc", "", DynamoRegexDialect.ECMASCRIPT))
            loadFormatTemplate(rFmt, DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s"))
            loadPrecompiledObject(rArt, DynamoPrecompiledArtifactDescriptor("meta", "k", emptyMap()))
            constStr(rColon, ":")
            constStr(rYes, "ITEM")
            constStr(rNo, "OTHER")
            dynInstanceOf(rCheck, rCand, rCand, "com.example.w2exec.Item")
            branchIfTrue(rCheck, bIsItem, bNotItem)

            switchToBlock(bIsItem)
            strConcatN(rOut, intArrayOf(rPrefix, rColon, rYes))
            ret(rOut)

            switchToBlock(bNotItem)
            strConcatN(rOut, intArrayOf(rPrefix, rColon, rNo))
            ret(rOut)
        }.build()

        val varargTagsFn = DynamoIrBuilder(
            id = "tagSummary",
            name = "tagSummary",
            params = listOf(
                DynamoParamDecl("head", DynamoType.Str),
                DynamoParamDecl("tags", DynamoType.ArrayOf(DynamoType.Str), isVariadic = true)
            ),
            returnType = DynamoType.Str
        ).apply {
            createBlock("entry")
            val rH = allocReg(DynamoType.Str)
            loadParam(rH, 0)
            ret(rH)
        }.build()

        val runnerCls = DynamoClassDecl(
            name = "Runner",
            packageName = "com.example.w2exec",
            fields = listOf(DynamoFieldDecl("cleanupMark", DynamoType.I64, DynamoVisibility.PUBLIC, initialValue = 0L, hasExplicitInitializer = true)),
            methods = listOf(
                DynamoMethodDecl("sumWithFinally", function = loopAndTryFinallyFn),
                DynamoMethodDecl("emitItems", function = genItemsFn),
                DynamoMethodDecl("awaitDouble", function = asyncAwaitFn),
                DynamoMethodDecl("inspectValue", function = concatAndGuardFn),
                DynamoMethodDecl("tagSummary", function = varargTagsFn)
            )
        )

        val ns = DynamoNamespaceDecl(
            name = "Ns",
            namespaces = listOf(
                DynamoNamespaceDecl(
                    name = "Inner",
                    functions = listOf(
                        DynamoIrBuilder("innerMul", "innerMul", listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64, defaultValue = 10L, hasDefaultValue = true)), DynamoType.I64).apply {
                            createBlock("entry")
                            val rA = allocReg(DynamoType.I64)
                            val rB = allocReg(DynamoType.I64)
                            val rOut = allocReg(DynamoType.I64)
                            loadParam(rA, 0)
                            loadParam(rB, 1)
                            mulI64(rOut, rA, rB)
                            ret(rOut)
                        }.build()
                    )
                )
            )
        )

        val module = DynamoModule(
            name = "Wave2Exec",
            packageName = "com.example.w2exec",
            classes = listOf(itemCls, runnerCls),
            namespaces = listOf(ns)
        )

        val emitted = JavaSourceEmitter().emitModule(module)
        val runnerJava = emitted.getValue("com/example/w2exec/Runner.java")
        expect(runnerJava).toContain("while (")
        expect(runnerJava.contains("switch (__bb)")).toBe(false)
        expect(runnerJava).toContain("instanceof com.example.w2exec.Item")
        expect(runnerJava).toContain("finally {")

        val compiler = ToolProvider.getSystemJavaCompiler()
        expect(compiler).toBeNotNull()
        val tmpDir = Files.createTempDirectory("jitdynamo-w2-java").toFile()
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
                val runnerClass = loader.loadClass("com.example.w2exec.Runner")
                val itemClass = loader.loadClass("com.example.w2exec.Item")
                val runner = runnerClass.getConstructor().newInstance()
                val item = itemClass.getConstructor().newInstance()

                expect(runnerClass.getMethod("sumWithFinally", Long::class.javaPrimitiveType).invoke(runner, 5L)).toBe(15L)
                expect(runnerClass.getField("cleanupMark").getLong(runner)).toBe(99L)

                @Suppress("UNCHECKED_CAST")
                val iter = runnerClass.getMethod("emitItems").invoke(runner) as Iterator<String>
                expect(iter.asSequence().toList()).toEqual(listOf("first", "second"))

                @Suppress("UNCHECKED_CAST")
                val cf = runnerClass.getMethod("awaitDouble", Any::class.java).invoke(runner, CompletableFuture.completedFuture(21L)) as CompletableFuture<Long>
                expect(cf.get()).toBe(42L)

                expect(runnerClass.getMethod("inspectValue", Any::class.java).invoke(runner, item)).toBe("pfx:ITEM")
                expect(runnerClass.getMethod("inspectValue", Any::class.java, String::class.java).invoke(runner, "x", "custom")).toBe("custom:OTHER")
                expect(runnerClass.getMethod("tagSummary", String::class.java, Array<String>::class.java).invoke(runner, "lead", arrayOf("a", "b"))).toBe("lead")

                val innerNsClass = loader.loadClass("com.example.w2exec.Ns\$Inner")
                expect(innerNsClass.getMethod("innerMul", Long::class.javaPrimitiveType).invoke(null, 7L)).toBe(70L)
                expect(innerNsClass.getMethod("innerMul", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(null, 7L, 3L)).toBe(21L)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
