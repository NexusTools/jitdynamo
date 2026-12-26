package com.nexustools.jitdynamo.plugin.compiler.python

import com.nexustools.jitdynamo.ir.DynamoAnnotation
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
import com.nexustools.knode.ast.model.AstDiagnosticSeverity
import com.nexustools.knode.ast.python.PythonAstLanguagePlugin
import com.nexustools.knode.ast.python.compiler.PyDecorator
import com.nexustools.knode.ast.python.compiler.PyExpr
import com.nexustools.knode.ast.python.compiler.PyParam
import com.nexustools.knode.ast.python.compiler.PyStmt
import com.nexustools.knode.ast.source.SourceDocument
import com.nexustools.knode.nulllogger.NullLogger

/**
 * Python language frontend that lowers Python 3.13 compiler ASTs into Dynamo IR modules.
 */
class PythonPluginCompiler : PluginLanguageFrontend {
    override val languageId: String = "python"
    override val fileExtensions: Set<String> = setOf("py")
    override val astPluginId: String = "python"

    private val logger = NullLogger("jitdynamo", "plugin-compiler", "python")

    override fun compileToIr(request: PluginCompileRequest): PluginFrontendIrResult {
        val diagnostics = ArrayList<PluginCompilerDiagnostic>()
        val functions = ArrayList<DynamoFunctionDecl>()
        val entrypoints = ArrayList<DynamoPluginEntrypoint>()
        val discoveredCapabilities = LinkedHashSet<String>(request.requestedCapabilities)
        val moduleName = request.entryModule

        val pySources = request.sources.entries
            .filter { (path, _) -> path.substringAfterLast('.', "").lowercase() in fileExtensions }
            .ifEmpty { request.sources.entries.toList() }

        for ((filePath, source) in pySources) {
            logger.debug("Parsing Python plugin source: $filePath")
            val program = PythonAstLanguagePlugin.parseCompilerAst(SourceDocument(filePath, source))
            for (diag in program.diagnostics) {
                diagnostics.add(
                    PluginCompilerDiagnostic(
                        severity = if (diag.severity == AstDiagnosticSeverity.ERROR) {
                            PluginCompilerDiagnostic.SEVERITY_ERROR
                        } else {
                            PluginCompilerDiagnostic.SEVERITY_WARNING
                        },
                        code = "PY_PARSE",
                        message = diag.message,
                        filePath = filePath,
                        line = diag.range.start,
                        column = 0
                    )
                )
            }

            for (stmt in program.body) {
                if (stmt is PyStmt.FuncDef) {
                    val caps = extractCapabilities(stmt.decorators)
                    discoveredCapabilities.addAll(caps)

                    val isEntrypoint = hasEntrypointDecorator(stmt.decorators) ||
                        !stmt.name.startsWith("_")

                    val fnDecl = lowerFunction(stmt, caps, isEntrypoint, filePath, diagnostics, discoveredCapabilities)
                    functions.add(fnDecl)

                    if (isEntrypoint) {
                        entrypoints.add(
                            DynamoPluginEntrypoint(
                                name = stmt.name,
                                moduleName = moduleName,
                                functionId = fnDecl.id,
                                paramTypes = fnDecl.params.map { it.type },
                                returnType = fnDecl.returnType
                            )
                        )
                    }
                }
            }
        }

        val module = DynamoModule(
            name = moduleName,
            functions = functions,
            metadata = mapOf("language" to languageId)
        )

        logger.debug("Compiled Python plugin '$moduleName' with ${functions.size} functions and ${entrypoints.size} entrypoints")

        return PluginFrontendIrResult(
            modules = listOf(module),
            entrypoints = entrypoints,
            diagnostics = diagnostics,
            discoveredCapabilities = discoveredCapabilities
        )
    }

    private fun hasEntrypointDecorator(decorators: List<PyDecorator>): Boolean =
        decorators.any { dec ->
            when (val expr = dec.expr) {
                is PyExpr.Name -> expr.id == "entrypoint"
                is PyExpr.Call -> {
                    val callee = expr.func
                    callee is PyExpr.Name && callee.id == "entrypoint"
                }
                else -> false
            }
        }

    private fun extractCapabilities(decorators: List<PyDecorator>): Set<String> {
        val caps = LinkedHashSet<String>()
        for (dec in decorators) {
            val expr = dec.expr
            if (expr is PyExpr.Call) {
                val callee = expr.func
                if (callee is PyExpr.Name && callee.id == "requires_capability") {
                    for (arg in expr.args) {
                        if (arg is PyExpr.Constant && arg.kind == PyExpr.ConstantKind.STRING) {
                            val value = unquoteStringLiteral(arg.raw)
                            if (value.isNotBlank()) {
                                caps.add(value)
                            }
                        }
                    }
                }
            }
        }
        return caps
    }

