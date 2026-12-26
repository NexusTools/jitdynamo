package com.nexustools.jitdynamo.plugin.compiler.typescript

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.plugin.DynamoPluginEntrypoint
import com.nexustools.jitdynamo.plugin.compiler.PluginCompileRequest
import com.nexustools.jitdynamo.plugin.compiler.PluginCompilerDiagnostic
import com.nexustools.jitdynamo.plugin.compiler.PluginFrontendIrResult
import com.nexustools.jitdynamo.plugin.compiler.PluginLanguageFrontend
import com.nexustools.knode.ast.javascript.compiler.JsBindingPattern
import com.nexustools.knode.ast.javascript.compiler.JsExpr
import com.nexustools.knode.ast.javascript.compiler.JsProgram
import com.nexustools.knode.ast.javascript.compiler.JsStmt
import com.nexustools.knode.ast.javascript.compiler.JsTypeAnnotation
import com.nexustools.knode.ast.source.SourceDocument
import com.nexustools.knode.ast.typescript.TypeScriptAstLanguagePlugin
import com.nexustools.knode.nulllogger.NullLogger

/**
 * TypeScript plugin compiler frontend consuming [TypeScriptAstLanguagePlugin.parseCompilerAst].
 *
 * Lowers exported TypeScript functions, typed arithmetic/numeric operations, local variables,
 * control flow (`if`/`else`, `while`, `for`, `return`), direct function calls, and
 * `host.<namespace>.<op>(...)` capability invocations into [DynamoModule] IR.
 */
class TypeScriptPluginCompiler : PluginLanguageFrontend {
    override val languageId: String = "typescript"
    override val fileExtensions: Set<String> = setOf("ts", "mts", "cts")
    override val astPluginId: String = "typescript"

    private val logger = NullLogger("jitdynamo", "plugin-compiler", "typescript")

    override fun compileToIr(request: PluginCompileRequest): PluginFrontendIrResult {
        val tsSources = request.sources.entries.filter { (path, _) ->
            val ext = path.substringAfterLast('.', "").lowercase()
            ext in fileExtensions
        }
        val selectedSources = if (tsSources.isNotEmpty()) tsSources else request.sources.entries.toList()
        if (selectedSources.isEmpty()) {
            return PluginFrontendIrResult(
                modules = emptyList(),
                entrypoints = emptyList(),
                diagnostics = listOf(
                    PluginCompilerDiagnostic(
                        severity = "error",
                        code = "TS_NO_SOURCE",
                        message = "No TypeScript source files provided in compile request"
                    )
                )
            )
        }
        val mergedStatements = ArrayList<JsStmt>()
        var firstProgram: JsProgram? = null
        for ((filePath, source) in selectedSources) {
            val program = TypeScriptAstLanguagePlugin.parseCompilerAst(
                SourceDocument(filePath, source)
            )
            if (firstProgram == null) {
                firstProgram = program
            }
            mergedStatements.addAll(program.statements)
        }
        val mergedProgram = firstProgram!!.copy(statements = mergedStatements)
        return lowerProgram(request.entryModule, mergedProgram)
    }

    private fun lowerProgram(moduleName: String, program: JsProgram): PluginFrontendIrResult {
        val diagnostics = ArrayList<PluginCompilerDiagnostic>()
        val functions = ArrayList<DynamoFunctionDecl>()
        val entrypoints = ArrayList<DynamoPluginEntrypoint>()
        val discoveredCapabilities = LinkedHashSet<String>()

        for (stmt in program.statements) {
            when (stmt) {
                is JsStmt.ExportDecl -> {
                    val decl = stmt.declaration
                    if (decl is JsStmt.FunctionDecl && decl.body != null && !decl.isDeclare) {
                        val fn = lowerFunction(decl, isExported = true, diagnostics = diagnostics, discoveredCapabilities = discoveredCapabilities)
                        functions.add(fn)
                        entrypoints.add(
                            DynamoPluginEntrypoint(
                                name = fn.name,
                                moduleName = moduleName,
                                functionId = fn.id,
                                paramTypes = fn.params.map { it.type },
                                returnType = fn.returnType
                            )
                        )
                    }
                }
                is JsStmt.FunctionDecl -> {
                    if (stmt.body != null && !stmt.isDeclare) {
                        functions.add(lowerFunction(stmt, isExported = false, diagnostics = diagnostics, discoveredCapabilities = discoveredCapabilities))
                    }
                }
                else -> {
                    // Type-only declarations (interface, type alias, empty stmt) require no IR emission.
                }
            }
        }

        val module = DynamoModule(
            name = moduleName,
            functions = functions
        )
        logger.debug("Compiled TypeScript module '$moduleName' with ${functions.size} function(s) and ${entrypoints.size} entrypoint(s)")
        return PluginFrontendIrResult(
            modules = listOf(module),
            entrypoints = entrypoints,
            diagnostics = diagnostics,
            discoveredCapabilities = discoveredCapabilities
        )
    }

