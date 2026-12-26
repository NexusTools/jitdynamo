package com.nexustools.jitdynamo.plugin.compiler.csharp

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.plugin.DynamoPluginEntrypoint
import com.nexustools.jitdynamo.plugin.compiler.HostSdkDescriptor
import com.nexustools.jitdynamo.plugin.compiler.PluginCompileRequest
import com.nexustools.jitdynamo.plugin.compiler.PluginCompilerDiagnostic
import com.nexustools.jitdynamo.plugin.compiler.PluginFrontendIrResult
import com.nexustools.jitdynamo.plugin.compiler.PluginLanguageFrontend
import com.nexustools.knode.ast.csharp.CSharpAstLanguagePlugin
import com.nexustools.knode.ast.csharp.compiler.CsDecl
import com.nexustools.knode.ast.csharp.compiler.CsExpr
import com.nexustools.knode.ast.csharp.compiler.CsStmt
import com.nexustools.knode.ast.csharp.compiler.CsTypeRef
import com.nexustools.knode.ast.source.SourceDocument
import com.nexustools.knode.nulllogger.NullLogger

/**
 * C# plugin language frontend that lowers `knode:extensions:ast:csharp` compiler ASTs
 * into verified Dynamo IR modules and plugin entrypoint descriptors.
 */
class CSharpPluginCompiler : PluginLanguageFrontend {
    private val logger = NullLogger("jitdynamo", "plugin-compiler", "csharp")

    override val languageId: String = "csharp"
    override val fileExtensions: Set<String> = setOf("cs")
    override val astPluginId: String = "csharp"

    override fun compileToIr(request: PluginCompileRequest): PluginFrontendIrResult {
        val diagnostics = ArrayList<PluginCompilerDiagnostic>()
        val modules = ArrayList<DynamoModule>()
        val entrypoints = ArrayList<DynamoPluginEntrypoint>()
        val discoveredCapabilities = LinkedHashSet<String>()

        for ((filePath, source) in request.sources) {
            logger.debug("Compiling C# plugin source $filePath")
            val unit = CSharpAstLanguagePlugin.parseCompilerAst(SourceDocument(filePath, source))
            for (diag in unit.diagnostics) {
                diagnostics.add(
                    PluginCompilerDiagnostic(
                        severity = if (diag.severity.name.equals("ERROR", ignoreCase = true)) {
                            PluginCompilerDiagnostic.SEVERITY_ERROR
                        } else {
                            PluginCompilerDiagnostic.SEVERITY_WARNING
                        },
                        code = diag.code.ifBlank { "CS_PARSE" },
                        message = diag.message,
                        filePath = filePath,
                        line = diag.range.start,
                        column = 0
                    )
                )
            }

            val moduleName = deriveModuleName(filePath, request.entryModule)
            val functions = ArrayList<DynamoFunctionDecl>()
            val exports = ArrayList<String>()

            collectMethods(
                decls = unit.members,
                filePath = filePath,
                moduleName = moduleName,
                hostSdk = request.hostSdk,
                functions = functions,
                exports = exports,
                entrypoints = entrypoints,
                discoveredCapabilities = discoveredCapabilities,
                diagnostics = diagnostics
            )

            modules.add(
                DynamoModule(
                    name = moduleName,
                    sourceFile = filePath,
                    functions = functions,
                    exports = exports,
                    sourceLanguage = languageId
                )
            )
        }

        return PluginFrontendIrResult(
            modules = modules,
            entrypoints = entrypoints,
            diagnostics = diagnostics,
            discoveredCapabilities = discoveredCapabilities
        )
    }

