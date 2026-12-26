package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.CodeBody
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.ExportEntry
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.ExportKind
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.FuncType
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.FunctionNameEntry
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.GlobalEntry
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.ImportDesc
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.ImportEntry
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.Limits
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.LocalDecl
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.Opcodes
import com.nexustools.jitdynamo.wasm.WasmBinaryWriter.ValueType
import com.nexustools.jitdynamo.wasm.WasmCfgStructurer.WasmCfgNode
import com.nexustools.jitdynamo.wasm.WasmModuleArtifact.CompiledFunctionMeta
import com.nexustools.jitdynamo.wasm.WasmModuleArtifact.IcDescriptor
import com.nexustools.jitdynamo.wasm.WasmModuleArtifact.WasmImportDescriptor
import com.nexustools.jitdynamo.wasm.WasmModuleArtifact.WasmRegKind

/**
 * Compiles verified [DynamoModule] IR (running [DynamoOptimizationPipeline] at [DynamoOptimizationLevel.O3]
 * by default) into a self-contained `.wasm` binary wrapped in [WasmModuleArtifact].
 */
class WasmIrCompiler(
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList(),
    val mathStrategy: WasmMathIntrinsics.Strategy = WasmMathIntrinsics.Strategy.HYBRID_HOST_AND_PURE,
    val enableFuelWatchdog: Boolean = false,
    val enableCooperativeSyscalls: Boolean = false
) {
    private val verifier = DynamoIrVerifier()
    private val structurer = WasmCfgStructurer()

    private class LabelToken(val tag: String)

    private data class ImportSpec(
        val key: String,
        val module: String,
        val name: String,
        val params: List<ValueType>,
        val results: List<ValueType>
    )

    private class ModuleCompileContext(
        val module: DynamoModule,
        val allFunctions: List<DynamoFunctionDecl>,
        val mathStrategy: WasmMathIntrinsics.Strategy
    ) {
        val stringPool = ArrayList<String>()
        val stringIndexMap = HashMap<String, Int>()
        val symbolPool = ArrayList<String>()
        val symbolIndexMap = HashMap<String, Int>()
        val byteBlobPool = ArrayList<ByteArray>()
        val typePool = ArrayList<DynamoType>()
        val typeIndexMap = HashMap<DynamoType, Int>()
        val icDescriptors = ArrayList<IcDescriptor>()
        val icIndexMap = HashMap<Pair<String, String>, Int>()

        val neededImportKeys = LinkedHashSet<String>()
        val neededHelpers = LinkedHashSet<WasmMathIntrinsics.HelperKind>()
        var usesLinearMemory = false
        var usesExcGlobals = false

        val types = ArrayList<FuncType>()
        val typeKeyMap = HashMap<FuncType, Int>()
        val imports = ArrayList<ImportEntry>()
        val importDescriptors = ArrayList<WasmImportDescriptor>()
        val importFuncIndices = HashMap<String, Int>()
        val helperFuncIndices = HashMap<WasmMathIntrinsics.HelperKind, Int>()
        val userFuncIndices = HashMap<String, Int>()
        val userFuncByName = HashMap<String, DynamoFunctionDecl>()
        val userFuncIndexByDeclId = HashMap<String, Int>()

        var arenaLenGlobalIdx = -1
        var activeArenaHandleGlobalIdx = -1
        var excFlagGlobalIdx = -1
        var excHandleGlobalIdx = -1

        var getExcFlagFuncIdx = -1
        var getExcHandleFuncIdx = -1
        var setExcStateFuncIdx = -1
        var setArenaStateFuncIdx = -1

        var usesFuel = false
        var fuelGlobalIdx = -1
        var setFuelFuncIdx = -1
        var getFuelFuncIdx = -1

        var usesCooperative = false
        val suspendingFunctionIds = HashSet<String>()
        val continuationsByFnId = HashMap<String, Map<Int, DynamoInstruction>>()
        var yieldGlobalBase = -1
        var getYieldStatusFuncIdx = -1
        var getYieldInfoFuncIdx = -1
        var setYieldResumeFuncIdx = -1
        var setContFrameFuncIdx = -1
        var resetContinuationFuncIdx = -1

        fun yieldGlobal(slot: Int): Int = yieldGlobalBase + slot

        fun internString(s: String): Int =
            stringIndexMap.getOrPut(s) {
                stringPool.add(s)
                stringPool.lastIndex
            }

        fun internSymbol(s: String): Int =
            symbolIndexMap.getOrPut(s) {
                symbolPool.add(s)
                symbolPool.lastIndex
            }

        fun internBlob(b: ByteArray): Int {
            byteBlobPool.add(b.copyOf())
            return byteBlobPool.lastIndex
        }

        fun internDynamoType(t: DynamoType): Int =
            typeIndexMap.getOrPut(t) {
                typePool.add(t)
                typePool.lastIndex
            }

        fun internIc(fnId: String, slotName: String): Int =
            icIndexMap.getOrPut(fnId to slotName) {
                icDescriptors.add(IcDescriptor(fnId, slotName))
                icDescriptors.lastIndex
            }

        fun internFuncType(params: List<ValueType>, results: List<ValueType>): Int {
            val ft = FuncType(params, results)
            return typeKeyMap.getOrPut(ft) {
                types.add(ft)
                types.lastIndex
            }
        }
    }

    fun compileModule(module: DynamoModule): WasmModuleArtifact {
        verifier.verifyModule(module)
        val effectiveModule = optimizeModule(module)
        val optimizedFunctions = effectiveModule.allFunctions()
        val ctx0 = ModuleCompileContext(effectiveModule, optimizedFunctions, mathStrategy)
        val allFunctions = if (enableCooperativeSyscalls) {
            optimizedFunctions.map { fn -> prepareCooperativeFunction(ctx0, fn) }
        } else {
            optimizedFunctions
        }
        val ctx = ModuleCompileContext(effectiveModule, allFunctions, mathStrategy)
        ctx.usesCooperative = ctx0.usesCooperative
        ctx.suspendingFunctionIds.addAll(ctx0.suspendingFunctionIds)
        ctx.continuationsByFnId.putAll(ctx0.continuationsByFnId)
        ctx.usesFuel = enableFuelWatchdog
        if (ctx.usesCooperative) {
            ctx.usesLinearMemory = true
            ctx.usesExcGlobals = true
            ctx.neededImportKeys.add("dynamo:arg_reset")
            ctx.neededImportKeys.add("dynamo:arg_push")
        }
        if (ctx.usesFuel) {
            ctx.usesExcGlobals = true
            ctx.neededImportKeys.add("dynamo:fuel_exhausted")
        }

        for (fn in allFunctions) {
            if (fn.name !in ctx.userFuncByName) {
                ctx.userFuncByName[fn.name] = fn
            }
        }

        preScanRequirements(ctx)
        allocateTablesAndIndices(ctx)

        val userBodies = ArrayList<CodeBody>(allFunctions.size)
        val functionMetas = ArrayList<CompiledFunctionMeta>(allFunctions.size)
        val usedExportNames = HashSet<String>()
        val exportEntries = ArrayList<ExportEntry>()
        val nameEntries = ArrayList<FunctionNameEntry>()

        for ((fnIdx, fn) in allFunctions.withIndex()) {
            val wasmFuncIdx = ctx.userFuncIndexByDeclId.getValue(fn.id)
            val body = compileFunctionBody(ctx, fnIdx, fn)
            userBodies.add(body)

            val baseExport = sanitizeExportName(fn.id.ifEmpty { fn.name })
            var exportName = baseExport
            var suffix = 1
            while (!usedExportNames.add(exportName)) {
                exportName = "${baseExport}_$suffix"
                suffix++
            }
            exportEntries.add(ExportEntry(exportName, ExportKind.FUNC, wasmFuncIdx))
            nameEntries.add(FunctionNameEntry(wasmFuncIdx, fn.name))

            val paramKinds = fn.params.map { kindOf(it.type) }
            val returnKind = if (fn.returnType == DynamoType.Void) null else kindOf(fn.returnType)
            functionMetas.add(
                CompiledFunctionMeta(
                    id = fn.id,
                    name = fn.name,
                    exportName = exportName,
                    funcIndex = wasmFuncIdx,
                    declaration = fn,
                    paramKinds = paramKinds,
                    returnKind = returnKind,
                    usesExceptionState = !fn.effects.isNoThrow,
                    usesLinearMemory = functionUsesMemory(fn),
                    usesThis = fn.blocks.any { b -> b.instructions.any { it.opcode == DynamoOpcode.LOAD_THIS } },
                    usesCaptures = fn.captureNames.isNotEmpty() || fn.blocks.any { b ->
                        b.instructions.any { it.opcode == DynamoOpcode.LOAD_PARAM && it.immLong >= fn.params.size }
                    },
                    hasSuspendedSyscalls = fn.id in ctx.suspendingFunctionIds
                )
            )
        }

        val allFuncTypeIndices = ArrayList<Int>()
        val allBodies = ArrayList<CodeBody>()

        // 1. Pure-WASM math helpers
        for (helper in ctx.neededHelpers) {
            when (helper) {
                WasmMathIntrinsics.HelperKind.EXP -> {
                    allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.F64), listOf(ValueType.F64)))
                    allBodies.add(WasmMathIntrinsics.buildPureExpHelperBody())
                }
                WasmMathIntrinsics.HelperKind.EXPM1 -> {
                    val expIdx = resolveExpFuncIndex(ctx)
                    allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.F64), listOf(ValueType.F64)))
                    allBodies.add(WasmMathIntrinsics.buildPureExpm1HelperBody(expIdx))
                }
                WasmMathIntrinsics.HelperKind.LOG -> {
                    allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.F64), listOf(ValueType.F64)))
                    allBodies.add(WasmMathIntrinsics.buildPureLogHelperBody())
                }
                WasmMathIntrinsics.HelperKind.TANH -> {
                    val expm1Idx = resolveExpm1FuncIndex(ctx)
                    allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.F64), listOf(ValueType.F64)))
                    allBodies.add(WasmMathIntrinsics.buildPureTanhHelperBody(expm1Idx))
                }
                WasmMathIntrinsics.HelperKind.ERF -> {
                    val expIdx = resolveExpFuncIndex(ctx)
                    allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.F64), listOf(ValueType.F64)))
                    allBodies.add(WasmMathIntrinsics.buildErfHelperBody(expIdx))
                }
                WasmMathIntrinsics.HelperKind.FMA -> {
                    allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.F64, ValueType.F64, ValueType.F64), listOf(ValueType.F64)))
                    allBodies.add(WasmMathIntrinsics.buildFmaHelperBody())
                }
            }
            val hIdx = ctx.helperFuncIndices.getValue(helper)
            nameEntries.add(FunctionNameEntry(hIdx, "__dynamo_${helper.name.lowercase()}"))
        }

        // 2. User functions
        for ((i, fn) in allFunctions.withIndex()) {
            val paramTypes = fn.params.map { kindOf(it.type).toValueType() }
            val resultTypes = if (fn.returnType == DynamoType.Void) emptyList() else listOf(kindOf(fn.returnType).toValueType())
            allFuncTypeIndices.add(ctx.internFuncType(paramTypes, resultTypes))
            allBodies.add(userBodies[i])
        }

        // 3. State helper exports (exception state + arena length/handle)
        if (ctx.usesExcGlobals) {
            allFuncTypeIndices.add(ctx.internFuncType(emptyList(), listOf(ValueType.I32)))
            allBodies.add(buildGetGlobalBody(ctx.excFlagGlobalIdx))
            exportEntries.add(ExportEntry("__get_exc_flag", ExportKind.FUNC, ctx.getExcFlagFuncIdx))

            allFuncTypeIndices.add(ctx.internFuncType(emptyList(), listOf(ValueType.I32)))
            allBodies.add(buildGetGlobalBody(ctx.excHandleGlobalIdx))
            exportEntries.add(ExportEntry("__get_exc_handle", ExportKind.FUNC, ctx.getExcHandleFuncIdx))

            allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.I32, ValueType.I32), emptyList()))
            allBodies.add(buildSetTwoGlobalsBody(ctx.excFlagGlobalIdx, ctx.excHandleGlobalIdx))
            exportEntries.add(ExportEntry("__set_exc_state", ExportKind.FUNC, ctx.setExcStateFuncIdx))
        }

        if (ctx.usesLinearMemory) {
            allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.I32, ValueType.I32), emptyList()))
            allBodies.add(buildSetTwoGlobalsBody(ctx.arenaLenGlobalIdx, ctx.activeArenaHandleGlobalIdx))
            exportEntries.add(ExportEntry("__set_arena_state", ExportKind.FUNC, ctx.setArenaStateFuncIdx))
        }

        if (ctx.usesFuel) {
            allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.I64), emptyList()))
            allBodies.add(buildSetGlobalBody(ctx.fuelGlobalIdx))
            exportEntries.add(ExportEntry("__set_fuel", ExportKind.FUNC, ctx.setFuelFuncIdx))

            allFuncTypeIndices.add(ctx.internFuncType(emptyList(), listOf(ValueType.I64)))
            allBodies.add(buildGetGlobalBody(ctx.fuelGlobalIdx))
            exportEntries.add(ExportEntry("__get_fuel", ExportKind.FUNC, ctx.getFuelFuncIdx))
        }

        if (ctx.usesCooperative) {
            allFuncTypeIndices.add(ctx.internFuncType(emptyList(), listOf(ValueType.I32)))
            allBodies.add(buildGetGlobalBody(ctx.yieldGlobal(YG_STATUS)))
            exportEntries.add(ExportEntry("__get_yield_status", ExportKind.FUNC, ctx.getYieldStatusFuncIdx))

            allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.I32), listOf(ValueType.I32)))
            allBodies.add(buildGetYieldInfoBody(ctx))
            exportEntries.add(ExportEntry("__get_yield_info", ExportKind.FUNC, ctx.getYieldInfoFuncIdx))

            allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.I32, ValueType.I32, ValueType.I32), emptyList()))
            allBodies.add(buildSetYieldResumeBody(ctx))
            exportEntries.add(ExportEntry("__set_yield_resume", ExportKind.FUNC, ctx.setYieldResumeFuncIdx))

            allFuncTypeIndices.add(ctx.internFuncType(listOf(ValueType.I32), emptyList()))
            allBodies.add(buildSetGlobalBody(ctx.yieldGlobal(YG_FRAME_BASE)))
            exportEntries.add(ExportEntry("__set_cont_frame", ExportKind.FUNC, ctx.setContFrameFuncIdx))

            allFuncTypeIndices.add(ctx.internFuncType(emptyList(), emptyList()))
            allBodies.add(buildResetContinuationBody(ctx))
            exportEntries.add(ExportEntry("__reset_continuation", ExportKind.FUNC, ctx.resetContinuationFuncIdx))
        }

        val globals = ArrayList<GlobalEntry>()
        if (ctx.usesLinearMemory) {
            globals.add(GlobalEntry(ValueType.I32, mutable = true, initExpr = WasmBinaryWriter.i32ConstExpr(0)))
            globals.add(GlobalEntry(ValueType.I32, mutable = true, initExpr = WasmBinaryWriter.i32ConstExpr(0)))
        }
        if (ctx.usesExcGlobals) {
            globals.add(GlobalEntry(ValueType.I32, mutable = true, initExpr = WasmBinaryWriter.i32ConstExpr(0)))
            globals.add(GlobalEntry(ValueType.I32, mutable = true, initExpr = WasmBinaryWriter.i32ConstExpr(0)))
        }
        if (ctx.usesFuel) {
            globals.add(GlobalEntry(ValueType.I64, mutable = true, initExpr = WasmBinaryWriter.i64ConstExpr(Long.MAX_VALUE)))
        }
        if (ctx.usesCooperative) {
            repeat(YIELD_GLOBAL_COUNT) {
                globals.add(GlobalEntry(ValueType.I32, mutable = true, initExpr = WasmBinaryWriter.i32ConstExpr(0)))
            }
        }

        val writer = WasmBinaryWriter()
        writer.writeHeader()
        writer.writeTypeSection(ctx.types)
        writer.writeImportSection(ctx.imports)
        writer.writeFunctionSection(allFuncTypeIndices)
        writer.writeGlobalSection(globals)
        writer.writeExportSection(exportEntries)
        writer.writeCodeSection(allBodies)
        writer.writeNameCustomSection(effectiveModule.name, nameEntries)

        return WasmModuleArtifact(
            module = effectiveModule,
            wasmBytes = writer.toByteArray(),
            functions = functionMetas,
            stringPool = ctx.stringPool,
            symbolPool = ctx.symbolPool,
            byteBlobPool = ctx.byteBlobPool,
            typePool = ctx.typePool,
            icDescriptors = ctx.icDescriptors,
            usesLinearMemory = ctx.usesLinearMemory,
            usesExcGlobals = ctx.usesExcGlobals,
            requiredImports = ctx.importDescriptors,
            usesFuelGlobal = ctx.usesFuel,
            usesCooperativeSyscalls = ctx.usesCooperative
        )
    }

    private fun optimizeModule(module: DynamoModule): DynamoModule =
        if (optimizationLevel == DynamoOptimizationLevel.O0 && customPasses.isEmpty()) {
            module
        } else {
            DynamoOptimizationPipeline(
                level = optimizationLevel,
                intrinsicRegistry = intrinsicRegistry,
                customPasses = customPasses
            ).optimizeModule(module)
        }

    private fun preScanRequirements(ctx: ModuleCompileContext) {
        val helperDeps = ArrayList<WasmMathIntrinsics.HelperKind>()
        for (fn in ctx.allFunctions) {
            val fnNoThrow = fn.effects.isNoThrow
            if (!fnNoThrow && fn.tryRegions.isNotEmpty()) {
                ctx.usesExcGlobals = true
            }
            val paramKinds = fn.params.map { kindOf(it.type) }
            val retKind = if (fn.returnType == DynamoType.Void) null else kindOf(fn.returnType)

            for (block in fn.blocks) {
                for (instr in block.instructions) {
                    if (!fnNoThrow && canInstructionThrow(instr, fn)) {
                        ctx.usesExcGlobals = true
                    }
                    scanInstructionRequirements(ctx, fn, instr, paramKinds, retKind, helperDeps)
                }
            }
            for (r in fn.tryRegions) {
                if (r.catchTypeFqn != null) {
                    ctx.neededImportKeys.add("dynamo:matches_exception")
                }
            }
        }
        // Resolve transitive math helper dependencies
        while (helperDeps.isNotEmpty()) {
            val next = helperDeps.removeAt(helperDeps.lastIndex)
            if (ctx.neededHelpers.add(next)) {
                when (next) {
                    WasmMathIntrinsics.HelperKind.EXPM1 -> helperDeps.add(WasmMathIntrinsics.HelperKind.EXP)
                    WasmMathIntrinsics.HelperKind.TANH -> helperDeps.add(WasmMathIntrinsics.HelperKind.EXPM1)
                    WasmMathIntrinsics.HelperKind.ERF -> {
                        if (mathStrategy == WasmMathIntrinsics.Strategy.PURE_WASM_INLINED) {
                            helperDeps.add(WasmMathIntrinsics.HelperKind.EXP)
                        } else {
                            ctx.neededImportKeys.add("math:exp")
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun scanInstructionRequirements(
        ctx: ModuleCompileContext,
        fn: DynamoFunctionDecl,
        instr: DynamoInstruction,
        paramKinds: List<WasmRegKind>,
        retKind: WasmRegKind?,
        helperDeps: MutableList<WasmMathIntrinsics.HelperKind>
    ) {
        fun needBox(kind: WasmRegKind, regType: DynamoType) {
            when (kind) {
                WasmRegKind.I32 -> {
                    if (regType == DynamoType.Bool) ctx.neededImportKeys.add("dynamo:box_bool")
                    else ctx.neededImportKeys.add("dynamo:box_i32")
                }
                WasmRegKind.I64 -> ctx.neededImportKeys.add("dynamo:box_i64")
                WasmRegKind.F32 -> ctx.neededImportKeys.add("dynamo:box_f32")
                WasmRegKind.F64 -> ctx.neededImportKeys.add("dynamo:box_f64")
                WasmRegKind.REF -> Unit
            }
        }

        fun needUnbox(kind: WasmRegKind) {
            when (kind) {
                WasmRegKind.I32 -> ctx.neededImportKeys.add("dynamo:unbox_i32")
                WasmRegKind.I64 -> ctx.neededImportKeys.add("dynamo:unbox_i64")
                WasmRegKind.F32, WasmRegKind.F64 -> ctx.neededImportKeys.add("dynamo:unbox_f64")
                WasmRegKind.REF -> Unit
            }
        }

        fun checkConvert(srcReg: Int, expectedKind: WasmRegKind) {
            if (srcReg < 0) return
            val srcKind = kindOf(fn.registerTypes[srcReg])
            if (srcKind == WasmRegKind.REF && expectedKind != WasmRegKind.REF) {
                needUnbox(expectedKind)
            } else if (srcKind != WasmRegKind.REF && expectedKind == WasmRegKind.REF) {
                needBox(srcKind, fn.registerTypes[srcReg])
            }
        }

        when (instr.opcode) {
            DynamoOpcode.MOVE -> {
                if (instr.srcA >= 0 && instr.dst >= 0) {
                    checkConvert(instr.srcA, kindOf(fn.registerTypes[instr.dst]))
                }
            }
            DynamoOpcode.CONST_STR -> ctx.neededImportKeys.add("dynamo:const_str")
            DynamoOpcode.CONST_BYTES -> ctx.neededImportKeys.add("dynamo:const_bytes")
            DynamoOpcode.LOAD_PRECOMPILED_REGEX -> ctx.neededImportKeys.add("dynamo:load_regex")
            DynamoOpcode.LOAD_FORMAT_TEMPLATE -> ctx.neededImportKeys.add("dynamo:load_template")
            DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> ctx.neededImportKeys.add("dynamo:load_precompiled")
            DynamoOpcode.LOAD_THIS -> ctx.neededImportKeys.add("dynamo:load_this")
            DynamoOpcode.LOAD_PARAM -> {
                val idx = instr.immLong.toInt()
                if (idx >= fn.params.size) {
                    ctx.neededImportKeys.add("dynamo:load_capture")
                    if (instr.dst >= 0 && kindOf(fn.registerTypes[instr.dst]) != WasmRegKind.REF) {
                        needUnbox(kindOf(fn.registerTypes[instr.dst]))
                    }
                } else if (instr.dst >= 0) {
                    val pKind = paramKinds[idx]
                    val dKind = kindOf(fn.registerTypes[instr.dst])
                    if (pKind == WasmRegKind.REF && dKind != WasmRegKind.REF) needUnbox(dKind)
                    if (pKind != WasmRegKind.REF && dKind == WasmRegKind.REF) needBox(pKind, fn.params[idx].type)
                }
            }
            DynamoOpcode.DIV_I32, DynamoOpcode.REM_I32, DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64 -> {
                if (!fn.effects.isNoThrow) {
                    ctx.neededImportKeys.add("dynamo:throw_div_zero")
                }
            }
            DynamoOpcode.BOX -> {
                checkConvert(instr.srcA, WasmRegKind.REF)
                if (instr.typeArg != null) ctx.neededImportKeys.add("dynamo:cast")
            }
            DynamoOpcode.UNBOX -> {
                val dstKind = kindOf(fn.registerTypes[instr.dst])
                if (dstKind == WasmRegKind.REF) {
                    ctx.neededImportKeys.add("dynamo:cast")
                } else {
                    needUnbox(dstKind)
                }
            }
            DynamoOpcode.REM_F64,
            DynamoOpcode.EXP_F64, DynamoOpcode.EXPM1_F64, DynamoOpcode.LOG_F64, DynamoOpcode.LOG1P_F64,
            DynamoOpcode.POW_F64, DynamoOpcode.SIN_F64, DynamoOpcode.COS_F64, DynamoOpcode.TANH_F64,
            DynamoOpcode.SINH_F64, DynamoOpcode.COSH_F64, DynamoOpcode.ATAN2_F64, DynamoOpcode.ERF_F64,
            DynamoOpcode.HYPOT_F64, DynamoOpcode.FMA_F64 -> {
                val helper = WasmMathIntrinsics.pureHelperForOpcode(instr.opcode, mathStrategy)
                if (helper != null) {
                    helperDeps.add(helper)
                } else {
                    val impName = WasmMathIntrinsics.hostMathImportName(instr.opcode)!!
                    ctx.neededImportKeys.add("math:$impName")
                }
            }
            DynamoOpcode.MEM_LOAD_F64, DynamoOpcode.MEM_STORE_F64,
            DynamoOpcode.MEM_LOAD_I32, DynamoOpcode.MEM_STORE_I32,
            DynamoOpcode.MEM_LOAD_I64, DynamoOpcode.MEM_STORE_I64,
            DynamoOpcode.MEM_LOAD_U8, DynamoOpcode.MEM_STORE_U8,
            DynamoOpcode.MEM_COPY, DynamoOpcode.MEM_FILL, DynamoOpcode.MEM_LEN -> {
                ctx.usesLinearMemory = true
                if (!fn.effects.isNoThrow) {
                    ctx.neededImportKeys.add("dynamo:throw_oob")
                }
                val hasHandleBase = (instr.srcA >= 0 && kindOf(fn.registerTypes[instr.srcA]) == WasmRegKind.REF) ||
                    (instr.opcode == DynamoOpcode.MEM_COPY && instr.argRegs.isNotEmpty() &&
                        ((instr.srcA >= 0 && kindOf(fn.registerTypes[instr.srcA]) == WasmRegKind.REF) ||
                            (instr.srcB >= 0 && kindOf(fn.registerTypes[instr.srcB]) == WasmRegKind.REF)))
                if (hasHandleBase) {
                    val memImport = when (instr.opcode) {
                        DynamoOpcode.MEM_LOAD_F64 -> "dynamo:mem_load_f64"
                        DynamoOpcode.MEM_STORE_F64 -> "dynamo:mem_store_f64"
                        DynamoOpcode.MEM_LOAD_I32 -> "dynamo:mem_load_i32"
                        DynamoOpcode.MEM_STORE_I32 -> "dynamo:mem_store_i32"
                        DynamoOpcode.MEM_LOAD_I64 -> "dynamo:mem_load_i64"
                        DynamoOpcode.MEM_STORE_I64 -> "dynamo:mem_store_i64"
                        DynamoOpcode.MEM_LOAD_U8 -> "dynamo:mem_load_u8"
                        DynamoOpcode.MEM_STORE_U8 -> "dynamo:mem_store_u8"
                        DynamoOpcode.MEM_COPY -> "dynamo:mem_copy"
                        DynamoOpcode.MEM_FILL -> "dynamo:mem_fill"
                        else -> "dynamo:mem_len"
                    }
                    ctx.neededImportKeys.add(memImport)
                }
            }
            DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL, DynamoOpcode.DYN_DIV,
            DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW, DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR,
            DynamoOpcode.DYN_BIT_XOR, DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR, DynamoOpcode.DYN_USHR -> {
                ctx.neededImportKeys.add("dynamo:dyn_binary")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
            }
            DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ, DynamoOpcode.DYN_STRICT_NE,
            DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE, DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE,
            DynamoOpcode.DYN_SPACESHIP -> {
                ctx.neededImportKeys.add("dynamo:dyn_compare")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
            }
            DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS, DynamoOpcode.DYN_BIT_NOT, DynamoOpcode.DYN_NOT -> {
                ctx.neededImportKeys.add("dynamo:dyn_unary")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.DYN_CONCAT -> {
                ctx.neededImportKeys.add("dynamo:dyn_concat")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
            }
            DynamoOpcode.STR_CONCAT_N -> {
                ctx.neededImportKeys.add("dynamo:arg_reset")
                ctx.neededImportKeys.add("dynamo:arg_push")
                ctx.neededImportKeys.add("dynamo:str_concat_n")
                for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
            }
            DynamoOpcode.DYN_TO_BOOL -> {
                ctx.neededImportKeys.add("dynamo:to_bool")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.DYN_TYPEOF -> {
                ctx.neededImportKeys.add("dynamo:typeof")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.DYN_INSTANCEOF -> {
                ctx.neededImportKeys.add("dynamo:instanceof")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
            }
            DynamoOpcode.DYN_CAST -> {
                ctx.neededImportKeys.add("dynamo:cast")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.GUARD_TYPE -> {
                ctx.neededImportKeys.add("dynamo:guard_type")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.NEW_OBJECT -> ctx.neededImportKeys.add("dynamo:new_object")
            DynamoOpcode.NEW_ARRAY -> {
                ctx.neededImportKeys.add("dynamo:arg_reset")
                ctx.neededImportKeys.add("dynamo:arg_push")
                ctx.neededImportKeys.add("dynamo:new_array")
                for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
            }
            DynamoOpcode.NEW_INSTANCE -> {
                ctx.neededImportKeys.add("dynamo:arg_reset")
                ctx.neededImportKeys.add("dynamo:arg_push")
                ctx.neededImportKeys.add("dynamo:new_instance")
                for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
            }
            DynamoOpcode.CONSTRUCT -> {
                ctx.neededImportKeys.add("dynamo:arg_reset")
                ctx.neededImportKeys.add("dynamo:arg_push")
                ctx.neededImportKeys.add("dynamo:construct")
                checkConvert(instr.srcA, WasmRegKind.REF)
                for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
            }
            DynamoOpcode.GET_FIELD -> {
                ctx.neededImportKeys.add("dynamo:get_field")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.SET_FIELD -> {
                ctx.neededImportKeys.add("dynamo:set_field")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
            }
            DynamoOpcode.GET_PROP_IC -> {
                ctx.neededImportKeys.add("dynamo:get_prop_ic")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.SET_PROP_IC -> {
                ctx.neededImportKeys.add("dynamo:set_prop_ic")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
            }
            DynamoOpcode.GET_INDEX -> {
                ctx.neededImportKeys.add("dynamo:get_index")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
            }
            DynamoOpcode.SET_INDEX -> {
                ctx.neededImportKeys.add("dynamo:set_index")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
                checkConvert(instr.srcC, WasmRegKind.REF)
            }
            DynamoOpcode.DELETE_PROP -> {
                ctx.neededImportKeys.add("dynamo:delete_prop")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.DELETE_INDEX -> {
                ctx.neededImportKeys.add("dynamo:delete_index")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
            }
            DynamoOpcode.GET_STATIC -> ctx.neededImportKeys.add("dynamo:get_static")
            DynamoOpcode.SET_STATIC -> {
                ctx.neededImportKeys.add("dynamo:set_static")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.ALLOC_CELL -> {
                ctx.neededImportKeys.add("dynamo:alloc_cell")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.LOAD_CELL -> {
                ctx.neededImportKeys.add("dynamo:load_cell")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.STORE_CELL -> {
                ctx.neededImportKeys.add("dynamo:store_cell")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
            }
            DynamoOpcode.LOAD_ENV -> ctx.neededImportKeys.add("dynamo:load_env")
            DynamoOpcode.STORE_ENV -> {
                ctx.neededImportKeys.add("dynamo:store_env")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.DEFINE_ENV -> {
                ctx.neededImportKeys.add("dynamo:define_env")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.CALL_DIRECT -> {
                val targetName = fn.constantPool.symbols[instr.symbolIndex]
                val localTarget = resolveDirectLocalTarget(ctx, targetName, instr.argRegs.size)
                if (localTarget != null) {
                    for ((i, argReg) in instr.argRegs.withIndex()) {
                        checkConvert(argReg, kindOf(localTarget.params[i].type))
                    }
                    if (instr.dst >= 0) {
                        val calleeRet = if (localTarget.returnType == DynamoType.Void) WasmRegKind.REF else kindOf(localTarget.returnType)
                        val dstKind = kindOf(fn.registerTypes[instr.dst])
                        if (calleeRet == WasmRegKind.REF && dstKind != WasmRegKind.REF) needUnbox(dstKind)
                        if (calleeRet != WasmRegKind.REF && dstKind == WasmRegKind.REF) needBox(calleeRet, localTarget.returnType)
                    }
                } else {
                    ctx.neededImportKeys.add("dynamo:arg_reset")
                    ctx.neededImportKeys.add("dynamo:arg_push")
                    ctx.neededImportKeys.add("dynamo:call_direct")
                    for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
                }
            }
            DynamoOpcode.HOST_SYSCALL -> {
                if (ctx.usesCooperative && fn.id in ctx.suspendingFunctionIds) {
                    if (!instr.immBool) {
                        ctx.neededImportKeys.add("dynamo:arg_reset")
                        ctx.neededImportKeys.add("dynamo:arg_push")
                        for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
                    }
                } else if (instr.immBool) {
                    ctx.neededImportKeys.add("dynamo:host_syscall_arena")
                } else {
                    ctx.neededImportKeys.add("dynamo:arg_reset")
                    ctx.neededImportKeys.add("dynamo:arg_push")
                    ctx.neededImportKeys.add("dynamo:host_syscall")
                    for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
                }
                if (instr.dst >= 0) {
                    val dstKind = kindOf(fn.registerTypes[instr.dst])
                    if (!instr.immBool && dstKind != WasmRegKind.REF) needUnbox(dstKind)
                    if (instr.immBool && dstKind == WasmRegKind.REF) needBox(WasmRegKind.I32, DynamoType.I32)
                }
            }
            DynamoOpcode.CALL_VIRTUAL -> {
                ctx.neededImportKeys.add("dynamo:arg_reset")
                ctx.neededImportKeys.add("dynamo:arg_push")
                ctx.neededImportKeys.add("dynamo:call_virtual")
                checkConvert(instr.srcA, WasmRegKind.REF)
                for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
            }
            DynamoOpcode.CALL_METHOD_IC -> {
                ctx.neededImportKeys.add("dynamo:arg_reset")
                ctx.neededImportKeys.add("dynamo:arg_push")
                ctx.neededImportKeys.add("dynamo:call_method_ic")
                checkConvert(instr.srcA, WasmRegKind.REF)
                for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
            }
            DynamoOpcode.CALL_DYNAMIC -> {
                ctx.neededImportKeys.add("dynamo:arg_reset")
                ctx.neededImportKeys.add("dynamo:arg_push")
                ctx.neededImportKeys.add("dynamo:call_dynamic")
                checkConvert(instr.srcA, WasmRegKind.REF)
                checkConvert(instr.srcB, WasmRegKind.REF)
                for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
            }
            DynamoOpcode.MAKE_CLOSURE -> {
                ctx.neededImportKeys.add("dynamo:arg_reset")
                ctx.neededImportKeys.add("dynamo:arg_push")
                ctx.neededImportKeys.add("dynamo:make_closure")
                for (r in instr.argRegs) checkConvert(r, WasmRegKind.REF)
            }
            DynamoOpcode.THROW -> {
                ctx.usesExcGlobals = true
                ctx.neededImportKeys.add("dynamo:throw")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.AWAIT -> {
                ctx.neededImportKeys.add("dynamo:await")
                checkConvert(instr.srcA, WasmRegKind.REF)
            }
            DynamoOpcode.RETURN -> {
                if (retKind != null && instr.srcA >= 0) {
                    checkConvert(instr.srcA, retKind)
                }
            }
            DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE,
            DynamoOpcode.SELECT_I32, DynamoOpcode.SELECT_I64, DynamoOpcode.SELECT_F64 -> {
                val condReg = if (instr.opcode.name.startsWith("SELECT_")) instr.srcC else instr.srcA
                if (condReg >= 0 && kindOf(fn.registerTypes[condReg]) == WasmRegKind.REF) {
                    ctx.neededImportKeys.add("dynamo:to_bool")
                }
            }
            else -> Unit
        }
        // Check dst unboxing/boxing if an op produces REF into primitive dst or vice versa
        if (instr.dst >= 0) {
            val dstKind = kindOf(fn.registerTypes[instr.dst])
            when (instr.opcode) {
                DynamoOpcode.CONST_STR, DynamoOpcode.CONST_BYTES,
                DynamoOpcode.LOAD_PRECOMPILED_REGEX, DynamoOpcode.LOAD_FORMAT_TEMPLATE, DynamoOpcode.LOAD_PRECOMPILED_OBJECT,
                DynamoOpcode.LOAD_THIS, DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL,
                DynamoOpcode.DYN_DIV, DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW,
                DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR, DynamoOpcode.DYN_BIT_XOR,
                DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR, DynamoOpcode.DYN_USHR,
                DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ, DynamoOpcode.DYN_STRICT_NE,
                DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE, DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE,
                DynamoOpcode.DYN_SPACESHIP, DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS,
                DynamoOpcode.DYN_BIT_NOT, DynamoOpcode.DYN_NOT, DynamoOpcode.DYN_CONCAT,
                DynamoOpcode.STR_CONCAT_N, DynamoOpcode.DYN_TYPEOF, DynamoOpcode.DYN_CAST,
                DynamoOpcode.NEW_OBJECT, DynamoOpcode.NEW_ARRAY, DynamoOpcode.NEW_INSTANCE, DynamoOpcode.CONSTRUCT,
                DynamoOpcode.GET_FIELD, DynamoOpcode.GET_PROP_IC, DynamoOpcode.GET_INDEX, DynamoOpcode.GET_STATIC,
                DynamoOpcode.ALLOC_CELL, DynamoOpcode.LOAD_CELL, DynamoOpcode.LOAD_ENV,
                DynamoOpcode.CALL_VIRTUAL, DynamoOpcode.CALL_METHOD_IC, DynamoOpcode.CALL_DYNAMIC,
                DynamoOpcode.MAKE_CLOSURE, DynamoOpcode.CATCH_EXCEPTION, DynamoOpcode.AWAIT -> {
                    if (dstKind != WasmRegKind.REF) needUnbox(dstKind)
                }
                DynamoOpcode.CALL_DIRECT -> {
                    val targetName = fn.constantPool.symbols[instr.symbolIndex]
                    if (resolveDirectLocalTarget(ctx, targetName, instr.argRegs.size) == null && dstKind != WasmRegKind.REF) {
                        needUnbox(dstKind)
                    }
                }
                else -> Unit
            }
        }
    }

    private fun allocateTablesAndIndices(ctx: ModuleCompileContext) {
        if (ctx.usesLinearMemory) {
            ctx.imports.add(ImportEntry("env", "memory", ImportDesc.Memory(Limits(1, null))))
            ctx.importDescriptors.add(WasmImportDescriptor("env", "memory", null, isMemory = true))
        }

        var nextFuncIdx = 0
        for (spec in ALL_IMPORT_SPECS) {
            if (spec.key !in ctx.neededImportKeys) continue
            val ft = FuncType(spec.params, spec.results)
            val typeIdx = ctx.internFuncType(spec.params, spec.results)
            ctx.imports.add(ImportEntry(spec.module, spec.name, ImportDesc.Func(typeIdx)))
            ctx.importDescriptors.add(WasmImportDescriptor(spec.module, spec.name, ft, isMemory = false))
            ctx.importFuncIndices[spec.key] = nextFuncIdx++
        }

        for (helper in ctx.neededHelpers) {
            ctx.helperFuncIndices[helper] = nextFuncIdx++
        }

        for (fn in ctx.allFunctions) {
            val idx = nextFuncIdx++
            ctx.userFuncIndices[fn.id] = idx
            ctx.userFuncIndexByDeclId[fn.id] = idx
        }

        if (ctx.usesExcGlobals) {
            ctx.getExcFlagFuncIdx = nextFuncIdx++
            ctx.getExcHandleFuncIdx = nextFuncIdx++
            ctx.setExcStateFuncIdx = nextFuncIdx++
        }
        if (ctx.usesLinearMemory) {
            ctx.setArenaStateFuncIdx = nextFuncIdx++
        }
        if (ctx.usesFuel) {
            ctx.setFuelFuncIdx = nextFuncIdx++
            ctx.getFuelFuncIdx = nextFuncIdx++
        }
        if (ctx.usesCooperative) {
            ctx.getYieldStatusFuncIdx = nextFuncIdx++
            ctx.getYieldInfoFuncIdx = nextFuncIdx++
            ctx.setYieldResumeFuncIdx = nextFuncIdx++
            ctx.setContFrameFuncIdx = nextFuncIdx++
            ctx.resetContinuationFuncIdx = nextFuncIdx++
        }

        var nextGlobalIdx = 0
        if (ctx.usesLinearMemory) {
            ctx.arenaLenGlobalIdx = nextGlobalIdx++
            ctx.activeArenaHandleGlobalIdx = nextGlobalIdx++
        }
        if (ctx.usesExcGlobals) {
            ctx.excFlagGlobalIdx = nextGlobalIdx++
            ctx.excHandleGlobalIdx = nextGlobalIdx++
        }
        if (ctx.usesFuel) {
            ctx.fuelGlobalIdx = nextGlobalIdx++
        }
        if (ctx.usesCooperative) {
            ctx.yieldGlobalBase = nextGlobalIdx
            nextGlobalIdx += YIELD_GLOBAL_COUNT
        }
    }

    private fun compileFunctionBody(
        ctx: ModuleCompileContext,
        fnIdx: Int,
        fn: DynamoFunctionDecl
    ): CodeBody {
        val structured = structurer.structure(fn, forceCooperativeDispatcher = fn.id in ctx.suspendingFunctionIds)
        val w = WasmBinaryWriter()
        val paramCount = fn.params.size
        val regCount = fn.registerCount
        val baseScratch = paramCount + regCount

        // Scratch locals:
        // 0..2: i32 (tmpI32_0, tmpI32_1, tmpI32_2)
        // 3: i32 (pcLocal), 4: i32 (pendingAction), 5: i32 (pendingTarget), 6: i32 (savedExcFlag), 7: i32 (savedExcHandle)
        // 8..9: i64 (tmpI64_0, tmpI64_1)
        // 10: f64 (tmpF64_0)
        // 11..14: pendingRet (i32, i64, f32, f64)
        val tmpI32_0 = baseScratch + 0
        val tmpI32_1 = baseScratch + 1
        val tmpI32_2 = baseScratch + 2
        val pcLocal = baseScratch + 3
        val pendingActionLocal = baseScratch + 4
        val pendingTargetLocal = baseScratch + 5
        val savedExcFlagLocal = baseScratch + 6
        val savedExcHandleLocal = baseScratch + 7
        val tmpI64_0 = baseScratch + 8
        val tmpI64_1 = baseScratch + 9
        val tmpF64_0 = baseScratch + 10
        val pendingRetI32 = baseScratch + 11
        val pendingRetI64 = baseScratch + 12
        val pendingRetF32 = baseScratch + 13
        val pendingRetF64 = baseScratch + 14

        val locals = ArrayList<LocalDecl>()
        for (r in 0 until regCount) {
            locals.add(LocalDecl(1, kindOf(fn.registerTypes[r]).toValueType()))
        }
        locals.add(LocalDecl(8, ValueType.I32))
        locals.add(LocalDecl(2, ValueType.I64))
        locals.add(LocalDecl(1, ValueType.F64))
        locals.add(LocalDecl(1, ValueType.I32))
        locals.add(LocalDecl(1, ValueType.I64))
        locals.add(LocalDecl(1, ValueType.F32))
        locals.add(LocalDecl(1, ValueType.F64))

        val regKinds = Array(regCount) { r -> kindOf(fn.registerTypes[r]) }
        val fnReturnKind = if (fn.returnType == DynamoType.Void) null else kindOf(fn.returnType)
        val labelStack = ArrayList<LabelToken>()
        val loopBreakStack = ArrayList<LabelToken>()
        val loopContinueStack = ArrayList<LabelToken>()
        val multiExitStack = ArrayList<List<LabelToken>>()
        val tryCatchStack = ArrayList<LabelToken>()

        fun regLocal(r: Int): Int = paramCount + r

        fun depthOf(tok: LabelToken): Int {
            val idx = labelStack.lastIndexOf(tok)
            if (idx < 0) throw DynamoException(fn, "Internal WASM label resolution error for '${tok.tag}'")
            return labelStack.lastIndex - idx
        }

        fun pushBlock(tok: LabelToken) {
            w.writeByte(Opcodes.BLOCK)
            w.writeByte(ValueType.VOID_BLOCK)
            labelStack.add(tok)
        }

        fun pushLoop(tok: LabelToken) {
            w.writeByte(Opcodes.LOOP)
            w.writeByte(ValueType.VOID_BLOCK)
            labelStack.add(tok)
        }

        fun pushIf(tok: LabelToken) {
            w.writeByte(Opcodes.IF)
            w.writeByte(ValueType.VOID_BLOCK)
            labelStack.add(tok)
        }

        fun emitElse() {
            w.writeByte(Opcodes.ELSE)
        }

        fun popEnd() {
            w.writeByte(Opcodes.END)
            labelStack.removeAt(labelStack.lastIndex)
        }

        fun emitBr(tok: LabelToken) {
            w.writeByte(Opcodes.BR)
            w.writeU32(depthOf(tok))
        }

        fun emitBrIf(tok: LabelToken) {
            w.writeByte(Opcodes.BR_IF)
            w.writeU32(depthOf(tok))
        }

        fun emitDefaultReturnVal() {
            when (fnReturnKind) {
                WasmRegKind.I32, WasmRegKind.REF -> { w.writeByte(Opcodes.I32_CONST); w.writeS32(0) }
                WasmRegKind.I64 -> { w.writeByte(Opcodes.I64_CONST); w.writeS64(0L) }
                WasmRegKind.F32 -> { w.writeByte(Opcodes.F32_CONST); w.writeF32(0.0f) }
                WasmRegKind.F64 -> { w.writeByte(Opcodes.F64_CONST); w.writeF64(0.0) }
                null -> Unit
            }
        }

        fun emitCallImport(key: String) {
            val idx = ctx.importFuncIndices.getValue(key)
            w.writeByte(Opcodes.CALL)
            w.writeU32(idx)
        }

        fun emitFuelTick() {
            if (!ctx.usesFuel) return
            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.fuelGlobalIdx)
            w.writeByte(Opcodes.I64_CONST); w.writeS64(1L)
            w.writeByte(Opcodes.I64_SUB)
            w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.fuelGlobalIdx)
            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.fuelGlobalIdx)
            w.writeByte(Opcodes.I64_CONST); w.writeS64(0L)
            w.writeByte(Opcodes.I64_LE_S)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            emitCallImport("dynamo:fuel_exhausted")
            if (ctx.usesCooperative) {
                w.writeByte(Opcodes.I32_CONST); w.writeS32(STATUS_FUEL_EXHAUSTED)
                w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.yieldGlobal(YG_STATUS))
            }
            emitDefaultReturnVal()
            w.writeByte(Opcodes.RETURN)
            w.writeByte(Opcodes.END)
        }

        fun emitBoxFromKind(kind: WasmRegKind, type: DynamoType) {
            when (kind) {
                WasmRegKind.I32 -> {
                    if (type == DynamoType.Bool) {
                        emitCallImport("dynamo:box_bool")
                    } else {
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(typeBoxTag(type))
                        emitCallImport("dynamo:box_i32")
                    }
                }
                WasmRegKind.I64 -> emitCallImport("dynamo:box_i64")
                WasmRegKind.F32 -> emitCallImport("dynamo:box_f32")
                WasmRegKind.F64 -> emitCallImport("dynamo:box_f64")
                WasmRegKind.REF -> Unit
            }
        }

        fun emitConvertStack(from: WasmRegKind, fromType: DynamoType, to: WasmRegKind, toType: DynamoType) {
            if (from == to) {
                if (to == WasmRegKind.I32) {
                    when (toType) {
                        DynamoType.U8 -> { w.writeByte(Opcodes.I32_CONST); w.writeS32(0xFF); w.writeByte(Opcodes.I32_AND) }
                        DynamoType.I8 -> { w.writeByte(Opcodes.I32_EXTEND8_S) }
                        DynamoType.I16 -> { w.writeByte(Opcodes.I32_EXTEND16_S) }
                        DynamoType.Bool -> if (fromType != DynamoType.Bool) {
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(0); w.writeByte(Opcodes.I32_NE)
                        }
                        else -> Unit
                    }
                }
                return
            }
            when {
                from == WasmRegKind.REF -> {
                    when (to) {
                        WasmRegKind.I32 -> emitCallImport("dynamo:unbox_i32")
                        WasmRegKind.I64 -> emitCallImport("dynamo:unbox_i64")
                        WasmRegKind.F32 -> { emitCallImport("dynamo:unbox_f64"); w.writeByte(Opcodes.F32_DEMOTE_F64) }
                        WasmRegKind.F64 -> emitCallImport("dynamo:unbox_f64")
                        WasmRegKind.REF -> Unit
                    }
                }
                to == WasmRegKind.REF -> emitBoxFromKind(from, fromType)
                from == WasmRegKind.I32 && to == WasmRegKind.I64 -> {
                    if (fromType == DynamoType.U8) w.writeByte(Opcodes.I64_EXTEND_I32_U)
                    else w.writeByte(Opcodes.I64_EXTEND_I32_S)
                }
                from == WasmRegKind.I32 && to == WasmRegKind.F32 -> {
                    if (fromType == DynamoType.U8) w.writeByte(Opcodes.F32_CONVERT_I32_U)
                    else w.writeByte(Opcodes.F32_CONVERT_I32_S)
                }
                from == WasmRegKind.I32 && to == WasmRegKind.F64 -> {
                    if (fromType == DynamoType.U8) w.writeByte(Opcodes.F64_CONVERT_I32_U)
                    else w.writeByte(Opcodes.F64_CONVERT_I32_S)
                }
                from == WasmRegKind.I64 && to == WasmRegKind.I32 -> w.writeByte(Opcodes.I32_WRAP_I64)
                from == WasmRegKind.I64 && to == WasmRegKind.F32 -> w.writeByte(Opcodes.F32_CONVERT_I64_S)
                from == WasmRegKind.I64 && to == WasmRegKind.F64 -> w.writeByte(Opcodes.F64_CONVERT_I64_S)
                from == WasmRegKind.F32 && to == WasmRegKind.I32 -> w.writeMiscOp(Opcodes.MISC_I32_TRUNC_SAT_F32_S)
                from == WasmRegKind.F32 && to == WasmRegKind.I64 -> w.writeMiscOp(Opcodes.MISC_I64_TRUNC_SAT_F32_S)
                from == WasmRegKind.F32 && to == WasmRegKind.F64 -> w.writeByte(Opcodes.F64_PROMOTE_F32)
                from == WasmRegKind.F64 && to == WasmRegKind.I32 -> w.writeMiscOp(Opcodes.MISC_I32_TRUNC_SAT_F64_S)
                from == WasmRegKind.F64 && to == WasmRegKind.I64 -> w.writeMiscOp(Opcodes.MISC_I64_TRUNC_SAT_F64_S)
                from == WasmRegKind.F64 && to == WasmRegKind.F32 -> w.writeByte(Opcodes.F32_DEMOTE_F64)
            }
            if (to == WasmRegKind.I32 && from != to) {
                when (toType) {
                    DynamoType.U8 -> { w.writeByte(Opcodes.I32_CONST); w.writeS32(0xFF); w.writeByte(Opcodes.I32_AND) }
                    DynamoType.I8 -> { w.writeByte(Opcodes.I32_EXTEND8_S) }
                    DynamoType.I16 -> { w.writeByte(Opcodes.I32_EXTEND16_S) }
                    DynamoType.Bool -> { w.writeByte(Opcodes.I32_CONST); w.writeS32(0); w.writeByte(Opcodes.I32_NE) }
                    else -> Unit
                }
            }
        }

        fun emitReadAs(reg: Int, targetKind: WasmRegKind, targetType: DynamoType = DynamoType.Dynamic) {
            if (reg < 0) {
                when (targetKind) {
                    WasmRegKind.I32, WasmRegKind.REF -> { w.writeByte(Opcodes.I32_CONST); w.writeS32(0) }
                    WasmRegKind.I64 -> { w.writeByte(Opcodes.I64_CONST); w.writeS64(0L) }
                    WasmRegKind.F32 -> { w.writeByte(Opcodes.F32_CONST); w.writeF32(0.0f) }
                    WasmRegKind.F64 -> { w.writeByte(Opcodes.F64_CONST); w.writeF64(0.0) }
                }
                return
            }
            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(regLocal(reg))
            emitConvertStack(regKinds[reg], fn.registerTypes[reg], targetKind, targetType)
        }

        fun emitWriteFromStack(dstReg: Int, stackKind: WasmRegKind, stackType: DynamoType = DynamoType.Dynamic) {
            if (dstReg < 0) {
                w.writeByte(Opcodes.DROP)
                return
            }
            emitConvertStack(stackKind, stackType, regKinds[dstReg], fn.registerTypes[dstReg])
            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(regLocal(dstReg))
        }

        fun emitConditionAsI32(reg: Int) {
            val k = regKinds[reg]
            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(regLocal(reg))
            when (k) {
                WasmRegKind.I32 -> { w.writeByte(Opcodes.I32_CONST); w.writeS32(0); w.writeByte(Opcodes.I32_NE) }
                WasmRegKind.I64 -> { w.writeByte(Opcodes.I64_CONST); w.writeS64(0L); w.writeByte(Opcodes.I64_NE) }
                WasmRegKind.F32 -> { w.writeByte(Opcodes.F32_CONST); w.writeF32(0.0f); w.writeByte(Opcodes.F32_NE) }
                WasmRegKind.F64 -> { w.writeByte(Opcodes.F64_CONST); w.writeF64(0.0); w.writeByte(Opcodes.F64_NE) }
                WasmRegKind.REF -> emitCallImport("dynamo:to_bool")
            }
        }

        fun emitExcCheck(onExc: (() -> Unit)? = null) {
            if (fn.effects.isNoThrow || !ctx.usesExcGlobals) return
            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.excFlagGlobalIdx)
            val ifTok = LabelToken("exc_chk")
            pushIf(ifTok)
            if (onExc != null) {
                onExc()
            } else if (tryCatchStack.isNotEmpty()) {
                emitBr(tryCatchStack.last())
            } else {
                emitDefaultReturnVal()
                w.writeByte(Opcodes.RETURN)
            }
            popEnd()
        }

        fun emitArenaBoundsCheck(offsetLocal: Int, width: Int, onExc: (() -> Unit)? = null) {
            if (fn.effects.isNoThrow) return
            // OOB if offset < 0 || (offset + width) >_u $arena_byte_len || width >_u $arena_byte_len
            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(offsetLocal)
            w.writeByte(Opcodes.I32_CONST); w.writeS32(0); w.writeByte(Opcodes.I32_LT_S)
            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(offsetLocal)
            w.writeByte(Opcodes.I32_CONST); w.writeS32(width); w.writeByte(Opcodes.I32_ADD)
            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx)
            w.writeByte(Opcodes.I32_GT_U)
            w.writeByte(Opcodes.I32_OR)
            // Also guard wrap-around if offset + width overflowed 32-bit signed/unsigned
            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(offsetLocal)
            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx)
            w.writeByte(Opcodes.I32_GT_U)
            w.writeByte(Opcodes.I32_OR)
            val oobIf = LabelToken("oob")
            pushIf(oobIf)
            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(offsetLocal)
            w.writeByte(Opcodes.I32_CONST); w.writeS32(width)
            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx)
            emitCallImport("dynamo:throw_oob")
            if (onExc != null) {
                onExc()
            } else if (tryCatchStack.isNotEmpty()) {
                emitBr(tryCatchStack.last())
            } else {
                emitDefaultReturnVal()
                w.writeByte(Opcodes.RETURN)
            }
            popEnd()
        }

        fun emitArenaOffsetInto(baseReg: Int, idxReg: Int, immLong: Long, targetLocal: Int) {
            val scale = DynamoMemoryFlags.byteScale(immLong)
            val effectiveScale = if (scale > 0) scale else 1
            emitReadAs(idxReg, WasmRegKind.I32)
            if (effectiveScale != 1) {
                w.writeByte(Opcodes.I32_CONST); w.writeS32(effectiveScale)
                w.writeByte(Opcodes.I32_MUL)
            }
            if (baseReg >= 0 && regKinds[baseReg] != WasmRegKind.REF) {
                emitReadAs(baseReg, WasmRegKind.I32)
                w.writeByte(Opcodes.I32_ADD)
            }
            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(targetLocal)
        }

        fun emitMemoryInstruction(instr: DynamoInstruction, onExc: (() -> Unit)? = null) {
            when (instr.opcode) {
                DynamoOpcode.MEM_LEN -> {
                    val scale = DynamoMemoryFlags.byteScale(instr.immLong)
                    val isHandleBase = instr.srcA >= 0 && regKinds[instr.srcA] == WasmRegKind.REF
                    if (isHandleBase) {
                        // If handle == 0 || handle == active_arena_handle -> direct, else dyn_mem_len
                        emitReadAs(instr.srcA, WasmRegKind.REF)
                        w.writeByte(Opcodes.LOCAL_TEE); w.writeU32(tmpI32_0)
                        w.writeByte(Opcodes.I32_EQZ)
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                        w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.activeArenaHandleGlobalIdx)
                        w.writeByte(Opcodes.I32_EQ)
                        w.writeByte(Opcodes.I32_OR)
                        val ifArena = LabelToken("mem_len_arena")
                        pushIf(ifArena)
                        w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx)
                        if (scale > 1) {
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(scale)
                            w.writeByte(Opcodes.I32_DIV_S)
                        }
                        emitWriteFromStack(instr.dst, WasmRegKind.I32)
                        emitElse()
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                        w.writeByte(Opcodes.I64_CONST); w.writeS64(instr.immLong)
                        emitCallImport("dynamo:mem_len")
                        emitWriteFromStack(instr.dst, WasmRegKind.I64)
                        popEnd()
                    } else {
                        w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx)
                        if (scale > 1) {
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(scale)
                            w.writeByte(Opcodes.I32_DIV_S)
                        }
                        emitWriteFromStack(instr.dst, WasmRegKind.I32)
                    }
                }
                DynamoOpcode.UDIV_I32 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I32)
                    emitReadAs(instr.srcB, WasmRegKind.I32)
                    w.writeByte(Opcodes.I32_DIV_U)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                }
                DynamoOpcode.UREM_I32 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I32)
                    emitReadAs(instr.srcB, WasmRegKind.I32)
                    w.writeByte(Opcodes.I32_REM_U)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                }
                DynamoOpcode.UDIV_I64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I64)
                    emitReadAs(instr.srcB, WasmRegKind.I64)
                    w.writeByte(Opcodes.I64_DIV_U)
                    emitWriteFromStack(instr.dst, WasmRegKind.I64)
                }
                DynamoOpcode.UREM_I64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I64)
                    emitReadAs(instr.srcB, WasmRegKind.I64)
                    w.writeByte(Opcodes.I64_REM_U)
                    emitWriteFromStack(instr.dst, WasmRegKind.I64)
                }
                DynamoOpcode.CMP_U32 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I32)
                    emitReadAs(instr.srcB, WasmRegKind.I32)
                    w.writeByte(
                        when (instr.predicate) {
                            DynamoCmpPredicate.EQ -> Opcodes.I32_EQ
                            DynamoCmpPredicate.NE -> Opcodes.I32_NE
                            DynamoCmpPredicate.LT -> Opcodes.I32_LT_U
                            DynamoCmpPredicate.LE -> Opcodes.I32_LE_U
                            DynamoCmpPredicate.GT -> Opcodes.I32_GT_U
                            DynamoCmpPredicate.GE -> Opcodes.I32_GE_U
                            null -> Opcodes.I32_EQ
                        }
                    )
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                }
                DynamoOpcode.CMP_U64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I64)
                    emitReadAs(instr.srcB, WasmRegKind.I64)
                    w.writeByte(
                        when (instr.predicate) {
                            DynamoCmpPredicate.EQ -> Opcodes.I64_EQ
                            DynamoCmpPredicate.NE -> Opcodes.I64_NE
                            DynamoCmpPredicate.LT -> Opcodes.I64_LT_U
                            DynamoCmpPredicate.LE -> Opcodes.I64_LE_U
                            DynamoCmpPredicate.GT -> Opcodes.I64_GT_U
                            DynamoCmpPredicate.GE -> Opcodes.I64_GE_U
                            null -> Opcodes.I64_EQ
                        }
                    )
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                }
                DynamoOpcode.F64_TO_F32 -> {
                    emitReadAs(instr.srcA, WasmRegKind.F64)
                    w.writeByte(Opcodes.F32_DEMOTE_F64)
                    w.writeByte(Opcodes.F64_PROMOTE_F32)
                    emitWriteFromStack(instr.dst, WasmRegKind.F64)
                }
                DynamoOpcode.F32_TO_F64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.F64)
                    emitWriteFromStack(instr.dst, WasmRegKind.F64)
                }
                DynamoOpcode.MEM_LOAD_I8 -> {
                    emitArenaOffsetInto(instr.srcA, instr.srcB, instr.immLong, tmpI32_1)
                    emitArenaBoundsCheck(tmpI32_1, 1, onExc)
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                    w.writeByte(Opcodes.I32_LOAD8_S); w.writeMemArg(0, 0)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                }
                DynamoOpcode.MEM_LOAD_I16 -> {
                    emitArenaOffsetInto(instr.srcA, instr.srcB, instr.immLong, tmpI32_1)
                    emitArenaBoundsCheck(tmpI32_1, 2, onExc)
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                    w.writeByte(Opcodes.I32_LOAD16_S); w.writeMemArg(0, 0)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                }
                DynamoOpcode.MEM_LOAD_U16 -> {
                    emitArenaOffsetInto(instr.srcA, instr.srcB, instr.immLong, tmpI32_1)
                    emitArenaBoundsCheck(tmpI32_1, 2, onExc)
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                    w.writeByte(Opcodes.I32_LOAD16_U); w.writeMemArg(0, 0)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                }
                DynamoOpcode.MEM_LOAD_F32 -> {
                    emitArenaOffsetInto(instr.srcA, instr.srcB, instr.immLong, tmpI32_1)
                    emitArenaBoundsCheck(tmpI32_1, 4, onExc)
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                    w.writeByte(Opcodes.F32_LOAD); w.writeMemArg(0, 0)
                    w.writeByte(Opcodes.F64_PROMOTE_F32)
                    emitWriteFromStack(instr.dst, WasmRegKind.F64)
                }
                DynamoOpcode.MEM_STORE_I16 -> {
                    emitArenaOffsetInto(instr.srcA, instr.srcB, instr.immLong, tmpI32_1)
                    emitArenaBoundsCheck(tmpI32_1, 2, onExc)
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                    emitReadAs(instr.srcC, WasmRegKind.I32)
                    w.writeByte(Opcodes.I32_STORE16); w.writeMemArg(0, 0)
                }
                DynamoOpcode.MEM_STORE_F32 -> {
                    emitArenaOffsetInto(instr.srcA, instr.srcB, instr.immLong, tmpI32_1)
                    emitArenaBoundsCheck(tmpI32_1, 4, onExc)
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                    emitReadAs(instr.srcC, WasmRegKind.F64)
                    w.writeByte(Opcodes.F32_DEMOTE_F64)
                    w.writeByte(Opcodes.F32_STORE); w.writeMemArg(0, 0)
                }
                DynamoOpcode.MEM_GROW -> {
                    emitReadAs(instr.srcB, WasmRegKind.I32)
                    w.writeByte(Opcodes.MEMORY_GROW)
                    w.writeByte(0x00)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                }
                DynamoOpcode.CALL_INDIRECT_TABLE -> {
                    for (arg in instr.argRegs) {
                        emitReadAs(arg, WasmRegKind.REF)
                    }
                    emitReadAs(instr.srcA, WasmRegKind.I32)
                    w.writeByte(Opcodes.CALL_INDIRECT)
                    w.writeU32(instr.immLong.toInt())
                    w.writeByte(0x00)
                    if (instr.dst >= 0) {
                        emitWriteFromStack(instr.dst, WasmRegKind.REF)
                    }
                }
                DynamoOpcode.MEM_LOAD_F64, DynamoOpcode.MEM_LOAD_I32, DynamoOpcode.MEM_LOAD_I64, DynamoOpcode.MEM_LOAD_U8 -> {
                    val width = when (instr.opcode) {
                        DynamoOpcode.MEM_LOAD_F64, DynamoOpcode.MEM_LOAD_I64 -> 8
                        DynamoOpcode.MEM_LOAD_I32 -> 4
                        else -> 1
                    }
                    val loadOp = when (instr.opcode) {
                        DynamoOpcode.MEM_LOAD_F64 -> Opcodes.F64_LOAD
                        DynamoOpcode.MEM_LOAD_I32 -> Opcodes.I32_LOAD
                        DynamoOpcode.MEM_LOAD_I64 -> Opcodes.I64_LOAD
                        else -> Opcodes.I32_LOAD8_U
                    }
                    val resultKind = when (instr.opcode) {
                        DynamoOpcode.MEM_LOAD_F64 -> WasmRegKind.F64
                        DynamoOpcode.MEM_LOAD_I64 -> WasmRegKind.I64
                        else -> WasmRegKind.I32
                    }
                    val isHandleBase = instr.srcA >= 0 && regKinds[instr.srcA] == WasmRegKind.REF
                    if (isHandleBase) {
                        emitReadAs(instr.srcA, WasmRegKind.REF)
                        w.writeByte(Opcodes.LOCAL_TEE); w.writeU32(tmpI32_0)
                        w.writeByte(Opcodes.I32_EQZ)
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                        w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.activeArenaHandleGlobalIdx)
                        w.writeByte(Opcodes.I32_EQ)
                        w.writeByte(Opcodes.I32_OR)
                        val ifArena = LabelToken("mem_load_arena")
                        pushIf(ifArena)
                        emitArenaOffsetInto(-1, instr.srcB, instr.immLong, tmpI32_1)
                        emitArenaBoundsCheck(tmpI32_1, width, onExc)
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                        w.writeByte(loadOp); w.writeMemArg(0, 0)
                        emitWriteFromStack(instr.dst, resultKind)
                        emitElse()
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                        emitReadAs(instr.srcB, WasmRegKind.I64)
                        w.writeByte(Opcodes.I64_CONST); w.writeS64(instr.immLong)
                        val impKey = when (instr.opcode) {
                            DynamoOpcode.MEM_LOAD_F64 -> "dynamo:mem_load_f64"
                            DynamoOpcode.MEM_LOAD_I32 -> "dynamo:mem_load_i32"
                            DynamoOpcode.MEM_LOAD_I64 -> "dynamo:mem_load_i64"
                            else -> "dynamo:mem_load_u8"
                        }
                        emitCallImport(impKey)
                        emitWriteFromStack(instr.dst, resultKind)
                        emitExcCheck(onExc)
                        popEnd()
                    } else {
                        emitArenaOffsetInto(instr.srcA, instr.srcB, instr.immLong, tmpI32_1)
                        emitArenaBoundsCheck(tmpI32_1, width, onExc)
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                        w.writeByte(loadOp); w.writeMemArg(0, 0)
                        emitWriteFromStack(instr.dst, resultKind)
                    }
                }
                DynamoOpcode.MEM_STORE_F64, DynamoOpcode.MEM_STORE_I32, DynamoOpcode.MEM_STORE_I64, DynamoOpcode.MEM_STORE_U8 -> {
                    val width = when (instr.opcode) {
                        DynamoOpcode.MEM_STORE_F64, DynamoOpcode.MEM_STORE_I64 -> 8
                        DynamoOpcode.MEM_STORE_I32 -> 4
                        else -> 1
                    }
                    val storeOp = when (instr.opcode) {
                        DynamoOpcode.MEM_STORE_F64 -> Opcodes.F64_STORE
                        DynamoOpcode.MEM_STORE_I32 -> Opcodes.I32_STORE
                        DynamoOpcode.MEM_STORE_I64 -> Opcodes.I64_STORE
                        else -> Opcodes.I32_STORE8
                    }
                    val valKind = when (instr.opcode) {
                        DynamoOpcode.MEM_STORE_F64 -> WasmRegKind.F64
                        DynamoOpcode.MEM_STORE_I64 -> WasmRegKind.I64
                        else -> WasmRegKind.I32
                    }
                    val isHandleBase = instr.srcA >= 0 && regKinds[instr.srcA] == WasmRegKind.REF
                    if (isHandleBase) {
                        emitReadAs(instr.srcA, WasmRegKind.REF)
                        w.writeByte(Opcodes.LOCAL_TEE); w.writeU32(tmpI32_0)
                        w.writeByte(Opcodes.I32_EQZ)
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                        w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.activeArenaHandleGlobalIdx)
                        w.writeByte(Opcodes.I32_EQ)
                        w.writeByte(Opcodes.I32_OR)
                        val ifArena = LabelToken("mem_store_arena")
                        pushIf(ifArena)
                        emitArenaOffsetInto(-1, instr.srcB, instr.immLong, tmpI32_1)
                        emitArenaBoundsCheck(tmpI32_1, width, onExc)
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                        emitReadAs(instr.srcC, valKind)
                        w.writeByte(storeOp); w.writeMemArg(0, 0)
                        emitElse()
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                        emitReadAs(instr.srcB, WasmRegKind.I64)
                        emitReadAs(instr.srcC, valKind)
                        w.writeByte(Opcodes.I64_CONST); w.writeS64(instr.immLong)
                        val impKey = when (instr.opcode) {
                            DynamoOpcode.MEM_STORE_F64 -> "dynamo:mem_store_f64"
                            DynamoOpcode.MEM_STORE_I32 -> "dynamo:mem_store_i32"
                            DynamoOpcode.MEM_STORE_I64 -> "dynamo:mem_store_i64"
                            else -> "dynamo:mem_store_u8"
                        }
                        emitCallImport(impKey)
                        emitExcCheck(onExc)
                        popEnd()
                    } else {
                        emitArenaOffsetInto(instr.srcA, instr.srcB, instr.immLong, tmpI32_1)
                        emitArenaBoundsCheck(tmpI32_1, width, onExc)
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                        emitReadAs(instr.srcC, valKind)
                        w.writeByte(storeOp); w.writeMemArg(0, 0)
                    }
                }
                DynamoOpcode.MEM_COPY -> {
                    val hasExplicitBases = instr.argRegs.isNotEmpty()
                    val isHandleBase = hasExplicitBases &&
                        ((instr.srcA >= 0 && regKinds[instr.srcA] == WasmRegKind.REF) ||
                            (instr.srcB >= 0 && regKinds[instr.srcB] == WasmRegKind.REF))
                    if (isHandleBase) {
                        emitReadAs(instr.srcA, WasmRegKind.REF)
                        emitReadAs(instr.argRegs[0], WasmRegKind.I64)
                        emitReadAs(instr.srcB, WasmRegKind.REF)
                        emitReadAs(instr.argRegs[1], WasmRegKind.I64)
                        emitReadAs(instr.srcC, WasmRegKind.I64)
                        emitCallImport("dynamo:mem_copy")
                        emitExcCheck(onExc)
                    } else {
                        if (hasExplicitBases) {
                            if (instr.srcA >= 0) {
                                emitReadAs(instr.srcA, WasmRegKind.I32)
                                emitReadAs(instr.argRegs[0], WasmRegKind.I32)
                                w.writeByte(Opcodes.I32_ADD)
                            } else {
                                emitReadAs(instr.argRegs[0], WasmRegKind.I32)
                            }
                            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI32_0)
                            if (instr.srcB >= 0) {
                                emitReadAs(instr.srcB, WasmRegKind.I32)
                                emitReadAs(instr.argRegs[1], WasmRegKind.I32)
                                w.writeByte(Opcodes.I32_ADD)
                            } else {
                                emitReadAs(instr.argRegs[1], WasmRegKind.I32)
                            }
                            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI32_1)
                        } else {
                            emitReadAs(instr.srcA, WasmRegKind.I32); w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI32_0)
                            emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI32_1)
                        }
                        emitReadAs(instr.srcC, WasmRegKind.I32); w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI32_2)
                        // Check dst & src ranges against arena_byte_len
                        if (!fn.effects.isNoThrow) {
                            // length < 0 -> throw_oob
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_2)
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(0); w.writeByte(Opcodes.I32_LT_S)
                            val lenNegIf = LabelToken("copy_len_neg")
                            pushIf(lenNegIf)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_2)
                            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx)
                            emitCallImport("dynamo:throw_oob")
                            if (onExc != null) onExc() else if (tryCatchStack.isNotEmpty()) emitBr(tryCatchStack.last()) else { emitDefaultReturnVal(); w.writeByte(Opcodes.RETURN) }
                            popEnd()
                            // dst + len
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_2); w.writeByte(Opcodes.I32_ADD)
                            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx); w.writeByte(Opcodes.I32_GT_U)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_2); w.writeByte(Opcodes.I32_ADD)
                            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx); w.writeByte(Opcodes.I32_GT_U)
                            w.writeByte(Opcodes.I32_OR)
                            val rangeIf = LabelToken("copy_oob")
                            pushIf(rangeIf)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_2)
                            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx)
                            emitCallImport("dynamo:throw_oob")
                            if (onExc != null) onExc() else if (tryCatchStack.isNotEmpty()) emitBr(tryCatchStack.last()) else { emitDefaultReturnVal(); w.writeByte(Opcodes.RETURN) }
                            popEnd()
                        }
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_2)
                        w.writeMiscOp(Opcodes.MISC_MEMORY_COPY)
                        w.writeByte(0x00)
                        w.writeByte(0x00)
                    }
                }
                DynamoOpcode.MEM_FILL -> {
                    val isHandleBase = instr.srcA >= 0 && regKinds[instr.srcA] == WasmRegKind.REF
                    if (isHandleBase) {
                        emitReadAs(instr.srcA, WasmRegKind.REF)
                        emitReadAs(instr.srcB, WasmRegKind.I64)
                        emitReadAs(instr.srcC, WasmRegKind.I64)
                        if (instr.argRegs.isNotEmpty()) {
                            emitReadAs(instr.argRegs[0], WasmRegKind.I32)
                        } else {
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(((instr.immLong ushr 8) and 0xFFL).toInt())
                        }
                        emitCallImport("dynamo:mem_fill")
                        emitExcCheck(onExc)
                    } else {
                        if (instr.srcA >= 0) {
                            emitReadAs(instr.srcA, WasmRegKind.I32)
                            emitReadAs(instr.srcB, WasmRegKind.I32)
                            w.writeByte(Opcodes.I32_ADD)
                        } else {
                            emitReadAs(instr.srcB, WasmRegKind.I32)
                        }
                        w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI32_0)
                        emitReadAs(instr.srcC, WasmRegKind.I32); w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI32_2)
                        if (!fn.effects.isNoThrow) {
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_2)
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(0); w.writeByte(Opcodes.I32_LT_S)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_2); w.writeByte(Opcodes.I32_ADD)
                            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx); w.writeByte(Opcodes.I32_GT_U)
                            w.writeByte(Opcodes.I32_OR)
                            val fillIf = LabelToken("fill_oob")
                            pushIf(fillIf)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_2)
                            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.arenaLenGlobalIdx)
                            emitCallImport("dynamo:throw_oob")
                            if (onExc != null) onExc() else if (tryCatchStack.isNotEmpty()) emitBr(tryCatchStack.last()) else { emitDefaultReturnVal(); w.writeByte(Opcodes.RETURN) }
                            popEnd()
                        }
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                        if (instr.argRegs.isNotEmpty()) {
                            emitReadAs(instr.argRegs[0], WasmRegKind.I32)
                        } else {
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(((instr.immLong ushr 8) and 0xFFL).toInt())
                        }
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_2)
                        w.writeMiscOp(Opcodes.MISC_MEMORY_FILL)
                        w.writeByte(0x00)
                    }
                }
                else -> Unit
            }
        }

        fun emitInstruction(instr: DynamoInstruction, onExc: (() -> Unit)? = null) {
            val pool: DynamoConstantPool = fn.constantPool
            when (instr.opcode) {
                DynamoOpcode.NOP -> Unit
                DynamoOpcode.MOVE -> {
                    if (instr.dst >= 0 && instr.srcA >= 0) {
                        emitReadAs(instr.srcA, regKinds[instr.dst], fn.registerTypes[instr.dst])
                        w.writeByte(Opcodes.LOCAL_SET); w.writeU32(regLocal(instr.dst))
                    }
                }
                DynamoOpcode.CONST_I32 -> {
                    val v = (if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong).toInt()
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(v)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32, DynamoType.I32)
                }
                DynamoOpcode.CONST_I64 -> {
                    val v = if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong
                    w.writeByte(Opcodes.I64_CONST); w.writeS64(v)
                    emitWriteFromStack(instr.dst, WasmRegKind.I64, DynamoType.I64)
                }
                DynamoOpcode.CONST_F64 -> {
                    val v = if (instr.constIndex >= 0) pool.doubles[instr.constIndex] else instr.immDouble
                    w.writeByte(Opcodes.F64_CONST); w.writeF64(v)
                    emitWriteFromStack(instr.dst, WasmRegKind.F64, DynamoType.F64)
                }
                DynamoOpcode.CONST_BOOL -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(if (instr.immBool) 1 else 0)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32, DynamoType.Bool)
                }
                DynamoOpcode.CONST_STR -> {
                    val idx = ctx.internString(pool.strings[instr.constIndex])
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(idx)
                    emitCallImport("dynamo:const_str")
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.CONST_BYTES -> {
                    val idx = ctx.internBlob(pool.byteBlobs[instr.constIndex])
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(idx)
                    emitCallImport("dynamo:const_bytes")
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.CONST_NULL -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.LOAD_PARAM -> {
                    val pIdx = instr.immLong.toInt()
                    if (pIdx in fn.params.indices) {
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(pIdx)
                        emitWriteFromStack(instr.dst, kindOf(fn.params[pIdx].type), fn.params[pIdx].type)
                    } else {
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(pIdx - fn.params.size)
                        emitCallImport("dynamo:load_capture")
                        emitWriteFromStack(instr.dst, WasmRegKind.REF)
                    }
                }
                DynamoOpcode.LOAD_THIS -> {
                    emitCallImport("dynamo:load_this")
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.LOAD_PRECOMPILED_REGEX -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(fnIdx)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(instr.constIndex)
                    emitCallImport("dynamo:load_regex")
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.LOAD_FORMAT_TEMPLATE -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(fnIdx)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(instr.constIndex)
                    emitCallImport("dynamo:load_template")
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(fnIdx)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(instr.constIndex)
                    emitCallImport("dynamo:load_precompiled")
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.ADD_I32 -> { emitReadAs(instr.srcA, WasmRegKind.I32); emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.I32_ADD); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.SUB_I32 -> { emitReadAs(instr.srcA, WasmRegKind.I32); emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.I32_SUB); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.MUL_I32 -> { emitReadAs(instr.srcA, WasmRegKind.I32); emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.I32_MUL); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.DIV_I32, DynamoOpcode.REM_I32 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I32); w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI32_0)
                    emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI32_1)
                    if (!fn.effects.isNoThrow) {
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1); w.writeByte(Opcodes.I32_EQZ)
                        val dzIf = LabelToken("div0_i32")
                        pushIf(dzIf)
                        emitCallImport("dynamo:throw_div_zero")
                        if (onExc != null) onExc() else if (tryCatchStack.isNotEmpty()) emitBr(tryCatchStack.last()) else { emitDefaultReturnVal(); w.writeByte(Opcodes.RETURN) }
                        popEnd()
                    }
                    // Handle Int.MIN_VALUE / -1 overflow trap
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0); w.writeByte(Opcodes.I32_CONST); w.writeS32(Int.MIN_VALUE); w.writeByte(Opcodes.I32_EQ)
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1); w.writeByte(Opcodes.I32_CONST); w.writeS32(-1); w.writeByte(Opcodes.I32_EQ)
                    w.writeByte(Opcodes.I32_AND)
                    val ovfIf = LabelToken("ovf_i32")
                    pushIf(ovfIf)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(if (instr.opcode == DynamoOpcode.DIV_I32) Int.MIN_VALUE else 0)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                    emitElse()
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_0)
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI32_1)
                    w.writeByte(if (instr.opcode == DynamoOpcode.DIV_I32) Opcodes.I32_DIV_S else Opcodes.I32_REM_S)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                    popEnd()
                }
                DynamoOpcode.NEG_I32 -> { w.writeByte(Opcodes.I32_CONST); w.writeS32(0); emitReadAs(instr.srcA, WasmRegKind.I32); w.writeByte(Opcodes.I32_SUB); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.AND_I32 -> { emitReadAs(instr.srcA, WasmRegKind.I32); emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.I32_AND); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.OR_I32 -> { emitReadAs(instr.srcA, WasmRegKind.I32); emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.I32_OR); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.XOR_I32 -> { emitReadAs(instr.srcA, WasmRegKind.I32); emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.I32_XOR); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.SHL_I32 -> { emitReadAs(instr.srcA, WasmRegKind.I32); emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.I32_SHL); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.SHR_I32 -> { emitReadAs(instr.srcA, WasmRegKind.I32); emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.I32_SHR_S); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.USHR_I32 -> { emitReadAs(instr.srcA, WasmRegKind.I32); emitReadAs(instr.srcB, WasmRegKind.I32); w.writeByte(Opcodes.I32_SHR_U); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.CMP_I32 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I32)
                    emitReadAs(instr.srcB, WasmRegKind.I32)
                    w.writeByte(
                        when (instr.predicate) {
                            DynamoCmpPredicate.EQ -> Opcodes.I32_EQ
                            DynamoCmpPredicate.NE -> Opcodes.I32_NE
                            DynamoCmpPredicate.LT -> Opcodes.I32_LT_S
                            DynamoCmpPredicate.LE -> Opcodes.I32_LE_S
                            DynamoCmpPredicate.GT -> Opcodes.I32_GT_S
                            DynamoCmpPredicate.GE -> Opcodes.I32_GE_S
                        }
                    )
                    emitWriteFromStack(instr.dst, WasmRegKind.I32, DynamoType.Bool)
                }
                DynamoOpcode.ADD_I64 -> { emitReadAs(instr.srcA, WasmRegKind.I64); emitReadAs(instr.srcB, WasmRegKind.I64); w.writeByte(Opcodes.I64_ADD); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.SUB_I64 -> { emitReadAs(instr.srcA, WasmRegKind.I64); emitReadAs(instr.srcB, WasmRegKind.I64); w.writeByte(Opcodes.I64_SUB); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.MUL_I64 -> { emitReadAs(instr.srcA, WasmRegKind.I64); emitReadAs(instr.srcB, WasmRegKind.I64); w.writeByte(Opcodes.I64_MUL); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I64); w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI64_0)
                    emitReadAs(instr.srcB, WasmRegKind.I64); w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI64_1)
                    if (!fn.effects.isNoThrow) {
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI64_1); w.writeByte(Opcodes.I64_EQZ)
                        val dzIf = LabelToken("div0_i64")
                        pushIf(dzIf)
                        emitCallImport("dynamo:throw_div_zero")
                        if (onExc != null) onExc() else if (tryCatchStack.isNotEmpty()) emitBr(tryCatchStack.last()) else { emitDefaultReturnVal(); w.writeByte(Opcodes.RETURN) }
                        popEnd()
                    }
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI64_0); w.writeByte(Opcodes.I64_CONST); w.writeS64(Long.MIN_VALUE); w.writeByte(Opcodes.I64_EQ)
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI64_1); w.writeByte(Opcodes.I64_CONST); w.writeS64(-1L); w.writeByte(Opcodes.I64_EQ)
                    w.writeByte(Opcodes.I32_AND)
                    val ovfIf = LabelToken("ovf_i64")
                    pushIf(ovfIf)
                    w.writeByte(Opcodes.I64_CONST); w.writeS64(if (instr.opcode == DynamoOpcode.DIV_I64) Long.MIN_VALUE else 0L)
                    emitWriteFromStack(instr.dst, WasmRegKind.I64)
                    emitElse()
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI64_0)
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI64_1)
                    w.writeByte(if (instr.opcode == DynamoOpcode.DIV_I64) Opcodes.I64_DIV_S else Opcodes.I64_REM_S)
                    emitWriteFromStack(instr.dst, WasmRegKind.I64)
                    popEnd()
                }
                DynamoOpcode.NEG_I64 -> { w.writeByte(Opcodes.I64_CONST); w.writeS64(0L); emitReadAs(instr.srcA, WasmRegKind.I64); w.writeByte(Opcodes.I64_SUB); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.AND_I64 -> { emitReadAs(instr.srcA, WasmRegKind.I64); emitReadAs(instr.srcB, WasmRegKind.I64); w.writeByte(Opcodes.I64_AND); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.OR_I64 -> { emitReadAs(instr.srcA, WasmRegKind.I64); emitReadAs(instr.srcB, WasmRegKind.I64); w.writeByte(Opcodes.I64_OR); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.XOR_I64 -> { emitReadAs(instr.srcA, WasmRegKind.I64); emitReadAs(instr.srcB, WasmRegKind.I64); w.writeByte(Opcodes.I64_XOR); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.SHL_I64 -> { emitReadAs(instr.srcA, WasmRegKind.I64); emitReadAs(instr.srcB, WasmRegKind.I64); w.writeByte(Opcodes.I64_SHL); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.SHR_I64 -> { emitReadAs(instr.srcA, WasmRegKind.I64); emitReadAs(instr.srcB, WasmRegKind.I64); w.writeByte(Opcodes.I64_SHR_S); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.USHR_I64 -> { emitReadAs(instr.srcA, WasmRegKind.I64); emitReadAs(instr.srcB, WasmRegKind.I64); w.writeByte(Opcodes.I64_SHR_U); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.CMP_I64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I64)
                    emitReadAs(instr.srcB, WasmRegKind.I64)
                    w.writeByte(
                        when (instr.predicate) {
                            DynamoCmpPredicate.EQ -> Opcodes.I64_EQ
                            DynamoCmpPredicate.NE -> Opcodes.I64_NE
                            DynamoCmpPredicate.LT -> Opcodes.I64_LT_S
                            DynamoCmpPredicate.LE -> Opcodes.I64_LE_S
                            DynamoCmpPredicate.GT -> Opcodes.I64_GT_S
                            DynamoCmpPredicate.GE -> Opcodes.I64_GE_S
                        }
                    )
                    emitWriteFromStack(instr.dst, WasmRegKind.I32, DynamoType.Bool)
                }
                DynamoOpcode.ADD_F64 -> { emitReadAs(instr.srcA, WasmRegKind.F64); emitReadAs(instr.srcB, WasmRegKind.F64); w.writeByte(Opcodes.F64_ADD); emitWriteFromStack(instr.dst, WasmRegKind.F64) }
                DynamoOpcode.SUB_F64 -> { emitReadAs(instr.srcA, WasmRegKind.F64); emitReadAs(instr.srcB, WasmRegKind.F64); w.writeByte(Opcodes.F64_SUB); emitWriteFromStack(instr.dst, WasmRegKind.F64) }
                DynamoOpcode.MUL_F64 -> { emitReadAs(instr.srcA, WasmRegKind.F64); emitReadAs(instr.srcB, WasmRegKind.F64); w.writeByte(Opcodes.F64_MUL); emitWriteFromStack(instr.dst, WasmRegKind.F64) }
                DynamoOpcode.DIV_F64 -> { emitReadAs(instr.srcA, WasmRegKind.F64); emitReadAs(instr.srcB, WasmRegKind.F64); w.writeByte(Opcodes.F64_DIV); emitWriteFromStack(instr.dst, WasmRegKind.F64) }
                DynamoOpcode.CMP_F64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.F64)
                    emitReadAs(instr.srcB, WasmRegKind.F64)
                    w.writeByte(
                        when (instr.predicate) {
                            DynamoCmpPredicate.EQ -> Opcodes.F64_EQ
                            DynamoCmpPredicate.NE -> Opcodes.F64_NE
                            DynamoCmpPredicate.LT -> Opcodes.F64_LT
                            DynamoCmpPredicate.LE -> Opcodes.F64_LE
                            DynamoCmpPredicate.GT -> Opcodes.F64_GT
                            DynamoCmpPredicate.GE -> Opcodes.F64_GE
                        }
                    )
                    emitWriteFromStack(instr.dst, WasmRegKind.I32, DynamoType.Bool)
                }
                DynamoOpcode.CONV_I64_F64 -> { emitReadAs(instr.srcA, WasmRegKind.I64); w.writeByte(Opcodes.F64_CONVERT_I64_S); emitWriteFromStack(instr.dst, WasmRegKind.F64) }
                DynamoOpcode.CONV_F64_I64 -> { emitReadAs(instr.srcA, WasmRegKind.F64); w.writeMiscOp(Opcodes.MISC_I64_TRUNC_SAT_F64_S); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.CONV_I32_I64 -> { emitReadAs(instr.srcA, WasmRegKind.I32); w.writeByte(Opcodes.I64_EXTEND_I32_S); emitWriteFromStack(instr.dst, WasmRegKind.I64) }
                DynamoOpcode.CONV_I64_I32 -> { emitReadAs(instr.srcA, WasmRegKind.I64); w.writeByte(Opcodes.I32_WRAP_I64); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.CONV_I32_F64 -> { emitReadAs(instr.srcA, WasmRegKind.I32); w.writeByte(Opcodes.F64_CONVERT_I32_S); emitWriteFromStack(instr.dst, WasmRegKind.F64) }
                DynamoOpcode.CONV_F64_I32 -> { emitReadAs(instr.srcA, WasmRegKind.F64); w.writeMiscOp(Opcodes.MISC_I32_TRUNC_SAT_F64_S); emitWriteFromStack(instr.dst, WasmRegKind.I32) }
                DynamoOpcode.BOX -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    if (instr.typeArg != null) {
                        val tIdx = ctx.internDynamoType(instr.typeArg!!)
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(tIdx)
                        emitCallImport("dynamo:cast")
                        emitExcCheck(onExc)
                    }
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.UNBOX -> {
                    val dstKind = if (instr.dst >= 0) regKinds[instr.dst] else WasmRegKind.REF
                    if (dstKind == WasmRegKind.REF) {
                        val targetType = instr.typeArg ?: if (instr.dst >= 0) fn.registerTypes[instr.dst] else DynamoType.Dynamic
                        val tIdx = ctx.internDynamoType(targetType)
                        emitReadAs(instr.srcA, WasmRegKind.REF)
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(tIdx)
                        emitCallImport("dynamo:cast")
                        emitExcCheck(onExc)
                        emitWriteFromStack(instr.dst, WasmRegKind.REF)
                    } else {
                        emitReadAs(instr.srcA, dstKind, fn.registerTypes[instr.dst])
                        w.writeByte(Opcodes.LOCAL_SET); w.writeU32(regLocal(instr.dst))
                    }
                }
                DynamoOpcode.SELECT_I32 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I32)
                    emitReadAs(instr.srcB, WasmRegKind.I32)
                    emitConditionAsI32(instr.srcC)
                    w.writeByte(Opcodes.SELECT)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32)
                }
                DynamoOpcode.SELECT_I64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I64)
                    emitReadAs(instr.srcB, WasmRegKind.I64)
                    emitConditionAsI32(instr.srcC)
                    w.writeByte(Opcodes.SELECT)
                    emitWriteFromStack(instr.dst, WasmRegKind.I64)
                }
                DynamoOpcode.SELECT_F64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.F64)
                    emitReadAs(instr.srcB, WasmRegKind.F64)
                    emitConditionAsI32(instr.srcC)
                    w.writeByte(Opcodes.SELECT)
                    emitWriteFromStack(instr.dst, WasmRegKind.F64)
                }
                DynamoOpcode.F64_TO_BITS_I64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.F64)
                    w.writeByte(Opcodes.I64_REINTERPRET_F64)
                    emitWriteFromStack(instr.dst, WasmRegKind.I64)
                }
                DynamoOpcode.I64_BITS_TO_F64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.I64)
                    w.writeByte(Opcodes.F64_REINTERPRET_I64)
                    emitWriteFromStack(instr.dst, WasmRegKind.F64)
                }
                DynamoOpcode.SQRT_F64, DynamoOpcode.ABS_F64, DynamoOpcode.NEG_F64,
                DynamoOpcode.FLOOR_F64, DynamoOpcode.CEIL_F64, DynamoOpcode.TRUNC_F64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.F64)
                    w.writeByte(WasmMathIntrinsics.nativeWasmByte(instr.opcode))
                    emitWriteFromStack(instr.dst, WasmRegKind.F64)
                }
                DynamoOpcode.MIN_F64, DynamoOpcode.MAX_F64, DynamoOpcode.COPYSIGN_F64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.F64)
                    emitReadAs(instr.srcB, WasmRegKind.F64)
                    w.writeByte(WasmMathIntrinsics.nativeWasmByte(instr.opcode))
                    emitWriteFromStack(instr.dst, WasmRegKind.F64)
                }
                DynamoOpcode.REM_F64,
                DynamoOpcode.EXP_F64, DynamoOpcode.EXPM1_F64, DynamoOpcode.LOG_F64, DynamoOpcode.LOG1P_F64,
                DynamoOpcode.POW_F64, DynamoOpcode.SIN_F64, DynamoOpcode.COS_F64, DynamoOpcode.TANH_F64,
                DynamoOpcode.SINH_F64, DynamoOpcode.COSH_F64, DynamoOpcode.ATAN2_F64, DynamoOpcode.ERF_F64,
                DynamoOpcode.HYPOT_F64, DynamoOpcode.FMA_F64 -> {
                    emitReadAs(instr.srcA, WasmRegKind.F64)
                    val arity = WasmMathIntrinsics.mathArity(instr.opcode)
                    if (arity >= 2) emitReadAs(instr.srcB, WasmRegKind.F64)
                    if (arity >= 3) emitReadAs(instr.srcC, WasmRegKind.F64)
                    val helper = WasmMathIntrinsics.pureHelperForOpcode(instr.opcode, mathStrategy)
                    if (helper != null) {
                        w.writeByte(Opcodes.CALL)
                        w.writeU32(ctx.helperFuncIndices.getValue(helper))
                    } else {
                        val impName = WasmMathIntrinsics.hostMathImportName(instr.opcode)!!
                        emitCallImport("math:$impName")
                    }
                    emitWriteFromStack(instr.dst, WasmRegKind.F64)
                }
                DynamoOpcode.MEM_LOAD_F64, DynamoOpcode.MEM_STORE_F64,
                DynamoOpcode.MEM_LOAD_I32, DynamoOpcode.MEM_STORE_I32,
                DynamoOpcode.MEM_LOAD_I64, DynamoOpcode.MEM_STORE_I64,
                DynamoOpcode.MEM_LOAD_U8, DynamoOpcode.MEM_STORE_U8,
                DynamoOpcode.MEM_COPY, DynamoOpcode.MEM_FILL, DynamoOpcode.MEM_LEN -> {
                    emitMemoryInstruction(instr, onExc)
                }
                DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL, DynamoOpcode.DYN_DIV,
                DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW, DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR,
                DynamoOpcode.DYN_BIT_XOR, DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR, DynamoOpcode.DYN_USHR -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(instr.opcode.ordinal)
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    emitCallImport("dynamo:dyn_binary")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ, DynamoOpcode.DYN_STRICT_NE,
                DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE, DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE,
                DynamoOpcode.DYN_SPACESHIP -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(instr.opcode.ordinal)
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    emitCallImport("dynamo:dyn_compare")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS, DynamoOpcode.DYN_BIT_NOT, DynamoOpcode.DYN_NOT -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(instr.opcode.ordinal)
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:dyn_unary")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.DYN_CONCAT -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    emitCallImport("dynamo:dyn_concat")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.STR_CONCAT_N -> {
                    emitCallImport("dynamo:arg_reset")
                    for (r in instr.argRegs) {
                        emitReadAs(r, WasmRegKind.REF)
                        emitCallImport("dynamo:arg_push")
                    }
                    emitCallImport("dynamo:str_concat_n")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.DYN_TO_BOOL -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:to_bool")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32, DynamoType.Bool)
                }
                DynamoOpcode.DYN_TYPEOF -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:typeof")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.DYN_INSTANCEOF -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    val symIdx = if (instr.symbolIndex >= 0) ctx.internSymbol(pool.symbols[instr.symbolIndex]) else -1
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(symIdx)
                    emitCallImport("dynamo:instanceof")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32, DynamoType.Bool)
                }
                DynamoOpcode.DYN_CAST -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    val t = instr.typeArg ?: if (instr.dst >= 0) fn.registerTypes[instr.dst] else DynamoType.Dynamic
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internDynamoType(t))
                    emitCallImport("dynamo:cast")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.NEW_OBJECT -> {
                    val symIdx = if (instr.symbolIndex >= 0) ctx.internSymbol(pool.symbols[instr.symbolIndex]) else -1
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(symIdx)
                    emitCallImport("dynamo:new_object")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.NEW_ARRAY -> {
                    emitCallImport("dynamo:arg_reset")
                    for (r in instr.argRegs) {
                        emitReadAs(r, WasmRegKind.REF)
                        emitCallImport("dynamo:arg_push")
                    }
                    emitCallImport("dynamo:new_array")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.NEW_INSTANCE -> {
                    emitCallImport("dynamo:arg_reset")
                    for (r in instr.argRegs) {
                        emitReadAs(r, WasmRegKind.REF)
                        emitCallImport("dynamo:arg_push")
                    }
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitCallImport("dynamo:new_instance")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.CONSTRUCT -> {
                    emitCallImport("dynamo:arg_reset")
                    for (r in instr.argRegs) {
                        emitReadAs(r, WasmRegKind.REF)
                        emitCallImport("dynamo:arg_push")
                    }
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:construct")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.GET_FIELD -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitCallImport("dynamo:get_field")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.SET_FIELD -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    emitCallImport("dynamo:set_field")
                    emitExcCheck(onExc)
                }
                DynamoOpcode.GET_PROP_IC -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    val icId = ctx.internIc(fn.id, fn.icSlotNames[instr.icSlot])
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(icId)
                    emitCallImport("dynamo:get_prop_ic")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.SET_PROP_IC -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    val icId = ctx.internIc(fn.id, fn.icSlotNames[instr.icSlot])
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(icId)
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    emitCallImport("dynamo:set_prop_ic")
                    emitExcCheck(onExc)
                }
                DynamoOpcode.GET_INDEX -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    emitCallImport("dynamo:get_index")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.SET_INDEX -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    emitReadAs(instr.srcC, WasmRegKind.REF)
                    emitCallImport("dynamo:set_index")
                    emitExcCheck(onExc)
                }
                DynamoOpcode.DELETE_PROP -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitCallImport("dynamo:delete_prop")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32, DynamoType.Bool)
                }
                DynamoOpcode.DELETE_INDEX -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    emitCallImport("dynamo:delete_index")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.I32, DynamoType.Bool)
                }
                DynamoOpcode.GET_STATIC -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitCallImport("dynamo:get_static")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.SET_STATIC -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:set_static")
                    emitExcCheck(onExc)
                }
                DynamoOpcode.ALLOC_CELL -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:alloc_cell")
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.LOAD_CELL -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:load_cell")
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.STORE_CELL -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    emitCallImport("dynamo:store_cell")
                }
                DynamoOpcode.LOAD_ENV -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(fnIdx)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitCallImport("dynamo:load_env")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.STORE_ENV -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(fnIdx)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:store_env")
                    emitExcCheck(onExc)
                }
                DynamoOpcode.DEFINE_ENV -> {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:define_env")
                }
                DynamoOpcode.CALL_DIRECT -> {
                    val targetName = pool.symbols[instr.symbolIndex]
                    val localTarget = resolveDirectLocalTarget(ctx, targetName, instr.argRegs.size)
                    if (localTarget != null) {
                        if (localTarget.id in ctx.suspendingFunctionIds) {
                            throw DynamoException(
                                fn,
                                "Cooperative WASM syscall function '${localTarget.name}' must be invoked as an export entry point, " +
                                    "not via nested CALL_DIRECT from '${fn.name}'"
                            )
                        }
                        for ((i, r) in instr.argRegs.withIndex()) {
                            val pType = localTarget.params[i].type
                            emitReadAs(r, kindOf(pType), pType)
                        }
                        w.writeByte(Opcodes.CALL)
                        w.writeU32(ctx.userFuncIndices.getValue(localTarget.id))
                        if (ctx.usesFuel) {
                            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.fuelGlobalIdx)
                            w.writeByte(Opcodes.I64_CONST); w.writeS64(0L)
                            w.writeByte(Opcodes.I64_LE_S)
                            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
                            emitDefaultReturnVal()
                            w.writeByte(Opcodes.RETURN)
                            w.writeByte(Opcodes.END)
                        }
                        if (!localTarget.effects.isNoThrow) {
                            emitExcCheck(onExc)
                        }
                        if (localTarget.returnType != DynamoType.Void) {
                            emitWriteFromStack(instr.dst, kindOf(localTarget.returnType), localTarget.returnType)
                        } else if (instr.dst >= 0) {
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                            emitWriteFromStack(instr.dst, WasmRegKind.REF)
                        }
                    } else {
                        emitCallImport("dynamo:arg_reset")
                        for (r in instr.argRegs) {
                            emitReadAs(r, WasmRegKind.REF)
                            emitCallImport("dynamo:arg_push")
                        }
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(targetName))
                        emitCallImport("dynamo:call_direct")
                        emitExcCheck(onExc)
                        emitWriteFromStack(instr.dst, WasmRegKind.REF)
                    }
                }
                DynamoOpcode.HOST_SYSCALL -> {
                    val target = pool.symbols[instr.symbolIndex]
                    val capId = (instr.immLong ushr 32).toInt()
                    val opId = instr.immLong.toInt()
                    if (instr.immBool) {
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(target))
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(capId)
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(opId)
                        emitReadAs(instr.srcA, WasmRegKind.I32, DynamoType.I32)
                        emitReadAs(instr.srcB, WasmRegKind.I32, DynamoType.I32)
                        emitReadAs(instr.srcC, WasmRegKind.I32, DynamoType.I32)
                        emitReadAs(instr.argRegs[0], WasmRegKind.I32, DynamoType.I32)
                        emitCallImport("dynamo:host_syscall_arena")
                        emitExcCheck(onExc)
                        emitWriteFromStack(instr.dst, WasmRegKind.I32, DynamoType.I32)
                    } else {
                        emitCallImport("dynamo:arg_reset")
                        for (r in instr.argRegs) {
                            emitReadAs(r, WasmRegKind.REF)
                            emitCallImport("dynamo:arg_push")
                        }
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(target))
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(capId)
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(opId)
                        emitCallImport("dynamo:host_syscall")
                        emitExcCheck(onExc)
                        emitWriteFromStack(instr.dst, WasmRegKind.REF)
                    }
                }
                DynamoOpcode.CALL_VIRTUAL -> {
                    emitCallImport("dynamo:arg_reset")
                    for (r in instr.argRegs) {
                        emitReadAs(r, WasmRegKind.REF)
                        emitCallImport("dynamo:arg_push")
                    }
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitCallImport("dynamo:call_virtual")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.CALL_METHOD_IC -> {
                    emitCallImport("dynamo:arg_reset")
                    for (r in instr.argRegs) {
                        emitReadAs(r, WasmRegKind.REF)
                        emitCallImport("dynamo:arg_push")
                    }
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    val icId = ctx.internIc(fn.id, fn.icSlotNames[instr.icSlot])
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(icId)
                    emitCallImport("dynamo:call_method_ic")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.CALL_DYNAMIC -> {
                    emitCallImport("dynamo:arg_reset")
                    for (r in instr.argRegs) {
                        emitReadAs(r, WasmRegKind.REF)
                        emitCallImport("dynamo:arg_push")
                    }
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitReadAs(instr.srcB, WasmRegKind.REF)
                    emitCallImport("dynamo:call_dynamic")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.MAKE_CLOSURE -> {
                    emitCallImport("dynamo:arg_reset")
                    for (r in instr.argRegs) {
                        emitReadAs(r, WasmRegKind.REF)
                        emitCallImport("dynamo:arg_push")
                    }
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(fnIdx)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(pool.symbols[instr.symbolIndex]))
                    emitCallImport("dynamo:make_closure")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                DynamoOpcode.CATCH_EXCEPTION -> {
                    if (ctx.usesExcGlobals && instr.dst >= 0) {
                        w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.excHandleGlobalIdx)
                        emitWriteFromStack(instr.dst, WasmRegKind.REF)
                    }
                }
                DynamoOpcode.AWAIT -> {
                    emitReadAs(instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:await")
                    emitExcCheck(onExc)
                    emitWriteFromStack(instr.dst, WasmRegKind.REF)
                }
                else -> Unit
            }
        }

        fun emitBranchCond(condInstr: DynamoInstruction, invert: Boolean, onExc: (() -> Unit)? = null) {
            when (condInstr.opcode) {
                DynamoOpcode.BRANCH_IF_TRUE -> {
                    emitConditionAsI32(condInstr.srcA)
                    if (invert) w.writeByte(Opcodes.I32_EQZ)
                }
                DynamoOpcode.BRANCH_IF_FALSE -> {
                    emitConditionAsI32(condInstr.srcA)
                    if (!invert) w.writeByte(Opcodes.I32_EQZ)
                }
                DynamoOpcode.GUARD_TYPE -> {
                    emitReadAs(condInstr.srcA, WasmRegKind.REF)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internDynamoType(condInstr.typeArg!!))
                    emitCallImport("dynamo:guard_type")
                    emitExcCheck(onExc)
                    if (invert) w.writeByte(Opcodes.I32_EQZ)
                }
                else -> throw DynamoException(fn, "Unexpected branch condition opcode: ${condInstr.opcode}")
            }
        }

        fun emitNode(node: WasmCfgNode) {
            when (node) {
                is WasmCfgNode.Seq -> {
                    for (child in node.nodes) {
                        emitNode(child)
                    }
                }
                is WasmCfgNode.BlockStmts -> {
                    val block = fn.blocks[node.blockId]
                    val nonTerm = if (block.instructions.isNotEmpty() && block.instructions.last().opcode.isTerminator()) {
                        block.instructions.dropLast(1)
                    } else {
                        block.instructions
                    }
                    for (ins in nonTerm) {
                        emitInstruction(ins)
                    }
                }
                is WasmCfgNode.If -> {
                    emitBranchCond(node.condInstr, node.invert)
                    val ifTok = LabelToken("if_${node.condBlockId}")
                    pushIf(ifTok)
                    emitNode(node.thenNode)
                    val elseNode = node.elseNode
                    if (elseNode != null && !isEmptyNode(elseNode)) {
                        emitElse()
                        emitNode(elseNode)
                    }
                    popEnd()
                }
                is WasmCfgNode.While -> {
                    val breakTok = LabelToken("while_brk_${node.headerBlockId}")
                    val contTok = LabelToken("while_cont_${node.headerBlockId}")
                    pushBlock(breakTok)
                    pushLoop(contTok)
                    loopBreakStack.add(breakTok)
                    loopContinueStack.add(contTok)

                    val headerBlock = fn.blocks[node.headerBlockId]
                    val nonTerm = headerBlock.instructions.dropLast(1)
                    for (ins in nonTerm) {
                        emitInstruction(ins)
                    }
                    emitBranchCond(node.condInstr, node.invert)
                    w.writeByte(Opcodes.I32_EQZ)
                    emitBrIf(breakTok)
                    emitNode(node.bodyNode)
                    emitFuelTick()
                    emitBr(contTok)

                    loopContinueStack.removeAt(loopContinueStack.lastIndex)
                    loopBreakStack.removeAt(loopBreakStack.lastIndex)
                    popEnd()
                    popEnd()
                }
                is WasmCfgNode.Loop -> {
                    val breakTok = LabelToken("loop_brk_${node.headerBlockId}")
                    val contTok = LabelToken("loop_cont_${node.headerBlockId}")
                    pushBlock(breakTok)
                    pushLoop(contTok)
                    loopBreakStack.add(breakTok)
                    loopContinueStack.add(contTok)

                    emitNode(node.bodyNode)
                    emitFuelTick()
                    emitBr(contTok)

                    loopContinueStack.removeAt(loopContinueStack.lastIndex)
                    loopBreakStack.removeAt(loopBreakStack.lastIndex)
                    popEnd()
                    popEnd()
                }
                is WasmCfgNode.MultiExitLoop -> {
                    val afterTok = LabelToken("multi_after_${node.headerBlockId}")
                    val exitTokens = node.exits.map { LabelToken("multi_exit_${node.headerBlockId}_${it.exitId}") }
                    val contTok = LabelToken("multi_cont_${node.headerBlockId}")

                    pushBlock(afterTok)
                    for (i in exitTokens.lastIndex downTo 0) {
                        pushBlock(exitTokens[i])
                    }
                    pushLoop(contTok)

                    loopContinueStack.add(contTok)
                    multiExitStack.add(exitTokens)

                    emitNode(node.bodyNode)
                    emitFuelTick()
                    emitBr(contTok)

                    multiExitStack.removeAt(multiExitStack.lastIndex)
                    loopContinueStack.removeAt(loopContinueStack.lastIndex)

                    popEnd() // loop $contTok
                    for (i in node.exits.indices) {
                        popEnd() // block $exit_i
                        val arm = node.exits[i]
                        emitNode(arm.epilogueNode)
                        if (i < node.exits.lastIndex && !endsWithUnconditionalBranchOrReturn(arm.epilogueNode)) {
                            emitBr(afterTok)
                        }
                    }
                    popEnd() // block $afterTok
                }
                is WasmCfgNode.ExitBranch -> {
                    val currentExits = multiExitStack.lastOrNull()
                        ?: throw DynamoException(fn, "ExitBranch(${node.exitId}) outside MultiExitLoop")
                    emitBr(currentExits[node.exitId])
                }
                is WasmCfgNode.Switch -> {
                    val switchEndTok = LabelToken("sw_end_${node.switchBlockId}")
                    val defTok = LabelToken("sw_def_${node.switchBlockId}")
                    val armTokens = node.arms.indices.map { LabelToken("sw_arm_${node.switchBlockId}_$it") }

                    emitReadAs(node.instr.srcA, WasmRegKind.I64)
                    w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI64_0)

                    pushBlock(switchEndTok)
                    pushBlock(defTok)
                    for (i in armTokens.lastIndex downTo 0) {
                        pushBlock(armTokens[i])
                    }

                    // Dispatch logic (inside innermost block)
                    val dispatchResult = tryEmitDenseBrTable(node, w, tmpI64_0, armTokens, defTok, ::depthOf)
                    if (!dispatchResult) {
                        for ((armIdx, arm) in node.arms.withIndex()) {
                            for (k in arm.keys) {
                                w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI64_0)
                                w.writeByte(Opcodes.I64_CONST); w.writeS64(k)
                                w.writeByte(Opcodes.I64_EQ)
                                emitBrIf(armTokens[armIdx])
                            }
                        }
                        emitBr(defTok)
                    }

                    for (i in node.arms.indices) {
                        popEnd() // arm_i block ends -> body starts here
                        emitNode(node.arms[i].node)
                        emitBr(switchEndTok)
                    }
                    popEnd() // defTok ends -> default body starts here
                    node.defaultNode?.let { emitNode(it) }
                    popEnd() // switchEndTok
                }
                is WasmCfgNode.Try -> {
                    val afterTryTok = LabelToken("try_after_${node.tryStartBlock}")
                    val tryCatchTok = LabelToken("try_catch_${node.tryStartBlock}")

                    pushBlock(afterTryTok)
                    pushBlock(tryCatchTok)
                    tryCatchStack.add(tryCatchTok)

                    emitNode(node.tryBody)

                    tryCatchStack.removeAt(tryCatchStack.lastIndex)
                    emitBr(afterTryTok)
                    popEnd() // end $tryCatchTok

                    // Inside catch dispatch ($exc_flag != 0)
                    for (c in node.catches) {
                        if (c.catchTypeFqn == null) {
                            if (c.catchReg >= 0) {
                                w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.excHandleGlobalIdx)
                                emitWriteFromStack(c.catchReg, WasmRegKind.REF)
                            }
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                            w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excFlagGlobalIdx)
                            emitNode(c.body)
                            emitBr(afterTryTok)
                        } else {
                            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.excHandleGlobalIdx)
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(c.catchTypeFqn))
                            emitCallImport("dynamo:matches_exception")
                            val matchIf = LabelToken("catch_match_${c.catchBlock}")
                            pushIf(matchIf)
                            if (c.catchReg >= 0) {
                                w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.excHandleGlobalIdx)
                                emitWriteFromStack(c.catchReg, WasmRegKind.REF)
                            }
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                            w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excFlagGlobalIdx)
                            emitNode(c.body)
                            emitBr(afterTryTok)
                            popEnd()
                        }
                    }

                    // No catch matched: run finallyBody (preserving exception state) then propagate
                    if (node.finallyBody != null && ctx.usesExcGlobals) {
                        w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.excFlagGlobalIdx)
                        w.writeByte(Opcodes.LOCAL_SET); w.writeU32(savedExcFlagLocal)
                        w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.excHandleGlobalIdx)
                        w.writeByte(Opcodes.LOCAL_SET); w.writeU32(savedExcHandleLocal)
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excFlagGlobalIdx)

                        emitNode(node.finallyBody)

                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(savedExcFlagLocal)
                        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excFlagGlobalIdx)
                        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(savedExcHandleLocal)
                        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excHandleGlobalIdx)
                    }
                    if (tryCatchStack.isNotEmpty()) {
                        emitBr(tryCatchStack.last())
                    } else {
                        emitDefaultReturnVal()
                        w.writeByte(Opcodes.RETURN)
                    }

                    popEnd() // end $afterTryTok

                    // Normal/caught path runs finallyBody if present
                    if (node.finallyBody != null) {
                        emitNode(node.finallyBody)
                    }
                }
                is WasmCfgNode.Return -> {
                    if (fnReturnKind != null && node.instr.opcode == DynamoOpcode.RETURN) {
                        emitReadAs(node.instr.srcA, fnReturnKind, fn.returnType)
                    } else if (fnReturnKind != null) {
                        emitDefaultReturnVal()
                    }
                    w.writeByte(Opcodes.RETURN)
                }
                is WasmCfgNode.Throw -> {
                    emitReadAs(node.instr.srcA, WasmRegKind.REF)
                    emitCallImport("dynamo:throw")
                    if (tryCatchStack.isNotEmpty()) {
                        emitBr(tryCatchStack.last())
                    } else {
                        emitDefaultReturnVal()
                        w.writeByte(Opcodes.RETURN)
                    }
                }
                WasmCfgNode.Break -> {
                    val tok = loopBreakStack.lastOrNull()
                        ?: throw DynamoException(fn, "Break outside loop")
                    emitBr(tok)
                }
                WasmCfgNode.Continue -> {
                    val tok = loopContinueStack.lastOrNull()
                        ?: throw DynamoException(fn, "Continue outside loop")
                    emitFuelTick()
                    emitBr(tok)
                }
                is WasmCfgNode.Dispatcher -> {
                    emitDispatcher(
                        ctx = ctx,
                        fn = fn,
                        node = node,
                        w = w,
                        pcLocal = pcLocal,
                        pendingActionLocal = pendingActionLocal,
                        pendingTargetLocal = pendingTargetLocal,
                        pendingRetI32 = pendingRetI32,
                        pendingRetI64 = pendingRetI64,
                        pendingRetF32 = pendingRetF32,
                        pendingRetF64 = pendingRetF64,
                        fnReturnKind = fnReturnKind,
                        labelStack = labelStack,
                        emitInstruction = ::emitInstruction,
                        emitBranchCond = ::emitBranchCond,
                        emitReadAs = ::emitReadAs,
                        emitWriteFromStack = ::emitWriteFromStack,
                        emitDefaultReturnVal = ::emitDefaultReturnVal,
                        emitCallImport = ::emitCallImport,
                        tmpI64 = tmpI64_0,
                        emitFuelTick = ::emitFuelTick,
                        spillLocalTypes = if (fn.id in ctx.suspendingFunctionIds) {
                            fn.params.map { kindOf(it.type).toValueType() } + locals.flatMap { decl -> List(decl.count) { decl.type } }
                        } else {
                            null
                        },
                        continuations = ctx.continuationsByFnId[fn.id].orEmpty()
                    )
                }
            }
        }

        emitNode(structured)
        // Ensure valid fallthrough type at end of WASM function body
        emitDefaultReturnVal()
        return CodeBody(locals, w.toByteArray())
    }

    private fun emitDispatcher(
        ctx: ModuleCompileContext,
        fn: DynamoFunctionDecl,
        node: WasmCfgNode.Dispatcher,
        w: WasmBinaryWriter,
        pcLocal: Int,
        pendingActionLocal: Int,
        pendingTargetLocal: Int,
        pendingRetI32: Int,
        pendingRetI64: Int,
        pendingRetF32: Int,
        pendingRetF64: Int,
        fnReturnKind: WasmRegKind?,
        labelStack: ArrayList<LabelToken>,
        emitInstruction: (DynamoInstruction, (() -> Unit)?) -> Unit,
        emitBranchCond: (DynamoInstruction, Boolean, (() -> Unit)?) -> Unit,
        emitReadAs: (Int, WasmRegKind, DynamoType) -> Unit,
        emitWriteFromStack: (Int, WasmRegKind, DynamoType) -> Unit,
        emitDefaultReturnVal: () -> Unit,
        emitCallImport: (String) -> Unit,
        tmpI64: Int,
        emitFuelTick: () -> Unit,
        spillLocalTypes: List<ValueType>?,
        continuations: Map<Int, DynamoInstruction>
    ) {
        val blockCount = node.blockCount
        val dispExitTok = LabelToken("disp_exit")
        val dispLoopTok = LabelToken("disp_loop")
        val blockTokens = List(blockCount) { b -> LabelToken("disp_b_$b") }

        fun depthOf(tok: LabelToken): Int = labelStack.lastIndex - labelStack.lastIndexOf(tok)

        fun pushB(tok: LabelToken) {
            w.writeByte(Opcodes.BLOCK); w.writeByte(ValueType.VOID_BLOCK); labelStack.add(tok)
        }
        fun pushL(tok: LabelToken) {
            w.writeByte(Opcodes.LOOP); w.writeByte(ValueType.VOID_BLOCK); labelStack.add(tok)
        }
        fun pushI(tok: LabelToken) {
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK); labelStack.add(tok)
        }
        fun popE() {
            w.writeByte(Opcodes.END); labelStack.removeAt(labelStack.lastIndex)
        }
        fun br(tok: LabelToken) {
            w.writeByte(Opcodes.BR); w.writeU32(depthOf(tok))
        }
        fun brIf(tok: LabelToken) {
            w.writeByte(Opcodes.BR_IF); w.writeU32(depthOf(tok))
        }

        fun routeExceptionFromRegions(regions: List<DynamoTryRegion>) {
            for (r in regions) {
                if (r.catchBlock >= 0) {
                    if (r.catchTypeFqn == null) {
                        if (r.catchReg >= 0) {
                            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.excHandleGlobalIdx)
                            emitWriteFromStack(r.catchReg, WasmRegKind.REF, fn.registerTypes[r.catchReg])
                        }
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excFlagGlobalIdx)
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(r.catchBlock)
                        w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
                        br(dispLoopTok)
                        return
                    } else {
                        w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.excHandleGlobalIdx)
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(ctx.internSymbol(r.catchTypeFqn!!))
                        emitCallImport("dynamo:matches_exception")
                        pushI(LabelToken("disp_cm"))
                        if (r.catchReg >= 0) {
                            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.excHandleGlobalIdx)
                            emitWriteFromStack(r.catchReg, WasmRegKind.REF, fn.registerTypes[r.catchReg])
                        }
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excFlagGlobalIdx)
                        w.writeByte(Opcodes.I32_CONST); w.writeS32(r.catchBlock)
                        w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
                        br(dispLoopTok)
                        popE()
                    }
                }
                if (r.finallyBlock >= 0) {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(2) // pending throw
                    w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingActionLocal)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(r.tryStartBlock)
                    w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingTargetLocal)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                    w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excFlagGlobalIdx)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(r.finallyBlock)
                    w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
                    br(dispLoopTok)
                    return
                }
            }
            emitDefaultReturnVal()
            w.writeByte(Opcodes.RETURN)
        }

        val finallyBlocks = fn.tryRegions.mapNotNull { if (it.finallyBlock >= 0) it.finallyBlock to it else null }
            .associate { it }

        fun findEnclosingFinallyExitingTo(blockId: Int, targetBlock: Int): DynamoTryRegion? {
            val regions = node.enclosingTryRegionsByBlock[blockId]
            return regions.firstOrNull { r ->
                r.finallyBlock >= 0 &&
                    targetBlock !in r.tryStartBlock..r.tryEndBlock &&
                    targetBlock != r.catchBlock &&
                    targetBlock != r.finallyBlock
            }
        }

        fun emitJumpTo(blockId: Int, targetBlock: Int) {
            if (targetBlock <= blockId) {
                emitFuelTick()
            }
            val finRegion = findEnclosingFinallyExitingTo(blockId, targetBlock)
            if (finRegion != null) {
                w.writeByte(Opcodes.I32_CONST); w.writeS32(3) // pending jump
                w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingActionLocal)
                w.writeByte(Opcodes.I32_CONST); w.writeS32(targetBlock)
                w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingTargetLocal)
                w.writeByte(Opcodes.I32_CONST); w.writeS32(finRegion.finallyBlock)
                w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
                br(dispLoopTok)
            } else {
                w.writeByte(Opcodes.I32_CONST); w.writeS32(targetBlock)
                w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
                br(dispLoopTok)
            }
        }

        fun emitSpillOrReload(store: Boolean) {
            val types = spillLocalTypes ?: return
            for ((idx, vt) in types.withIndex()) {
                w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.yieldGlobal(YG_FRAME_BASE))
                if (store) {
                    w.writeByte(Opcodes.LOCAL_GET); w.writeU32(idx)
                    w.writeByte(
                        when (vt) {
                            ValueType.I64 -> Opcodes.I64_STORE
                            ValueType.F32 -> Opcodes.F32_STORE
                            ValueType.F64 -> Opcodes.F64_STORE
                            else -> Opcodes.I32_STORE
                        }
                    )
                    w.writeMemArg(0, idx * SPILL_SLOT_BYTES)
                } else {
                    w.writeByte(
                        when (vt) {
                            ValueType.I64 -> Opcodes.I64_LOAD
                            ValueType.F32 -> Opcodes.F32_LOAD
                            ValueType.F64 -> Opcodes.F64_LOAD
                            else -> Opcodes.I32_LOAD
                        }
                    )
                    w.writeMemArg(0, idx * SPILL_SLOT_BYTES)
                    w.writeByte(Opcodes.LOCAL_SET); w.writeU32(idx)
                }
            }
        }

        fun setYieldGlobal(slot: Int, value: Int) {
            w.writeByte(Opcodes.I32_CONST); w.writeS32(value)
            w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.yieldGlobal(slot))
        }

        fun setYieldGlobalFromReg(slot: Int, reg: Int) {
            emitReadAs(reg, WasmRegKind.I32, DynamoType.I32)
            w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.yieldGlobal(slot))
        }

        fun emitSuspension(blockId: Int, instr: DynamoInstruction) {
            val continuationBlock = blockId + 1
            val target = fn.constantPool.symbols[instr.symbolIndex]
            if (!instr.immBool) {
                emitCallImport("dynamo:arg_reset")
                for (r in instr.argRegs) {
                    emitReadAs(r, WasmRegKind.REF, DynamoType.Dynamic)
                    emitCallImport("dynamo:arg_push")
                }
            }
            setYieldGlobal(YG_SYM, ctx.internSymbol(target))
            setYieldGlobal(YG_CAP, (instr.immLong ushr 32).toInt())
            setYieldGlobal(YG_OP, instr.immLong.toInt())
            if (instr.immBool) {
                setYieldGlobal(YG_IS_ARENA, 1)
                setYieldGlobalFromReg(YG_REQ_OFF, instr.srcA)
                setYieldGlobalFromReg(YG_REQ_LEN, instr.srcB)
                setYieldGlobalFromReg(YG_RESP_OFF, instr.srcC)
                setYieldGlobalFromReg(YG_RESP_CAP, instr.argRegs[0])
            } else {
                setYieldGlobal(YG_IS_ARENA, 0)
                setYieldGlobal(YG_REQ_OFF, 0)
                setYieldGlobal(YG_REQ_LEN, 0)
                setYieldGlobal(YG_RESP_OFF, 0)
                setYieldGlobal(YG_RESP_CAP, 0)
            }
            setYieldGlobal(YG_STATE, continuationBlock)
            setYieldGlobal(YG_STATUS, STATUS_YIELD_HOSTCALL)
            emitSpillOrReload(store = true)
            emitDefaultReturnVal()
            w.writeByte(Opcodes.RETURN)
        }

        if (spillLocalTypes != null) {
            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.yieldGlobal(YG_STATE))
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            emitSpillOrReload(store = false)
            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.yieldGlobal(YG_STATE))
            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
            setYieldGlobal(YG_STATE, 0)
            setYieldGlobal(YG_STATUS, 0)
            w.writeByte(Opcodes.ELSE)
            w.writeByte(Opcodes.I32_CONST); w.writeS32(node.entryBlockId)
            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
            w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingActionLocal)
            w.writeByte(Opcodes.END)
        } else {
            w.writeByte(Opcodes.I32_CONST); w.writeS32(node.entryBlockId)
            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
            w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingActionLocal)
        }

        pushB(dispExitTok)
        pushL(dispLoopTok)
        for (b in blockCount - 1 downTo 0) {
            pushB(blockTokens[b])
        }

        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(pcLocal)
        w.writeByte(Opcodes.BR_TABLE)
        w.writeU32(blockCount)
        for (b in 0 until blockCount) {
            w.writeU32(depthOf(blockTokens[b]))
        }
        w.writeU32(depthOf(dispExitTok))

        for (b in 0 until blockCount) {
            popE() // end blockTokens[b] -> body of block b starts here
            val block = fn.blocks[b]
            val regions = node.enclosingTryRegionsByBlock[b]
            val onExc: () -> Unit = { routeExceptionFromRegions(regions) }
            val term = block.terminatorOrNull()
            val nonTerm = if (term != null) block.instructions.dropLast(1) else block.instructions

            val resumedFrom = continuations[b]
            if (resumedFrom != null) {
                w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.yieldGlobal(YG_EXC))
                pushI(LabelToken("resume_exc_$b"))
                setYieldGlobal(YG_EXC, 0)
                w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.yieldGlobal(YG_RESULT))
                w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excHandleGlobalIdx)
                w.writeByte(Opcodes.I32_CONST); w.writeS32(1)
                w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excFlagGlobalIdx)
                routeExceptionFromRegions(regions)
                w.writeByte(Opcodes.ELSE)
                if (resumedFrom.immBool) {
                    w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.yieldGlobal(YG_RESULT))
                    emitWriteFromStack(resumedFrom.dst, WasmRegKind.I32, DynamoType.I32)
                } else {
                    w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.yieldGlobal(YG_RESULT))
                    emitWriteFromStack(resumedFrom.dst, WasmRegKind.REF, DynamoType.Dynamic)
                }
                popE()
            }

            for (ins in nonTerm) {
                if (spillLocalTypes != null && ins.opcode == DynamoOpcode.HOST_SYSCALL) {
                    emitSuspension(b, ins)
                } else {
                    emitInstruction(ins, onExc)
                }
            }

            if (b in finallyBlocks) {
                // Check if pending action (1=return, 2=throw, 3=jump) must resume after finally
                val finRegion = finallyBlocks.getValue(b)
                w.writeByte(Opcodes.LOCAL_GET); w.writeU32(pendingActionLocal)
                w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                w.writeByte(Opcodes.I32_NE)
                pushI(LabelToken("fin_pending_$b"))

                // Action 1: return
                w.writeByte(Opcodes.LOCAL_GET); w.writeU32(pendingActionLocal)
                w.writeByte(Opcodes.I32_CONST); w.writeS32(1)
                w.writeByte(Opcodes.I32_EQ)
                pushI(LabelToken("fin_ret_$b"))
                w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingActionLocal)
                val outerFin = node.enclosingTryRegionsByBlock[finRegion.tryStartBlock].firstOrNull {
                    it.finallyBlock >= 0 && it !== finRegion
                }
                if (outerFin != null) {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(1)
                    w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingActionLocal)
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(outerFin.finallyBlock)
                    w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
                    br(dispLoopTok)
                } else {
                    when (fnReturnKind) {
                        WasmRegKind.I32, WasmRegKind.REF -> { w.writeByte(Opcodes.LOCAL_GET); w.writeU32(pendingRetI32) }
                        WasmRegKind.I64 -> { w.writeByte(Opcodes.LOCAL_GET); w.writeU32(pendingRetI64) }
                        WasmRegKind.F32 -> { w.writeByte(Opcodes.LOCAL_GET); w.writeU32(pendingRetF32) }
                        WasmRegKind.F64 -> { w.writeByte(Opcodes.LOCAL_GET); w.writeU32(pendingRetF64) }
                        null -> Unit
                    }
                    w.writeByte(Opcodes.RETURN)
                }
                popE()

                // Action 2: rethrow
                w.writeByte(Opcodes.LOCAL_GET); w.writeU32(pendingActionLocal)
                w.writeByte(Opcodes.I32_CONST); w.writeS32(2)
                w.writeByte(Opcodes.I32_EQ)
                pushI(LabelToken("fin_throw_$b"))
                w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingActionLocal)
                if (ctx.usesExcGlobals) {
                    w.writeByte(Opcodes.I32_CONST); w.writeS32(1)
                    w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.excFlagGlobalIdx)
                }
                val outerRegions = node.enclosingTryRegionsByBlock[finRegion.tryStartBlock].filter { it !== finRegion }
                routeExceptionFromRegions(outerRegions)
                popE()

                // Action 3: deferred jump
                w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
                w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingActionLocal)
                w.writeByte(Opcodes.LOCAL_GET); w.writeU32(pendingTargetLocal)
                w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
                br(dispLoopTok)

                popE()
            }

            if (term == null) {
                br(dispExitTok)
            } else {
                when (term.opcode) {
                    DynamoOpcode.JUMP -> emitJumpTo(b, term.targetBlock)
                    DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE, DynamoOpcode.GUARD_TYPE -> {
                        emitBranchCond(term, false, onExc)
                        pushI(LabelToken("disp_br_$b"))
                        emitJumpTo(b, term.targetBlock)
                        w.writeByte(Opcodes.ELSE)
                        emitJumpTo(b, term.falseBlock)
                        popE()
                    }
                    DynamoOpcode.SWITCH_TABLE -> {
                        emitReadAs(term.srcA, WasmRegKind.I64, DynamoType.I64)
                        w.writeByte(Opcodes.LOCAL_SET); w.writeU32(tmpI64)
                        for (i in term.switchKeys.indices) {
                            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(tmpI64)
                            w.writeByte(Opcodes.I64_CONST); w.writeS64(term.switchKeys[i])
                            w.writeByte(Opcodes.I64_EQ)
                            pushI(LabelToken("disp_sw_${b}_$i"))
                            emitJumpTo(b, term.switchTargets[i])
                            popE()
                        }
                        emitJumpTo(b, term.targetBlock)
                    }
                    DynamoOpcode.RETURN, DynamoOpcode.RETURN_VOID -> {
                        val finRegion = regions.firstOrNull { it.finallyBlock >= 0 && b != it.finallyBlock }
                        if (finRegion != null) {
                            if (fnReturnKind != null && term.opcode == DynamoOpcode.RETURN) {
                                emitReadAs(term.srcA, fnReturnKind, fn.returnType)
                                val retLoc = when (fnReturnKind) {
                                    WasmRegKind.I32, WasmRegKind.REF -> pendingRetI32
                                    WasmRegKind.I64 -> pendingRetI64
                                    WasmRegKind.F32 -> pendingRetF32
                                    WasmRegKind.F64 -> pendingRetF64
                                }
                                w.writeByte(Opcodes.LOCAL_SET); w.writeU32(retLoc)
                            }
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(1)
                            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pendingActionLocal)
                            w.writeByte(Opcodes.I32_CONST); w.writeS32(finRegion.finallyBlock)
                            w.writeByte(Opcodes.LOCAL_SET); w.writeU32(pcLocal)
                            br(dispLoopTok)
                        } else {
                            if (fnReturnKind != null && term.opcode == DynamoOpcode.RETURN) {
                                emitReadAs(term.srcA, fnReturnKind, fn.returnType)
                            } else if (fnReturnKind != null) {
                                emitDefaultReturnVal()
                            }
                            w.writeByte(Opcodes.RETURN)
                        }
                    }
                    DynamoOpcode.THROW -> {
                        emitReadAs(term.srcA, WasmRegKind.REF, DynamoType.Dynamic)
                        emitCallImport("dynamo:throw")
                        routeExceptionFromRegions(regions)
                    }
                    else -> br(dispExitTok)
                }
            }
        }

        popE() // end dispLoopTok
        popE() // end dispExitTok
    }

    private fun tryEmitDenseBrTable(
        node: WasmCfgNode.Switch,
        w: WasmBinaryWriter,
        keyLocal: Int,
        armTokens: List<LabelToken>,
        defTok: LabelToken,
        depthOf: (LabelToken) -> Int
    ): Boolean {
        if (node.arms.size < 2) return false
        var minKey = Long.MAX_VALUE
        var maxKey = Long.MIN_VALUE
        for (arm in node.arms) {
            for (k in arm.keys) {
                if (k < minKey) minKey = k
                if (k > maxKey) maxKey = k
            }
        }
        if (minKey < Int.MIN_VALUE.toLong() || maxKey > Int.MAX_VALUE.toLong()) return false
        val span = maxKey - minKey + 1L
        if (span <= 0L || span > 256L) return false

        val tableSize = span.toInt()
        val targetDepths = IntArray(tableSize) { depthOf(defTok) }
        for ((armIdx, arm) in node.arms.withIndex()) {
            val depth = depthOf(armTokens[armIdx])
            for (k in arm.keys) {
                targetDepths[(k - minKey).toInt()] = depth
            }
        }

        // Guard out-of-range keys: (key < minKey || key > maxKey) -> br defTok
        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(keyLocal)
        w.writeByte(Opcodes.I64_CONST); w.writeS64(minKey)
        w.writeByte(Opcodes.I64_LT_S)
        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(keyLocal)
        w.writeByte(Opcodes.I64_CONST); w.writeS64(maxKey)
        w.writeByte(Opcodes.I64_GT_S)
        w.writeByte(Opcodes.I32_OR)
        w.writeByte(Opcodes.BR_IF); w.writeU32(depthOf(defTok))

        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(keyLocal)
        if (minKey != 0L) {
            w.writeByte(Opcodes.I64_CONST); w.writeS64(minKey)
            w.writeByte(Opcodes.I64_SUB)
        }
        w.writeByte(Opcodes.I32_WRAP_I64)
        w.writeByte(Opcodes.BR_TABLE)
        w.writeU32(tableSize)
        for (d in targetDepths) {
            w.writeU32(d)
        }
        w.writeU32(depthOf(defTok))
        return true
    }

    private fun isEmptyNode(node: WasmCfgNode): Boolean = when (node) {
        is WasmCfgNode.Seq -> node.nodes.all(::isEmptyNode)
        else -> false
    }

    private fun endsWithUnconditionalBranchOrReturn(node: WasmCfgNode): Boolean = when (node) {
        is WasmCfgNode.Return, is WasmCfgNode.Throw, WasmCfgNode.Break,
        WasmCfgNode.Continue, is WasmCfgNode.ExitBranch -> true
        is WasmCfgNode.Seq -> node.nodes.lastOrNull()?.let(::endsWithUnconditionalBranchOrReturn) ?: false
        else -> false
    }

    private fun resolveDirectLocalTarget(
        ctx: ModuleCompileContext,
        symbolName: String,
        argCount: Int
    ): DynamoFunctionDecl? {
        val byId = ctx.allFunctions.firstOrNull { it.id == symbolName }
        val candidate = byId ?: ctx.userFuncByName[symbolName] ?: return null
        if (candidate.captureNames.isNotEmpty()) return null
        if (candidate.params.size != argCount) return null
        return candidate
    }

    private fun canInstructionThrow(instr: DynamoInstruction, fn: DynamoFunctionDecl): Boolean = when (instr.opcode) {
        DynamoOpcode.THROW,
        DynamoOpcode.DIV_I32, DynamoOpcode.REM_I32,
        DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64,
        DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL, DynamoOpcode.DYN_DIV,
        DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW, DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR,
        DynamoOpcode.DYN_BIT_XOR, DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR, DynamoOpcode.DYN_USHR,
        DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ, DynamoOpcode.DYN_STRICT_NE,
        DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE, DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE,
        DynamoOpcode.DYN_SPACESHIP, DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS, DynamoOpcode.DYN_BIT_NOT,
        DynamoOpcode.DYN_NOT, DynamoOpcode.DYN_CONCAT, DynamoOpcode.STR_CONCAT_N,
        DynamoOpcode.DYN_TO_BOOL, DynamoOpcode.DYN_TYPEOF, DynamoOpcode.DYN_INSTANCEOF, DynamoOpcode.DYN_CAST,
        DynamoOpcode.GUARD_TYPE, DynamoOpcode.NEW_OBJECT, DynamoOpcode.NEW_ARRAY, DynamoOpcode.NEW_INSTANCE,
        DynamoOpcode.CONSTRUCT, DynamoOpcode.GET_FIELD, DynamoOpcode.SET_FIELD,
        DynamoOpcode.GET_PROP_IC, DynamoOpcode.SET_PROP_IC, DynamoOpcode.GET_INDEX, DynamoOpcode.SET_INDEX,
        DynamoOpcode.DELETE_PROP, DynamoOpcode.DELETE_INDEX, DynamoOpcode.GET_STATIC, DynamoOpcode.SET_STATIC,
        DynamoOpcode.LOAD_ENV, DynamoOpcode.STORE_ENV,
        DynamoOpcode.CALL_DIRECT, DynamoOpcode.CALL_VIRTUAL, DynamoOpcode.CALL_METHOD_IC,
        DynamoOpcode.CALL_DYNAMIC, DynamoOpcode.MAKE_CLOSURE, DynamoOpcode.AWAIT,
        DynamoOpcode.MEM_LOAD_F64, DynamoOpcode.MEM_STORE_F64,
        DynamoOpcode.MEM_LOAD_I32, DynamoOpcode.MEM_STORE_I32,
        DynamoOpcode.MEM_LOAD_I64, DynamoOpcode.MEM_STORE_I64,
        DynamoOpcode.MEM_LOAD_U8, DynamoOpcode.MEM_STORE_U8,
        DynamoOpcode.MEM_COPY, DynamoOpcode.MEM_FILL, DynamoOpcode.HOST_SYSCALL -> true
        DynamoOpcode.BOX -> instr.typeArg != null
        DynamoOpcode.UNBOX -> instr.dst >= 0 && kindOf(fn.registerTypes[instr.dst]) == WasmRegKind.REF
        else -> false
    }

    private fun functionUsesMemory(fn: DynamoFunctionDecl): Boolean =
        fn.blocks.any { b ->
            b.instructions.any {
                when (it.opcode) {
                    DynamoOpcode.MEM_LOAD_F64, DynamoOpcode.MEM_STORE_F64,
                    DynamoOpcode.MEM_LOAD_I32, DynamoOpcode.MEM_STORE_I32,
                    DynamoOpcode.MEM_LOAD_I64, DynamoOpcode.MEM_STORE_I64,
                    DynamoOpcode.MEM_LOAD_U8, DynamoOpcode.MEM_STORE_U8,
                    DynamoOpcode.MEM_COPY, DynamoOpcode.MEM_FILL, DynamoOpcode.MEM_LEN -> true
                    else -> false
                }
            }
        }

    private fun resolveExpFuncIndex(ctx: ModuleCompileContext): Int =
        ctx.helperFuncIndices[WasmMathIntrinsics.HelperKind.EXP]
            ?: ctx.importFuncIndices.getValue("math:exp")

    private fun resolveExpm1FuncIndex(ctx: ModuleCompileContext): Int =
        ctx.helperFuncIndices[WasmMathIntrinsics.HelperKind.EXPM1]
            ?: ctx.importFuncIndices.getValue("math:expm1")

    private fun buildGetGlobalBody(globalIdx: Int): CodeBody {
        val w = WasmBinaryWriter()
        w.writeByte(Opcodes.GLOBAL_GET)
        w.writeU32(globalIdx)
        return CodeBody(emptyList(), w.toByteArray())
    }

    private fun buildSetGlobalBody(globalIdx: Int): CodeBody {
        val w = WasmBinaryWriter()
        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(0)
        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(globalIdx)
        return CodeBody(emptyList(), w.toByteArray())
    }

    private fun buildGetYieldInfoBody(ctx: ModuleCompileContext): CodeBody {
        val w = WasmBinaryWriter()
        for (slot in 0 until YIELD_GLOBAL_COUNT) {
            w.writeByte(Opcodes.LOCAL_GET); w.writeU32(0)
            w.writeByte(Opcodes.I32_CONST); w.writeS32(slot)
            w.writeByte(Opcodes.I32_EQ)
            w.writeByte(Opcodes.IF); w.writeByte(ValueType.VOID_BLOCK)
            w.writeByte(Opcodes.GLOBAL_GET); w.writeU32(ctx.yieldGlobal(slot))
            w.writeByte(Opcodes.RETURN)
            w.writeByte(Opcodes.END)
        }
        w.writeByte(Opcodes.I32_CONST); w.writeS32(-1)
        return CodeBody(emptyList(), w.toByteArray())
    }

    private fun buildSetYieldResumeBody(ctx: ModuleCompileContext): CodeBody {
        val w = WasmBinaryWriter()
        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(0)
        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.yieldGlobal(YG_STATE))
        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(1)
        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.yieldGlobal(YG_RESULT))
        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(2)
        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.yieldGlobal(YG_EXC))
        w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.yieldGlobal(YG_STATUS))
        return CodeBody(emptyList(), w.toByteArray())
    }

    private fun buildResetContinuationBody(ctx: ModuleCompileContext): CodeBody {
        val w = WasmBinaryWriter()
        for (slot in 0 until YIELD_GLOBAL_COUNT) {
            if (slot == YG_FRAME_BASE) continue
            w.writeByte(Opcodes.I32_CONST); w.writeS32(0)
            w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(ctx.yieldGlobal(slot))
        }
        return CodeBody(emptyList(), w.toByteArray())
    }

    private fun isSuspensionSite(fn: DynamoFunctionDecl, instr: DynamoInstruction): Boolean =
        instr.opcode == DynamoOpcode.HOST_SYSCALL ||
            (instr.opcode == DynamoOpcode.CALL_DIRECT &&
                instr.symbolIndex in fn.constantPool.symbols.indices &&
                fn.constantPool.symbols[instr.symbolIndex].startsWith(CAPABILITY_PREFIX))

    /**
     * Splits every basic block after each cooperative suspension site (`HOST_SYSCALL` or external
     * `cap::*` `CALL_DIRECT`) so each suspension is followed by a dedicated continuation block that
     * the resumed dispatcher enters directly by block id. Block ids are renumbered contiguously so
     * try-region ranges keep their membership semantics.
     */
    private fun prepareCooperativeFunction(ctx: ModuleCompileContext, fn: DynamoFunctionDecl): DynamoFunctionDecl {
        val hasSuspension = fn.blocks.any { b -> b.instructions.any { isSuspensionSite(fn, it) } }
        if (!hasSuspension) return fn
        if (fn.isGenerator || fn.isAsync) {
            throw DynamoException(fn, "Cooperative WASM syscalls are not supported in generator/async function '${fn.name}'")
        }
        val finallyBlocks = fn.tryRegions.mapNotNull { r -> r.finallyBlock.takeIf { it >= 0 } }.toSet()

        val segmentsPerBlock = IntArray(fn.blocks.size)
        for ((b, block) in fn.blocks.withIndex()) {
            val count = block.instructions.dropLast(1).count { isSuspensionSite(fn, it) }
            if (count > 0 && b in finallyBlocks) {
                throw DynamoException(
                    fn,
                    "Cooperative WASM syscalls are not supported inside finally block $b of '${fn.name}'"
                )
            }
            segmentsPerBlock[b] = count + 1
        }
        val newStart = IntArray(fn.blocks.size)
        var cursor = 0
        for (b in fn.blocks.indices) {
            newStart[b] = cursor
            cursor += segmentsPerBlock[b]
        }
        fun newEnd(b: Int): Int = newStart[b] + segmentsPerBlock[b] - 1
        fun remap(target: Int): Int = if (target >= 0) newStart[target] else target

        val newBlocks = ArrayList<DynamoBasicBlock>(cursor)
        val continuations = LinkedHashMap<Int, DynamoInstruction>()
        for ((b, block) in fn.blocks.withIndex()) {
            val term = block.instructions.last()
            val body = block.instructions.dropLast(1)
            var segment = ArrayList<DynamoInstruction>()
            var segIdx = 0
            for (instr in body) {
                val rewritten = if (instr.opcode == DynamoOpcode.CALL_DIRECT && isSuspensionSite(fn, instr)) {
                    instr.copy(opcode = DynamoOpcode.HOST_SYSCALL, immBool = false, immLong = 0L)
                } else {
                    instr
                }
                segment.add(rewritten)
                if (isSuspensionSite(fn, rewritten)) {
                    val segId = newStart[b] + segIdx
                    segment.add(DynamoInstruction(opcode = DynamoOpcode.JUMP, targetBlock = segId + 1, line = rewritten.line))
                    newBlocks.add(DynamoBasicBlock(segId, "${block.label}#$segIdx", segment))
                    continuations[segId + 1] = rewritten
                    segment = ArrayList()
                    segIdx++
                }
            }
            val remappedTerm = term.copy(
                targetBlock = remap(term.targetBlock),
                falseBlock = remap(term.falseBlock),
                switchTargets = IntArray(term.switchTargets.size) { i -> remap(term.switchTargets[i]) }
            )
            segment.add(remappedTerm)
            val lastId = newStart[b] + segIdx
            newBlocks.add(DynamoBasicBlock(lastId, if (segIdx == 0) block.label else "${block.label}#$segIdx", segment))
        }
        val newRegions = fn.tryRegions.map { r ->
            r.copy(
                tryStartBlock = newStart[r.tryStartBlock],
                tryEndBlock = newEnd(r.tryEndBlock),
                catchBlock = remap(r.catchBlock),
                finallyBlock = remap(r.finallyBlock)
            )
        }
        ctx.usesCooperative = true
        ctx.suspendingFunctionIds.add(fn.id)
        ctx.continuationsByFnId[fn.id] = continuations
        return fn.copy(blocks = newBlocks, tryRegions = newRegions)
    }

    private fun buildSetTwoGlobalsBody(g0: Int, g1: Int): CodeBody {
        val w = WasmBinaryWriter()
        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(0)
        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(g0)
        w.writeByte(Opcodes.LOCAL_GET); w.writeU32(1)
        w.writeByte(Opcodes.GLOBAL_SET); w.writeU32(g1)
        return CodeBody(emptyList(), w.toByteArray())
    }

    private fun sanitizeExportName(raw: String): String {
        val sb = StringBuilder(raw.length + 2)
        for (ch in raw) {
            if (ch.isLetterOrDigit() || ch == '_' || ch == '$' || ch == '.') sb.append(ch)
            else sb.append('_')
        }
        if (sb.isEmpty()) sb.append("fn")
        return sb.toString()
    }

    companion object {
        /** Yield status reported by `__get_yield_status()` when execution completed normally. */
        const val STATUS_DONE = 0

        /** Yield status reported by `__get_yield_status()` when a cooperative host syscall is pending. */
        const val STATUS_YIELD_HOSTCALL = 1

        /** Yield status reported by `__get_yield_status()` when loop fuel was exhausted. */
        const val STATUS_FUEL_EXHAUSTED = 2

        /** Slot indices accepted by the exported `__get_yield_info(slot)` helper. */
        const val YG_STATUS = 0
        const val YG_STATE = 1
        const val YG_SYM = 2
        const val YG_CAP = 3
        const val YG_OP = 4
        const val YG_IS_ARENA = 5
        const val YG_REQ_OFF = 6
        const val YG_REQ_LEN = 7
        const val YG_RESP_OFF = 8
        const val YG_RESP_CAP = 9
        const val YG_RESULT = 10
        const val YG_EXC = 11
        const val YG_FRAME_BASE = 12
        const val YIELD_GLOBAL_COUNT = 13

        /** Bytes reserved per spilled Wasm local inside a cooperative continuation frame. */
        const val SPILL_SLOT_BYTES = 8

        private const val CAPABILITY_PREFIX = "cap::"
        internal const val BOX_TAG_I32 = 0
        internal const val BOX_TAG_I8 = 1
        internal const val BOX_TAG_U8 = 2
        internal const val BOX_TAG_I16 = 3

        internal fun typeBoxTag(type: DynamoType): Int = when (type) {
            DynamoType.I8 -> BOX_TAG_I8
            DynamoType.U8 -> BOX_TAG_U8
            DynamoType.I16 -> BOX_TAG_I16
            else -> BOX_TAG_I32
        }

        fun kindOf(type: DynamoType): WasmRegKind = when (type) {
            DynamoType.Bool, DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32 -> WasmRegKind.I32
            DynamoType.I64 -> WasmRegKind.I64
            DynamoType.F32 -> WasmRegKind.F32
            DynamoType.F64 -> WasmRegKind.F64
            else -> WasmRegKind.REF
        }

        private val ALL_IMPORT_SPECS: List<ImportSpec> = listOf(
            // Math imports
            ImportSpec("math:rem", "math", "rem", listOf(ValueType.F64, ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:exp", "math", "exp", listOf(ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:expm1", "math", "expm1", listOf(ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:log", "math", "log", listOf(ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:log1p", "math", "log1p", listOf(ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:pow", "math", "pow", listOf(ValueType.F64, ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:sin", "math", "sin", listOf(ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:cos", "math", "cos", listOf(ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:tanh", "math", "tanh", listOf(ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:sinh", "math", "sinh", listOf(ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:cosh", "math", "cosh", listOf(ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:atan2", "math", "atan2", listOf(ValueType.F64, ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:hypot", "math", "hypot", listOf(ValueType.F64, ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:erf", "math", "erf", listOf(ValueType.F64), listOf(ValueType.F64)),
            ImportSpec("math:fma", "math", "fma", listOf(ValueType.F64, ValueType.F64, ValueType.F64), listOf(ValueType.F64)),

            // Dynamo runtime trampoline imports
            ImportSpec("dynamo:const_str", "dynamo", "const_str", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:const_bytes", "dynamo", "const_bytes", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:load_regex", "dynamo", "load_regex", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:load_template", "dynamo", "load_template", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:load_precompiled", "dynamo", "load_precompiled", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:load_this", "dynamo", "load_this", emptyList(), listOf(ValueType.I32)),
            ImportSpec("dynamo:load_capture", "dynamo", "load_capture", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:box_bool", "dynamo", "box_bool", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:box_i32", "dynamo", "box_i32", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:box_i64", "dynamo", "box_i64", listOf(ValueType.I64), listOf(ValueType.I32)),
            ImportSpec("dynamo:box_f32", "dynamo", "box_f32", listOf(ValueType.F32), listOf(ValueType.I32)),
            ImportSpec("dynamo:box_f64", "dynamo", "box_f64", listOf(ValueType.F64), listOf(ValueType.I32)),
            ImportSpec("dynamo:unbox_i32", "dynamo", "unbox_i32", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:unbox_i64", "dynamo", "unbox_i64", listOf(ValueType.I32), listOf(ValueType.I64)),
            ImportSpec("dynamo:unbox_f64", "dynamo", "unbox_f64", listOf(ValueType.I32), listOf(ValueType.F64)),
            ImportSpec("dynamo:to_bool", "dynamo", "to_bool", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:dyn_binary", "dynamo", "dyn_binary", listOf(ValueType.I32, ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:dyn_compare", "dynamo", "dyn_compare", listOf(ValueType.I32, ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:dyn_unary", "dynamo", "dyn_unary", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:dyn_concat", "dynamo", "dyn_concat", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:typeof", "dynamo", "typeof", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:instanceof", "dynamo", "instanceof", listOf(ValueType.I32, ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:cast", "dynamo", "cast", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:guard_type", "dynamo", "guard_type", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:new_object", "dynamo", "new_object", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:get_field", "dynamo", "get_field", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:set_field", "dynamo", "set_field", listOf(ValueType.I32, ValueType.I32, ValueType.I32), emptyList()),
            ImportSpec("dynamo:get_prop_ic", "dynamo", "get_prop_ic", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:set_prop_ic", "dynamo", "set_prop_ic", listOf(ValueType.I32, ValueType.I32, ValueType.I32), emptyList()),
            ImportSpec("dynamo:get_index", "dynamo", "get_index", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:set_index", "dynamo", "set_index", listOf(ValueType.I32, ValueType.I32, ValueType.I32), emptyList()),
            ImportSpec("dynamo:delete_prop", "dynamo", "delete_prop", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:delete_index", "dynamo", "delete_index", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:get_static", "dynamo", "get_static", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:set_static", "dynamo", "set_static", listOf(ValueType.I32, ValueType.I32), emptyList()),
            ImportSpec("dynamo:alloc_cell", "dynamo", "alloc_cell", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:load_cell", "dynamo", "load_cell", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:store_cell", "dynamo", "store_cell", listOf(ValueType.I32, ValueType.I32), emptyList()),
            ImportSpec("dynamo:load_env", "dynamo", "load_env", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:store_env", "dynamo", "store_env", listOf(ValueType.I32, ValueType.I32, ValueType.I32), emptyList()),
            ImportSpec("dynamo:define_env", "dynamo", "define_env", listOf(ValueType.I32, ValueType.I32), emptyList()),
            ImportSpec("dynamo:arg_reset", "dynamo", "arg_reset", emptyList(), emptyList()),
            ImportSpec("dynamo:arg_push", "dynamo", "arg_push", listOf(ValueType.I32), emptyList()),
            ImportSpec("dynamo:str_concat_n", "dynamo", "str_concat_n", emptyList(), listOf(ValueType.I32)),
            ImportSpec("dynamo:new_array", "dynamo", "new_array", emptyList(), listOf(ValueType.I32)),
            ImportSpec("dynamo:new_instance", "dynamo", "new_instance", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:construct", "dynamo", "construct", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:call_direct", "dynamo", "call_direct", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:call_virtual", "dynamo", "call_virtual", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:call_method_ic", "dynamo", "call_method_ic", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:call_dynamic", "dynamo", "call_dynamic", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:make_closure", "dynamo", "make_closure", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:throw", "dynamo", "throw", listOf(ValueType.I32), emptyList()),
            ImportSpec("dynamo:throw_oob", "dynamo", "throw_oob", listOf(ValueType.I32, ValueType.I32, ValueType.I32), emptyList()),
            ImportSpec("dynamo:throw_div_zero", "dynamo", "throw_div_zero", emptyList(), emptyList()),
            ImportSpec("dynamo:matches_exception", "dynamo", "matches_exception", listOf(ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:await", "dynamo", "await", listOf(ValueType.I32), listOf(ValueType.I32)),
            ImportSpec("dynamo:mem_load_f64", "dynamo", "mem_load_f64", listOf(ValueType.I32, ValueType.I64, ValueType.I64), listOf(ValueType.F64)),
            ImportSpec("dynamo:mem_store_f64", "dynamo", "mem_store_f64", listOf(ValueType.I32, ValueType.I64, ValueType.F64, ValueType.I64), emptyList()),
            ImportSpec("dynamo:mem_load_i32", "dynamo", "mem_load_i32", listOf(ValueType.I32, ValueType.I64, ValueType.I64), listOf(ValueType.I32)),
            ImportSpec("dynamo:mem_store_i32", "dynamo", "mem_store_i32", listOf(ValueType.I32, ValueType.I64, ValueType.I32, ValueType.I64), emptyList()),
            ImportSpec("dynamo:mem_load_i64", "dynamo", "mem_load_i64", listOf(ValueType.I32, ValueType.I64, ValueType.I64), listOf(ValueType.I64)),
            ImportSpec("dynamo:mem_store_i64", "dynamo", "mem_store_i64", listOf(ValueType.I32, ValueType.I64, ValueType.I64, ValueType.I64), emptyList()),
            ImportSpec("dynamo:mem_load_u8", "dynamo", "mem_load_u8", listOf(ValueType.I32, ValueType.I64, ValueType.I64), listOf(ValueType.I32)),
            ImportSpec("dynamo:mem_store_u8", "dynamo", "mem_store_u8", listOf(ValueType.I32, ValueType.I64, ValueType.I32, ValueType.I64), emptyList()),
            ImportSpec("dynamo:mem_copy", "dynamo", "mem_copy", listOf(ValueType.I32, ValueType.I64, ValueType.I32, ValueType.I64, ValueType.I64), emptyList()),
            ImportSpec("dynamo:mem_fill", "dynamo", "mem_fill", listOf(ValueType.I32, ValueType.I64, ValueType.I64, ValueType.I32), emptyList()),
            ImportSpec("dynamo:mem_len", "dynamo", "mem_len", listOf(ValueType.I32, ValueType.I64), listOf(ValueType.I64)),
            ImportSpec("dynamo:host_syscall", "dynamo", "host_syscall", listOf(ValueType.I32, ValueType.I32, ValueType.I32), listOf(ValueType.I32)),
            ImportSpec(
                "dynamo:host_syscall_arena",
                "dynamo",
                "host_syscall_arena",
                listOf(ValueType.I32, ValueType.I32, ValueType.I32, ValueType.I32, ValueType.I32, ValueType.I32, ValueType.I32),
                listOf(ValueType.I32)
            ),
            ImportSpec("dynamo:fuel_exhausted", "dynamo", "fuel_exhausted", emptyList(), emptyList())
        )
    }
}