    private fun lowerFunction(
        decl: JsStmt.FunctionDecl,
        isExported: Boolean,
        diagnostics: MutableList<PluginCompilerDiagnostic>,
        discoveredCapabilities: MutableSet<String>
    ): DynamoFunctionDecl {
        val params = decl.params.mapIndexed { index, param ->
            val paramName = extractBindingName(param.pattern) ?: "arg$index"
            val paramType = mapTypeAnnotation(param.typeAnnotation)
            DynamoParamDecl(name = paramName, type = paramType)
        }
        val returnType = mapTypeAnnotation(decl.returnType)
        val builder = DynamoIrBuilder(
            id = decl.name,
            name = decl.name,
            params = params,
            returnType = returnType,
            isAsync = decl.isAsync,
            isGenerator = decl.isGenerator,
            isExported = isExported
        )
        val ctx = LoweringContext(builder, diagnostics, discoveredCapabilities)
        builder.createBlock("entry")
        for ((index, param) in params.withIndex()) {
            val reg = builder.allocReg(param.type)
            builder.loadParam(reg, index)
            ctx.locals[param.name] = reg
        }
        val body = decl.body
        if (body != null) {
            for (stmt in body.statements) {
                if (builder.blockHasTerminator()) break
                lowerStmt(stmt, ctx)
            }
        }
        if (!builder.blockHasTerminator()) {
            if (returnType == DynamoType.Void) {
                builder.retVoid()
            } else {
                val zeroReg = emitDefaultValue(returnType, builder)
                builder.ret(zeroReg)
            }
        }
        return builder.build()
    }

    private fun lowerStmt(stmt: JsStmt, ctx: LoweringContext) {
        val builder = ctx.builder
        when (stmt) {
            is JsStmt.EmptyStmt -> Unit
            is JsStmt.BlockStmt -> {
                for (inner in stmt.statements) {
                    if (builder.blockHasTerminator()) break
                    lowerStmt(inner, ctx)
                }
            }
            is JsStmt.VariableDecl -> {
                for (declarator in stmt.declarations) {
                    val name = extractBindingName(declarator.id)
                    if (name == null) {
                        ctx.addError("TS_UNSUPPORTED_BINDING", "Unsupported destructuring binding in TypeScriptPluginCompiler")
                        continue
                    }
                    val declaredType = mapTypeAnnotation(declarator.typeAnnotation)
                    val initReg = declarator.init?.let { lowerExpr(it, ctx, declaredType) }
                    val reg = if (initReg != null) {
                        val effectiveType = if (declarator.typeAnnotation != null) declaredType else builder.regType(initReg)
                        val coerced = coerceReg(initReg, effectiveType, builder)
                        val localReg = builder.allocReg(effectiveType)
                        builder.move(localReg, coerced)
                        localReg
                    } else {
                        val localReg = builder.allocReg(declaredType)
                        val defaultReg = emitDefaultValue(declaredType, builder)
                        builder.move(localReg, defaultReg)
                        localReg
                    }
                    ctx.locals[name] = reg
                }
            }
            is JsStmt.ExpressionStmt -> {
                lowerExpr(stmt.expression, ctx)
            }
            is JsStmt.ReturnStmt -> {
                val arg = stmt.argument
                if (arg == null) {
                    builder.retVoid()
                } else {
                    val valueReg = lowerExpr(arg, ctx, builder.returnType)
                    val coerced = if (builder.returnType != DynamoType.Dynamic && builder.returnType != DynamoType.Void) {
                        coerceReg(valueReg, builder.returnType, builder)
                    } else {
                        valueReg
                    }
                    builder.ret(coerced)
                }
            }
            is JsStmt.IfStmt -> {
                val condReg = lowerExpr(stmt.test, ctx, DynamoType.Bool)
                val alternate = stmt.alternate
                val thenBlock = builder.createBlock("if_then")
                val elseBlock = if (alternate != null) builder.createBlock("if_else") else -1
                val mergeBlock = builder.createBlock("if_merge")
                builder.branchIfTrue(condReg, thenBlock, if (elseBlock >= 0) elseBlock else mergeBlock)

                builder.switchToBlock(thenBlock)
                lowerStmt(stmt.consequent, ctx)
                if (!builder.blockHasTerminator()) {
                    builder.jump(mergeBlock)
                }

                if (elseBlock >= 0 && alternate != null) {
                    builder.switchToBlock(elseBlock)
                    lowerStmt(alternate, ctx)
                    if (!builder.blockHasTerminator()) {
                        builder.jump(mergeBlock)
                    }
                }
                builder.switchToBlock(mergeBlock)
            }
            is JsStmt.WhileStmt -> {
                val condBlock = builder.createBlock("while_cond")
                val bodyBlock = builder.createBlock("while_body")
                val exitBlock = builder.createBlock("while_exit")
                builder.jump(condBlock)

                builder.switchToBlock(condBlock)
                val condReg = lowerExpr(stmt.test, ctx, DynamoType.Bool)
                builder.branchIfTrue(condReg, bodyBlock, exitBlock)

                builder.switchToBlock(bodyBlock)
                ctx.loopStack.add(LoopTargets(breakBlock = exitBlock, continueBlock = condBlock))
                lowerStmt(stmt.body, ctx)
                ctx.loopStack.removeAt(ctx.loopStack.lastIndex)
                if (!builder.blockHasTerminator()) {
                    builder.jump(condBlock)
                }

                builder.switchToBlock(exitBlock)
            }
            is JsStmt.ForStmt -> {
                when (val init = stmt.init) {
                    is JsStmt.VariableDecl -> lowerStmt(init, ctx)
                    is JsExpr -> lowerExpr(init, ctx)
                    null -> Unit
                    else -> Unit
                }
                val condBlock = builder.createBlock("for_cond")
                val bodyBlock = builder.createBlock("for_body")
                val updateBlock = builder.createBlock("for_update")
                val exitBlock = builder.createBlock("for_exit")
                builder.jump(condBlock)

                builder.switchToBlock(condBlock)
                val test = stmt.test
                if (test != null) {
                    val condReg = lowerExpr(test, ctx, DynamoType.Bool)
                    builder.branchIfTrue(condReg, bodyBlock, exitBlock)
                } else {
                    builder.jump(bodyBlock)
                }

                builder.switchToBlock(bodyBlock)
                ctx.loopStack.add(LoopTargets(breakBlock = exitBlock, continueBlock = updateBlock))
                lowerStmt(stmt.body, ctx)
                ctx.loopStack.removeAt(ctx.loopStack.lastIndex)
                if (!builder.blockHasTerminator()) {
                    builder.jump(updateBlock)
                }

                builder.switchToBlock(updateBlock)
                val update = stmt.update
                if (update != null) {
                    lowerExpr(update, ctx)
                }
                builder.jump(condBlock)

                builder.switchToBlock(exitBlock)
            }
            is JsStmt.BreakStmt -> {
                val loop = ctx.loopStack.lastOrNull()
                if (loop == null) {
                    ctx.addError("TS_INVALID_BREAK", "'break' statement outside of loop")
                } else {
                    builder.jump(loop.breakBlock)
                }
            }
            is JsStmt.ContinueStmt -> {
                val loop = ctx.loopStack.lastOrNull()
                if (loop == null) {
                    ctx.addError("TS_INVALID_CONTINUE", "'continue' statement outside of loop")
                } else {
                    builder.jump(loop.continueBlock)
                }
            }
            else -> {
                ctx.diagnostics.add(
                    PluginCompilerDiagnostic(
                        severity = "error",
                        code = "TS_UNSUPPORTED_STMT",
                        message = "Unsupported TypeScript statement kind: ${stmt.kind}"
                    )
                )
            }
        }
    }