    private fun collectMethods(
        decls: List<CsDecl>,
        filePath: String,
        moduleName: String,
        hostSdk: HostSdkDescriptor?,
        functions: MutableList<DynamoFunctionDecl>,
        exports: MutableList<String>,
        entrypoints: MutableList<DynamoPluginEntrypoint>,
        discoveredCapabilities: MutableSet<String>,
        diagnostics: MutableList<PluginCompilerDiagnostic>,
        enclosingCapabilities: Set<String> = emptySet()
    ) {
        for (decl in decls) {
            when (decl) {
                is CsDecl.NamespaceDecl -> {
                    collectMethods(
                        decls = decl.members,
                        filePath = filePath,
                        moduleName = moduleName,
                        hostSdk = hostSdk,
                        functions = functions,
                        exports = exports,
                        entrypoints = entrypoints,
                        discoveredCapabilities = discoveredCapabilities,
                        diagnostics = diagnostics,
                        enclosingCapabilities = enclosingCapabilities
                    )
                }

                is CsDecl.TypeDecl -> {
                    val typeCaps = enclosingCapabilities + extractCapabilities(decl.attributes)
                    discoveredCapabilities.addAll(typeCaps)
                    collectMethods(
                        decls = decl.members,
                        filePath = filePath,
                        moduleName = moduleName,
                        hostSdk = hostSdk,
                        functions = functions,
                        exports = exports,
                        entrypoints = entrypoints,
                        discoveredCapabilities = discoveredCapabilities,
                        diagnostics = diagnostics,
                        enclosingCapabilities = typeCaps
                    )
                }

                is CsDecl.MethodDecl -> {
                    val methodCaps = enclosingCapabilities + extractCapabilities(decl.attributes)
                    discoveredCapabilities.addAll(methodCaps)

                    val isEntrypoint = hasAttribute(decl.attributes, "PluginEntrypoint") ||
                        (decl.modifiers.contains("public") && decl.modifiers.contains("static"))

                    val paramDecls = decl.parameters.map { p ->
                        DynamoParamDecl(
                            name = p.name,
                            type = lowerType(p.type)
                        )
                    }
                    val returnType = lowerType(decl.returnType)
                    val funcId = decl.name
                    val builder = DynamoIrBuilder(
                        id = funcId,
                        name = decl.name,
                        params = paramDecls,
                        returnType = returnType,
                        isExported = isEntrypoint
                    )
                    val lowerer = MethodLowerer(
                        builder = builder,
                        hostSdk = hostSdk,
                        discoveredCapabilities = discoveredCapabilities,
                        diagnostics = diagnostics,
                        filePath = filePath
                    )
                    lowerer.lowerMethod(decl)
                    functions.add(builder.build())

                    if (isEntrypoint) {
                        exports.add(funcId)
                        entrypoints.add(
                            DynamoPluginEntrypoint(
                                name = decl.name,
                                moduleName = moduleName,
                                functionId = funcId,
                                paramTypes = paramDecls.map { it.type },
                                returnType = returnType
                            )
                        )
                    }
                }

                else -> Unit
            }
        }
    }

    private fun extractCapabilities(attributes: List<CsDecl.AttributeSpec>): Set<String> {
        val caps = LinkedHashSet<String>()
        for (attr in attributes) {
            val simpleName = attributeSimpleName(attr.type)
            if (simpleName == "RequiresCapability" || simpleName == "RequiresCapabilityAttribute") {
                val firstArg = attr.arguments.firstOrNull()?.expression
                if (firstArg is CsExpr.Literal && firstArg.kind == CsExpr.LiteralKind.STRING) {
                    val value = unquoteStringLiteral(firstArg.text)
                    if (value.isNotBlank()) {
                        caps.add(value)
                    }
                }
            }
        }
        return caps
    }

    private fun hasAttribute(attributes: List<CsDecl.AttributeSpec>, name: String): Boolean =
        attributes.any { attr ->
            val simple = attributeSimpleName(attr.type)
            simple == name || simple == "${name}Attribute"
        }

    private fun attributeSimpleName(type: CsTypeRef): String = when (type) {
        is CsTypeRef.Named -> type.name
        is CsTypeRef.Predefined -> type.name
        is CsTypeRef.Generic -> attributeSimpleName(type.target)
        else -> ""
    }