    private fun lowerFunction(
        func: PyStmt.FuncDef,
        capabilities: Set<String>,
        isExported: Boolean,
        filePath: String,
        diagnostics: MutableList<PluginCompilerDiagnostic>,
        discoveredCapabilities: MutableSet<String>
    ): DynamoFunctionDecl {
        val params = func.params.map { param ->
            DynamoParamDecl(
                name = param.name,
                type = resolveTypeAnnotation(param.annotation, isReturn = false)
            )
        }
        val returnType = resolveTypeAnnotation(func.returns, isReturn = true)
        val annotations = capabilities.map { cap ->
            DynamoAnnotation(fqn = "requires_capability", arguments = mapOf("value" to cap))
        }

        val builder = DynamoIrBuilder(
            id = func.name,
            name = func.name,
            params = params,
            returnType = returnType,
            isExported = isExported,
            annotations = annotations
        )

        val ctx = LoweringContext(builder, filePath, diagnostics, discoveredCapabilities)
        val entryBlock = builder.createBlock("entry")
        builder.switchToBlock(entryBlock)

        for ((paramIndex, param) in params.withIndex()) {
            val reg = builder.allocReg(param.type)
            builder.loadParam(reg, paramIndex, func.range.start)
            ctx.locals[param.name] = reg
        }

        ctx.lowerBlock(func.body)

        if (!builder.blockHasTerminator()) {
            if (returnType == DynamoType.Void) {
                builder.retVoid(func.range.end)
            } else {
                val defaultReg = builder.allocReg(returnType)
                when (returnType) {
                    DynamoType.I32 -> builder.constI32(defaultReg, 0, func.range.end)
                    DynamoType.I64 -> builder.constI64(defaultReg, 0L, func.range.end)
                    DynamoType.F64, DynamoType.F32 -> builder.constF64(defaultReg, 0.0, func.range.end)
                    DynamoType.Bool -> builder.constBool(defaultReg, false, func.range.end)
                    DynamoType.Str -> builder.constStr(defaultReg, "", func.range.end)
                    else -> builder.constNull(defaultReg, func.range.end)
                }
                builder.ret(defaultReg, func.range.end)
            }
        }

        return builder.build()
    }

    private fun resolveTypeAnnotation(expr: PyExpr?, isReturn: Boolean): DynamoType {
        if (expr == null) {
            return DynamoType.Dynamic
        }
        return when (expr) {
            is PyExpr.Name -> when (expr.id) {
                "int", "i64" -> DynamoType.I64
                "i32" -> DynamoType.I32
                "float", "f64" -> DynamoType.F64
                "f32" -> DynamoType.F32
                "bool" -> DynamoType.Bool
                "str", "string" -> DynamoType.Str
                "bytes" -> DynamoType.ArrayOf(DynamoType.U8)
                "None" -> if (isReturn) DynamoType.Void else DynamoType.Dynamic
                else -> DynamoType.Dynamic
            }
            is PyExpr.Constant -> if (expr.kind == PyExpr.ConstantKind.NONE && isReturn) {
                DynamoType.Void
            } else {
                DynamoType.Dynamic
            }
            else -> DynamoType.Dynamic
        }
    }