    private fun lowerExpr(
        expr: JsExpr,
        ctx: LoweringContext,
        hintType: DynamoType = DynamoType.Dynamic
    ): Int {
        val builder = ctx.builder
        return when (expr) {
            is JsExpr.NumberLiteral -> {
                val raw = expr.raw
                if (hintType == DynamoType.I32) {
                    val reg = builder.allocReg(DynamoType.I32)
                    builder.constI32(reg, raw.toInt())
                    reg
                } else if (hintType == DynamoType.I64) {
                    val reg = builder.allocReg(DynamoType.I64)
                    builder.constI64(reg, raw.toLong())
                    reg
                } else if (raw.contains('.') || raw.contains('e') || raw.contains('E') || hintType == DynamoType.F64 || hintType == DynamoType.F32) {
                    val reg = builder.allocReg(DynamoType.F64)
                    builder.constF64(reg, raw.toDouble())
                    reg
                } else {
                    val reg = builder.allocReg(DynamoType.I64)
                    builder.constI64(reg, raw.toLong())
                    reg
                }
            }
            is JsExpr.BooleanLiteral -> {
                val reg = builder.allocReg(DynamoType.Bool)
                builder.constBool(reg, expr.value)
                reg
            }
            is JsExpr.StringLiteral -> {
                val reg = builder.allocReg(DynamoType.Str)
                builder.constStr(reg, expr.value)
                reg
            }
            is JsExpr.Identifier -> {
                ctx.locals[expr.name] ?: run {
                    ctx.addError("TS_UNRESOLVED_IDENT", "Unresolved identifier '${expr.name}' in function '${builder.name}'")
                    emitDefaultValue(hintType.takeIf { it != DynamoType.Void } ?: DynamoType.I64, builder)
                }
            }
            is JsExpr.MemberExpr -> {
                val objName = (expr.obj as? JsExpr.Identifier)?.name
                val propName = (expr.property as? JsExpr.Identifier)?.name
                if (objName == "Math" && propName == "PI") {
                    val reg = builder.allocReg(DynamoType.F64)
                    builder.constF64(reg, kotlin.math.PI)
                    reg
                } else {
                    ctx.addError("TS_UNSUPPORTED_MEMBER", "Unsupported member expression '${objName}.${propName}'")
                    emitDefaultValue(hintType.takeIf { it != DynamoType.Void } ?: DynamoType.I64, builder)
                }
            }
            is JsExpr.AsExpr -> {
                val targetType = mapTypeAnnotation(expr.typeAnnotation)
                val innerReg = lowerExpr(expr.expression, ctx, targetType)
                coerceReg(innerReg, targetType, builder)
            }
            is JsExpr.SatisfiesExpr -> lowerExpr(expr.expression, ctx, mapTypeAnnotation(expr.typeAnnotation))
            is JsExpr.NonNullExpr -> lowerExpr(expr.expression, ctx, hintType)
            is JsExpr.ConditionalExpr -> {
                val condReg = lowerExpr(expr.test, ctx, DynamoType.Bool)
                val thenBlock = builder.createBlock("tern_then")
                val elseBlock = builder.createBlock("tern_else")
                val mergeBlock = builder.createBlock("tern_merge")
                val resultType = if (hintType != DynamoType.Dynamic && hintType != DynamoType.Void) hintType else DynamoType.F64
                val resultReg = builder.allocReg(resultType)
                builder.branchIfTrue(condReg, thenBlock, elseBlock)

                builder.switchToBlock(thenBlock)
                val thenVal = coerceReg(lowerExpr(expr.consequent, ctx, resultType), resultType, builder)
                builder.move(resultReg, thenVal)
                builder.jump(mergeBlock)

                builder.switchToBlock(elseBlock)
                val elseVal = coerceReg(lowerExpr(expr.alternate, ctx, resultType), resultType, builder)
                builder.move(resultReg, elseVal)
                builder.jump(mergeBlock)

                builder.switchToBlock(mergeBlock)
                resultReg
            }
            is JsExpr.LogicalExpr -> lowerShortCircuitLogical(expr.operator, expr.left, expr.right, ctx)
            is JsExpr.UnaryExpr -> {
                val argReg = lowerExpr(expr.argument, ctx, hintType)
                val type = builder.regType(argReg)
                val dst = builder.allocReg(type)
                when (expr.operator) {
                    "-" -> when (type) {
                        DynamoType.I32 -> builder.negI32(dst, argReg)
                        DynamoType.I64 -> builder.negI64(dst, argReg)
                        else -> builder.negF64(dst, argReg)
                    }
                    "+" -> builder.move(dst, argReg)
                    "~" -> {
                        val intType = if (type == DynamoType.I32) DynamoType.I32 else DynamoType.I64
                        val intArg = coerceReg(argReg, intType, builder)
                        val negOne = builder.allocReg(intType)
                        builder.setRegType(dst, intType)
                        if (intType == DynamoType.I32) {
                            builder.constI32(negOne, -1)
                            builder.xorI32(dst, intArg, negOne)
                        } else {
                            builder.constI64(negOne, -1L)
                            builder.xorI64(dst, intArg, negOne)
                        }
                    }
                    "!" -> {
                        val falseReg = builder.allocReg(DynamoType.Bool)
                        builder.constBool(falseReg, false)
                        builder.setRegType(dst, DynamoType.Bool)
                        builder.cmpI64(dst, argReg, falseReg, DynamoCmpPredicate.EQ)
                    }
                    else -> {
                        ctx.addError("TS_UNSUPPORTED_UNARY", "Unsupported unary operator '${expr.operator}'")
                        builder.move(dst, argReg)
                    }
                }
                dst
            }
            is JsExpr.UpdateExpr -> {
                val target = expr.argument as? JsExpr.Identifier
                    ?: throw IllegalArgumentException("Update expression target must be an identifier")
                val localReg = ctx.locals[target.name]
                    ?: throw IllegalArgumentException("Unresolved identifier '${target.name}'")
                val type = builder.regType(localReg)
                val oneReg = builder.allocReg(type)
                when (type) {
                    DynamoType.I32 -> builder.constI32(oneReg, 1)
                    DynamoType.F64, DynamoType.F32 -> builder.constF64(oneReg, 1.0)
                    else -> builder.constI64(oneReg, 1L)
                }
                val prevReg = if (!expr.prefix) {
                    val saved = builder.allocReg(type)
                    builder.move(saved, localReg)
                    saved
                } else {
                    localReg
                }
                val updated = builder.allocReg(type)
                when (expr.operator) {
                    "++" -> when (type) {
                        DynamoType.I32 -> builder.addI32(updated, localReg, oneReg)
                        DynamoType.F64, DynamoType.F32 -> builder.addF64(updated, localReg, oneReg)
                        else -> builder.addI64(updated, localReg, oneReg)
                    }
                    "--" -> when (type) {
                        DynamoType.I32 -> builder.subI32(updated, localReg, oneReg)
                        DynamoType.F64, DynamoType.F32 -> builder.subF64(updated, localReg, oneReg)
                        else -> builder.subI64(updated, localReg, oneReg)
                    }
                    else -> throw IllegalArgumentException("Unsupported update operator '${expr.operator}'")
                }
                builder.move(localReg, updated)
                if (expr.prefix) localReg else prevReg
            }
            is JsExpr.AssignmentExpr -> {
                val target = expr.left as? JsExpr.Identifier
                if (target == null) {
                    ctx.addError("TS_UNSUPPORTED_ASSIGN_TARGET", "Assignment target must be an identifier")
                    return emitDefaultValue(hintType.takeIf { it != DynamoType.Void } ?: DynamoType.I64, builder)
                }
                val localReg = ctx.locals[target.name]
                if (localReg == null) {
                    ctx.addError("TS_UNRESOLVED_IDENT", "Unresolved identifier '${target.name}'")
                    return emitDefaultValue(hintType.takeIf { it != DynamoType.Void } ?: DynamoType.I64, builder)
                }
                val targetType = builder.regType(localReg)
                val rhsReg = coerceReg(lowerExpr(expr.right, ctx, targetType), targetType, builder)
                if (expr.operator == "=") {
                    builder.move(localReg, rhsReg)
                } else {
                    val res = builder.allocReg(targetType)
                    when (expr.operator) {
                        "+=" -> emitAdd(res, localReg, rhsReg, targetType, builder)
                        "-=" -> emitSub(res, localReg, rhsReg, targetType, builder)
                        "*=" -> emitMul(res, localReg, rhsReg, targetType, builder)
                        "/=" -> emitDiv(res, localReg, rhsReg, targetType, builder)
                        "%=" -> emitRem(res, localReg, rhsReg, targetType, builder)
                        "&=" -> emitBitwise(res, localReg, rhsReg, "&", targetType, builder)
                        "|=" -> emitBitwise(res, localReg, rhsReg, "|", targetType, builder)
                        "^=" -> emitBitwise(res, localReg, rhsReg, "^", targetType, builder)
                        "<<=" -> emitBitwise(res, localReg, rhsReg, "<<", targetType, builder)
                        ">>=" -> emitBitwise(res, localReg, rhsReg, ">>", targetType, builder)
                        ">>>=" -> emitBitwise(res, localReg, rhsReg, ">>>", targetType, builder)
                        else -> {
                            ctx.addError("TS_UNSUPPORTED_ASSIGN_OP", "Unsupported assignment operator '${expr.operator}'")
                            builder.move(res, localReg)
                        }
                    }
                    builder.move(localReg, res)
                }
                localReg
            }
            is JsExpr.BinaryExpr -> {
                if (expr.operator == "&&" || expr.operator == "||") {
                    return lowerShortCircuitLogical(expr.operator, expr.left, expr.right, ctx)
                }
                val rawLhs = lowerExpr(expr.left, ctx, hintType)
                val rawRhs = lowerExpr(expr.right, ctx, builder.regType(rawLhs))
                val isBitwise = expr.operator in setOf("&", "|", "^", "<<", ">>", ">>>")
                val opType = if (isBitwise) {
                    val a = builder.regType(rawLhs)
                    val b = builder.regType(rawRhs)
                    if (a == DynamoType.I32 && b == DynamoType.I32) DynamoType.I32 else DynamoType.I64
                } else {
                    promoteNumericType(builder.regType(rawLhs), builder.regType(rawRhs))
                }
                val lhsReg = coerceReg(rawLhs, opType, builder)
                val rhsReg = coerceReg(rawRhs, opType, builder)
                val predicate = mapComparisonOperator(expr.operator)
                if (predicate != null) {
                    val dst = builder.allocReg(DynamoType.Bool)
                    when (opType) {
                        DynamoType.I32 -> builder.cmpI32(dst, lhsReg, rhsReg, predicate)
                        DynamoType.F64, DynamoType.F32 -> builder.cmpF64(dst, lhsReg, rhsReg, predicate)
                        else -> builder.cmpI64(dst, lhsReg, rhsReg, predicate)
                    }
                    dst
                } else {
                    val dst = builder.allocReg(opType)
                    when (expr.operator) {
                        "+" -> emitAdd(dst, lhsReg, rhsReg, opType, builder)
                        "-" -> emitSub(dst, lhsReg, rhsReg, opType, builder)
                        "*" -> emitMul(dst, lhsReg, rhsReg, opType, builder)
                        "/" -> emitDiv(dst, lhsReg, rhsReg, opType, builder)
                        "%" -> emitRem(dst, lhsReg, rhsReg, opType, builder)
                        "&", "|", "^", "<<", ">>", ">>>" -> emitBitwise(dst, lhsReg, rhsReg, expr.operator, opType, builder)
                        else -> {
                            ctx.addError("TS_UNSUPPORTED_BINARY_OP", "Unsupported binary operator '${expr.operator}'")
                            builder.move(dst, lhsReg)
                        }
                    }
                    dst
                }
            }
            is JsExpr.CallExpr -> lowerCall(expr, ctx, hintType)
            else -> {
                ctx.addError("TS_UNSUPPORTED_EXPR", "Unsupported TypeScript expression kind: ${expr.kind}")
                emitDefaultValue(hintType.takeIf { it != DynamoType.Void } ?: DynamoType.I64, builder)
            }
        }
    }

