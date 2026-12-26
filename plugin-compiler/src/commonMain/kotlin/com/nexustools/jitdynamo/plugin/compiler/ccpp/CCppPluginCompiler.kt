package com.nexustools.jitdynamo.plugin.compiler.ccpp

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.plugin.DynamoPluginEntrypoint
import com.nexustools.jitdynamo.plugin.compiler.PluginCompileRequest
import com.nexustools.jitdynamo.plugin.compiler.PluginCompilerDiagnostic
import com.nexustools.jitdynamo.plugin.compiler.PluginFrontendIrResult
import com.nexustools.jitdynamo.plugin.compiler.PluginLanguageFrontend
import com.nexustools.knode.ast.c.CAstLanguagePlugin
import com.nexustools.knode.ast.c.compiler.CDecl
import com.nexustools.knode.ast.c.compiler.CExpr
import com.nexustools.knode.ast.c.compiler.CPreprocessor
import com.nexustools.knode.ast.c.compiler.CPreprocessorConfig
import com.nexustools.knode.ast.c.compiler.CStmt
import com.nexustools.knode.ast.c.compiler.CTypeRef
import com.nexustools.knode.ast.cpp.CppAstLanguagePlugin
import com.nexustools.knode.ast.cpp.compiler.CppDecl
import com.nexustools.knode.ast.cpp.compiler.CppExpr
import com.nexustools.knode.ast.cpp.compiler.CppStmt
import com.nexustools.knode.ast.cpp.compiler.CppTypeRef
import com.nexustools.knode.ast.model.AstDiagnosticSeverity
import com.nexustools.knode.ast.source.SourceDocument
import com.nexustools.knode.nulllogger.NullLogger

/**
 * Sandboxed C/C++ plugin compiler frontend that preprocesses source using [SandboxedCppHeaders],
 * parses via [CAstLanguagePlugin.parseCompilerAst] / [CppAstLanguagePlugin.parseCompilerAst],
 * and lowers functions, arithmetic, control flow, arena/pointer accesses, and
 * `host_<ns>_<op>` / `host::<ns>::<op>` calls into `DynamoModule` IR with `HOST_SYSCALL`.
 */
