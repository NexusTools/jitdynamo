package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.aot.java.JavaSourceEmitter
import com.nexustools.jitdynamo.aot.kotlin.KotlinSourceEmitter
import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoExportDecl
import com.nexustools.jitdynamo.ir.DynamoExportKind
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoReflectionMetadata
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoCallable
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoForeignValue
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoValueAdapter
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class JsForeignStub(
    private val prim: Any? = null,
    private val boolVal: Boolean? = null,
    private val longVal: Long? = null,
    private val doubleVal: Double? = null,
    private val strVal: String? = null,
    private val bytesVal: ByteArray? = null,
    private val listVal: List<Any?>? = null,
    private val mapVal: Map<String, Any?>? = null,
    private val shapeVal: DynamoShapeObject? = null,
    private val callableVal: DynamoCallable? = null
) : DynamoForeignValue {
    override val foreignLanguageTag: String = "js"
    override fun unwrapPrimitiveOrNull(): Any? = prim
    override fun asForeignBool(): Boolean? = boolVal
    override fun asForeignLong(): Long? = longVal
    override fun asForeignDouble(): Double? = doubleVal
    override fun asForeignString(): String? = strVal
    override fun asForeignBytes(): ByteArray? = bytesVal
    override fun asForeignList(): List<Any?>? = listVal
    override fun asForeignMap(): Map<String, Any?>? = mapVal
    override fun asForeignShapeObject(): DynamoShapeObject? = shapeVal
    override fun asForeignCallable(): DynamoCallable? = callableVal
}

private class PhpForeignStub(
    private val prim: Any? = null,
    private val boolVal: Boolean? = null,
    private val longVal: Long? = null,
    private val doubleVal: Double? = null,
    private val strVal: String? = null,
    private val bytesVal: ByteArray? = null,
    private val listVal: List<Any?>? = null,
    private val mapVal: Map<String, Any?>? = null,
    private val shapeVal: DynamoShapeObject? = null,
    private val callableVal: DynamoCallable? = null
) : DynamoForeignValue {
    override val foreignLanguageTag: String = "php"
    override fun unwrapPrimitiveOrNull(): Any? = prim
    override fun asForeignBool(): Boolean? = boolVal
    override fun asForeignLong(): Long? = longVal
    override fun asForeignDouble(): Double? = doubleVal
    override fun asForeignString(): String? = strVal
    override fun asForeignBytes(): ByteArray? = bytesVal
    override fun asForeignList(): List<Any?>? = listVal
    override fun asForeignMap(): Map<String, Any?>? = mapVal
    override fun asForeignShapeObject(): DynamoShapeObject? = shapeVal
    override fun asForeignCallable(): DynamoCallable? = callableVal
}

private class ForeignMapBackedShape(
    override val dynamoShapeId: Int,
    private val backing: LinkedHashMap<String, Any?>
) : DynamoShapeObject, Map<String, Any?> by backing {
    override fun readDynamoSlot(slot: Int): Any? = backing.values.elementAtOrNull(slot)
    override fun writeDynamoSlot(slot: Int, value: Any?) {
        val key = backing.keys.elementAtOrNull(slot) ?: return
        backing[key] = value
    }
    override fun resolveDynamoSlot(name: String): Int = backing.keys.indexOf(name)
    override fun equals(other: Any?): Boolean = backing == other
    override fun hashCode(): Int = backing.hashCode()
    override fun toString(): String = backing.toString()
}