    private fun lowerCall(
        call: JsExpr.CallExpr,
        ctx: LoweringContext,
        hintType: DynamoType
    ): Int {
        val builder = ctx.builder
        val hostTarget = extractHostSyscallTarget(call.callee)
        if (hostTarget != null) {
            val argRegs = IntArray(call.arguments.size) { index ->
                lowerExpr(call.arguments[index], ctx)
            }
            ctx.discoveredCapabilities.add(hostTarget)
            val dst = builder.allocReg(hintType)
            builder.hostSyscall(
                dst = dst,
                target = hostTarget,
                argRegs = argRegs
            )
            return dst
        }

        val memberCallee = call.callee as? JsExpr.MemberExpr
        if (memberCallee != null) {
            val objName = (memberCallee.obj as? JsExpr.Identifier)?.name
            val methodName = (memberCallee.property as? JsExpr.Identifier)?.name
            if (objName == "arena" && methodName != null) {
                return lowerArenaCall(methodName, call.arguments, ctx)
            }
            if (objName == "Math" && methodName != null) {
                return lowerMathCall(methodName, call.arguments, ctx)
            }
            ctx.addError("TS_UNSUPPORTED_CALLEE", "Unsupported member call '${objName}.${methodName}'")
            return emitDefaultValue(hintType.takeIf { it != DynamoType.Void } ?: DynamoType.I64, builder)
        }

        val calleeIdent = call.callee as? JsExpr.Identifier
        if (calleeIdent == null) {
            ctx.addError("TS_UNSUPPORTED_CALLEE", "Unsupported callee expression kind: ${call.callee.kind}")
            return emitDefaultValue(hintType.takeIf { it != DynamoType.Void } ?: DynamoType.I64, builder)
        }

        if (calleeIdent.name == "i32" && call.arguments.size == 1) {
            return coerceReg(lowerExpr(call.arguments[0], ctx, DynamoType.I32), DynamoType.I32, builder)
        }
        if (calleeIdent.name == "i64" && call.arguments.size == 1) {
            return coerceReg(lowerExpr(call.arguments[0], ctx, DynamoType.I64), DynamoType.I64, builder)
        }
        if (calleeIdent.name == "f64" && call.arguments.size == 1) {
            return coerceReg(lowerExpr(call.arguments[0], ctx, DynamoType.F64), DynamoType.F64, builder)
        }

        val argRegs = IntArray(call.arguments.size) { index ->
            lowerExpr(call.arguments[index], ctx)
        }
        val dst = builder.allocReg(hintType)
        builder.callDirect(dst, calleeIdent.name, argRegs)
        return dst
    }