class CCppPluginCompiler(
    val layout: CStackAndStructLayout = CStackAndStructLayout()
) : PluginLanguageFrontend {
    override val languageId: String = "cpp"
    override val fileExtensions: Set<String> = setOf("c", "h", "cpp", "hpp", "cc")
    override val astPluginId: String = "cpp"

    private val logger = NullLogger("jitdynamo", "ccpp-plugin-compiler")

    override fun compileToIr(request: PluginCompileRequest): PluginFrontendIrResult {
        val modules = ArrayList<DynamoModule>()
        val entrypoints = ArrayList<DynamoPluginEntrypoint>()
        val diagnostics = ArrayList<PluginCompilerDiagnostic>()
        val discoveredCapabilities = LinkedHashSet<String>()

        for ((filePath, source) in request.sources) {
            try {
                val moduleName = filePath.substringAfterLast('/').substringBeforeLast('.')
                    .ifBlank { request.entryModule }
                val module = compileToModule(source, filePath, moduleName)
                modules.add(module)
                for (fn in module.functions) {
                    if (fn.isExported) {
                        entrypoints.add(DynamoPluginEntrypoint(name = fn.name, moduleName = module.name, functionId = fn.id))
                    }
                    for (block in fn.blocks) {
                        for (inst in block.instructions) {
                            if (inst.opcode == DynamoOpcode.HOST_SYSCALL && inst.symbolIndex in fn.constantPool.symbols.indices) {
                                val target = fn.constantPool.symbols[inst.symbolIndex]
                                if (target.isNotBlank()) {
                                    discoveredCapabilities.add(target)
                                }
                            }
                        }
                    }
                }
            } catch (e: IllegalArgumentException) {
                diagnostics.add(
                    PluginCompilerDiagnostic(
                        severity = "error",
                        code = "CCPP_COMPILE_ERROR",
                        message = e.message ?: "Failed to compile '$filePath'",
                        filePath = filePath,
                        line = 1,
                        column = 1
                    )
                )
            }
        }

        return PluginFrontendIrResult(
            modules = modules,
            entrypoints = entrypoints,
            diagnostics = diagnostics,
            discoveredCapabilities = discoveredCapabilities,
            parameterSchemaJson = request.parameterSchemaJson,
            contributionJson = request.contributionJson
        )
    }

    fun preprocess(
        source: String,
        fileName: String = "plugin.cpp",
        defines: Map<String, String> = emptyMap()
    ): String {
        val config = CPreprocessorConfig(
            initialDefines = defines,
            includeResolver = { headerName, isSystem ->
                if (SandboxedCppHeaders.isBlocked(headerName)) {
                    throw IllegalArgumentException(
                        "Blocked host header '#include <$headerName>' in sandboxed plugin '$fileName'"
                    )
                }
                SandboxedCppHeaders.resolve(headerName, isSystem)
            }
        )
        val preprocessor = CPreprocessor(config)
        val expanded = preprocessor.process(source, fileName)
        val errors = preprocessor.getDiagnostics().filter { it.severity == AstDiagnosticSeverity.ERROR }
        if (errors.isNotEmpty()) {
            throw IllegalArgumentException(
                "Preprocessor failed for '$fileName': ${errors.joinToString("; ") { it.message }}"
            )
        }
        return expanded
    }

    fun compileToModule(
        source: String,
        fileName: String = "plugin.cpp",
        moduleName: String = fileName.substringBeforeLast('.'),
        defines: Map<String, String> = emptyMap()
    ): DynamoModule {
        val expanded = preprocess(source, fileName, defines)
        val doc = SourceDocument(path = "plugin:///$fileName", text = expanded)
        val extension = fileName.substringAfterLast('.', missingDelimiterValue = "cpp").lowercase()
        val functions = if (extension == "c" || extension == "h") {
            logger.debug("Compiling C plugin unit: $fileName")
            compileCUnit(doc)
        } else {
            logger.debug("Compiling C++ plugin unit: $fileName")
            compileCppUnit(doc)
        }
        return DynamoModule(
            name = moduleName,
            functions = functions
        )
    }

    private fun compileCUnit(doc: SourceDocument): List<DynamoFunctionDecl> {
        val unit = CAstLanguagePlugin.parseCompilerAst(doc)
        val functions = ArrayList<DynamoFunctionDecl>()
        for (decl in unit.declarations) {
            when (decl) {
                is CDecl.StructDecl -> {
                    val name = decl.name
                    if (name != null && decl.isComplete) {
                        val fields = decl.fields.mapNotNull { field ->
                            val fieldName = field.name ?: return@mapNotNull null
                            val (size, align) = CStackAndStructLayout.sizeAndAlignmentForType(renderCType(field.type))
                            CStackAndStructLayout.FieldSpec(fieldName, size, align)
                        }
                        layout.registerStruct(name, fields)
                    }
                }
                is CDecl.FunctionDecl -> {
                    val body = decl.body ?: continue
                    functions.add(lowerCFunction(decl, body))
                }
                else -> Unit
            }
        }
        return functions
    }

    private fun compileCppUnit(doc: SourceDocument): List<DynamoFunctionDecl> {
        val unit = CppAstLanguagePlugin.parseCompilerAst(doc)
        val functions = ArrayList<DynamoFunctionDecl>()
        collectCppDecls(unit.declarations, prefix = "", out = functions)
        return functions
    }

    private fun collectCppDecls(
        decls: List<CppDecl>,
        prefix: String,
        out: MutableList<DynamoFunctionDecl>
    ) {
        for (decl in decls) {
            when (decl) {
                is CppDecl.NamespaceDecl -> {
                    val nsName = decl.name
                    val nextPrefix = when {
                        nsName.isNullOrBlank() -> prefix
                        prefix.isEmpty() -> nsName
                        else -> "${prefix}::$nsName"
                    }
                    collectCppDecls(decl.declarations, nextPrefix, out)
                }
                is CppDecl.ExternLinkageDecl -> collectCppDecls(decl.declarations, prefix, out)
                is CppDecl.ClassDecl -> {
                    val className = decl.name
                    if (className != null) {
                        val fields = decl.members.filterIsInstance<CppDecl.VarDecl>().map { member ->
                            val (size, align) = CStackAndStructLayout.sizeAndAlignmentForType(renderCppType(member.type))
                            CStackAndStructLayout.FieldSpec(member.name, size, align)
                        }
                        if (fields.isNotEmpty()) {
                            layout.registerStruct(className, fields)
                        }
                    }
                }
                is CppDecl.FunctionDecl -> {
                    val body = decl.body ?: continue
                    out.add(lowerCppFunction(decl, body, prefix))
                }
                else -> Unit
            }
        }
    }

    private fun lowerCFunction(decl: CDecl.FunctionDecl, body: CStmt.Compound): DynamoFunctionDecl {
        val params = decl.params.mapIndexed { idx, p ->
            DynamoParamDecl(
                name = p.name ?: "arg$idx",
                type = DynamoType.I64
            )
        }
        val builder = DynamoIrBuilder(
            id = decl.name,
            name = decl.name,
            params = params,
            returnType = DynamoType.I64
        )
        val entry = builder.createBlock("entry")
        builder.switchToBlock(entry)
        val locals = HashMap<String, Int>()
        for ((idx, param) in params.withIndex()) {
            val reg = builder.allocReg(DynamoType.I64)
            builder.loadParam(reg, idx)
            locals[param.name] = reg
        }
        lowerCStmt(body, builder, locals)
        ensureTerminated(builder)
        return builder.build()
    }

    private fun lowerCStmt(
        stmt: CStmt,
        builder: DynamoIrBuilder,
        locals: MutableMap<String, Int>
    ) {
        when (stmt) {
            is CStmt.Compound -> {
                for (s in stmt.statements) {
                    lowerCStmt(s, builder, locals)
                }
            }
            is CStmt.DeclStmt -> {
                val decl = stmt.decl
                if (decl is CDecl.VarDecl) {
                    val reg = builder.allocReg(DynamoType.I64)
                    if (decl.initializer != null) {
                        val initReg = lowerCExpr(decl.initializer!!, builder, locals)
                        builder.move(reg, initReg)
                    } else {
                        builder.constI64(reg, 0L)
                    }
                    locals[decl.name] = reg
                }
            }
            is CStmt.ExprStmt -> {
                lowerCExpr(stmt.expr, builder, locals)
            }
            is CStmt.If -> {
                val condReg = lowerCExpr(stmt.condition, builder, locals)
                val thenBlock = builder.createBlock("if_then")
                val elseBlock = if (stmt.elseBranch != null) builder.createBlock("if_else") else -1
                val mergeBlock = builder.createBlock("if_merge")
                builder.branchIfTrue(condReg, thenBlock, if (elseBlock >= 0) elseBlock else mergeBlock)

                builder.switchToBlock(thenBlock)
                lowerCStmt(stmt.thenBranch, builder, locals)
                builder.jump(mergeBlock)

                if (stmt.elseBranch != null) {
                    builder.switchToBlock(elseBlock)
                    lowerCStmt(stmt.elseBranch!!, builder, locals)
                    builder.jump(mergeBlock)
                }
                builder.switchToBlock(mergeBlock)
            }
            is CStmt.While -> {
                val condBlock = builder.createBlock("while_cond")
                val bodyBlock = builder.createBlock("while_body")
                val exitBlock = builder.createBlock("while_exit")
                builder.jump(condBlock)

                builder.switchToBlock(condBlock)
                val condReg = lowerCExpr(stmt.condition, builder, locals)
                builder.branchIfTrue(condReg, bodyBlock, exitBlock)

                builder.switchToBlock(bodyBlock)
                lowerCStmt(stmt.body, builder, locals)
                builder.jump(condBlock)

                builder.switchToBlock(exitBlock)
            }
            is CStmt.For -> {
                if (stmt.init != null) {
                    lowerCStmt(stmt.init!!, builder, locals)
                }
                val condBlock = builder.createBlock("for_cond")
                val bodyBlock = builder.createBlock("for_body")
                val exitBlock = builder.createBlock("for_exit")
                builder.jump(condBlock)

                builder.switchToBlock(condBlock)
                if (stmt.condition != null) {
                    val condReg = lowerCExpr(stmt.condition!!, builder, locals)
                    builder.branchIfTrue(condReg, bodyBlock, exitBlock)
                } else {
                    builder.jump(bodyBlock)
                }

                builder.switchToBlock(bodyBlock)
                lowerCStmt(stmt.body, builder, locals)
                if (stmt.update != null) {
                    lowerCExpr(stmt.update!!, builder, locals)
                }
                builder.jump(condBlock)

                builder.switchToBlock(exitBlock)
            }
            is CStmt.Return -> {
                val value = stmt.value
                if (value != null) {
                    val reg = lowerCExpr(value, builder, locals)
                    builder.ret(reg)
                } else {
                    builder.retVoid()
                }
            }
            else -> Unit
        }
    }

    private fun lowerCExpr(
        expr: CExpr,
        builder: DynamoIrBuilder,
        locals: MutableMap<String, Int>
    ): Int = when (expr) {
        is CExpr.IntLiteral -> {
            val reg = builder.allocReg(DynamoType.I64)
            builder.constI64(reg, parseIntLiteral(expr.text))
            reg
        }
        is CExpr.FloatLiteral -> {
            val reg = builder.allocReg(DynamoType.F64)
            builder.constF64(reg, parseFloatLiteral(expr.text))
            reg
        }
        is CExpr.BoolLiteral -> {
            val reg = builder.allocReg(DynamoType.I64)
            builder.constI64(reg, if (expr.value) 1L else 0L)
            reg
        }
        is CExpr.NullPtrLiteral -> {
            val reg = builder.allocReg(DynamoType.I64)
            builder.constI64(reg, 0L)
            reg
        }
        is CExpr.Identifier -> locals[expr.name] ?: builder.allocReg(DynamoType.I64).also {
            builder.constI64(it, 0L)
        }
        is CExpr.Binary -> emitBinaryOp(expr.op, lowerCExpr(expr.left, builder, locals), lowerCExpr(expr.right, builder, locals), builder)
        is CExpr.Assign -> {
            val rhs = lowerCExpr(expr.value, builder, locals)
            val target = expr.target
            if (target is CExpr.Identifier) {
                val dst = locals.getOrPut(target.name) { builder.allocReg(DynamoType.I64) }
                if (expr.op == "=") {
                    builder.move(dst, rhs)
                } else {
                    val op = expr.op.removeSuffix("=")
                    val res = emitBinaryOp(op, dst, rhs, builder)
                    builder.move(dst, res)
                }
                dst
            } else {
                rhs
            }
        }
        is CExpr.Call -> {
            val argRegs = IntArray(expr.args.size) { idx -> lowerCExpr(expr.args[idx], builder, locals) }
            val dst = builder.allocReg(DynamoType.I64)
            val calleeName = (expr.callee as? CExpr.Identifier)?.name
            if (calleeName != null && isHostSyscallName(calleeName)) {
                builder.hostSyscall(dst, normalizeHostTarget(calleeName), argRegs)
            } else if (calleeName != null) {
                builder.callDirect(dst, calleeName, argRegs)
            } else {
                builder.constI64(dst, 0L)
            }
            dst
        }
        is CExpr.Index -> {
            val baseReg = lowerCExpr(expr.target, builder, locals)
            val idxReg = lowerCExpr(expr.index, builder, locals)
            val dst = builder.allocReg(DynamoType.I64)
            builder.addI64(dst, baseReg, idxReg)
            dst
        }
        is CExpr.Cast -> lowerCExpr(expr.expr, builder, locals)
        else -> builder.allocReg(DynamoType.I64).also { builder.constI64(it, 0L) }
    }

    private fun lowerCppFunction(
        decl: CppDecl.FunctionDecl,
        body: CppStmt.Compound,
        namespacePrefix: String
    ): DynamoFunctionDecl {
        val fullName = if (namespacePrefix.isEmpty()) decl.name else "${namespacePrefix}::${decl.name}"
        val params = decl.params.mapIndexed { idx, p ->
            DynamoParamDecl(
                name = p.name ?: "arg$idx",
                type = DynamoType.I64
            )
        }
        val builder = DynamoIrBuilder(
            id = fullName,
            name = fullName,
            params = params,
            returnType = DynamoType.I64
        )
        val entry = builder.createBlock("entry")
        builder.switchToBlock(entry)
        val locals = HashMap<String, Int>()
        for ((idx, param) in params.withIndex()) {
            val reg = builder.allocReg(DynamoType.I64)
            builder.loadParam(reg, idx)
            locals[param.name] = reg
        }
        lowerCppStmt(body, builder, locals)
        ensureTerminated(builder)
        return builder.build()
    }

    private fun lowerCppStmt(
        stmt: CppStmt,
        builder: DynamoIrBuilder,
        locals: MutableMap<String, Int>
    ) {
        when (stmt) {
            is CppStmt.Compound -> {
                for (s in stmt.statements) {
                    lowerCppStmt(s, builder, locals)
                }
            }
            is CppStmt.DeclStmt -> {
                val decl = stmt.decl
                if (decl is CppDecl.VarDecl) {
                    val reg = builder.allocReg(DynamoType.I64)
                    if (decl.initializer != null) {
                        val initReg = lowerCppExpr(decl.initializer!!, builder, locals)
                        builder.move(reg, initReg)
                    } else {
                        builder.constI64(reg, 0L)
                    }
                    locals[decl.name] = reg
                }
            }
            is CppStmt.ExprStmt -> lowerCppExpr(stmt.expr, builder, locals)
            is CppStmt.If -> {
                val condReg = lowerCppExpr(stmt.condition, builder, locals)
                val thenBlock = builder.createBlock("if_then")
                val elseBlock = if (stmt.elseBranch != null) builder.createBlock("if_else") else -1
                val mergeBlock = builder.createBlock("if_merge")
                builder.branchIfTrue(condReg, thenBlock, if (elseBlock >= 0) elseBlock else mergeBlock)

                builder.switchToBlock(thenBlock)
                lowerCppStmt(stmt.thenBranch, builder, locals)
                builder.jump(mergeBlock)

                if (stmt.elseBranch != null) {
                    builder.switchToBlock(elseBlock)
                    lowerCppStmt(stmt.elseBranch!!, builder, locals)
                    builder.jump(mergeBlock)
                }
                builder.switchToBlock(mergeBlock)
            }
            is CppStmt.While -> {
                val condBlock = builder.createBlock("while_cond")
                val bodyBlock = builder.createBlock("while_body")
                val exitBlock = builder.createBlock("while_exit")
                builder.jump(condBlock)

                builder.switchToBlock(condBlock)
                val condReg = lowerCppExpr(stmt.condition, builder, locals)
                builder.branchIfTrue(condReg, bodyBlock, exitBlock)

                builder.switchToBlock(bodyBlock)
                lowerCppStmt(stmt.body, builder, locals)
                builder.jump(condBlock)

                builder.switchToBlock(exitBlock)
            }
            is CppStmt.For -> {
                if (stmt.init != null) {
                    lowerCppStmt(stmt.init!!, builder, locals)
                }
                val condBlock = builder.createBlock("for_cond")
                val bodyBlock = builder.createBlock("for_body")
                val exitBlock = builder.createBlock("for_exit")
                builder.jump(condBlock)

                builder.switchToBlock(condBlock)
                if (stmt.condition != null) {
                    val condReg = lowerCppExpr(stmt.condition!!, builder, locals)
                    builder.branchIfTrue(condReg, bodyBlock, exitBlock)
                } else {
                    builder.jump(bodyBlock)
                }

                builder.switchToBlock(bodyBlock)
                lowerCppStmt(stmt.body, builder, locals)
                if (stmt.update != null) {
                    lowerCppExpr(stmt.update!!, builder, locals)
                }
                builder.jump(condBlock)

                builder.switchToBlock(exitBlock)
            }
            is CppStmt.Return -> {
                val value = stmt.value
                if (value != null) {
                    val reg = lowerCppExpr(value, builder, locals)
                    builder.ret(reg)
                } else {
                    builder.retVoid()
                }
            }
            else -> Unit
        }
    }

    private fun lowerCppExpr(
        expr: CppExpr,
        builder: DynamoIrBuilder,
        locals: MutableMap<String, Int>
    ): Int = when (expr) {
        is CppExpr.IntLiteral -> builder.allocReg(DynamoType.I64).also {
            builder.constI64(it, parseIntLiteral(expr.text))
        }
        is CppExpr.FloatLiteral -> builder.allocReg(DynamoType.F64).also {
            builder.constF64(it, parseFloatLiteral(expr.text))
        }
        is CppExpr.BoolLiteral -> builder.allocReg(DynamoType.I64).also {
            builder.constI64(it, if (expr.value) 1L else 0L)
        }
        is CppExpr.NullPtrLiteral -> builder.allocReg(DynamoType.I64).also {
            builder.constI64(it, 0L)
        }
        is CppExpr.Identifier -> locals[expr.name] ?: builder.allocReg(DynamoType.I64).also {
            builder.constI64(it, 0L)
        }
        is CppExpr.Binary -> emitBinaryOp(expr.op, lowerCppExpr(expr.left, builder, locals), lowerCppExpr(expr.right, builder, locals), builder)
        is CppExpr.Assign -> {
            val rhs = lowerCppExpr(expr.value, builder, locals)
            val target = expr.target
            if (target is CppExpr.Identifier) {
                val dst = locals.getOrPut(target.name) { builder.allocReg(DynamoType.I64) }
                if (expr.op == "=") {
                    builder.move(dst, rhs)
                } else {
                    val op = expr.op.removeSuffix("=")
                    val res = emitBinaryOp(op, dst, rhs, builder)
                    builder.move(dst, res)
                }
                dst
            } else {
                rhs
            }
        }
        is CppExpr.Call -> {
            val argRegs = IntArray(expr.args.size) { idx -> lowerCppExpr(expr.args[idx], builder, locals) }
            val dst = builder.allocReg(DynamoType.I64)
            val calleeName = when (val callee = expr.callee) {
                is CppExpr.Identifier -> callee.name
                is CppExpr.ScopeResolution -> callee.parts.joinToString("::")
                else -> null
            }
            if (calleeName != null && isHostSyscallName(calleeName)) {
                builder.hostSyscall(dst, normalizeHostTarget(calleeName), argRegs)
            } else if (calleeName != null) {
                builder.callDirect(dst, calleeName, argRegs)
            } else {
                builder.constI64(dst, 0L)
            }
            dst
        }
        is CppExpr.Index -> {
            val baseReg = lowerCppExpr(expr.target, builder, locals)
            val idxReg = lowerCppExpr(expr.index, builder, locals)
            val dst = builder.allocReg(DynamoType.I64)
            builder.addI64(dst, baseReg, idxReg)
            dst
        }
        is CppExpr.CastExpr -> lowerCppExpr(expr.expr, builder, locals)
        else -> builder.allocReg(DynamoType.I64).also { builder.constI64(it, 0L) }
    }

    private fun emitBinaryOp(op: String, lhs: Int, rhs: Int, builder: DynamoIrBuilder): Int {
        val dst = builder.allocReg(DynamoType.I64)
        when (op) {
            "+" -> builder.addI64(dst, lhs, rhs)
            "-" -> builder.dynBinary(DynamoOpcode.SUB_I64, dst, lhs, rhs)
            "*" -> builder.dynBinary(DynamoOpcode.MUL_I64, dst, lhs, rhs)
            "/" -> builder.dynBinary(DynamoOpcode.DIV_I64, dst, lhs, rhs)
            "%" -> builder.dynBinary(DynamoOpcode.DYN_MOD, dst, lhs, rhs)
            "==" -> builder.cmpI64(dst, lhs, rhs, DynamoCmpPredicate.EQ)
            "!=" -> builder.cmpI64(dst, lhs, rhs, DynamoCmpPredicate.NE)
            "<" -> builder.cmpI64(dst, lhs, rhs, DynamoCmpPredicate.LT)
            "<=" -> builder.cmpI64(dst, lhs, rhs, DynamoCmpPredicate.LE)
            ">" -> builder.cmpI64(dst, lhs, rhs, DynamoCmpPredicate.GT)
            ">=" -> builder.cmpI64(dst, lhs, rhs, DynamoCmpPredicate.GE)
            else -> builder.dynBinary(DynamoOpcode.DYN_ADD, dst, lhs, rhs)
        }
        return dst
    }

    private fun ensureTerminated(builder: DynamoIrBuilder) {
        if (builder.blockHasTerminator()) return
        val zero = builder.allocReg(DynamoType.I64)
        builder.constI64(zero, 0L)
        builder.ret(zero)
    }

    private fun isHostSyscallName(name: String): Boolean =
        name.startsWith("host_") || name.startsWith("host::")

    private fun normalizeHostTarget(name: String): String {
        if (name.startsWith("cap::")) return name
        if (name.startsWith("host::")) {
            val rest = name.removePrefix("host::")
            val sep = rest.indexOf("::")
            return if (sep > 0 && sep + 2 < rest.length) {
                "cap::${rest.substring(0, sep)}::${rest.substring(sep + 2)}"
            } else {
                "cap::$rest"
            }
        }
        val rest = name.removePrefix("host_")
        val sep = rest.indexOf('_')
        return if (sep > 0 && sep + 1 < rest.length) {
            "cap::${rest.substring(0, sep)}::${rest.substring(sep + 1)}"
        } else {
            "cap::$rest"
        }
    }

    private fun parseIntLiteral(text: String): Long {
        val clean = text.trimEnd('u', 'U', 'l', 'L').replace("'", "")
        return when {
            clean.startsWith("0x", ignoreCase = true) -> clean.substring(2).toLongOrNull(16) ?: 0L
            clean.startsWith("0b", ignoreCase = true) -> clean.substring(2).toLongOrNull(2) ?: 0L
            else -> clean.toLongOrNull() ?: 0L
        }
    }

    private fun parseFloatLiteral(text: String): Double =
        text.trimEnd('f', 'F', 'l', 'L').replace("'", "").toDoubleOrNull() ?: 0.0

    private fun renderCType(type: CTypeRef): String = when (type) {
        is CTypeRef.Primitive -> type.name
        is CTypeRef.Pointer -> "${renderCType(type.target)}*"
        is CTypeRef.Array -> "${renderCType(type.element)}*"
        is CTypeRef.StructRef -> "struct ${type.name}"
        is CTypeRef.UnionRef -> "union ${type.name}"
        is CTypeRef.EnumRef -> "enum ${type.name}"
        is CTypeRef.TypedefRef -> type.name
        is CTypeRef.FunctionPointer -> "void*"
        is CTypeRef.Qualified -> renderCType(type.base)
    }

    private fun renderCppType(type: CppTypeRef): String = when (type) {
        is CppTypeRef.Primitive -> type.name
        is CppTypeRef.Pointer -> "${renderCppType(type.target)}*"
        is CppTypeRef.LValueRef -> "${renderCppType(type.target)}*"
        is CppTypeRef.RValueRef -> "${renderCppType(type.target)}*"
        is CppTypeRef.Array -> "${renderCppType(type.element)}*"
        is CppTypeRef.ScopedName -> type.parts.joinToString("::")
        is CppTypeRef.TemplateInstance -> renderCppType(type.base)
        is CppTypeRef.Auto -> "int64_t"
        is CppTypeRef.Decltype -> "int64_t"
        is CppTypeRef.Qualified -> renderCppType(type.base)
    }
}