@JestSuite
val polyglotForeignValueAndPackagingSuite = jestSuite("PolyglotForeignValueAndPackagingTest") {
    it("jsAndPhpForeignValuesExchangeAllTypesCleanlyThroughAdapterCodecAndHooks") {
        val jsStr = JsForeignStub(strVal = "from-js")
        val phpStr = PhpForeignStub(strVal = "from-php")
        val jsNumInt = JsForeignStub(longVal = 25L, doubleVal = 25.0)
        val phpNumFloat = PhpForeignStub(longVal = 2L, doubleVal = 2.5)
        val jsBool = JsForeignStub(boolVal = true)
        val phpBool = PhpForeignStub(boolVal = false)
        val jsList = JsForeignStub(listVal = listOf("a", 1L, true))
        val phpAssocMap = PhpForeignStub(mapVal = linkedMapOf("host" to "localhost", "port" to 8080L))
        val phpBytes = PhpForeignStub(bytesVal = byteArrayOf(0x4B, 0x50))

        val nestedPhp = PhpForeignStub(prim = JsForeignStub(prim = "deep-ok"))
        expect(DynamoValueAdapter.toHostValue(nestedPhp)).toBe("deep-ok")

        var deepChain: DynamoForeignValue = JsForeignStub(strVal = "bottom")
        repeat(10) {
            deepChain = PhpForeignStub(prim = deepChain)
        }
        expect(DynamoValueAdapter.toHostValue(deepChain) is DynamoForeignValue).toBe(true)

        expect(DynamoValueAdapter.toHostValue(jsStr)).toBe("from-js")
        expect(DynamoValueAdapter.toHostValue(phpStr)).toBe("from-php")
        expect(DynamoValueAdapter.toHostValue(jsNumInt)).toBe(25L)
        expect(DynamoValueAdapter.toHostValue(phpNumFloat)).toBe(2.5)
        expect(DynamoValueAdapter.toHostValue(jsBool)).toBe(true)
        expect(DynamoValueAdapter.toHostValue(phpBool)).toBe(false)
        expect(DynamoValueAdapter.toHostValue(phpBytes) as ByteArray).toEqual(byteArrayOf(0x4B, 0x50))

        expect(DynamoValueAdapter.toListOrNull(jsList)).toEqual(listOf("a", 1L, true))
        expect(DynamoValueAdapter.toListOrNull(PhpForeignStub(prim = arrayOf(9, 8)))).toEqual(listOf(9, 8))
        expect(DynamoValueAdapter.toListOrNull(setOf(1, 2))).toEqual(listOf(1, 2))
        expect(DynamoValueAdapter.toListOrNull(123)).toBeNull()

        expect(DynamoValueAdapter.toMapOrNull(phpAssocMap)).toEqual(mapOf("host" to "localhost", "port" to 8080L))
        val shapeMap = ForeignMapBackedShape(5, linkedMapOf("k" to "v"))
        expect(DynamoValueAdapter.toMapOrNull(JsForeignStub(shapeVal = shapeMap))).toEqual(mapOf("k" to "v"))
        expect(DynamoValueAdapter.toMapOrNull(mapOf(1 to "one"))).toEqual(mapOf("1" to "one"))
        expect(DynamoValueAdapter.toMapOrNull("not-a-map")).toBeNull()

        val fn = object : DynamoCallable {
            override fun call(receiver: Any?, vararg args: Any?): Any =
                "${DynamoValueAdapter.toHostValue(args[0])}+${DynamoValueAdapter.toHostValue(args[1])}"
        }
        val wrappedCall = PhpForeignStub(callableVal = fn)
        expect(DynamoValueAdapter.toCallableOrNull(wrappedCall)).toBe(fn)
        expect(DynamoValueAdapter.toCallableOrNull(wrappedCall)!!.call(null, jsStr, phpStr)).toBe("from-js+from-php")

        val hooks = DynamoDefaultRuntimeHooks()
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_ADD, jsNumInt, phpNumFloat)).toBe(27.5)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_GT, jsNumInt, phpNumFloat)).toBe(true)
        expect(hooks.dynamicConcat(jsStr, phpStr)).toBe("from-jsfrom-php")
        expect(DynamoValueCodec.toBoolean(jsBool)).toBe(true)
        expect(DynamoValueCodec.toBoolean(phpBool)).toBe(false)
        expect(DynamoValueCodec.toStringValue(phpStr)).toBe("from-php")
    }

    it("multiModulePackagingProducesNonCollidingFilePairsAndCoversWrapperGeneratorBranches") {
        val fnAlpha = DynamoIrBuilder("alpha_fn", "alphaFn", listOf(DynamoParamDecl("x", DynamoType.I64)), DynamoType.I64).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I64)
            loadParam(r0, 0)
            ret(r0)
        }.build()

        val fnBeta = DynamoIrBuilder("beta_fn", "betaFn", listOf(DynamoParamDecl("s", DynamoType.Str)), DynamoType.Str).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.Str)
            loadParam(r0, 0)
            ret(r0)
        }.build()

        val collidingRuntimeCls = DynamoClassDecl(name = "ModAlphaRuntime", packageName = "com.poly.alpha")
        val collidingModuleCls = DynamoClassDecl(name = "ModAlphaModule", packageName = "com.poly.alpha")

        val baseNoZeroArg = DynamoClassDecl(
            name = "BaseReq",
            packageName = "com.poly.alpha",
            modifiers = setOf(DynamoModifier.OPEN),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("BaseReq_init", "<init>", listOf(DynamoParamDecl("id", DynamoType.I64)), DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val sealedDerived = DynamoClassDecl(
            name = "DerivedReq",
            packageName = "com.poly.alpha",
            superClass = "BaseReq",
            modifiers = setOf(DynamoModifier.SEALED),
            annotations = listOf(DynamoAnnotation("Deprecated", mapOf("message" to "use v2"))),
            fields = listOf(
                DynamoFieldDecl(
                    name = "computed",
                    type = DynamoType.Str,
                    getterFunctionId = "alpha_fn",
                    setterFunctionId = "alpha_fn"
                )
            ),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder(
                        "DerivedReq_init",
                        "<init>",
                        listOf(
                            DynamoParamDecl("id", DynamoType.I64),
                            DynamoParamDecl("tag", DynamoType.U8, defaultValue = 7, hasDefaultValue = true),
                            DynamoParamDecl("ratio", DynamoType.F64, defaultValue = Double.NaN, hasDefaultValue = true)
                        ),
                        DynamoType.Void
                    ).apply {
                        createBlock("entry")
                        retVoid()
                    }.build(),
                    superArgCount = 1
                )
            ),
            methods = listOf(
                DynamoMethodDecl(
                    name = "__get",
                    function = DynamoIrBuilder(
                        "DerivedReq_get",
                        "__get",
                        listOf(DynamoParamDecl("k", DynamoType.Str)),
                        DynamoType.Dynamic,
                        reflection = DynamoReflectionMetadata("get", "get", attributes = mapOf("operator" to "get"))
                    ).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.Dynamic)
                        constNull(r)
                        ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    name = "__set",
                    function = DynamoIrBuilder(
                        "DerivedReq_set",
                        "__set",
                        listOf(DynamoParamDecl("k", DynamoType.Str), DynamoParamDecl("v", DynamoType.Dynamic)),
                        DynamoType.Void
                    ).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                ),
                DynamoMethodDecl(
                    name = "sumVararg",
                    function = DynamoIrBuilder(
                        "DerivedReq_sumVararg",
                        "sumVararg",
                        listOf(DynamoParamDecl("nums", DynamoType.ArrayOf(DynamoType.I64), isVariadic = true)),
                        DynamoType.I64
                    ).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.I64)
                        constI64(r, 0L)
                        ret(r)
                    }.build()
                )
            )
        )

        val floatEnum = DynamoEnumDecl(
            name = "FloatScale",
            packageName = "com.poly.alpha",
            backingType = DynamoType.F32,
            entries = listOf(DynamoEnumEntryDecl("MIN", 0.25f), DynamoEnumEntryDecl("MAX", 1.5f)),
            methods = listOf(
                DynamoMethodDecl(
                    "label",
                    function = DynamoIrBuilder("FloatScale_label", "label", returnType = DynamoType.Str).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.Str)
                        constStr(r, "scale")
                        ret(r)
                    }.build()
                )
            )
        )

        val modAlpha = DynamoModule(
            name = "ModAlpha",
            packageName = "com.poly.alpha",
            classes = listOf(collidingRuntimeCls, collidingModuleCls, baseNoZeroArg, sealedDerived),
            enums = listOf(floatEnum),
            functions = listOf(fnAlpha),
            constants = mapOf("INF_POS" to Double.POSITIVE_INFINITY, "INF_NEG" to Double.NEGATIVE_INFINITY, "PI_ALIAS" to 3.14),
            exportDecls = listOf(
                DynamoExportDecl("alphaFn", "alpha_fn", DynamoExportKind.FUNCTION),
                DynamoExportDecl("alphaAlias", "alpha_fn", DynamoExportKind.FUNCTION),
                DynamoExportDecl("PI_EXPORTED", "PI_ALIAS", DynamoExportKind.CONSTANT)
            )
        )

        val modBeta = DynamoModule(
            name = "ModBeta",
            packageName = "com.poly.beta",
            functions = listOf(fnBeta),
            constants = mapOf("VERSION" to "2.0")
        )

        val ktGenO0 = KotlinClassWrapperGenerator(
            aotEmitter = KotlinSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0),
            optimizationLevel = DynamoOptimizationLevel.O0
        )
        val javaGenO0 = JavaClassWrapperGenerator(
            aotEmitter = JavaSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0),
            optimizationLevel = DynamoOptimizationLevel.O0
        )

        val ktAlpha = ktGenO0.generate(modAlpha, DynamoWrapperMode.COMPILED_BACKED)
        val ktBeta = ktGenO0.generate(modBeta, DynamoWrapperMode.COMPILED_BACKED)
        val javaAlpha = javaGenO0.generate(modAlpha, DynamoWrapperMode.COMPILED_BACKED)
        val javaBeta = javaGenO0.generate(modBeta, DynamoWrapperMode.COMPILED_BACKED)

        expect((ktAlpha.keys intersect ktBeta.keys).isEmpty()).toBe(true)
        expect((javaAlpha.keys intersect javaBeta.keys).isEmpty()).toBe(true)

        expect("com/poly/alpha/ModAlphaRuntimeFacade.kt" in ktAlpha).toBe(true)
        expect("com/poly/alpha/ModAlphaModuleFacade.kt" in ktAlpha).toBe(true)
        expect("com/poly/alpha/ModAlphaRuntimeFacade.java" in javaAlpha).toBe(true)
        expect("com/poly/alpha/ModAlphaModuleFacade.java" in javaAlpha).toBe(true)

        val derivedKt = ktAlpha.getValue("com/poly/alpha/DerivedReq.kt")
        expect(derivedKt.contains("sealed class DerivedReq")).toBe(true)
        expect(derivedKt.contains("operator fun get(")).toBe(true)
        expect(derivedKt.contains("operator fun set(")).toBe(true)
        expect(derivedKt.contains("nums.toTypedArray()")).toBe(true)
        expect(derivedKt.contains("Double.NaN")).toBe(true)

        val derivedJava = javaAlpha.getValue("com/poly/alpha/DerivedReq.java")
        expect(derivedJava.contains("super(controller, id);")).toBe(true)
        expect(derivedJava.contains("Double.NaN")).toBe(true)

        val alphaModKt = ktAlpha.getValue("com/poly/alpha/ModAlphaModuleFacade.kt")
        expect(alphaModKt.contains("fun alphaAlias(")).toBe(true)
        expect(alphaModKt.contains("PI_EXPORTED")).toBe(true)

        val standaloneKt = ktGenO0.generate(modBeta, DynamoWrapperMode.STANDALONE_AOT)
        val standaloneJava = javaGenO0.generate(modBeta, DynamoWrapperMode.STANDALONE_AOT)
        expect("com/poly/beta/ModBetaModule.kt" in standaloneKt).toBe(true)
        expect("com/poly/beta/ModBetaModule.java" in standaloneJava).toBe(true)
        expect("com/poly/beta/ModBetaRuntime.kt" in standaloneKt).toBe(false)
    }
}
