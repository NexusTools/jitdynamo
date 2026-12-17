package com.nexustools.jitdynamo.aot.kotlin

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val kotlinStaticHooksTestSuite = jestSuite("KotlinStaticHooksTest") {
    it("classCompanionExposesSetStaticDynamoHooksAndResolveStaticDynamoHooks") {
        val instAdd = DynamoIrBuilder(
            id = "HookedKt_dynAdd",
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

        val pureFn = DynamoIrBuilder(
            id = "PureKt_id",
            name = "id",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I64)
            loadParam(r0, 0)
            ret(r0)
        }.build()

        val hookedCls = DynamoClassDecl(
            name = "HookedKt",
            packageName = "com.example.kthooks",
            methods = listOf(DynamoMethodDecl("dynAdd", function = instAdd))
        )
        val pureCls = DynamoClassDecl(
            name = "PureKt",
            packageName = "com.example.kthooks",
            methods = listOf(DynamoMethodDecl("id", function = pureFn))
        )

        val hookedEnum = DynamoEnumDecl(
            name = "HookedEnum",
            packageName = "com.example.kthooks",
            entries = listOf(DynamoEnumEntryDecl("ALPHA")),
            methods = listOf(
                DynamoMethodDecl(
                    "combine",
                    function = DynamoIrBuilder(
                        "HookedEnum_combine",
                        "combine",
                        listOf(DynamoParamDecl("v", DynamoType.Dynamic)),
                        DynamoType.Dynamic
                    ).apply {
                        createBlock("entry")
                        val r0 = allocReg(DynamoType.Dynamic)
                        val r1 = allocReg(DynamoType.Dynamic)
                        loadParam(r0, 0)
                        dynUnary(DynamoOpcode.DYN_NEG, r1, r0)
                        ret(r1)
                    }.build()
                )
            )
        )

        val module = DynamoModule(
            name = "KtHooksCheck",
            packageName = "com.example.kthooks",
            classes = listOf(hookedCls, pureCls),
            enums = listOf(hookedEnum)
        )

        val emitted = KotlinSourceEmitter().emitModule(module)
        val hookedKt = emitted.getValue("com/example/kthooks/HookedKt.kt")
        expect(hookedKt).toContain("private var __dynamoHooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks? = null")
        expect(hookedKt).toContain("fun setDynamoHooks(hooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks?)")
        expect(hookedKt).toContain("protected fun __resolveDynamoHooks(): com.nexustools.jitdynamo.spi.DynamoRuntimeHooks =")
        expect(hookedKt).toContain("this.__dynamoHooks ?: __resolveStaticDynamoHooks()")
        expect(hookedKt).toContain("companion object {")
        expect(hookedKt).toContain("private var __staticDynamoHooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks? = null")
        expect(hookedKt).toContain("fun setStaticDynamoHooks(hooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks?)")
        expect(hookedKt).toContain("fun __resolveStaticDynamoHooks(): com.nexustools.jitdynamo.spi.DynamoRuntimeHooks =")
        expect(hookedKt).toContain("__staticDynamoHooks ?: __defaultDynamoHooks()")

        val pureKt = emitted.getValue("com/example/kthooks/PureKt.kt")
        expect(pureKt.contains("setStaticDynamoHooks")).toBe(false)
        expect(pureKt.contains("__resolveStaticDynamoHooks")).toBe(false)

        val enumKt = emitted.getValue("com/example/kthooks/HookedEnum.kt")
        expect(enumKt).toContain("fun setDynamoHooks(hooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks?)")
        expect(enumKt).toContain("__staticDynamoHooks ?: __defaultDynamoHooks()")
    }

    it("kotlinEmitterRunsCustomPassesWithO0AndCoversTypeMapperEdges") {
        var customPassCalls = 0
        val pass = object : DynamoIrOptimizationPass {
            override val id: String = "kt-o0-probe"
            override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.PRE_SIMPLIFY
            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                customPassCalls++
                return module
            }
        }
        val fn = DynamoIrBuilder(
            "fn_edge",
            "fn_edge",
            listOf(
                DynamoParamDecl("cb", DynamoType.FunctionType(listOf(DynamoType.I64), DynamoType.Str, isAsync = true)),
                DynamoParamDecl("ref", DynamoType.ByRef(DynamoType.I32))
            ),
            DynamoType.GenericRef("kotlin.collections.Map", listOf(DynamoType.Str, DynamoType.Nullable(DynamoType.I64)))
        ).apply {
            createBlock("entry")
            val rNull = allocReg(DynamoType.Dynamic)
            constNull(rNull)
            ret(rNull)
        }.build()

        val mod = DynamoModule("EdgeMod", "com.example.edge", functions = listOf(fn))
        val emitterO0NoCustom = KotlinSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0)
        emitterO0NoCustom.emitModule(mod)
        expect(customPassCalls).toBe(0)

        val emitterO0Custom = KotlinSourceEmitter(
            optimizationLevel = DynamoOptimizationLevel.O0,
            customPasses = listOf(pass)
        )
        val out = emitterO0Custom.emitModule(mod)
        expect(customPassCalls >= 1).toBe(true) // M1: customPasses execute even at O0
        val callsAfterO0 = customPassCalls
        val scriptKt = out.getValue("com/example/edge/EdgeModModule.kt")
        expect(scriptKt.contains("suspend (Long) -> String") || scriptKt.contains("(Long) -> String")).toBe(true)

        val emitterO1Custom = KotlinSourceEmitter(
            optimizationLevel = DynamoOptimizationLevel.O1,
            customPasses = listOf(pass)
        )
        emitterO1Custom.emitModule(mod)
        expect(customPassCalls >= 1).toBe(true)
    }
}