    private class LoweringContext(
        val builder: DynamoIrBuilder,
        val filePath: String,
        val diagnostics: MutableList<PluginCompilerDiagnostic>,
        val discoveredCapabilities: MutableSet<String>
    ) {
        val locals = HashMap<String, Int>()
        private val loopBreaks = ArrayList<Int>()
        private val loopContinues = ArrayList<Int>()

        fun lowerBlock(stmts: List<PyStmt>) {
            for (stmt in stmts) {
                if (builder.blockHasTerminator()) {
                    return
                }
                lowerStmt(stmt)
            }
        }

        private fun lowerStmt(stmt: PyStmt) {
            val line = stmt.range.start
            when (stmt) {
                is PyStmt.Pass -> builder.nop(line)

                is PyStmt.Return -> {
                    val value = stmt.value
                    if (value == null) {
                        builder.retVoid(line)
                    } else {
                        val reg = lowerExpr(value)
                        builder.ret(reg, line)
                    }
                }

                is PyStmt.Assign -> {
                    val valueReg = lowerExpr(stmt.value)
                    for (target in stmt.targets) {
                        assignTarget(target, valueReg, line)
                    }
                }

                is PyStmt.AnnAssign -> {
                    val value = stmt.value
                    if (value != null) {
                        val valueReg = lowerExpr(value)
                        assignTarget(stmt.target, valueReg, line)
                    }
                }

                is PyStmt.AugAssign -> {
                    val lhsReg = lowerExpr(stmt.target)
                    val rhsReg = lowerExpr(stmt.value)
                    val op = stmt.op.removeSuffix("=")
                    val resReg = emitBinary(op, lhsReg, rhsReg, line)
                    assignTarget(stmt.target, resReg, line)
                }

                is PyStmt.If -> {
                    val condReg = lowerExpr(stmt.test)
                    val thenBlock = builder.createBlock("if_then")
                    val elseBlock = if (stmt.orElse.isNotEmpty()) builder.createBlock("if_else") else null
                    val mergeBlock = builder.createBlock("if_merge")

                    builder.branchIfTrue(condReg, thenBlock, elseBlock ?: mergeBlock, line)

                    builder.switchToBlock(thenBlock)
                    lowerBlock(stmt.body)
                    if (!builder.blockHasTerminator()) {
                        builder.jump(mergeBlock, line)
                    }

                    if (elseBlock != null) {
                        builder.switchToBlock(elseBlock)
                        lowerBlock(stmt.orElse)
                        if (!builder.blockHasTerminator()) {
                            builder.jump(mergeBlock, line)
                        }
                    }

                    builder.switchToBlock(mergeBlock)
                }

                is PyStmt.While -> {
                    val condBlock = builder.createBlock("while_cond")
                    val bodyBlock = builder.createBlock("while_body")
                    val exitBlock = builder.createBlock("while_exit")

                    builder.jump(condBlock, line)
                    builder.switchToBlock(condBlock)
                    val condReg = lowerExpr(stmt.test)
                    builder.branchIfTrue(condReg, bodyBlock, exitBlock, line)

                    loopContinues.add(condBlock)
                    loopBreaks.add(exitBlock)
                    builder.switchToBlock(bodyBlock)
                    lowerBlock(stmt.body)
                    if (!builder.blockHasTerminator()) {
                        builder.jump(condBlock, line)
                    }
                    loopBreaks.removeAt(loopBreaks.lastIndex)
                    loopContinues.removeAt(loopContinues.lastIndex)

                    builder.switchToBlock(exitBlock)
                }

                is PyStmt.Break -> {
                    val target = loopBreaks.lastOrNull()
                    if (target != null) {
                        builder.jump(target, line)
                    } else {
                        diagnostics.add(
                            PluginCompilerDiagnostic(
                                severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                                code = "PY_BREAK_OUTSIDE_LOOP",
                                message = "'break' outside loop",
                                filePath = filePath,
                                line = line
                            )
                        )
                    }
                }

                is PyStmt.Continue -> {
                    val target = loopContinues.lastOrNull()
                    if (target != null) {
                        builder.jump(target, line)
                    } else {
                        diagnostics.add(
                            PluginCompilerDiagnostic(
                                severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                                code = "PY_CONTINUE_OUTSIDE_LOOP",
                                message = "'continue' outside loop",
                                filePath = filePath,
                                line = line
                            )
                        )
                    }
                }

                is PyStmt.ExprStmt -> {
                    lowerExpr(stmt.value)
                }

                else -> {
                    builder.nop(line)
                }
            }
        }

        private fun assignTarget(target: PyExpr, valueReg: Int, line: Int) {
            when (target) {
                is PyExpr.Name -> {
                    val existing = locals[target.id]
                    if (existing != null) {
                        builder.move(existing, valueReg, line)
                    } else {
                        val reg = builder.allocReg(builder.regType(valueReg))
                        builder.move(reg, valueReg, line)
                        locals[target.id] = reg
                    }
                }
                is PyExpr.Attribute -> {
                    val objReg = lowerExpr(target.value)
                    builder.setField(objReg, target.attr, valueReg, line)
                }
                is PyExpr.Subscript -> {
                    val objReg = lowerExpr(target.value)
                    val idxReg = lowerExpr(target.slice)
                    builder.setIndex(objReg, idxReg, valueReg, line)
                }
                else -> {
                    diagnostics.add(
                        PluginCompilerDiagnostic(
                            severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                            code = "PY_UNSUPPORTED_TARGET",
                            message = "Unsupported assignment target",
                            filePath = filePath,
                            line = line
                        )
                    )
                }
            }
        }

        private fun lowerExpr(expr: PyExpr): Int {
            val line = expr.range.start
            return when (expr) {
                is PyExpr.Constant -> lowerConstant(expr, line)

                is PyExpr.Name -> {
                    val localReg = locals[expr.id]
                    if (localReg != null) {
                        localReg
                    } else {
                        val reg = builder.allocReg(DynamoType.Dynamic)
                        builder.loadEnv(reg, expr.id, line)
                        reg
                    }
                }

                is PyExpr.BinOp -> {
                    val lhs = lowerExpr(expr.left)
                    val rhs = lowerExpr(expr.right)
                    emitBinary(expr.op, lhs, rhs, line)
                }

                is PyExpr.UnaryOp -> {
                    val operand = lowerExpr(expr.operand)
                    emitUnary(expr.op, operand, line)
                }

                is PyExpr.Compare -> {
                    var current = lowerExpr(expr.left)
                    var result = -1
                    for (cmp in expr.ops) {
                        val rhs = lowerExpr(cmp.comparator)
                        val cmpReg = emitCompare(cmp.op, current, rhs, line)
                        result = if (result == -1) {
                            cmpReg
                        } else {
                            val combined = builder.allocReg(DynamoType.Bool)
                            builder.dynBinary(DynamoOpcode.DYN_BIT_AND, combined, result, cmpReg, line)
                            combined
                        }
                        current = rhs
                    }
                    result
                }

                is PyExpr.BoolOp -> {
                    val opcode = if (expr.op == "and") DynamoOpcode.DYN_BIT_AND else DynamoOpcode.DYN_BIT_OR
                    var acc = lowerExpr(expr.values.first())
                    for (i in 1 until expr.values.size) {
                        val rhs = lowerExpr(expr.values[i])
                        val dst = builder.allocReg(DynamoType.Bool)
                        builder.dynBinary(opcode, dst, acc, rhs, line)
                        acc = dst
                    }
                    acc
                }

                is PyExpr.IfExp -> {
                    val condReg = lowerExpr(expr.test)
                    val resultReg = builder.allocReg(DynamoType.Dynamic)
                    val thenBlock = builder.createBlock("tern_then")
                    val elseBlock = builder.createBlock("tern_else")
                    val mergeBlock = builder.createBlock("tern_merge")

                    builder.branchIfTrue(condReg, thenBlock, elseBlock, line)

                    builder.switchToBlock(thenBlock)
                    val thenReg = lowerExpr(expr.body)
                    builder.move(resultReg, thenReg, line)
                    builder.jump(mergeBlock, line)

                    builder.switchToBlock(elseBlock)
                    val elseReg = lowerExpr(expr.orElse)
                    builder.move(resultReg, elseReg, line)
                    builder.jump(mergeBlock, line)

                    builder.switchToBlock(mergeBlock)
                    resultReg
                }

                is PyExpr.Call -> lowerCall(expr, line)

                is PyExpr.Attribute -> {
                    val objReg = lowerExpr(expr.value)
                    val dst = builder.allocReg(DynamoType.Dynamic)
                    builder.getField(dst, objReg, expr.attr, line)
                    dst
                }

                is PyExpr.Subscript -> {
                    val objReg = lowerExpr(expr.value)
                    val idxReg = lowerExpr(expr.slice)
                    val dst = builder.allocReg(DynamoType.Dynamic)
                    builder.getIndex(dst, objReg, idxReg, line)
                    dst
                }

                is PyExpr.ListExpr -> {
                    val elemRegs = IntArray(expr.elts.size) { i -> lowerExpr(expr.elts[i]) }
                    val dst = builder.allocReg(DynamoType.Dynamic)
                    builder.newArray(dst, elemRegs, line)
                    dst
                }

                is PyExpr.TupleExpr -> {
                    val elemRegs = IntArray(expr.elts.size) { i -> lowerExpr(expr.elts[i]) }
                    val dst = builder.allocReg(DynamoType.Dynamic)
                    builder.newArray(dst, elemRegs, line)
                    dst
                }

                else -> {
                    val dst = builder.allocReg(DynamoType.Dynamic)
                    builder.constNull(dst, line)
                    dst
                }
            }
        }

        private fun lowerConstant(expr: PyExpr.Constant, line: Int): Int {
            return when (expr.kind) {
                PyExpr.ConstantKind.NUMBER -> {
                    val clean = expr.raw.replace("_", "")
                    if (clean.contains('.') || clean.contains('e') || clean.contains('E')) {
                        val reg = builder.allocReg(DynamoType.F64)
                        builder.constF64(reg, clean.toDouble(), line)
                        reg
                    } else {
                        val reg = builder.allocReg(DynamoType.I64)
                        val longValue = when {
                            clean.startsWith("0x") || clean.startsWith("0X") -> clean.substring(2).toLong(16)
                            clean.startsWith("0b") || clean.startsWith("0B") -> clean.substring(2).toLong(2)
                            clean.startsWith("0o") || clean.startsWith("0O") -> clean.substring(2).toLong(8)
                            else -> clean.toLong()
                        }
                        builder.constI64(reg, longValue, line)
                        reg
                    }
                }
                PyExpr.ConstantKind.STRING -> {
                    val reg = builder.allocReg(DynamoType.Str)
                    builder.constStr(reg, unquoteStringLiteral(expr.raw), line)
                    reg
                }
                PyExpr.ConstantKind.BOOL -> {
                    val reg = builder.allocReg(DynamoType.Bool)
                    builder.constBool(reg, expr.raw == "True", line)
                    reg
                }
                PyExpr.ConstantKind.NONE, PyExpr.ConstantKind.ELLIPSIS -> {
                    val reg = builder.allocReg(DynamoType.Dynamic)
                    builder.constNull(reg, line)
                    reg
                }
                PyExpr.ConstantKind.BYTES -> {
                    val reg = builder.allocReg(DynamoType.ArrayOf(DynamoType.U8))
                    builder.constBytes(reg, unquoteStringLiteral(expr.raw).encodeToByteArray(), line)
                    reg
                }
            }
        }

        private fun lowerCall(call: PyExpr.Call, line: Int): Int {
            val argRegs = IntArray(call.args.size) { i -> lowerExpr(call.args[i]) }
            val dst = builder.allocReg(DynamoType.Dynamic)

            val hostTarget = extractHostSyscallTarget(call.func)
            if (hostTarget != null) {
                discoveredCapabilities.add(hostTarget)
                builder.hostSyscall(dst, target = hostTarget, argRegs = argRegs, line = line)
                return dst
            }

            return when (val func = call.func) {
                is PyExpr.Name -> {
                    builder.callDirect(dst, func.id, argRegs, line)
                    dst
                }
                is PyExpr.Attribute -> {
                    val receiverReg = lowerExpr(func.value)
                    builder.callVirtual(dst, receiverReg, func.attr, argRegs, line)
                    dst
                }
                else -> {
                    val calleeReg = lowerExpr(func)
                    builder.callDynamic(dst, calleeReg, argRegs, line)
                    dst
                }
            }
        }

        private fun extractHostSyscallTarget(expr: PyExpr): String? {
            if (expr is PyExpr.Attribute) {
                val inner = expr.value
                if (inner is PyExpr.Attribute) {
                    val root = inner.value
                    if (root is PyExpr.Name && root.id == "host") {
                        return "cap::${inner.attr}::${expr.attr}"
                    }
                }
            }
            return null
        }

        private fun emitBinary(op: String, lhs: Int, rhs: Int, line: Int): Int {
            val lhsType = builder.regType(lhs)
            val rhsType = builder.regType(rhs)

            if (lhsType == DynamoType.I64 && rhsType == DynamoType.I64) {
                val dst = builder.allocReg(DynamoType.I64)
                when (op) {
                    "+" -> builder.addI64(dst, lhs, rhs, line)
                    "-" -> builder.subI64(dst, lhs, rhs, line)
                    "*" -> builder.mulI64(dst, lhs, rhs, line)
                    "//", "/" -> builder.divI64(dst, lhs, rhs, line)
                    "%" -> builder.remI64(dst, lhs, rhs, line)
                    "&" -> builder.andI64(dst, lhs, rhs, line)
                    "|" -> builder.orI64(dst, lhs, rhs, line)
                    "^" -> builder.xorI64(dst, lhs, rhs, line)
                    "<<" -> builder.shlI64(dst, lhs, rhs, line)
                    ">>" -> builder.shrI64(dst, lhs, rhs, line)
                    else -> builder.dynBinary(dynBinaryOpcode(op), dst, lhs, rhs, line)
                }
                return dst
            }

            if (lhsType == DynamoType.F64 && rhsType == DynamoType.F64) {
                val dst = builder.allocReg(DynamoType.F64)
                when (op) {
                    "+" -> builder.addF64(dst, lhs, rhs, line)
                    "-" -> builder.subF64(dst, lhs, rhs, line)
                    "*" -> builder.mulF64(dst, lhs, rhs, line)
                    "/" -> builder.divF64(dst, lhs, rhs, line)
                    "%" -> builder.remF64(dst, lhs, rhs, line)
                    else -> builder.dynBinary(dynBinaryOpcode(op), dst, lhs, rhs, line)
                }
                return dst
            }

            val dst = builder.allocReg(DynamoType.Dynamic)
            builder.dynBinary(dynBinaryOpcode(op), dst, lhs, rhs, line)
            return dst
        }

        private fun dynBinaryOpcode(op: String): DynamoOpcode = when (op) {
            "+" -> DynamoOpcode.DYN_ADD
            "-" -> DynamoOpcode.DYN_SUB
            "*" -> DynamoOpcode.DYN_MUL
            "/", "//" -> DynamoOpcode.DYN_DIV
            "%" -> DynamoOpcode.DYN_MOD
            "&" -> DynamoOpcode.DYN_BIT_AND
            "|" -> DynamoOpcode.DYN_BIT_OR
            "^" -> DynamoOpcode.DYN_BIT_XOR
            "<<" -> DynamoOpcode.DYN_SHL
            ">>" -> DynamoOpcode.DYN_SHR
            else -> DynamoOpcode.DYN_ADD
        }

        private fun emitUnary(op: String, operand: Int, line: Int): Int {
            val type = builder.regType(operand)
            return when (op) {
                "-" -> {
                    val dst = builder.allocReg(type)
                    when (type) {
                        DynamoType.I64 -> builder.negI64(dst, operand, line)
                        DynamoType.F64 -> builder.negF64(dst, operand, line)
                        else -> builder.dynUnary(DynamoOpcode.DYN_NEG, dst, operand, line)
                    }
                    dst
                }
                "not" -> {
                    val dst = builder.allocReg(DynamoType.Bool)
                    builder.dynUnary(DynamoOpcode.DYN_NOT, dst, operand, line)
                    dst
                }
                "+" -> operand
                else -> {
                    val dst = builder.allocReg(DynamoType.Dynamic)
                    builder.dynUnary(DynamoOpcode.DYN_NOT, dst, operand, line)
                    dst
                }
            }
        }

        private fun emitCompare(op: String, lhs: Int, rhs: Int, line: Int): Int {
            val predicate = when (op) {
                "==" -> DynamoCmpPredicate.EQ
                "!=" -> DynamoCmpPredicate.NE
                "<" -> DynamoCmpPredicate.LT
                "<=" -> DynamoCmpPredicate.LE
                ">" -> DynamoCmpPredicate.GT
                ">=" -> DynamoCmpPredicate.GE
                else -> null
            }
            val dst = builder.allocReg(DynamoType.Bool)
            if (predicate != null && builder.regType(lhs) == DynamoType.I64 && builder.regType(rhs) == DynamoType.I64) {
                builder.cmpI64(dst, lhs, rhs, predicate, line)
            } else if (predicate != null && builder.regType(lhs) == DynamoType.F64 && builder.regType(rhs) == DynamoType.F64) {
                builder.cmpF64(dst, lhs, rhs, predicate, line)
            } else {
                val opcode = when (op) {
                    "==" -> DynamoOpcode.DYN_EQ
                    "!=" -> DynamoOpcode.DYN_NE
                    "<" -> DynamoOpcode.DYN_LT
                    "<=" -> DynamoOpcode.DYN_LE
                    ">" -> DynamoOpcode.DYN_GT
                    ">=" -> DynamoOpcode.DYN_GE
                    else -> DynamoOpcode.DYN_EQ
                }
                builder.dynBinary(opcode, dst, lhs, rhs, line)
            }
            return dst
        }
    }

    private companion object {
        fun unquoteStringLiteral(raw: String): String {
            var s = raw
            while (s.isNotEmpty() && s[0] in charArrayOf('b', 'B', 'r', 'R', 'u', 'U', 'f', 'F')) {
                s = s.substring(1)
            }
            return when {
                s.length >= 6 && (s.startsWith("\"\"\"") && s.endsWith("\"\"\"") || s.startsWith("'''") && s.endsWith("'''")) ->
                    s.substring(3, s.length - 3)
                s.length >= 2 && (s.first() == '"' && s.last() == '"' || s.first() == '\'' && s.last() == '\'') ->
                    s.substring(1, s.length - 1)
                else -> s
            }
        }
    }
}