    private fun lowerType(type: CsTypeRef): DynamoType = when (type) {
        is CsTypeRef.Predefined -> when (type.name) {
            "void" -> DynamoType.Void
            "bool" -> DynamoType.Bool
            "sbyte" -> DynamoType.I8
            "byte" -> DynamoType.U8
            "short", "ushort" -> DynamoType.I16
            "int", "uint" -> DynamoType.I32
            "long", "ulong" -> DynamoType.I64
            "float" -> DynamoType.F32
            "double" -> DynamoType.F64
            "string" -> DynamoType.Str
            else -> DynamoType.Dynamic
        }

        is CsTypeRef.Named -> when (type.name) {
            "Void" -> DynamoType.Void
            "Boolean", "bool" -> DynamoType.Bool
            "SByte" -> DynamoType.I8
            "Byte" -> DynamoType.U8
            "Int16", "UInt16" -> DynamoType.I16
            "Int32", "UInt32", "int", "uint" -> DynamoType.I32
            "Int64", "UInt64", "long", "ulong" -> DynamoType.I64
            "Single", "float" -> DynamoType.F32
            "Double", "double" -> DynamoType.F64
            "String", "string" -> DynamoType.Str
            else -> DynamoType.Ref(type.name)
        }

        is CsTypeRef.Nullable -> DynamoType.Nullable(lowerType(type.elementType))
        is CsTypeRef.Array -> DynamoType.ArrayOf(lowerType(type.elementType))
        else -> DynamoType.Dynamic
    }

    private fun deriveModuleName(filePath: String, fallback: String): String {
        val base = filePath.substringAfterLast('/').substringAfterLast('\\')
        val withoutExt = base.substringBeforeLast('.')
        return withoutExt.ifBlank { fallback }
    }