    private fun lowerArenaCall(
        method: String,
        args: List<JsExpr>,
        ctx: LoweringContext
    ): Int {
        val builder = ctx.builder
        return when (method) {
            "readU8" -> {
                val off = coerceReg(lowerExpr(args[0], ctx, DynamoType.I32), DynamoType.I32, builder)
                val dst = builder.allocReg(DynamoType.I32)
                builder.memLoadU8(dst, off)
                dst
            }
            "writeU8" -> {
                val off = coerceReg(lowerExpr(args[0], ctx, DynamoType.I32), DynamoType.I32, builder)
                val value = coerceReg(lowerExpr(args[1], ctx, DynamoType.I32), DynamoType.I32, builder)
                builder.memStoreU8(off, value)
                emitDefaultValue(DynamoType.I32, builder)
            }
            "readI32" -> {
                val off = coerceReg(lowerExpr(args[0], ctx, DynamoType.I32), DynamoType.I32, builder)
                val dst = builder.allocReg(DynamoType.I32)
                builder.memLoadI32(dst, off)
                dst
            }
            "writeI32" -> {
                val off = coerceReg(lowerExpr(args[0], ctx, DynamoType.I32), DynamoType.I32, builder)
                val value = coerceReg(lowerExpr(args[1], ctx, DynamoType.I32), DynamoType.I32, builder)
                builder.memStoreI32(off, value)
                emitDefaultValue(DynamoType.I32, builder)
            }
            "readF32" -> {
                val off = coerceReg(lowerExpr(args[0], ctx, DynamoType.I32), DynamoType.I32, builder)
                val dst = builder.allocReg(DynamoType.F64)
                builder.memLoadF32(dst, off)
                dst
            }
            "writeF32" -> {
                val off = coerceReg(lowerExpr(args[0], ctx, DynamoType.I32), DynamoType.I32, builder)
                val value = coerceReg(lowerExpr(args[1], ctx, DynamoType.F64), DynamoType.F64, builder)
                builder.memStoreF32(off, value)
                emitDefaultValue(DynamoType.I32, builder)
            }
            "readF64" -> {
                val off = coerceReg(lowerExpr(args[0], ctx, DynamoType.I32), DynamoType.I32, builder)
                val dst = builder.allocReg(DynamoType.F64)
                builder.memLoadF64(dst, off)
                dst
            }
            "writeF64" -> {
                val off = coerceReg(lowerExpr(args[0], ctx, DynamoType.I32), DynamoType.I32, builder)
                val value = coerceReg(lowerExpr(args[1], ctx, DynamoType.F64), DynamoType.F64, builder)
                builder.memStoreF64(off, value)
                emitDefaultValue(DynamoType.I32, builder)
            }
            "len" -> {
                val dst = builder.allocReg(DynamoType.I64)
                builder.memLen(dst)
                dst
            }
            "copy" -> {
                val dstOff = coerceReg(lowerExpr(args[0], ctx, DynamoType.I32), DynamoType.I32, builder)
                val srcOff = coerceReg(lowerExpr(args[1], ctx, DynamoType.I32), DynamoType.I32, builder)
                val len = coerceReg(lowerExpr(args[2], ctx, DynamoType.I32), DynamoType.I32, builder)
                builder.memCopy(dstOff, srcOff, len)
                emitDefaultValue(DynamoType.I32, builder)
            }
            "fill" -> {
                val dstOff = coerceReg(lowerExpr(args[0], ctx, DynamoType.I32), DynamoType.I32, builder)
                val value = coerceReg(lowerExpr(args[1], ctx, DynamoType.I32), DynamoType.I32, builder)
                val len = coerceReg(lowerExpr(args[2], ctx, DynamoType.I32), DynamoType.I32, builder)
                builder.memFill(dstOff, len, valueReg = value)
                emitDefaultValue(DynamoType.I32, builder)
            }
            else -> {
                ctx.addError("TS_UNSUPPORTED_ARENA_METHOD", "Unsupported arena method 'arena.$method'")
                emitDefaultValue(DynamoType.I32, builder)
            }
        }
    }

