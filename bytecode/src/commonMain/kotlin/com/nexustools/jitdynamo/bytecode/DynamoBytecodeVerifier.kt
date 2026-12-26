package com.nexustools.jitdynamo.bytecode

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrVerificationException
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry

/**
 * Extended bytecode and IR verifier enforcing structural invariants, resource budgets,
 * [DynamoIrProfile] capability restrictions, CFG definite assignment, typed-register compatibility,
 * and strict declared-import closure.
 */
open class DynamoBytecodeVerifier(
    private val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT
) : DynamoIrVerifier() {
    override fun verifyModule(module: DynamoModule) {
        verifyModule(
            module = module,
            profile = DynamoIrProfile.FULL_DYNAMIC,
            limits = DynamoBytecodeLimits(),
            declaredImports = null
        )
    }

    fun verifyModule(
        module: DynamoModule,
        profile: DynamoIrProfile = DynamoIrProfile.FULL_DYNAMIC,
        limits: DynamoBytecodeLimits = DynamoBytecodeLimits(),
        declaredImports: Set<String>? = null
    ) {
        super.verifyModule(module)
        verifyModuleLimits(module, limits)

        val allFns = module.allFunctions()
        if (allFns.size > limits.maxFunctions) {
            throw DynamoIrVerificationException(
                "Module '${module.name}' has ${allFns.size} functions, exceeding maxFunctions ${limits.maxFunctions}"
            )
        }

        val definedSymbols = HashSet<String>(allFns.size * 2)
        val fnsById = HashMap<String, DynamoFunctionDecl>(allFns.size * 2)
        for (fn in allFns) {
            definedSymbols.add(fn.id)
            definedSymbols.add(fn.name)
            fnsById[fn.id] = fn
        }
        val tablesByName = module.functionTables.associateBy { it.name }

        for (fn in allFns) {
            verifyFunctionLimits(fn, limits)
            verifyProfileOpcodes(fn, profile)
            verifyDefiniteAssignment(fn)
            verifyRegisterTypeCompatibility(fn)
            if (profile == DynamoIrProfile.SANDBOXED_PLUGIN) {
                verifySandboxedMemoryAndTableOps(fn, tablesByName, fnsById)
            }
            if (declaredImports != null) {
                verifyDeclaredImports(fn, definedSymbols, declaredImports)
            }
        }
    }

    fun verifyBytes(
        bytes: ByteArray,
        profile: DynamoIrProfile = DynamoIrProfile.FULL_DYNAMIC,
        limits: DynamoBytecodeLimits = DynamoBytecodeLimits(),
        declaredImports: Set<String>? = null
    ): DynamoModule {
        val module = DynamoBytecodeReader.readModule(bytes, limits)
        verifyModule(module, profile, limits, declaredImports)
        return module
    }

    private fun verifyModuleLimits(module: DynamoModule, limits: DynamoBytecodeLimits) {
        if (module.compiledRegexPool.size > limits.maxPoolEntries ||
            module.formatTemplatePool.size > limits.maxPoolEntries ||
            module.byteBlobs.size > limits.maxPoolEntries ||
            module.precompiledArtifactPool.size > limits.maxPoolEntries
        ) {
            throw DynamoIrVerificationException(
                "Module '${module.name}' pool entry count exceeds maxPoolEntries ${limits.maxPoolEntries}"
            )
        }
        var totalConstBytes = 0L
        for (blob in module.byteBlobs) {
            totalConstBytes += blob.size.toLong()
            if (totalConstBytes > limits.maxConstantBytes) {
                throw DynamoIrVerificationException(
                    "Module '${module.name}' constant bytes exceed maxConstantBytes ${limits.maxConstantBytes}"
                )
            }
        }
        for (art in module.precompiledArtifactPool) {
            totalConstBytes += art.binaryPayload.size.toLong()
            if (totalConstBytes > limits.maxConstantBytes) {
                throw DynamoIrVerificationException(
                    "Module '${module.name}' constant bytes exceed maxConstantBytes ${limits.maxConstantBytes}"
                )
            }
        }

        var declCount = module.exportDecls.size + module.reExports.size
        fun checkType(type: DynamoType, fnId: String? = null) {
            val depth = typeDepth(type)
            if (depth > limits.maxTypeNestingDepth) {
                throw DynamoIrVerificationException(
                    "Type nesting depth $depth exceeds maxTypeNestingDepth ${limits.maxTypeNestingDepth}",
                    fnId
                )
            }
        }
        fun checkField(f: DynamoFieldDecl) {
            declCount++
            checkType(f.type)
        }
        fun checkIface(iface: DynamoInterfaceDecl) {
            declCount++
            for (p in iface.properties) checkField(p)
            for (m in iface.methods) declCount++
        }
        fun checkClass(cls: DynamoClassDecl) {
            declCount++
            for (f in cls.fields) checkField(f)
            for (sf in cls.staticFields) checkField(sf)
            declCount += cls.constructors.size + cls.methods.size + cls.staticMethods.size
            for (nested in cls.nestedClasses) checkClass(nested)
        }
        fun checkEnum(en: DynamoEnumDecl) {
            declCount++
            en.backingType?.let { checkType(it) }
            declCount += en.methods.size + en.staticMethods.size
        }
        fun checkNamespace(ns: DynamoNamespaceDecl) {
            declCount++
            for (iface in ns.interfaces) checkIface(iface)
            for (cls in ns.classes) checkClass(cls)
            for (en in ns.enums) checkEnum(en)
            for (p in ns.properties) checkField(p)
            declCount += ns.exports.size + ns.reExports.size
            for (sub in ns.namespaces) checkNamespace(sub)
        }

        for (iface in module.interfaces) checkIface(iface)
        for (cls in module.classes) checkClass(cls)
        for (en in module.enums) checkEnum(en)
        for (ns in module.namespaces) checkNamespace(ns)
        if (declCount > limits.maxDeclarations) {
            throw DynamoIrVerificationException(
                "Module '${module.name}' declaration count $declCount exceeds maxDeclarations ${limits.maxDeclarations}"
            )
        }
    }

    private fun verifyFunctionLimits(fn: DynamoFunctionDecl, limits: DynamoBytecodeLimits) {
        if (fn.registerCount > limits.maxRegisters) {
            throw DynamoIrVerificationException(
                "registerCount ${fn.registerCount} exceeds maxRegisters ${limits.maxRegisters}",
                fn.id
            )
        }
        if (fn.blocks.size > limits.maxBlocksPerFunction) {
            throw DynamoIrVerificationException(
                "blockCount ${fn.blocks.size} exceeds maxBlocksPerFunction ${limits.maxBlocksPerFunction}",
                fn.id
            )
        }
        val pool = fn.constantPool
        if (pool.ints.size > limits.maxPoolEntries ||
            pool.doubles.size > limits.maxPoolEntries ||
            pool.strings.size > limits.maxPoolEntries ||
            pool.symbols.size > limits.maxPoolEntries ||
            pool.byteBlobs.size > limits.maxPoolEntries ||
            pool.regexDescriptors.size > limits.maxPoolEntries ||
            pool.formatTemplates.size > limits.maxPoolEntries ||
            pool.precompiledArtifacts.size > limits.maxPoolEntries ||
            fn.icSlotNames.size > limits.maxPoolEntries
        ) {
            throw DynamoIrVerificationException(
                "Constant pool entries exceed maxPoolEntries ${limits.maxPoolEntries}",
                fn.id
            )
        }
        var poolBytes = 0L
        for (s in pool.strings) poolBytes += s.length.toLong()
        for (b in pool.byteBlobs) poolBytes += b.size.toLong()
        for (art in pool.precompiledArtifacts) poolBytes += art.binaryPayload.size.toLong()
        if (poolBytes > limits.maxConstantBytes) {
            throw DynamoIrVerificationException(
                "Function constant pool bytes exceed maxConstantBytes ${limits.maxConstantBytes}",
                fn.id
            )
        }

        fun checkType(type: DynamoType, blockId: Int? = null, instrIdx: Int? = null) {
            val d = typeDepth(type)
            if (d > limits.maxTypeNestingDepth) {
                throw DynamoIrVerificationException(
                    "Type nesting depth $d exceeds maxTypeNestingDepth ${limits.maxTypeNestingDepth}",
                    fn.id,
                    blockId,
                    instrIdx
                )
            }
        }
        checkType(fn.returnType)
        for (p in fn.params) checkType(p.type)
        for (rt in fn.registerTypes) checkType(rt)

        var totalInstrs = 0
        for (block in fn.blocks) {
            totalInstrs += block.instructions.size
            if (totalInstrs > limits.maxInstructionsPerFunction) {
                throw DynamoIrVerificationException(
                    "Instruction count $totalInstrs exceeds maxInstructionsPerFunction ${limits.maxInstructionsPerFunction}",
                    fn.id,
                    block.id
                )
            }
            for ((idx, instr) in block.instructions.withIndex()) {
                if (instr.switchKeys.size > limits.maxSwitchCases) {
                    throw DynamoIrVerificationException(
                        "SWITCH_TABLE cases ${instr.switchKeys.size} exceed maxSwitchCases ${limits.maxSwitchCases}",
                        fn.id,
                        block.id,
                        idx
                    )
                }
                if (instr.argRegs.size > limits.maxArgRegs) {
                    throw DynamoIrVerificationException(
                        "argRegs.size ${instr.argRegs.size} exceeds maxArgRegs ${limits.maxArgRegs}",
                        fn.id,
                        block.id,
                        idx
                    )
                }
                instr.typeArg?.let { checkType(it, block.id, idx) }
            }
        }
    }

    private fun verifyProfileOpcodes(fn: DynamoFunctionDecl, profile: DynamoIrProfile) {
        if (profile == DynamoIrProfile.FULL_DYNAMIC) return
        for (block in fn.blocks) {
            for ((idx, instr) in block.instructions.withIndex()) {
                if (!profile.isOpcodeAllowed(instr.opcode)) {
                    throw DynamoIrVerificationException(
                        "Opcode ${instr.opcode} is forbidden under profile $profile",
                        fn.id,
                        block.id,
                        idx
                    )
                }
            }
        }
    }

    private fun verifySandboxedMemoryAndTableOps(
        fn: DynamoFunctionDecl,
        tablesByName: Map<String, com.nexustools.jitdynamo.ir.DynamoFunctionTableDecl>,
        fnsById: Map<String, DynamoFunctionDecl>
    ) {
        for (block in fn.blocks) {
            for ((idx, instr) in block.instructions.withIndex()) {
                when (instr.opcode) {
                    DynamoOpcode.CALL_INDIRECT_TABLE -> {
                        val tableName = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                            ?: throw DynamoIrVerificationException(
                                "CALL_INDIRECT_TABLE symbolIndex ${instr.symbolIndex} out of bounds",
                                fn.id,
                                block.id,
                                idx
                            )
                        val table = tablesByName[tableName]
                            ?: throw DynamoIrVerificationException(
                                "CALL_INDIRECT_TABLE references unknown function table '$tableName'",
                                fn.id,
                                block.id,
                                idx
                            )
                        for (targetId in table.functionIds) {
                            val targetFn = fnsById[targetId] ?: continue
                            if (targetFn.params.size != instr.argRegs.size) {
                                throw DynamoIrVerificationException(
                                    "CALL_INDIRECT_TABLE '$tableName' arity mismatch for '$targetId': expected ${targetFn.params.size}, got ${instr.argRegs.size}",
                                    fn.id,
                                    block.id,
                                    idx
                                )
                            }
                        }
                    }
                    DynamoOpcode.MEM_GROW -> {
                        val deltaType = fn.registerTypes.getOrNull(instr.srcB)
                        if (deltaType != null && deltaType != DynamoType.I32 && deltaType != DynamoType.I64 && deltaType != DynamoType.Dynamic) {
                            throw DynamoIrVerificationException(
                                "MEM_GROW deltaBytes register ${instr.srcB} must be I32/I64/Dynamic (was $deltaType)",
                                fn.id,
                                block.id,
                                idx
                            )
                        }
                        val dstType = fn.registerTypes.getOrNull(instr.dst)
                        if (dstType != null && dstType != DynamoType.I32 && dstType != DynamoType.I64 && dstType != DynamoType.Dynamic) {
                            throw DynamoIrVerificationException(
                                "MEM_GROW dst register ${instr.dst} must be I32/I64/Dynamic (was $dstType)",
                                fn.id,
                                block.id,
                                idx
                            )
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun verifyDefiniteAssignment(fn: DynamoFunctionDecl) {
        val regCount = fn.registerCount
        if (regCount == 0 || fn.blocks.isEmpty()) return

        val blockCount = fn.blocks.size
        val reachable = BooleanArray(blockCount)
        val queue = ArrayDeque<Int>()
        reachable[0] = true
        queue.addLast(0)
        while (queue.isNotEmpty()) {
            val bId = queue.removeFirst()
            val term = fn.blocks[bId].terminatorOrNull()
            term?.forEachSuccessor { succ ->
                if (succ in 0 until blockCount && !reachable[succ]) {
                    reachable[succ] = true
                    queue.addLast(succ)
                }
            }
            for (region in fn.tryRegions) {
                if (bId in region.tryStartBlock..region.tryEndBlock) {
                    if (region.catchBlock in 0 until blockCount && !reachable[region.catchBlock]) {
                        reachable[region.catchBlock] = true
                        queue.addLast(region.catchBlock)
                    }
                    if (region.finallyBlock in 0 until blockCount && !reachable[region.finallyBlock]) {
                        reachable[region.finallyBlock] = true
                        queue.addLast(region.finallyBlock)
                    }
                }
            }
        }

        val cfgPreds = Array(blockCount) { ArrayList<Int>() }
        for (bId in 0 until blockCount) {
            if (!reachable[bId]) continue
            fn.blocks[bId].terminatorOrNull()?.forEachSuccessor { succ ->
                if (succ in 0 until blockCount && reachable[succ]) {
                    cfgPreds[succ].add(bId)
                }
            }
        }

        data class TryIncoming(val tryBlockId: Int, val definedCatchReg: Int)
        val tryPreds = Array(blockCount) { ArrayList<TryIncoming>() }
        for (region in fn.tryRegions) {
            for (tb in region.tryStartBlock..region.tryEndBlock) {
                if (!reachable[tb]) continue
                if (region.catchBlock in 0 until blockCount) {
                    tryPreds[region.catchBlock].add(TryIncoming(tb, region.catchReg))
                }
                if (region.finallyBlock in 0 until blockCount && region.finallyBlock != region.catchBlock) {
                    tryPreds[region.finallyBlock].add(TryIncoming(tb, -1))
                }
            }
        }

        val inSets = Array(blockCount) { BooleanArray(regCount) }
        val outSets = Array(blockCount) { b ->
            if (b == 0 || !reachable[b]) BooleanArray(regCount) else BooleanArray(regCount) { true }
        }

        fun simulateBlock(bId: Int) {
            val cur = inSets[bId].copyOf()
            for (instr in fn.blocks[bId].instructions) {
                if (instr.dst >= 0) {
                    cur[instr.dst] = true
                }
            }
            outSets[bId] = cur
        }
        simulateBlock(0)

        val candidate = BooleanArray(regCount)
        var changed = true
        while (changed) {
            changed = false
            for (bId in 1 until blockCount) {
                if (!reachable[bId]) continue
                val cPreds = cfgPreds[bId]
                val tPreds = tryPreds[bId]
                if (cPreds.isEmpty() && tPreds.isEmpty()) continue

                candidate.fill(true)
                for (p in cPreds) {
                    val pOut = outSets[p]
                    for (r in 0 until regCount) {
                        if (!pOut[r]) candidate[r] = false
                    }
                }
                for (tp in tPreds) {
                    val tIn = inSets[tp.tryBlockId]
                    val catchReg = tp.definedCatchReg
                    for (r in 0 until regCount) {
                        if (r != catchReg && !tIn[r]) candidate[r] = false
                    }
                }

                val curIn = inSets[bId]
                var inChanged = false
                for (r in 0 until regCount) {
                    if (curIn[r] != candidate[r]) {
                        curIn[r] = candidate[r]
                        inChanged = true
                    }
                }

                val oldOut = outSets[bId]
                val newOut = curIn.copyOf()
                for (instr in fn.blocks[bId].instructions) {
                    if (instr.dst >= 0) newOut[instr.dst] = true
                }
                var outChanged = false
                for (r in 0 until regCount) {
                    if (oldOut[r] != newOut[r]) {
                        outChanged = true
                        break
                    }
                }
                if (outChanged) {
                    outSets[bId] = newOut
                    changed = true
                } else if (inChanged) {
                    changed = true
                }
            }
        }

        // Verify all read-before-write occurrences in reachable blocks
        for (bId in 0 until blockCount) {
            if (!reachable[bId]) continue
            val assigned = inSets[bId].copyOf()
            val instrs = fn.blocks[bId].instructions
            for (idx in instrs.indices) {
                val instr = instrs[idx]
                instr.forEachReadReg { reg ->
                    if (!assigned[reg]) {
                        throw DynamoIrVerificationException(
                            "Register r$reg read before definite assignment",
                            fn.id,
                            bId,
                            idx
                        )
                    }
                }
                if (instr.dst >= 0) {
                    assigned[instr.dst] = true
                }
            }
        }
    }

    private fun verifyRegisterTypeCompatibility(fn: DynamoFunctionDecl) {
        val regTypes = fn.registerTypes

        fun requireRegClass(
            blockId: Int,
            idx: Int,
            role: String,
            reg: Int,
            expectedDesc: String,
            predicate: (DynamoType) -> Boolean
        ) {
            if (reg < 0) return
            val actual = regTypes[reg]
            if (!predicate(actual)) {
                throw DynamoIrVerificationException(
                    "Register r$reg ($role) has type $actual incompatible with $expectedDesc",
                    fn.id,
                    blockId,
                    idx
                )
            }
        }

        for (block in fn.blocks) {
            for ((idx, instr) in block.instructions.withIndex()) {
                when (instr.opcode) {
                    DynamoOpcode.ADD_I32,
                    DynamoOpcode.SUB_I32,
                    DynamoOpcode.MUL_I32,
                    DynamoOpcode.DIV_I32,
                    DynamoOpcode.REM_I32,
                    DynamoOpcode.AND_I32,
                    DynamoOpcode.OR_I32,
                    DynamoOpcode.XOR_I32,
                    DynamoOpcode.SHL_I32,
                    DynamoOpcode.SHR_I32,
                    DynamoOpcode.USHR_I32,
                    DynamoOpcode.CMP_I32 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "I32-compatible", ::isInt32Compatible)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "I32-compatible", ::isInt32Compatible)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "I32-compatible", ::isInt32Compatible)
                    }
                    DynamoOpcode.NEG_I32 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "I32-compatible", ::isInt32Compatible)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "I32-compatible", ::isInt32Compatible)
                    }
                    DynamoOpcode.SELECT_I32 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "I32-compatible", ::isInt32Compatible)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "I32-compatible", ::isInt32Compatible)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "I32-compatible", ::isInt32Compatible)
                        requireRegClass(block.id, idx, "srcC", instr.srcC, "condition", ::isConditionCompatible)
                    }

                    DynamoOpcode.ADD_I64,
                    DynamoOpcode.SUB_I64,
                    DynamoOpcode.MUL_I64,
                    DynamoOpcode.DIV_I64,
                    DynamoOpcode.REM_I64,
                    DynamoOpcode.AND_I64,
                    DynamoOpcode.OR_I64,
                    DynamoOpcode.XOR_I64,
                    DynamoOpcode.SHL_I64,
                    DynamoOpcode.SHR_I64,
                    DynamoOpcode.USHR_I64,
                    DynamoOpcode.CMP_I64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "integer-like", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "integer-like", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "integer-like", DynamoType::isIntegerLike)
                    }
                    DynamoOpcode.NEG_I64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "integer-like", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "integer-like", DynamoType::isIntegerLike)
                    }
                    DynamoOpcode.SELECT_I64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "integer-like", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "integer-like", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "integer-like", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcC", instr.srcC, "condition", ::isConditionCompatible)
                    }

                    DynamoOpcode.ADD_F64,
                    DynamoOpcode.SUB_F64,
                    DynamoOpcode.MUL_F64,
                    DynamoOpcode.DIV_F64,
                    DynamoOpcode.REM_F64,
                    DynamoOpcode.MIN_F64,
                    DynamoOpcode.MAX_F64,
                    DynamoOpcode.COPYSIGN_F64,
                    DynamoOpcode.POW_F64,
                    DynamoOpcode.ATAN2_F64,
                    DynamoOpcode.HYPOT_F64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "floating-point", DynamoType::isFloatingPoint)
                    }
                    DynamoOpcode.CMP_F64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "integer/bool", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "floating-point", DynamoType::isFloatingPoint)
                    }
                    DynamoOpcode.NEG_F64,
                    DynamoOpcode.SQRT_F64,
                    DynamoOpcode.ABS_F64,
                    DynamoOpcode.FLOOR_F64,
                    DynamoOpcode.CEIL_F64,
                    DynamoOpcode.TRUNC_F64,
                    DynamoOpcode.EXP_F64,
                    DynamoOpcode.EXPM1_F64,
                    DynamoOpcode.LOG_F64,
                    DynamoOpcode.LOG1P_F64,
                    DynamoOpcode.SIN_F64,
                    DynamoOpcode.COS_F64,
                    DynamoOpcode.TANH_F64,
                    DynamoOpcode.SINH_F64,
                    DynamoOpcode.COSH_F64,
                    DynamoOpcode.ERF_F64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "floating-point", DynamoType::isFloatingPoint)
                    }
                    DynamoOpcode.FMA_F64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcC", instr.srcC, "floating-point", DynamoType::isFloatingPoint)
                    }
                    DynamoOpcode.SELECT_F64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcC", instr.srcC, "condition", ::isConditionCompatible)
                    }

                    DynamoOpcode.CONV_I64_F64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "integer-like", DynamoType::isIntegerLike)
                    }
                    DynamoOpcode.CONV_F64_I64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "integer-like", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "floating-point", DynamoType::isFloatingPoint)
                    }
                    DynamoOpcode.CONV_I32_I64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "I64", ::isInt64Exact)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "I32-compatible", ::isInt32Compatible)
                    }
                    DynamoOpcode.CONV_I64_I32 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "I32-compatible", ::isInt32Compatible)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "I64", ::isInt64Exact)
                    }
                    DynamoOpcode.CONV_I32_F64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "I32-compatible", ::isInt32Compatible)
                    }
                    DynamoOpcode.CONV_F64_I32 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "I32-compatible", ::isInt32Compatible)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "floating-point", DynamoType::isFloatingPoint)
                    }
                    DynamoOpcode.F64_TO_BITS_I64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "I64", ::isInt64Exact)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "floating-point", DynamoType::isFloatingPoint)
                    }
                    DynamoOpcode.I64_BITS_TO_F64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "I64", ::isInt64Exact)
                    }

                    DynamoOpcode.MEM_LOAD_F64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "floating-point", DynamoType::isFloatingPoint)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "integer offset", DynamoType::isIntegerLike)
                    }
                    DynamoOpcode.MEM_STORE_F64 -> {
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "integer offset", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcC", instr.srcC, "floating-point", DynamoType::isFloatingPoint)
                    }
                    DynamoOpcode.MEM_LOAD_I32, DynamoOpcode.MEM_LOAD_U8 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "I32-compatible", ::isInt32Compatible)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "integer offset", DynamoType::isIntegerLike)
                    }
                    DynamoOpcode.MEM_STORE_I32, DynamoOpcode.MEM_STORE_U8 -> {
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "integer offset", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcC", instr.srcC, "I32-compatible", ::isInt32Compatible)
                    }
                    DynamoOpcode.MEM_LOAD_I64 -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "integer-like", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "integer offset", DynamoType::isIntegerLike)
                    }
                    DynamoOpcode.MEM_STORE_I64 -> {
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "integer offset", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcC", instr.srcC, "integer-like", DynamoType::isIntegerLike)
                    }
                    DynamoOpcode.MEM_LEN -> {
                        requireRegClass(block.id, idx, "dst", instr.dst, "integer-like", DynamoType::isIntegerLike)
                    }
                    DynamoOpcode.MEM_COPY -> {
                        requireRegClass(block.id, idx, "srcC", instr.srcC, "integer length", DynamoType::isIntegerLike)
                        if (instr.argRegs.isEmpty()) {
                            requireRegClass(block.id, idx, "srcA", instr.srcA, "integer offset", DynamoType::isIntegerLike)
                            requireRegClass(block.id, idx, "srcB", instr.srcB, "integer offset", DynamoType::isIntegerLike)
                        } else {
                            requireRegClass(block.id, idx, "argRegs[0]", instr.argRegs[0], "integer offset", DynamoType::isIntegerLike)
                            requireRegClass(block.id, idx, "argRegs[1]", instr.argRegs[1], "integer offset", DynamoType::isIntegerLike)
                        }
                    }
                    DynamoOpcode.MEM_FILL -> {
                        requireRegClass(block.id, idx, "srcB", instr.srcB, "integer offset", DynamoType::isIntegerLike)
                        requireRegClass(block.id, idx, "srcC", instr.srcC, "integer length", DynamoType::isIntegerLike)
                        if (instr.argRegs.isNotEmpty()) {
                            requireRegClass(block.id, idx, "argRegs[0]", instr.argRegs[0], "integer byte", DynamoType::isIntegerLike)
                        }
                    }

                    DynamoOpcode.HOST_SYSCALL -> {
                        if (instr.immBool) {
                            requireRegClass(block.id, idx, "dst", instr.dst, "I32-compatible", ::isInt32Compatible)
                            requireRegClass(block.id, idx, "srcA", instr.srcA, "I32-compatible", ::isInt32Compatible)
                            requireRegClass(block.id, idx, "srcB", instr.srcB, "I32-compatible", ::isInt32Compatible)
                            requireRegClass(block.id, idx, "srcC", instr.srcC, "I32-compatible", ::isInt32Compatible)
                            if (instr.argRegs.isNotEmpty()) {
                                requireRegClass(
                                    block.id,
                                    idx,
                                    "argRegs[0]",
                                    instr.argRegs[0],
                                    "I32-compatible",
                                    ::isInt32Compatible
                                )
                            }
                        }
                    }

                    DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE -> {
                        requireRegClass(block.id, idx, "srcA", instr.srcA, "condition", ::isConditionCompatible)
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun verifyDeclaredImports(
        fn: DynamoFunctionDecl,
        definedSymbols: Set<String>,
        declaredImports: Set<String>
    ) {
        val symbols = fn.constantPool.symbols
        for (block in fn.blocks) {
            for ((idx, instr) in block.instructions.withIndex()) {
                when (instr.opcode) {
                    DynamoOpcode.HOST_SYSCALL -> {
                        val target = symbols[instr.symbolIndex]
                        if (target !in declaredImports) {
                            throw DynamoIrVerificationException(
                                "HOST_SYSCALL target '$target' is not in declaredImports",
                                fn.id,
                                block.id,
                                idx
                            )
                        }
                    }
                    DynamoOpcode.CALL_DIRECT -> {
                        val target = symbols[instr.symbolIndex]
                        if (target !in definedSymbols &&
                            !intrinsicRegistry.hasEvaluator(target) &&
                            !intrinsicRegistry.isPure(target) &&
                            target !in declaredImports
                        ) {
                            throw DynamoIrVerificationException(
                                "External CALL_DIRECT target '$target' is not in declaredImports",
                                fn.id,
                                block.id,
                                idx
                            )
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun isInt32Compatible(t: DynamoType): Boolean = when (t) {
        DynamoType.Bool, DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32 -> true
        else -> false
    }

    private fun isInt64Exact(t: DynamoType): Boolean = t == DynamoType.I64

    private fun isConditionCompatible(t: DynamoType): Boolean = t != DynamoType.Void

    private fun typeDepth(type: DynamoType): Int = when (type) {
        DynamoType.Void,
        DynamoType.Bool,
        DynamoType.I8,
        DynamoType.U8,
        DynamoType.I16,
        DynamoType.I32,
        DynamoType.I64,
        DynamoType.F32,
        DynamoType.F64,
        DynamoType.Str,
        DynamoType.Dynamic,
        is DynamoType.Ref -> 1
        is DynamoType.GenericRef -> 1 + (type.typeArguments.maxOfOrNull(::typeDepth) ?: 0)
        is DynamoType.Union -> 1 + (type.types.maxOfOrNull(::typeDepth) ?: 0)
        is DynamoType.ArrayOf -> 1 + typeDepth(type.elementType)
        is DynamoType.MapOf -> 1 + maxOf(typeDepth(type.keyType), typeDepth(type.valueType))
        is DynamoType.Tuple -> 1 + (type.elements.maxOfOrNull(::typeDepth) ?: 0)
        is DynamoType.Nullable -> 1 + typeDepth(type.inner)
        is DynamoType.ByRef -> 1 + typeDepth(type.inner)
        is DynamoType.TypeVar -> 1 + (type.upperBounds.maxOfOrNull(::typeDepth) ?: 0)
        is DynamoType.FunctionType -> {
            val paramMax = type.paramTypes.maxOfOrNull(::typeDepth) ?: 0
            1 + maxOf(paramMax, typeDepth(type.returnType))
        }
    }
}