    private fun unquoteStringLiteral(raw: String): String {
        if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) {
            return raw.substring(1, raw.length - 1)
        }
        return raw
    }

    private class MethodLowerer(
        private val builder: DynamoIrBuilder,
        private val hostSdk: HostSdkDescriptor?,
        private val discoveredCapabilities: MutableSet<String>,
        private val diagnostics: MutableList<PluginCompilerDiagnostic>,
        private val filePath: String
    ) {
        private val locals = HashMap<String, Int>()
        private val loopBreakTargets = ArrayList<Int>()
        private val loopContinueTargets = ArrayList<Int>()

        fun lowerMethod(decl: CsDecl.MethodDecl) {
            val entry = builder.createBlock("entry")
            builder.switchToBlock(entry)

            for ((index, param) in decl.parameters.withIndex()) {
                val type = builder.params[index].type
                val reg = builder.allocReg(type)
                builder.loadParam(reg, index, param.range.start)
                locals[param.name] = reg
            }

            val body = decl.body
            val exprBody = decl.expressionBody
            when {
                body != null -> lowerBlock(body)
                exprBody != null -> {
                    val valueReg = lowerExpr(exprBody)
                    builder.ret(valueReg, exprBody.range.start)
                }
            }

            if (!builder.blockHasTerminator()) {
                if (builder.returnType == DynamoType.Void) {
                    builder.retVoid(decl.range.end)
                } else {
                    val zeroReg = builder.allocReg(builder.returnType)
                    emitDefaultValue(zeroReg, builder.returnType, decl.range.end)
                    builder.ret(zeroReg, decl.range.end)
                }
            }
        }

        private fun lowerBlock(block: CsStmt.Block) {
            for (stmt in block.statements) {
                if (builder.blockHasTerminator()) break
                lowerStmt(stmt)
            }
        }

        private fun lowerStmt(stmt: CsStmt) {
            val line = stmt.range.start
            when (stmt) {
                is CsStmt.Block -> lowerBlock(stmt)
                is CsStmt.Empty -> Unit
                is CsStmt.LocalVarDecl -> {
                    val declaredType = lowerLocalType(stmt.type)
                    for (declarator in stmt.declarators) {
                        val initReg = declarator.initializer?.let { lowerExpr(it) }
                        val regType = if (declaredType == DynamoType.Dynamic && initReg != null) {
                            builder.regType(initReg)
                        } else {
                            declaredType
                        }
                        val localReg = builder.allocReg(regType)
                        if (initReg != null) {
                            builder.move(localReg, initReg, declarator.range.start)
                        } else {
                            emitDefaultValue(localReg, regType, declarator.range.start)
                        }
                        locals[declarator.name] = localReg
                    }
                }

                is CsStmt.ExprStmt -> {
                    lowerExpr(stmt.expression)
                }

                is CsStmt.If -> {
                    val condReg = lowerExpr(stmt.condition)
                    val thenBlock = builder.createBlock("if_then")
                    val elseBlock = if (stmt.elseBranch != null) builder.createBlock("if_else") else -1
                    val mergeBlock = builder.createBlock("if_merge")

                    builder.branchIfTrue(
                        condReg = condReg,
                        trueBlock = thenBlock,
                        falseBlock = if (elseBlock >= 0) elseBlock else mergeBlock,
                        line = line
                    )

                    builder.switchToBlock(thenBlock)
                    lowerStmt(stmt.thenBranch)
                    if (!builder.blockHasTerminator()) {
                        builder.jump(mergeBlock, line)
                    }

                    val elseBranch = stmt.elseBranch
                    if (elseBlock >= 0 && elseBranch != null) {
                        builder.switchToBlock(elseBlock)
                        lowerStmt(elseBranch)
                        if (!builder.blockHasTerminator()) {
                            builder.jump(mergeBlock, line)
                        }
                    }

                    builder.switchToBlock(mergeBlock)
                }

                is CsStmt.While -> {
                    val condBlock = builder.createBlock("while_cond")
                    val bodyBlock = builder.createBlock("while_body")
                    val exitBlock = builder.createBlock("while_exit")

                    builder.jump(condBlock, line)
                    builder.switchToBlock(condBlock)
                    val condReg = lowerExpr(stmt.condition)
                    builder.branchIfTrue(condReg, bodyBlock, exitBlock, line)

                    loopBreakTargets.add(exitBlock)
                    loopContinueTargets.add(condBlock)
                    builder.switchToBlock(bodyBlock)
                    lowerStmt(stmt.body)
                    if (!builder.blockHasTerminator()) {
                        builder.jump(condBlock, line)
                    }
                    loopBreakTargets.removeAt(loopBreakTargets.lastIndex)
                    loopContinueTargets.removeAt(loopContinueTargets.lastIndex)

                    builder.switchToBlock(exitBlock)
                }

                is CsStmt.For -> {
                    val forInit = stmt.initializer
                    if (forInit != null) {
                        lowerStmt(forInit)
                    }
                    for (initExpr in stmt.initializers) {
                        lowerExpr(initExpr)
                    }

                    val condBlock = builder.createBlock("for_cond")
                    val bodyBlock = builder.createBlock("for_body")
                    val iterBlock = builder.createBlock("for_iter")
                    val exitBlock = builder.createBlock("for_exit")

                    builder.jump(condBlock, line)
                    builder.switchToBlock(condBlock)
                    val forCond = stmt.condition
                    if (forCond != null) {
                        val condReg = lowerExpr(forCond)
                        builder.branchIfTrue(condReg, bodyBlock, exitBlock, line)
                    } else {
                        builder.jump(bodyBlock, line)
                    }

                    loopBreakTargets.add(exitBlock)
                    loopContinueTargets.add(iterBlock)
                    builder.switchToBlock(bodyBlock)
                    lowerStmt(stmt.body)
                    if (!builder.blockHasTerminator()) {
                        builder.jump(iterBlock, line)
                    }
                    loopBreakTargets.removeAt(loopBreakTargets.lastIndex)
                    loopContinueTargets.removeAt(loopContinueTargets.lastIndex)

                    builder.switchToBlock(iterBlock)
                    for (iterExpr in stmt.iterators) {
                        lowerExpr(iterExpr)
                    }
                    if (!builder.blockHasTerminator()) {
                        builder.jump(condBlock, line)
                    }

                    builder.switchToBlock(exitBlock)
                }

                is CsStmt.Break -> {
                    val target = loopBreakTargets.lastOrNull()
                    if (target != null) {
                        builder.jump(target, line)
                    } else {
                        diagnostics.add(
                            PluginCompilerDiagnostic(
                                severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                                code = "CS_BREAK_OUTSIDE_LOOP",
                                message = "break statement outside of loop",
                                filePath = filePath,
                                line = line,
                                column = 0
                            )
                        )
                    }
                }

                is CsStmt.Continue -> {
                    val target = loopContinueTargets.lastOrNull()
                    if (target != null) {
                        builder.jump(target, line)
                    } else {
                        diagnostics.add(
                            PluginCompilerDiagnostic(
                                severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                                code = "CS_CONTINUE_OUTSIDE_LOOP",
                                message = "continue statement outside of loop",
                                filePath = filePath,
                                line = line,
                                column = 0
                            )
                        )
                    }
                }

                is CsStmt.Return -> {
                    val retExpr = stmt.expression
                    if (retExpr != null) {
                        val valueReg = lowerExpr(retExpr)
                        builder.ret(valueReg, line)
                    } else {
                        builder.retVoid(line)
                    }
                }

                else -> {
                    diagnostics.add(
                        PluginCompilerDiagnostic(
                            severity = PluginCompilerDiagnostic.SEVERITY_WARNING,
                            code = "CS_UNSUPPORTED_STMT",
                            message = "Unsupported C# statement: ${stmt::class.simpleName}",
                            filePath = filePath,
                            line = line,
                            column = 0
                        )
                    )
                }
            }
        }

        private fun lowerExpr(expr: CsExpr): Int {
            val line = expr.range.start
            return when (expr) {
                is CsExpr.Literal -> lowerLiteral(expr)
                is CsExpr.Identifier -> {
                    val reg = locals[expr.name]
                    if (reg != null) {
                        reg
                    } else {
                        val fallback = builder.allocReg(DynamoType.Dynamic)
                        builder.constNull(fallback, line)
                        fallback
                    }
                }

                is CsExpr.Parenthesized -> lowerExpr(expr.expression)
                is CsExpr.Assign -> lowerAssign(expr)
                is CsExpr.Prefix -> lowerPrefix(expr)
                is CsExpr.Postfix -> lowerPostfix(expr)
                is CsExpr.Binary -> lowerBinary(expr)
                is CsExpr.Invocation -> lowerInvocation(expr)
                else -> {
                    val dst = builder.allocReg(DynamoType.Dynamic)
                    builder.constNull(dst, line)
                    diagnostics.add(
                        PluginCompilerDiagnostic(
                            severity = PluginCompilerDiagnostic.SEVERITY_WARNING,
                            code = "CS_UNSUPPORTED_EXPR",
                            message = "Unsupported C# expression: ${expr::class.simpleName}",
                            filePath = filePath,
                            line = line,
                            column = 0
                        )
                    )
                    dst
                }
            }
        }

        private fun lowerLiteral(expr: CsExpr.Literal): Int {
            val line = expr.range.start
            return when (expr.kind) {
                CsExpr.LiteralKind.NUMBER -> {
                    val clean = expr.text.replace("_", "")
                    if (clean.contains('.') || clean.endsWith('f', true) || clean.endsWith('d', true)) {
                        val dst = builder.allocReg(
                            if (clean.endsWith('f', true)) DynamoType.F32 else DynamoType.F64
                        )
                        val parsed = clean.trimEnd('f', 'F', 'd', 'D', 'm', 'M').toDoubleOrNull() ?: 0.0
                        builder.constF64(dst, parsed, line)
                        dst
                    } else if (clean.endsWith('L', true) || clean.endsWith("UL", true)) {
                        val dst = builder.allocReg(DynamoType.I64)
                        val parsed = clean.trimEnd('l', 'L', 'u', 'U').toLongOrNull() ?: 0L
                        builder.constI64(dst, parsed, line)
                        dst
                    } else {
                        val dst = builder.allocReg(DynamoType.I32)
                        val parsed = clean.trimEnd('u', 'U').toIntOrNull() ?: 0
                        builder.constI32(dst, parsed, line)
                        dst
                    }
                }

                CsExpr.LiteralKind.BOOL -> {
                    val dst = builder.allocReg(DynamoType.Bool)
                    builder.constBool(dst, expr.text == "true", line)
                    dst
                }

                CsExpr.LiteralKind.STRING, CsExpr.LiteralKind.RAW_STRING -> {
                    val dst = builder.allocReg(DynamoType.Str)
                    val value = if (expr.text.length >= 2 && expr.text.startsWith('"') && expr.text.endsWith('"')) {
                        expr.text.substring(1, expr.text.length - 1)
                    } else {
                        expr.text
                    }
                    builder.constStr(dst, value, line)
                    dst
                }

                CsExpr.LiteralKind.CHAR -> {
                    val dst = builder.allocReg(DynamoType.I32)
                    val ch = if (expr.text.length >= 3) expr.text[1].code else 0
                    builder.constI32(dst, ch, line)
                    dst
                }

                CsExpr.LiteralKind.NULL, CsExpr.LiteralKind.DEFAULT -> {
                    val dst = builder.allocReg(DynamoType.Dynamic)
                    builder.constNull(dst, line)
                    dst
                }
            }
        }

        private fun lowerAssign(expr: CsExpr.Assign): Int {
            val line = expr.range.start
            val targetName = (expr.target as? CsExpr.Identifier)?.name
            val rhsReg = lowerExpr(expr.value)
            if (targetName == null) {
                return rhsReg
            }
            val targetReg = locals.getOrPut(targetName) { builder.allocReg(builder.regType(rhsReg)) }
            when (expr.operator) {
                "=" -> builder.move(targetReg, rhsReg, line)
                "+=" -> emitNumericBinary(targetReg, targetReg, rhsReg, "+", line)
                "-=" -> emitNumericBinary(targetReg, targetReg, rhsReg, "-", line)
                "*=" -> emitNumericBinary(targetReg, targetReg, rhsReg, "*", line)
                "/=" -> emitNumericBinary(targetReg, targetReg, rhsReg, "/", line)
                "%=" -> emitNumericBinary(targetReg, targetReg, rhsReg, "%", line)
                else -> builder.move(targetReg, rhsReg, line)
            }
            return targetReg
        }

        private fun lowerPrefix(expr: CsExpr.Prefix): Int {
            val line = expr.range.start
            val operand = lowerExpr(expr.operand)
            val operandType = builder.regType(operand)
            return when (expr.operator) {
                "+" -> operand
                "-" -> {
                    val dst = builder.allocReg(operandType)
                    when (operandType) {
                        DynamoType.I32, DynamoType.I16, DynamoType.I8, DynamoType.U8 -> builder.negI32(dst, operand, line)
                        DynamoType.I64 -> builder.negI64(dst, operand, line)
                        DynamoType.F32, DynamoType.F64 -> builder.negF64(dst, operand, line)
                        else -> builder.dynUnary(DynamoOpcode.DYN_NEG, dst, operand, line)
                    }
                    dst
                }

                "!" -> {
                    val dst = builder.allocReg(DynamoType.Bool)
                    builder.dynUnary(DynamoOpcode.DYN_NOT, dst, operand, line)
                    dst
                }

                "++" -> {
                    val one = builder.allocReg(operandType)
                    emitOne(one, operandType, line)
                    emitNumericBinary(operand, operand, one, "+", line)
                    operand
                }

                "--" -> {
                    val one = builder.allocReg(operandType)
                    emitOne(one, operandType, line)
                    emitNumericBinary(operand, operand, one, "-", line)
                    operand
                }

                else -> operand
            }
        }

        private fun lowerPostfix(expr: CsExpr.Postfix): Int {
            val line = expr.range.start
            val operand = lowerExpr(expr.operand)
            val operandType = builder.regType(operand)
            val oldVal = builder.allocReg(operandType)
            builder.move(oldVal, operand, line)
            val one = builder.allocReg(operandType)
            emitOne(one, operandType, line)
            when (expr.operator) {
                "++" -> emitNumericBinary(operand, operand, one, "+", line)
                "--" -> emitNumericBinary(operand, operand, one, "-", line)
            }
            return oldVal
        }

        private fun lowerBinary(expr: CsExpr.Binary): Int {
            val line = expr.range.start
            val lhs = lowerExpr(expr.left)
            val rhs = lowerExpr(expr.right)
            val lhsType = builder.regType(lhs)
            val rhsType = builder.regType(rhs)

            val cmpPredicate = when (expr.operator) {
                "==" -> DynamoCmpPredicate.EQ
                "!=" -> DynamoCmpPredicate.NE
                "<" -> DynamoCmpPredicate.LT
                "<=" -> DynamoCmpPredicate.LE
                ">" -> DynamoCmpPredicate.GT
                ">=" -> DynamoCmpPredicate.GE
                else -> null
            }
            if (cmpPredicate != null) {
                val dst = builder.allocReg(DynamoType.Bool)
                when {
                    lhsType.isFloatingPoint() || rhsType.isFloatingPoint() ->
                        builder.cmpF64(dst, lhs, rhs, cmpPredicate, line)
                    lhsType == DynamoType.I64 || rhsType == DynamoType.I64 ->
                        builder.cmpI64(dst, lhs, rhs, cmpPredicate, line)
                    else ->
                        builder.cmpI32(dst, lhs, rhs, cmpPredicate, line)
                }
                return dst
            }

            if (expr.operator == "&&" || expr.operator == "||") {
                val dst = builder.allocReg(DynamoType.Bool)
                val op = if (expr.operator == "&&") DynamoOpcode.DYN_BIT_AND else DynamoOpcode.DYN_BIT_OR
                builder.dynBinary(op, dst, lhs, rhs, line)
                return dst
            }

            val resultType = promoteNumericType(lhsType, rhsType)
            val dst = builder.allocReg(resultType)
            emitNumericBinary(dst, lhs, rhs, expr.operator, line)
            return dst
        }

        private fun emitNumericBinary(dst: Int, lhs: Int, rhs: Int, op: String, line: Int) {
            val type = builder.regType(dst)
            when {
                type.isFloatingPoint() -> when (op) {
                    "+" -> builder.addF64(dst, lhs, rhs, line)
                    "-" -> builder.subF64(dst, lhs, rhs, line)
                    "*" -> builder.mulF64(dst, lhs, rhs, line)
                    "/" -> builder.divF64(dst, lhs, rhs, line)
                    "%" -> builder.remF64(dst, lhs, rhs, line)
                    else -> builder.dynBinary(DynamoOpcode.DYN_ADD, dst, lhs, rhs, line)
                }

                type == DynamoType.I64 -> when (op) {
                    "+" -> builder.addI64(dst, lhs, rhs, line)
                    "-" -> builder.subI64(dst, lhs, rhs, line)
                    "*" -> builder.mulI64(dst, lhs, rhs, line)
                    "/" -> builder.divI64(dst, lhs, rhs, line)
                    "%" -> builder.remI64(dst, lhs, rhs, line)
                    "&" -> builder.andI64(dst, lhs, rhs, line)
                    "|" -> builder.orI64(dst, lhs, rhs, line)
                    "^" -> builder.xorI64(dst, lhs, rhs, line)
                    "<<" -> builder.shlI64(dst, lhs, rhs, line)
                    ">>" -> builder.shrI64(dst, lhs, rhs, line)
                    ">>>" -> builder.ushrI64(dst, lhs, rhs, line)
                    else -> builder.dynBinary(DynamoOpcode.DYN_ADD, dst, lhs, rhs, line)
                }

                else -> when (op) {
                    "+" -> builder.addI32(dst, lhs, rhs, line)
                    "-" -> builder.subI32(dst, lhs, rhs, line)
                    "*" -> builder.mulI32(dst, lhs, rhs, line)
                    "/" -> builder.divI32(dst, lhs, rhs, line)
                    "%" -> builder.remI32(dst, lhs, rhs, line)
                    "&" -> builder.andI32(dst, lhs, rhs, line)
                    "|" -> builder.orI32(dst, lhs, rhs, line)
                    "^" -> builder.xorI32(dst, lhs, rhs, line)
                    "<<" -> builder.shlI32(dst, lhs, rhs, line)
                    ">>" -> builder.shrI32(dst, lhs, rhs, line)
                    ">>>" -> builder.ushrI32(dst, lhs, rhs, line)
                    else -> builder.dynBinary(DynamoOpcode.DYN_ADD, dst, lhs, rhs, line)
                }
            }
        }

        private fun lowerInvocation(expr: CsExpr.Invocation): Int {
            val line = expr.range.start
            val argRegs = IntArray(expr.arguments.size) { i ->
                lowerExpr(expr.arguments[i].expression)
            }
            val hostCall = extractHostCall(expr.callee)
            if (hostCall != null) {
                val (namespace, opName) = hostCall
                val target = "cap::$namespace::$opName"
                discoveredCapabilities.add(target)
                val capIndex = hostSdk?.capabilities?.indexOfFirst { it.capabilityId == "cap::$namespace" } ?: -1
                val capId = if (capIndex >= 0) capIndex else 0
                val opIndex = if (capIndex >= 0 && hostSdk != null) {
                    hostSdk.capabilities[capIndex].operations.indexOfFirst { it.name == opName }
                } else {
                    -1
                }
                val opId = if (opIndex >= 0) opIndex else 0
                val dst = builder.allocReg(DynamoType.Dynamic)
                builder.hostSyscall(
                    dst = dst,
                    target = target,
                    argRegs = argRegs,
                    capId = capId,
                    opId = opId,
                    line = line
                )
                return dst
            }

            val dst = builder.allocReg(DynamoType.Dynamic)
            when (val callee = expr.callee) {
                is CsExpr.Identifier -> {
                    builder.callDirect(dst, callee.name, argRegs, line)
                }

                is CsExpr.MemberAccess -> {
                    val recvReg = lowerExpr(callee.receiver)
                    builder.callVirtual(dst, recvReg, callee.member, argRegs, line)
                }

                else -> {
                    val fnReg = lowerExpr(callee)
                    builder.callDynamic(dst, fnReg, argRegs = argRegs, line = line)
                }
            }
            return dst
        }

        private fun extractHostCall(callee: CsExpr): Pair<String, String>? {
            if (callee !is CsExpr.MemberAccess) return null
            val mid = callee.receiver
            if (mid !is CsExpr.MemberAccess) return null
            val root = mid.receiver
            if (root is CsExpr.Identifier && root.name == "Host") {
                return mid.member.lowercase() to callee.member
            }
            return null
        }

        private fun lowerLocalType(type: CsTypeRef): DynamoType = when (type) {
            is CsTypeRef.Predefined -> when (type.name) {
                "bool" -> DynamoType.Bool
                "sbyte" -> DynamoType.I8
                "byte" -> DynamoType.U8
                "short", "ushort" -> DynamoType.I16
                "int", "uint" -> DynamoType.I32
                "long", "ulong" -> DynamoType.I64
                "float" -> DynamoType.F32
                "double" -> DynamoType.F64
                "string" -> DynamoType.Str
                else -> DynamoType.Dynamic
            }

            is CsTypeRef.Named -> if (type.name == "var") DynamoType.Dynamic else DynamoType.Ref(type.name)
            else -> DynamoType.Dynamic
        }

        private fun promoteNumericType(lhs: DynamoType, rhs: DynamoType): DynamoType = when {
            lhs == DynamoType.F64 || rhs == DynamoType.F64 -> DynamoType.F64
            lhs == DynamoType.F32 || rhs == DynamoType.F32 -> DynamoType.F32
            lhs == DynamoType.I64 || rhs == DynamoType.I64 -> DynamoType.I64
            lhs == DynamoType.I32 || rhs == DynamoType.I32 -> DynamoType.I32
            else -> DynamoType.Dynamic
        }

        private fun emitDefaultValue(dst: Int, type: DynamoType, line: Int) {
            when (type) {
                DynamoType.Bool -> builder.constBool(dst, false, line)
                DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32 -> builder.constI32(dst, 0, line)
                DynamoType.I64 -> builder.constI64(dst, 0L, line)
                DynamoType.F32, DynamoType.F64 -> builder.constF64(dst, 0.0, line)
                DynamoType.Str -> builder.constStr(dst, "", line)
                else -> builder.constNull(dst, line)
            }
        }

        private fun emitOne(dst: Int, type: DynamoType, line: Int) {
            when (type) {
                DynamoType.I64 -> builder.constI64(dst, 1L, line)
                DynamoType.F32, DynamoType.F64 -> builder.constF64(dst, 1.0, line)
                else -> builder.constI32(dst, 1, line)
            }
        }
    }
}