    private fun lowerMathCall(
        method: String,
        args: List<JsExpr>,
        ctx: LoweringContext
    ): Int {
        val builder = ctx.builder
        val dst = builder.allocReg(DynamoType.F64)
        fun f64Arg(index: Int): Int = coerceReg(lowerExpr(args[index], ctx, DynamoType.F64), DynamoType.F64, builder)
        when (method) {
            "abs" -> builder.absF64(dst, f64Arg(0))
            "min" -> builder.minF64(dst, f64Arg(0), f64Arg(1))
            "max" -> builder.maxF64(dst, f64Arg(0), f64Arg(1))
            "floor" -> builder.floorF64(dst, f64Arg(0))
            "ceil" -> builder.ceilF64(dst, f64Arg(0))
            "round" -> {
                val x = f64Arg(0)
                val half = builder.allocReg(DynamoType.F64)
                builder.constF64(half, 0.5)
                val shifted = builder.allocReg(DynamoType.F64)
                builder.addF64(shifted, x, half)
                builder.floorF64(dst, shifted)
            }
            "sqrt" -> builder.sqrtF64(dst, f64Arg(0))
            "sin" -> builder.sinF64(dst, f64Arg(0))
            "cos" -> builder.cosF64(dst, f64Arg(0))
            "tan" -> {
                val x = f64Arg(0)
                val s = builder.allocReg(DynamoType.F64)
                val c = builder.allocReg(DynamoType.F64)
                builder.sinF64(s, x)
                builder.cosF64(c, x)
                builder.divF64(dst, s, c)
            }
            "atan2" -> builder.atan2F64(dst, f64Arg(0), f64Arg(1))
            "pow" -> builder.powF64(dst, f64Arg(0), f64Arg(1))
            "exp" -> builder.expF64(dst, f64Arg(0))
            "log" -> builder.logF64(dst, f64Arg(0))
            else -> {
                ctx.addError("TS_UNSUPPORTED_MATH_METHOD", "Unsupported Math method 'Math.$method'")
                builder.constF64(dst, 0.0)
            }
        }
        return dst
    }

    private fun lowerShortCircuitLogical(
        operator: String,
        left: JsExpr,
        right: JsExpr,
        ctx: LoweringContext
    ): Int {
        val builder = ctx.builder
        val lhsReg = lowerExpr(left, ctx, DynamoType.Bool)
        val resultReg = builder.allocReg(DynamoType.Bool)
        val rhsBlock = builder.createBlock("logic_rhs")
        val shortBlock = builder.createBlock("logic_short")
        val mergeBlock = builder.createBlock("logic_merge")
        if (operator == "&&") {
            builder.branchIfTrue(lhsReg, rhsBlock, shortBlock)
        } else {
            builder.branchIfTrue(lhsReg, shortBlock, rhsBlock)
        }

        builder.switchToBlock(shortBlock)
        builder.move(resultReg, lhsReg)
        builder.jump(mergeBlock)

        builder.switchToBlock(rhsBlock)
        val rhsReg = lowerExpr(right, ctx, DynamoType.Bool)
        builder.move(resultReg, rhsReg)
        builder.jump(mergeBlock)

        builder.switchToBlock(mergeBlock)
        return resultReg
    }

    private fun coerceReg(srcReg: Int, targetType: DynamoType, builder: DynamoIrBuilder): Int {
        val srcType = builder.regType(srcReg)
        if (srcType == targetType || targetType == DynamoType.Dynamic || targetType == DynamoType.Void) {
            return srcReg
        }
        val dst = builder.allocReg(targetType)
        when {
            srcType == DynamoType.I32 && targetType == DynamoType.I64 -> builder.convI32ToI64(dst, srcReg)
            srcType == DynamoType.I64 && targetType == DynamoType.I32 -> builder.convI64ToI32(dst, srcReg)
            srcType == DynamoType.I32 && (targetType == DynamoType.F64 || targetType == DynamoType.F32) -> builder.convI32ToF64(dst, srcReg)
            srcType == DynamoType.I64 && (targetType == DynamoType.F64 || targetType == DynamoType.F32) -> builder.convI64ToF64(dst, srcReg)
            (srcType == DynamoType.F64 || srcType == DynamoType.F32) && targetType == DynamoType.I32 -> builder.convF64ToI32(dst, srcReg)
            (srcType == DynamoType.F64 || srcType == DynamoType.F32) && targetType == DynamoType.I64 -> builder.convF64ToI64(dst, srcReg)
            else -> builder.move(dst, srcReg)
        }
        return dst
    }

    private fun extractHostSyscallTarget(callee: JsExpr): String? {
        val outer = callee as? JsExpr.MemberExpr ?: return null
        val opName = (outer.property as? JsExpr.Identifier)?.name ?: return null
        val inner = outer.obj as? JsExpr.MemberExpr ?: return null
        val nsName = (inner.property as? JsExpr.Identifier)?.name ?: return null
        val root = (inner.obj as? JsExpr.Identifier)?.name ?: return null
        if (root != "host") return null
        return "cap::$nsName::$opName"
    }

    private fun emitAdd(dst: Int, lhs: Int, rhs: Int, type: DynamoType, builder: DynamoIrBuilder) {
        when (type) {
            DynamoType.I32 -> builder.addI32(dst, lhs, rhs)
            DynamoType.F64, DynamoType.F32 -> builder.addF64(dst, lhs, rhs)
            else -> builder.addI64(dst, lhs, rhs)
        }
    }

    private fun emitSub(dst: Int, lhs: Int, rhs: Int, type: DynamoType, builder: DynamoIrBuilder) {
        when (type) {
            DynamoType.I32 -> builder.subI32(dst, lhs, rhs)
            DynamoType.F64, DynamoType.F32 -> builder.subF64(dst, lhs, rhs)
            else -> builder.subI64(dst, lhs, rhs)
        }
    }

    private fun emitMul(dst: Int, lhs: Int, rhs: Int, type: DynamoType, builder: DynamoIrBuilder) {
        when (type) {
            DynamoType.I32 -> builder.mulI32(dst, lhs, rhs)
            DynamoType.F64, DynamoType.F32 -> builder.mulF64(dst, lhs, rhs)
            else -> builder.mulI64(dst, lhs, rhs)
        }
    }

    private fun emitDiv(dst: Int, lhs: Int, rhs: Int, type: DynamoType, builder: DynamoIrBuilder) {
        when (type) {
            DynamoType.I32 -> builder.divI32(dst, lhs, rhs)
            DynamoType.F64, DynamoType.F32 -> builder.divF64(dst, lhs, rhs)
            else -> builder.divI64(dst, lhs, rhs)
        }
    }

    private fun emitRem(dst: Int, lhs: Int, rhs: Int, type: DynamoType, builder: DynamoIrBuilder) {
        when (type) {
            DynamoType.I32 -> builder.remI32(dst, lhs, rhs)
            DynamoType.F64, DynamoType.F32 -> builder.remF64(dst, lhs, rhs)
            else -> builder.remI64(dst, lhs, rhs)
        }
    }

    private fun emitBitwise(dst: Int, lhs: Int, rhs: Int, op: String, type: DynamoType, builder: DynamoIrBuilder) {
        if (type == DynamoType.I32) {
            when (op) {
                "&" -> builder.andI32(dst, lhs, rhs)
                "|" -> builder.orI32(dst, lhs, rhs)
                "^" -> builder.xorI32(dst, lhs, rhs)
                "<<" -> builder.shlI32(dst, lhs, rhs)
                ">>" -> builder.shrI32(dst, lhs, rhs)
                ">>>" -> builder.ushrI32(dst, lhs, rhs)
            }
        } else {
            when (op) {
                "&" -> builder.andI64(dst, lhs, rhs)
                "|" -> builder.orI64(dst, lhs, rhs)
                "^" -> builder.xorI64(dst, lhs, rhs)
                "<<" -> builder.shlI64(dst, lhs, rhs)
                ">>" -> builder.shrI64(dst, lhs, rhs)
                ">>>" -> builder.ushrI64(dst, lhs, rhs)
            }
        }
    }

    private fun emitDefaultValue(type: DynamoType, builder: DynamoIrBuilder): Int {
        val reg = builder.allocReg(type)
        when (type) {
            DynamoType.I32 -> builder.constI32(reg, 0)
            DynamoType.I64 -> builder.constI64(reg, 0L)
            DynamoType.F64, DynamoType.F32 -> builder.constF64(reg, 0.0)
            DynamoType.Bool -> builder.constBool(reg, false)
            DynamoType.Str -> builder.constStr(reg, "")
            else -> builder.constI64(reg, 0L)
        }
        return reg
    }

    private fun mapComparisonOperator(op: String): DynamoCmpPredicate? = when (op) {
        "==", "===" -> DynamoCmpPredicate.EQ
        "!=", "!==" -> DynamoCmpPredicate.NE
        "<" -> DynamoCmpPredicate.LT
        "<=" -> DynamoCmpPredicate.LE
        ">" -> DynamoCmpPredicate.GT
        ">=" -> DynamoCmpPredicate.GE
        else -> null
    }

    private fun promoteNumericType(a: DynamoType, b: DynamoType): DynamoType {
        if (a == DynamoType.F64 || b == DynamoType.F64 || a == DynamoType.F32 || b == DynamoType.F32) {
            return DynamoType.F64
        }
        if (a == DynamoType.I64 || b == DynamoType.I64) {
            return DynamoType.I64
        }
        if (a == DynamoType.I32 || b == DynamoType.I32) {
            return DynamoType.I32
        }
        return DynamoType.I64
    }

    private fun mapTypeAnnotation(annotation: JsTypeAnnotation?): DynamoType {
        val raw = annotation?.raw?.trim()?.removePrefix(":")?.trim() ?: return DynamoType.Dynamic
        return when (raw) {
            "i32" -> DynamoType.I32
            "i64" -> DynamoType.I64
            "f32" -> DynamoType.F32
            "f64", "number" -> DynamoType.F64
            "boolean" -> DynamoType.Bool
            "string" -> DynamoType.Str
            "void" -> DynamoType.Void
            else -> DynamoType.Dynamic
        }
    }

    private fun extractBindingName(pattern: JsBindingPattern): String? =
        (pattern as? JsBindingPattern.Identifier)?.name

    private class LoopTargets(
        val breakBlock: Int,
        val continueBlock: Int
    )

    private class LoweringContext(
        val builder: DynamoIrBuilder,
        val diagnostics: MutableList<PluginCompilerDiagnostic>,
        val discoveredCapabilities: MutableSet<String>,
        val locals: MutableMap<String, Int> = HashMap(),
        val loopStack: MutableList<LoopTargets> = ArrayList()
    ) {
        fun addError(code: String, message: String) {
            diagnostics.add(
                PluginCompilerDiagnostic(
                    severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                    code = code,
                    message = message
                )
            )
        }
    }
}
