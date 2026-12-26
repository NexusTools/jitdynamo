package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoCfgStructurer
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoNumericKind
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPlatformNumbers
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry

/**
 * Emits compilable Java 11+ source files (`Map<String, String>` keyed by `pkg/ClassName.java`)
 * for all classes, interfaces, enums, nested namespaces, and top-level functions in a [DynamoModule],
 * defaulting to [DynamoOptimizationLevel.O3] optimization and structured control-flow reconstruction.
 */
class JavaSourceEmitter(
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList()
) {
    private val cfgStructurer = DynamoCfgStructurer()

    fun emitModule(module: DynamoModule): Map<String, String> {
        val optimized = if (optimizationLevel == DynamoOptimizationLevel.O0 && customPasses.isEmpty()) {
            module
        } else {
            DynamoOptimizationPipeline(
                level = optimizationLevel,
                intrinsicRegistry = intrinsicRegistry,
                customPasses = customPasses
            ).optimizeModule(module)
        }

        val out = LinkedHashMap<String, String>()
        val context = ModuleEmitContext(optimized)

        for (iface in optimized.interfaces) {
            val effectivePkg = iface.packageName.ifEmpty { optimized.packageName }
            val key = fileKey(effectivePkg, JavaIdentifierSanitizer.sanitizeTypeName(iface.name))
            out[key] = emitInterfaceFile(iface, effectivePkg)
        }

        for (en in optimized.enums) {
            val effectivePkg = en.packageName.ifEmpty { optimized.packageName }
            val key = fileKey(effectivePkg, JavaIdentifierSanitizer.sanitizeTypeName(en.name))
            out[key] = emitEnumFile(en, effectivePkg, context)
        }

        for (cls in optimized.classes) {
            val effectivePkg = cls.packageName.ifEmpty { optimized.packageName }
            val key = fileKey(effectivePkg, JavaIdentifierSanitizer.sanitizeTypeName(cls.name))
            out[key] = emitClassFile(cls, effectivePkg, context)
        }

        for (ns in optimized.namespaces) {
            val key = fileKey(optimized.packageName, JavaIdentifierSanitizer.sanitizeTypeName(ns.name))
            out[key] = emitNamespaceFile(ns, optimized.packageName, context)
        }

        if (optimized.functions.isNotEmpty() || optimized.topLevelInit != null || optimized.constants.isNotEmpty()) {
            val scriptClassName = context.scriptClassName
            val key = fileKey(optimized.packageName, scriptClassName)
            out[key] = emitScriptClass(optimized, scriptClassName, context)
        }

        return out
    }

    private fun emitInterfaceFile(iface: DynamoInterfaceDecl, packageName: String): String {
        val sb = StringBuilder()
        val sanitizedPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
        if (sanitizedPkg.isNotEmpty()) {
            sb.append("package ").append(sanitizedPkg).append(";\n\n")
        }
        emitInterfaceBody(sb, iface, isNested = false, indent = "")
        return sb.toString()
    }

    private fun emitInterfaceBody(
        sb: StringBuilder,
        iface: DynamoInterfaceDecl,
        isNested: Boolean,
        indent: String
    ) {
        emitDocComment(sb, iface.docComment, indent)
        emitAnnotations(sb, iface.annotations, indent)
        val ifaceName = JavaIdentifierSanitizer.sanitizeTypeName(iface.name)
        val vis = mapTypeVisibility(iface.visibility, isNested)
        sb.append(indent).append(vis).append("interface ").append(ifaceName)
        if (iface.typeParameters.isNotEmpty()) {
            sb.append("<").append(iface.typeParameters.joinToString(", ") { JavaIdentifierSanitizer.sanitizeTypeName(it) }).append(">")
        }
        if (iface.superInterfaces.isNotEmpty()) {
            val supers = iface.superInterfaces.joinToString(", ") { sanitizeTypeRef(it) }
            sb.append(" extends ").append(supers)
        }
        sb.append(" {\n")
        val memberIndent = "$indent    "

        for ((constName, constVal) in iface.constants) {
            val safeName = JavaIdentifierSanitizer.sanitizeIdentifier(constName)
            val inferredType = inferConstantType(constVal)
            sb.append(memberIndent)
                .append(JavaTypeMapper.mapVariableType(inferredType))
                .append(" ")
                .append(safeName)
                .append(" = ")
                .append(formatLiteral(constVal, inferredType))
                .append(";\n")
        }
        if (iface.constants.isNotEmpty() && iface.methods.isNotEmpty()) {
            sb.append("\n")
        }

        for (method in iface.methods) {
            val fn = method.function
            emitDocComment(sb, fn.docComment, memberIndent)
            emitAnnotations(sb, method.annotations + fn.annotations, memberIndent)
            val methodName = JavaIdentifierSanitizer.sanitizeIdentifier(method.name)
            val isAsync = fn.isAsync || DynamoModifier.ASYNC in method.modifiers
            val isGen = fn.isGenerator || DynamoModifier.GENERATOR in method.modifiers
            val retType = mapEffectiveReturnType(fn.returnType, isAsync, isGen)
            val params = formatParamList(fn.params)
            sb.append(memberIndent).append(retType).append(" ").append(methodName).append("(").append(params).append(");\n")
            emitDefaultValueInterfaceOverloads(sb, methodName, retType, fn.params, memberIndent)
        }

        sb.append(indent).append("}\n")
    }

    private fun emitEnumFile(
        en: DynamoEnumDecl,
        packageName: String,
        context: ModuleEmitContext
    ): String {
        val sb = StringBuilder()
        val sanitizedPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
        if (sanitizedPkg.isNotEmpty()) {
            sb.append("package ").append(sanitizedPkg).append(";\n\n")
        }
        emitEnumBody(sb, en, isNested = false, indent = "", context = context)
        return sb.toString()
    }

    private fun emitEnumBody(
        sb: StringBuilder,
        en: DynamoEnumDecl,
        isNested: Boolean,
        indent: String,
        context: ModuleEmitContext
    ) {
        emitDocComment(sb, en.docComment, indent)
        emitAnnotations(sb, en.annotations, indent)
        val enumName = JavaIdentifierSanitizer.sanitizeTypeName(en.name)
        val vis = mapTypeVisibility(en.visibility, isNested)
        sb.append(indent).append(vis).append("enum ").append(enumName)
        if (en.interfaces.isNotEmpty()) {
            val impls = en.interfaces.joinToString(", ") { sanitizeTypeRef(it) }
            sb.append(" implements ").append(impls)
        }
        sb.append(" {\n")
        val memberIndent = "$indent    "

        val backingType = en.backingType
        val hasBacking = backingType != null
        val backingJavaType = backingType?.let { JavaTypeMapper.mapVariableType(it) }

        if (en.entries.isEmpty()) {
            sb.append(memberIndent).append(";\n")
        } else {
            en.entries.forEachIndexed { index, entry ->
                val entryName = JavaIdentifierSanitizer.sanitizeIdentifier(entry.name)
                sb.append(memberIndent).append(entryName)
                if (backingType != null) {
                    val lit = formatLiteral(entry.backingValue, backingType)
                    sb.append("(").append(lit).append(")")
                }
                sb.append(if (index == en.entries.lastIndex) ";\n" else ",\n")
            }
        }

        if (backingType != null && backingJavaType != null) {
            sb.append("\n")
            sb.append(memberIndent).append("private final ").append(backingJavaType).append(" value;\n\n")
            sb.append(memberIndent).append(enumName).append("(").append(backingJavaType).append(" value) {\n")
            sb.append(memberIndent).append("    this.value = value;\n")
            sb.append(memberIndent).append("}\n\n")
            sb.append(memberIndent).append("public ").append(backingJavaType).append(" getValue() {\n")
            sb.append(memberIndent).append("    return this.value;\n")
            sb.append(memberIndent).append("}\n\n")

            val eqExpr = enumValueEqualsExpr("item.value", "value", backingType)
            sb.append(memberIndent).append("public static ").append(enumName).append(" from(").append(backingJavaType).append(" value) {\n")
            sb.append(memberIndent).append("    ").append(enumName).append(" found = tryFrom(value);\n")
            sb.append(memberIndent).append("    if (found == null) {\n")
            sb.append(memberIndent).append("        throw new IllegalArgumentException(\"Unknown ").append(enumName).append(" value: \" + value);\n")
            sb.append(memberIndent).append("    }\n")
            sb.append(memberIndent).append("    return found;\n")
            sb.append(memberIndent).append("}\n\n")

            sb.append(memberIndent).append("public static ").append(enumName).append(" tryFrom(").append(backingJavaType).append(" value) {\n")
            sb.append(memberIndent).append("    for (").append(enumName).append(" item : values()) {\n")
            sb.append(memberIndent).append("        if (").append(eqExpr).append(") {\n")
            sb.append(memberIndent).append("            return item;\n")
            sb.append(memberIndent).append("        }\n")
            sb.append(memberIndent).append("    }\n")
            sb.append(memberIndent).append("    return null;\n")
            sb.append(memberIndent).append("}\n")
        } else {
            sb.append("\n")
            sb.append(memberIndent).append("public static ").append(enumName).append(" from(String name) {\n")
            sb.append(memberIndent).append("    ").append(enumName).append(" found = tryFrom(name);\n")
            sb.append(memberIndent).append("    if (found == null) {\n")
            sb.append(memberIndent).append("        throw new IllegalArgumentException(\"Unknown ").append(enumName).append(" entry: \" + name);\n")
            sb.append(memberIndent).append("    }\n")
            sb.append(memberIndent).append("    return found;\n")
            sb.append(memberIndent).append("}\n\n")
            sb.append(memberIndent).append("public static ").append(enumName).append(" tryFrom(String name) {\n")
            sb.append(memberIndent).append("    if (name == null) return null;\n")
            sb.append(memberIndent).append("    for (").append(enumName).append(" item : values()) {\n")
            sb.append(memberIndent).append("        if (item.name().equals(name)) {\n")
            sb.append(memberIndent).append("            return item;\n")
            sb.append(memberIndent).append("        }\n")
            sb.append(memberIndent).append("    }\n")
            sb.append(memberIndent).append("    return null;\n")
            sb.append(memberIndent).append("}\n")
        }

        for ((constName, constVal) in en.constants) {
            val safeName = JavaIdentifierSanitizer.sanitizeIdentifier(constName)
            val inferredType = inferConstantType(constVal)
            sb.append("\n").append(memberIndent).append("public static final ")
                .append(JavaTypeMapper.mapVariableType(inferredType))
                .append(" ")
                .append(safeName)
                .append(" = ")
                .append(formatLiteral(constVal, inferredType))
                .append(";\n")
        }

        val allFns = en.methods.map { it.function } + en.staticMethods.map { it.function }
        val needsHooks = allFns.any { functionNeedsHooks(it, context, null) }
        if (needsHooks) {
            emitHooksInfrastructure(sb, instanceField = false, context = context, indent = memberIndent)
        }
        if (allFns.any { functionUsesMemoryOps(it) }) {
            emitJavaMemoryInfrastructure(sb, indent = memberIndent)
        }

        for (method in en.methods) {
            sb.append("\n")
            emitMethod(sb, method, ownerClass = null, isStatic = false, context = context, indent = memberIndent)
        }
        for (method in en.staticMethods) {
            sb.append("\n")
            emitMethod(sb, method, ownerClass = null, isStatic = true, context = context, indent = memberIndent)
        }
        for (fn in allFns) {
            emitNestedFunctions(sb, fn, ownerClass = null, context = context, indent = memberIndent)
        }

        sb.append(indent).append("}\n")
    }

    private fun emitClassFile(
        cls: DynamoClassDecl,
        packageName: String,
        context: ModuleEmitContext
    ): String {
        val sb = StringBuilder()
        val sanitizedPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
        if (sanitizedPkg.isNotEmpty()) {
            sb.append("package ").append(sanitizedPkg).append(";\n\n")
        }
        emitClassBody(sb, cls, isNested = false, indent = "", context = context)
        return sb.toString()
    }

    private fun emitClassBody(
        sb: StringBuilder,
        cls: DynamoClassDecl,
        isNested: Boolean,
        indent: String,
        context: ModuleEmitContext
    ) {
        emitDocComment(sb, cls.docComment, indent)
        emitAnnotations(sb, cls.annotations, indent)
        val className = JavaIdentifierSanitizer.sanitizeTypeName(cls.name)
        val vis = mapTypeVisibility(cls.visibility, isNested)
        sb.append(indent).append(vis)
        if (isNested) sb.append("static ")
        if (DynamoModifier.ABSTRACT in cls.modifiers) {
            sb.append("abstract ")
        } else if (DynamoModifier.FINAL in cls.modifiers && DynamoModifier.OPEN !in cls.modifiers) {
            sb.append("final ")
        }
        sb.append("class ").append(className)

        if (cls.typeParameters.isNotEmpty()) {
            val typeParams = cls.typeParameters.joinToString(", ") {
                JavaIdentifierSanitizer.sanitizeTypeName(it)
            }
            sb.append("<").append(typeParams).append(">")
        }

        cls.superClass?.takeIf { it.isNotBlank() }?.let { superCls ->
            sb.append(" extends ").append(sanitizeTypeRef(superCls))
        }

        if (cls.interfaces.isNotEmpty()) {
            val impls = cls.interfaces.joinToString(", ") { sanitizeTypeRef(it) }
            sb.append(" implements ").append(impls)
        }
        sb.append(" {\n")
        val memberIndent = "$indent    "

        val allFns = buildList {
            cls.constructors.forEach { add(it.function) }
            cls.methods.forEach { add(it.function) }
            cls.staticMethods.forEach { add(it.function) }
        }
        val needsHooks = allFns.any { functionNeedsHooks(it, context, cls) }
        if (needsHooks) {
            emitHooksInfrastructure(sb, instanceField = true, context = context, indent = memberIndent)
        }
        if (allFns.any { functionUsesMemoryOps(it) }) {
            emitJavaMemoryInfrastructure(sb, indent = memberIndent)
        }

        for ((constName, constVal) in cls.constants) {
            val safeName = JavaIdentifierSanitizer.sanitizeIdentifier(constName)
            val inferredType = inferConstantType(constVal)
            sb.append(memberIndent).append("public static final ")
                .append(JavaTypeMapper.mapVariableType(inferredType))
                .append(" ")
                .append(safeName)
                .append(" = ")
                .append(formatLiteral(constVal, inferredType))
                .append(";\n")
        }

        for (field in cls.staticFields) {
            emitField(sb, field, isStatic = true, ownerClass = cls, context = context, indent = memberIndent)
        }

        for (field in cls.fields) {
            emitField(sb, field, isStatic = false, ownerClass = cls, context = context, indent = memberIndent)
        }

        for (ctor in cls.constructors) {
            sb.append("\n")
            emitConstructor(sb, className, ctor, cls, context, memberIndent)
        }

        for (method in cls.methods) {
            sb.append("\n")
            emitMethod(sb, method, ownerClass = cls, isStatic = false, context = context, indent = memberIndent)
        }

        for (method in cls.staticMethods) {
            sb.append("\n")
            emitMethod(sb, method, ownerClass = cls, isStatic = true, context = context, indent = memberIndent)
        }

        for (fn in allFns) {
            emitNestedFunctions(sb, fn, ownerClass = cls, context = context, indent = memberIndent)
        }

        for (nestedCls in cls.nestedClasses) {
            sb.append("\n")
            emitClassBody(sb, nestedCls, isNested = true, indent = memberIndent, context = context)
        }

        sb.append(indent).append("}\n")
    }

    private fun emitNamespaceFile(
        ns: DynamoNamespaceDecl,
        packageName: String,
        context: ModuleEmitContext
    ): String {
        val sb = StringBuilder()
        val sanitizedPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
        if (sanitizedPkg.isNotEmpty()) {
            sb.append("package ").append(sanitizedPkg).append(";\n\n")
        }
        emitNamespaceBody(sb, ns, isNested = false, indent = "", context = context)
        return sb.toString()
    }

    private fun emitNamespaceBody(
        sb: StringBuilder,
        ns: DynamoNamespaceDecl,
        isNested: Boolean,
        indent: String,
        context: ModuleEmitContext
    ) {
        emitDocComment(sb, ns.docComment, indent)
        val nsName = JavaIdentifierSanitizer.sanitizeTypeName(ns.name)
        sb.append(indent).append("public ")
        if (isNested) sb.append("static ")
        sb.append("final class ").append(nsName).append(" {\n")
        val memberIndent = "$indent    "
        sb.append(memberIndent).append("private ").append(nsName).append("() {}\n")

        for ((constName, constVal) in ns.constants) {
            val safeName = JavaIdentifierSanitizer.sanitizeIdentifier(constName)
            val inferred = inferConstantType(constVal)
            sb.append("\n").append(memberIndent).append("public static final ")
                .append(JavaTypeMapper.mapVariableType(inferred))
                .append(" ").append(safeName).append(" = ")
                .append(formatLiteral(constVal, inferred)).append(";\n")
        }

        for (prop in ns.properties) {
            emitField(sb, prop, isStatic = true, ownerClass = null, context = context, indent = memberIndent)
        }

        val needsHooks = ns.functions.any { functionNeedsHooks(it, context, null) }
        if (needsHooks) {
            emitHooksInfrastructure(sb, instanceField = false, context = context, indent = memberIndent)
        }
        if (ns.functions.any { functionUsesMemoryOps(it) }) {
            emitJavaMemoryInfrastructure(sb, indent = memberIndent)
        }

        for (fn in ns.functions) {
            sb.append("\n")
            val fnName = JavaIdentifierSanitizer.sanitizeIdentifier(fn.name)
            emitTopLevelFunction(sb, fn, fnName, context, memberIndent)
        }

        for (fn in ns.functions) {
            emitNestedFunctions(sb, fn, ownerClass = null, context = context, indent = memberIndent)
        }

        for (iface in ns.interfaces) {
            sb.append("\n")
            emitInterfaceBody(sb, iface, isNested = true, indent = memberIndent)
        }
        for (en in ns.enums) {
            sb.append("\n")
            emitEnumBody(sb, en, isNested = true, indent = memberIndent, context = context)
        }
        for (cls in ns.classes) {
            sb.append("\n")
            emitClassBody(sb, cls, isNested = true, indent = memberIndent, context = context)
        }
        for (subNs in ns.namespaces) {
            sb.append("\n")
            emitNamespaceBody(sb, subNs, isNested = true, indent = memberIndent, context = context)
        }

        sb.append(indent).append("}\n")
    }

    private fun emitScriptClass(
        module: DynamoModule,
        scriptClassName: String,
        context: ModuleEmitContext
    ): String {
        val sb = StringBuilder()
        val sanitizedPkg = JavaIdentifierSanitizer.sanitizePackageName(module.packageName)
        if (sanitizedPkg.isNotEmpty()) {
            sb.append("package ").append(sanitizedPkg).append(";\n\n")
        }

        sb.append("public final class ").append(scriptClassName).append(" {\n")
        sb.append("    private ").append(scriptClassName).append("() {}\n")

        for ((constName, constVal) in module.constants) {
            val safeName = JavaIdentifierSanitizer.sanitizeIdentifier(constName)
            val inferredType = inferConstantType(constVal)
            sb.append("\n    public static final ")
                .append(JavaTypeMapper.mapVariableType(inferredType))
                .append(" ")
                .append(safeName)
                .append(" = ")
                .append(formatLiteral(constVal, inferredType))
                .append(";\n")
        }

        val allFns = buildList {
            module.topLevelInit?.let { add(it) }
            addAll(module.functions)
        }
        val needsHooks = allFns.any { functionNeedsHooks(it, context, null) }
        if (needsHooks) {
            emitHooksInfrastructure(sb, instanceField = false, context = context, indent = "    ")
        }
        if (allFns.any { functionUsesMemoryOps(it) }) {
            emitJavaMemoryInfrastructure(sb, indent = "    ")
        }

        module.topLevelInit?.let { initFn ->
            sb.append("\n")
            emitTopLevelFunction(sb, initFn, "topLevelInit", context, "    ")
        }

        for (fn in module.functions) {
            sb.append("\n")
            val fnName = JavaIdentifierSanitizer.sanitizeIdentifier(fn.name)
            emitTopLevelFunction(sb, fn, fnName, context, "    ")
        }

        for (fn in allFns) {
            emitNestedFunctions(sb, fn, ownerClass = null, context = context, indent = "    ")
        }

        sb.append("}\n")
        return sb.toString()
    }

    private fun emitField(
        sb: StringBuilder,
        field: DynamoFieldDecl,
        isStatic: Boolean,
        ownerClass: DynamoClassDecl?,
        context: ModuleEmitContext,
        indent: String
    ) {
        emitDocComment(sb, field.docComment, indent)
        emitAnnotations(sb, field.annotations, indent)
        val vis = mapMemberVisibility(field.visibility)
        val isStaticMod = isStatic || DynamoModifier.STATIC in field.modifiers
        val isReadonly = DynamoModifier.READONLY in field.modifiers || DynamoModifier.FINAL in field.modifiers
        val fieldType = JavaTypeMapper.mapVariableType(field.type)
        val fieldName = JavaIdentifierSanitizer.sanitizeIdentifier(field.name)

        sb.append(indent)
        if (vis.isNotEmpty()) sb.append(vis).append(" ")
        if (isStaticMod) sb.append("static ")
        if (isReadonly) sb.append("final ")
        sb.append(fieldType).append(" ").append(fieldName)
        if (field.hasExplicitInitializer || field.initialValue != null) {
            sb.append(" = ").append(formatLiteral(field.initialValue, field.type))
        }
        sb.append(";\n")

        val pascal = field.name.replaceFirstChar { it.uppercaseChar() }
        field.getterFunctionId?.let { gid ->
            val getterFn = context.findFunctionById(gid)
            if (getterFn != null) {
                val gName = JavaIdentifierSanitizer.sanitizeIdentifier("get$pascal")
                val gRet = JavaTypeMapper.mapType(field.type)
                sb.append("\n").append(indent)
                if (vis.isNotEmpty()) sb.append(vis).append(" ")
                if (isStaticMod) sb.append("static ")
                sb.append(gRet).append(" ").append(gName).append("() {\n")
                lowerFunctionBody(
                    sb = sb,
                    fn = getterFn,
                    ownerClass = ownerClass,
                    isStatic = isStaticMod,
                    isConstructor = false,
                    hasCaptures = getterFn.captureNames.isNotEmpty(),
                    forceReturnTypeOverride = field.type,
                    context = context,
                    indent = "$indent    "
                )
                sb.append(indent).append("}\n")
            }
        }
        field.setterFunctionId?.let { sid ->
            val setterFn = context.findFunctionById(sid)
            if (setterFn != null && !isReadonly) {
                val sName = JavaIdentifierSanitizer.sanitizeIdentifier("set$pascal")
                val paramName = setterFn.params.firstOrNull()?.name?.let { JavaIdentifierSanitizer.sanitizeIdentifier(it) } ?: "value"
                sb.append("\n").append(indent)
                if (vis.isNotEmpty()) sb.append(vis).append(" ")
                if (isStaticMod) sb.append("static ")
                sb.append("void ").append(sName).append("(").append(fieldType).append(" ").append(paramName).append(") {\n")
                lowerFunctionBody(
                    sb = sb,
                    fn = setterFn,
                    ownerClass = ownerClass,
                    isStatic = isStaticMod,
                    isConstructor = false,
                    hasCaptures = setterFn.captureNames.isNotEmpty(),
                    forceReturnTypeOverride = DynamoType.Void,
                    context = context,
                    indent = "$indent    "
                )
                sb.append(indent).append("}\n")
            }
        }
    }

    private fun emitConstructor(
        sb: StringBuilder,
        className: String,
        ctor: DynamoConstructorDecl,
        cls: DynamoClassDecl,
        context: ModuleEmitContext,
        indent: String
    ) {
        val fn = ctor.function
        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, ctor.annotations + fn.annotations, indent)
        val vis = mapMemberVisibility(ctor.visibility)
        val params = formatParamList(fn.params)
        sb.append(indent)
        if (vis.isNotEmpty()) sb.append(vis).append(" ")
        sb.append(className).append("(").append(params).append(") {\n")
        if (!cls.superClass.isNullOrBlank() && ctor.superArgCount > 0) {
            val superArgs = fn.params.take(ctor.superArgCount).mapIndexed { idx, p ->
                JavaIdentifierSanitizer.sanitizeIdentifier(p.name.ifEmpty { "p$idx" })
            }.joinToString(", ")
            sb.append(indent).append("    super(").append(superArgs).append(");\n")
        }
        lowerFunctionBody(
            sb = sb,
            fn = fn,
            ownerClass = cls,
            isStatic = false,
            isConstructor = true,
            hasCaptures = fn.captureNames.isNotEmpty(),
            context = context,
            indent = "$indent    "
        )
        sb.append(indent).append("}\n")

        // Emit delegating constructor overloads for trailing default-value parameters
        val firstDef = firstTrailingDefaultIndex(fn.params)
        if (firstDef in 0 until fn.params.size) {
            for (arity in (fn.params.size - 1) downTo firstDef) {
                val subParams = formatParamList(fn.params.take(arity), allowVararg = false)
                val callArgs = formatDefaultForwardArgs(fn.params, arity)
                sb.append("\n").append(indent)
                if (vis.isNotEmpty()) sb.append(vis).append(" ")
                sb.append(className).append("(").append(subParams).append(") {\n")
                sb.append(indent).append("    this(").append(callArgs).append(");\n")
                sb.append(indent).append("}\n")
            }
        }
    }

    private fun emitMethod(
        sb: StringBuilder,
        method: DynamoMethodDecl,
        ownerClass: DynamoClassDecl?,
        isStatic: Boolean,
        context: ModuleEmitContext,
        indent: String
    ) {
        val fn = method.function
        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, method.annotations + fn.annotations, indent)
        val effectiveStatic = isStatic || DynamoModifier.STATIC in method.modifiers
        val isAbstract = DynamoModifier.ABSTRACT in method.modifiers
        val isExtern = DynamoModifier.EXTERN in method.modifiers
        val isFinal = DynamoModifier.FINAL in method.modifiers
        val isOverride = DynamoModifier.OVERRIDE in method.modifiers
        val isAsync = fn.isAsync || DynamoModifier.ASYNC in method.modifiers
        val isGen = fn.isGenerator || DynamoModifier.GENERATOR in method.modifiers

        if (isOverride) {
            sb.append(indent).append("@Override\n")
        }
        val vis = mapMemberVisibility(method.visibility)
        val methodName = JavaIdentifierSanitizer.sanitizeIdentifier(method.name)
        val retType = mapEffectiveReturnType(fn.returnType, isAsync, isGen)
        val params = formatParamList(fn.params)

        sb.append(indent)
        if (vis.isNotEmpty()) sb.append(vis).append(" ")
        if (effectiveStatic) sb.append("static ")
        if (isAbstract) sb.append("abstract ")
        if (isExtern && !isAbstract) sb.append("native ")
        if (isFinal && !effectiveStatic && !isAbstract) sb.append("final ")
        if (fn.typeParameters.isNotEmpty()) {
            sb.append("<").append(fn.typeParameters.joinToString(", ") { JavaIdentifierSanitizer.sanitizeTypeName(it) }).append("> ")
        }
        sb.append(retType).append(" ").append(methodName).append("(").append(params).append(")")

        if (isAbstract || isExtern) {
            sb.append(";\n")
            if (!isExtern) {
                emitDefaultValueOverloads(sb, vis, effectiveStatic, isFinal, methodName, retType, fn.params, indent)
            }
            return
        }

        sb.append(" {\n")
        emitWrappedFunctionBody(
            sb = sb,
            fn = fn,
            ownerClass = ownerClass,
            isStatic = effectiveStatic,
            isConstructor = false,
            isAsync = isAsync,
            isGenerator = isGen,
            context = context,
            indent = "$indent    "
        )
        sb.append(indent).append("}\n")

        emitDefaultValueOverloads(sb, vis, effectiveStatic, isFinal, methodName, retType, fn.params, indent)
    }

    private fun emitTopLevelFunction(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        methodName: String,
        context: ModuleEmitContext,
        indent: String
    ) {
        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, fn.annotations, indent)
        val isAsync = fn.isAsync
        val isGen = fn.isGenerator
        val retType = mapEffectiveReturnType(fn.returnType, isAsync, isGen)
        val params = formatParamList(fn.params)
        val vis = if (fn.visibility == DynamoVisibility.PRIVATE) "private" else if (fn.visibility == DynamoVisibility.INTERNAL) "" else "public"
        sb.append(indent)
        if (vis.isNotEmpty()) sb.append(vis).append(" ")
        sb.append("static ")
        if (fn.typeParameters.isNotEmpty()) {
            sb.append("<").append(fn.typeParameters.joinToString(", ") { JavaIdentifierSanitizer.sanitizeTypeName(it) }).append("> ")
        }
        sb.append(retType).append(" ").append(methodName)
            .append("(").append(params).append(") {\n")
        emitWrappedFunctionBody(
            sb = sb,
            fn = fn,
            ownerClass = null,
            isStatic = true,
            isConstructor = false,
            isAsync = isAsync,
            isGenerator = isGen,
            context = context,
            indent = "$indent    "
        )
        sb.append(indent).append("}\n")

        emitDefaultValueOverloads(sb, vis, isStatic = true, isFinal = false, methodName = methodName, retType = retType, params = fn.params, indent = indent)
    }

    private fun emitWrappedFunctionBody(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        ownerClass: DynamoClassDecl?,
        isStatic: Boolean,
        isConstructor: Boolean,
        isAsync: Boolean,
        isGenerator: Boolean,
        context: ModuleEmitContext,
        indent: String
    ) {
        if (isGenerator) {
            emitGeneratorFunctionBody(sb, fn, ownerClass, isStatic, context, indent)
            return
        }
        if (isAsync) {
            val boxedRet = if (fn.returnType == DynamoType.Void) DynamoType.Void else fn.returnType
            sb.append(indent).append("return java.util.concurrent.CompletableFuture.supplyAsync(() -> {\n")
            lowerFunctionBody(
                sb = sb,
                fn = fn,
                ownerClass = ownerClass,
                isStatic = isStatic,
                isConstructor = false,
                hasCaptures = fn.captureNames.isNotEmpty(),
                forceNullForVoidReturn = true,
                forceBoxedAsyncReturn = true,
                forceReturnTypeOverride = boxedRet,
                context = context,
                indent = "$indent    "
            )
            sb.append(indent).append("});\n")
            return
        }
        lowerFunctionBody(
            sb = sb,
            fn = fn,
            ownerClass = ownerClass,
            isStatic = isStatic,
            isConstructor = isConstructor,
            hasCaptures = fn.captureNames.isNotEmpty(),
            context = context,
            indent = indent
        )
    }

    private fun emitNestedFunctions(
        sb: StringBuilder,
        parent: DynamoFunctionDecl,
        ownerClass: DynamoClassDecl?,
        context: ModuleEmitContext,
        indent: String
    ) {
        for (nested in parent.nestedFunctions) {
            val helperName = "__dynamoNested_${JavaIdentifierSanitizer.sanitizeIdentifier(nested.id)}"
            sb.append("\n").append(indent).append("private static Object ").append(helperName)
                .append("(Object[] __captures, Object[] __args) {\n")
            lowerFunctionBody(
                sb = sb,
                fn = nested,
                ownerClass = ownerClass,
                isStatic = true,
                isConstructor = false,
                hasCaptures = true,
                paramsFromArgsArray = true,
                forceBoxedReturn = true,
                context = context,
                indent = "$indent    "
            )
            sb.append(indent).append("}\n")
            emitNestedFunctions(sb, nested, ownerClass, context, indent)
        }
    }

    private fun emitHooksInfrastructure(
        sb: StringBuilder,
        instanceField: Boolean,
        context: ModuleEmitContext,
        indent: String
    ) {
        if (instanceField) {
            sb.append(indent).append("private volatile com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __dynamoHooks;\n")
            sb.append(indent).append("private static volatile com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __staticDynamoHooks;\n\n")
            sb.append(indent).append("public void setDynamoHooks(com.nexustools.jitdynamo.spi.DynamoRuntimeHooks hooks) {\n")
            sb.append(indent).append("    this.__dynamoHooks = hooks;\n")
            sb.append(indent).append("}\n\n")
            sb.append(indent).append("public static void setStaticDynamoHooks(com.nexustools.jitdynamo.spi.DynamoRuntimeHooks hooks) {\n")
            sb.append(indent).append("    __staticDynamoHooks = hooks;\n")
            sb.append(indent).append("}\n\n")
            sb.append(indent).append("protected com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __resolveDynamoHooks() {\n")
            sb.append(indent).append("    com.nexustools.jitdynamo.spi.DynamoRuntimeHooks h = this.__dynamoHooks;\n")
            sb.append(indent).append("    return h != null ? h : __resolveStaticDynamoHooks();\n")
            sb.append(indent).append("}\n\n")
            sb.append(indent).append("protected static com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __resolveStaticDynamoHooks() {\n")
            sb.append(indent).append("    com.nexustools.jitdynamo.spi.DynamoRuntimeHooks h = __staticDynamoHooks;\n")
            sb.append(indent).append("    return h != null ? h : __defaultDynamoHooks();\n")
            sb.append(indent).append("}\n\n")
        } else {
            sb.append("\n").append(indent).append("private static volatile com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __staticDynamoHooks;\n\n")
            sb.append(indent).append("public static void setDynamoHooks(com.nexustools.jitdynamo.spi.DynamoRuntimeHooks hooks) {\n")
            sb.append(indent).append("    __staticDynamoHooks = hooks;\n")
            sb.append(indent).append("}\n\n")
            sb.append(indent).append("private static com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __resolveDynamoHooks() {\n")
            sb.append(indent).append("    com.nexustools.jitdynamo.spi.DynamoRuntimeHooks h = __staticDynamoHooks;\n")
            sb.append(indent).append("    return h != null ? h : __defaultDynamoHooks();\n")
            sb.append(indent).append("}\n\n")
        }

        sb.append(indent).append("private static final com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __DEFAULT_DYNAMO_HOOKS = ")
            .append(context.defaultHooksExpr).append(";\n\n")
        sb.append(indent).append("private static com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __defaultDynamoHooks() {\n")
        sb.append(indent).append("    return __DEFAULT_DYNAMO_HOOKS;\n")
        sb.append(indent).append("}\n")
    }

    private fun functionUsesMemoryOps(fn: DynamoFunctionDecl): Boolean {
        for (block in fn.blocks) {
            for (instr in block.instructions) {
                when (instr.opcode) {
                    DynamoOpcode.MEM_LOAD_F64,
                    DynamoOpcode.MEM_STORE_F64,
                    DynamoOpcode.MEM_LOAD_I32,
                    DynamoOpcode.MEM_STORE_I32,
                    DynamoOpcode.MEM_LOAD_I64,
                    DynamoOpcode.MEM_STORE_I64,
                    DynamoOpcode.MEM_LOAD_U8,
                    DynamoOpcode.MEM_STORE_U8,
                    DynamoOpcode.MEM_COPY,
                    DynamoOpcode.MEM_FILL,
                    DynamoOpcode.MEM_LEN -> return true
                    DynamoOpcode.HOST_SYSCALL -> if (instr.immBool) return true
                    else -> Unit
                }
            }
        }
        return fn.nestedFunctions.any { functionUsesMemoryOps(it) }
    }

    private fun emitJavaMemoryInfrastructure(sb: StringBuilder, indent: String) {
        sb.append("\n").append(indent).append("private static volatile com.nexustools.jitdynamo.spi.DynamoLinearArena __activeDynamoArena;\n\n")
        sb.append(indent).append("public static void setDynamoArena(com.nexustools.jitdynamo.spi.DynamoLinearArena arena) {\n")
        sb.append(indent).append("    __activeDynamoArena = arena;\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static com.nexustools.jitdynamo.spi.DynamoLinearArena __requireDynamoArena() {\n")
        sb.append(indent).append("    com.nexustools.jitdynamo.spi.DynamoLinearArena a = __activeDynamoArena;\n")
        sb.append(indent).append("    if (a == null) throw new IllegalStateException(\"Memory operation requires active DynamoLinearArena\");\n")
        sb.append(indent).append("    return a;\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static int __dynamoArenaOff(long baseOff, long idxOrOff, long immLong) {\n")
        sb.append(indent).append("    int scale = com.nexustools.jitdynamo.ir.DynamoMemoryFlags.INSTANCE.byteScale(immLong);\n")
        sb.append(indent).append("    long eff = (scale > 0) ? (long) scale : 1L;\n")
        sb.append(indent).append("    return (int) (baseOff + idxOrOff * eff);\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static int __dynamoArrayIdx(long baseOff, long idxOrOff, long immLong, int elemBytes) {\n")
        sb.append(indent).append("    int scale = com.nexustools.jitdynamo.ir.DynamoMemoryFlags.INSTANCE.byteScale(immLong);\n")
        sb.append(indent).append("    if (scale == 0 || scale == elemBytes) return (int) (baseOff / elemBytes + idxOrOff);\n")
        sb.append(indent).append("    if (scale == 1) return (int) ((baseOff + idxOrOff) / elemBytes);\n")
        sb.append(indent).append("    return (int) ((baseOff + idxOrOff * scale) / elemBytes);\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static int __dynamoReadI32Bytes(byte[] b, int o) {\n")
        sb.append(indent).append("    return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static void __dynamoWriteI32Bytes(byte[] b, int o, int v) {\n")
        sb.append(indent).append("    b[o] = (byte) (v & 0xFF); b[o + 1] = (byte) ((v >>> 8) & 0xFF); b[o + 2] = (byte) ((v >>> 16) & 0xFF); b[o + 3] = (byte) ((v >>> 24) & 0xFF);\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static long __dynamoReadI64Bytes(byte[] b, int o) {\n")
        sb.append(indent).append("    return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8) | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24) | ((b[o + 4] & 0xFFL) << 32) | ((b[o + 5] & 0xFFL) << 40) | ((b[o + 6] & 0xFFL) << 48) | ((b[o + 7] & 0xFFL) << 56);\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static void __dynamoWriteI64Bytes(byte[] b, int o, long v) {\n")
        sb.append(indent).append("    for (int i = 0; i < 8; i++) b[o + i] = (byte) ((v >>> (i * 8)) & 0xFFL);\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static Object __dynamoResolveTarget(Object obj) {\n")
        sb.append(indent).append("    if (obj == null || obj instanceof Number) return __requireDynamoArena();\n")
        sb.append(indent).append("    return obj;\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static long __dynamoResolveBase(Object obj) {\n")
        sb.append(indent).append("    return (obj instanceof Number) ? ((Number) obj).longValue() : 0L;\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static double __dynamoMemLoadF64(Object obj, long idxOrOff, long immLong) {\n")
        sb.append(indent).append("    Object t = __dynamoResolveTarget(obj);\n")
        sb.append(indent).append("    long base = __dynamoResolveBase(obj);\n")
        sb.append(indent).append("    if (t instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) return ((com.nexustools.jitdynamo.spi.DynamoLinearArena) t).readF64(__dynamoArenaOff(base, idxOrOff, immLong));\n")
        sb.append(indent).append("    if (t instanceof double[]) return ((double[]) t)[__dynamoArrayIdx(base, idxOrOff, immLong, 8)];\n")
        sb.append(indent).append("    if (t instanceof byte[]) return Double.longBitsToDouble(__dynamoReadI64Bytes((byte[]) t, __dynamoArenaOff(base, idxOrOff, immLong)));\n")
        sb.append(indent).append("    throw new IllegalStateException(\"MEM_LOAD_F64 unsupported target\");\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static void __dynamoMemStoreF64(Object obj, long idxOrOff, long immLong, double value) {\n")
        sb.append(indent).append("    Object t = __dynamoResolveTarget(obj);\n")
        sb.append(indent).append("    long base = __dynamoResolveBase(obj);\n")
        sb.append(indent).append("    if (t instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) { ((com.nexustools.jitdynamo.spi.DynamoLinearArena) t).writeF64(__dynamoArenaOff(base, idxOrOff, immLong), value); return; }\n")
        sb.append(indent).append("    if (t instanceof double[]) { ((double[]) t)[__dynamoArrayIdx(base, idxOrOff, immLong, 8)] = value; return; }\n")
        sb.append(indent).append("    if (t instanceof byte[]) { __dynamoWriteI64Bytes((byte[]) t, __dynamoArenaOff(base, idxOrOff, immLong), Double.doubleToRawLongBits(value)); return; }\n")
        sb.append(indent).append("    throw new IllegalStateException(\"MEM_STORE_F64 unsupported target\");\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static int __dynamoMemLoadI32(Object obj, long idxOrOff, long immLong) {\n")
        sb.append(indent).append("    Object t = __dynamoResolveTarget(obj);\n")
        sb.append(indent).append("    long base = __dynamoResolveBase(obj);\n")
        sb.append(indent).append("    if (t instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) return ((com.nexustools.jitdynamo.spi.DynamoLinearArena) t).readI32(__dynamoArenaOff(base, idxOrOff, immLong));\n")
        sb.append(indent).append("    if (t instanceof int[]) return ((int[]) t)[__dynamoArrayIdx(base, idxOrOff, immLong, 4)];\n")
        sb.append(indent).append("    if (t instanceof byte[]) return __dynamoReadI32Bytes((byte[]) t, __dynamoArenaOff(base, idxOrOff, immLong));\n")
        sb.append(indent).append("    throw new IllegalStateException(\"MEM_LOAD_I32 unsupported target\");\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static void __dynamoMemStoreI32(Object obj, long idxOrOff, long immLong, int value) {\n")
        sb.append(indent).append("    Object t = __dynamoResolveTarget(obj);\n")
        sb.append(indent).append("    long base = __dynamoResolveBase(obj);\n")
        sb.append(indent).append("    if (t instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) { ((com.nexustools.jitdynamo.spi.DynamoLinearArena) t).writeI32(__dynamoArenaOff(base, idxOrOff, immLong), value); return; }\n")
        sb.append(indent).append("    if (t instanceof int[]) { ((int[]) t)[__dynamoArrayIdx(base, idxOrOff, immLong, 4)] = value; return; }\n")
        sb.append(indent).append("    if (t instanceof byte[]) { __dynamoWriteI32Bytes((byte[]) t, __dynamoArenaOff(base, idxOrOff, immLong), value); return; }\n")
        sb.append(indent).append("    throw new IllegalStateException(\"MEM_STORE_I32 unsupported target\");\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static long __dynamoMemLoadI64(Object obj, long idxOrOff, long immLong) {\n")
        sb.append(indent).append("    Object t = __dynamoResolveTarget(obj);\n")
        sb.append(indent).append("    long base = __dynamoResolveBase(obj);\n")
        sb.append(indent).append("    if (t instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) return ((com.nexustools.jitdynamo.spi.DynamoLinearArena) t).readI64(__dynamoArenaOff(base, idxOrOff, immLong));\n")
        sb.append(indent).append("    if (t instanceof long[]) return ((long[]) t)[__dynamoArrayIdx(base, idxOrOff, immLong, 8)];\n")
        sb.append(indent).append("    if (t instanceof byte[]) return __dynamoReadI64Bytes((byte[]) t, __dynamoArenaOff(base, idxOrOff, immLong));\n")
        sb.append(indent).append("    throw new IllegalStateException(\"MEM_LOAD_I64 unsupported target\");\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static void __dynamoMemStoreI64(Object obj, long idxOrOff, long immLong, long value) {\n")
        sb.append(indent).append("    Object t = __dynamoResolveTarget(obj);\n")
        sb.append(indent).append("    long base = __dynamoResolveBase(obj);\n")
        sb.append(indent).append("    if (t instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) { ((com.nexustools.jitdynamo.spi.DynamoLinearArena) t).writeI64(__dynamoArenaOff(base, idxOrOff, immLong), value); return; }\n")
        sb.append(indent).append("    if (t instanceof long[]) { ((long[]) t)[__dynamoArrayIdx(base, idxOrOff, immLong, 8)] = value; return; }\n")
        sb.append(indent).append("    if (t instanceof byte[]) { __dynamoWriteI64Bytes((byte[]) t, __dynamoArenaOff(base, idxOrOff, immLong), value); return; }\n")
        sb.append(indent).append("    throw new IllegalStateException(\"MEM_STORE_I64 unsupported target\");\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static int __dynamoMemLoadU8(Object obj, long idxOrOff, long immLong) {\n")
        sb.append(indent).append("    Object t = __dynamoResolveTarget(obj);\n")
        sb.append(indent).append("    int off = __dynamoArenaOff(__dynamoResolveBase(obj), idxOrOff, immLong);\n")
        sb.append(indent).append("    if (t instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) return ((com.nexustools.jitdynamo.spi.DynamoLinearArena) t).readU8(off);\n")
        sb.append(indent).append("    if (t instanceof byte[]) return ((byte[]) t)[off] & 0xFF;\n")
        sb.append(indent).append("    throw new IllegalStateException(\"MEM_LOAD_U8 unsupported target\");\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static void __dynamoMemStoreU8(Object obj, long idxOrOff, long immLong, int value) {\n")
        sb.append(indent).append("    Object t = __dynamoResolveTarget(obj);\n")
        sb.append(indent).append("    int off = __dynamoArenaOff(__dynamoResolveBase(obj), idxOrOff, immLong);\n")
        sb.append(indent).append("    if (t instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) { ((com.nexustools.jitdynamo.spi.DynamoLinearArena) t).writeU8(off, value); return; }\n")
        sb.append(indent).append("    if (t instanceof byte[]) { ((byte[]) t)[off] = (byte) (value & 0xFF); return; }\n")
        sb.append(indent).append("    throw new IllegalStateException(\"MEM_STORE_U8 unsupported target\");\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static void __dynamoMemCopy(Object dstObj, long dstOffIn, Object srcObj, long srcOffIn, long length) {\n")
        sb.append(indent).append("    int len = (int) length;\n")
        sb.append(indent).append("    Object dt = __dynamoResolveTarget(dstObj);\n")
        sb.append(indent).append("    Object st = __dynamoResolveTarget(srcObj);\n")
        sb.append(indent).append("    int dstOff = (int) (__dynamoResolveBase(dstObj) + dstOffIn);\n")
        sb.append(indent).append("    int srcOff = (int) (__dynamoResolveBase(srcObj) + srcOffIn);\n")
        sb.append(indent).append("    if (dt instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena && st == dt) { ((com.nexustools.jitdynamo.spi.DynamoLinearArena) dt).copyRange(dstOff, srcOff, len); return; }\n")
        sb.append(indent).append("    if (dt instanceof byte[] && st instanceof byte[]) { System.arraycopy(st, srcOff, dt, dstOff, len); return; }\n")
        sb.append(indent).append("    if (dt instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena && st instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) {\n")
        sb.append(indent).append("        com.nexustools.jitdynamo.spi.DynamoLinearArena d = (com.nexustools.jitdynamo.spi.DynamoLinearArena) dt;\n")
        sb.append(indent).append("        com.nexustools.jitdynamo.spi.DynamoLinearArena s = (com.nexustools.jitdynamo.spi.DynamoLinearArena) st;\n")
        sb.append(indent).append("        for (int i = 0; i < len; i++) d.writeU8(dstOff + i, s.readU8(srcOff + i));\n")
        sb.append(indent).append("        return;\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("    if (dt instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena && st instanceof byte[]) {\n")
        sb.append(indent).append("        com.nexustools.jitdynamo.spi.DynamoLinearArena d = (com.nexustools.jitdynamo.spi.DynamoLinearArena) dt;\n")
        sb.append(indent).append("        byte[] s = (byte[]) st;\n")
        sb.append(indent).append("        for (int i = 0; i < len; i++) d.writeU8(dstOff + i, s[srcOff + i] & 0xFF);\n")
        sb.append(indent).append("        return;\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("    if (dt instanceof byte[] && st instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) {\n")
        sb.append(indent).append("        byte[] d = (byte[]) dt;\n")
        sb.append(indent).append("        com.nexustools.jitdynamo.spi.DynamoLinearArena s = (com.nexustools.jitdynamo.spi.DynamoLinearArena) st;\n")
        sb.append(indent).append("        for (int i = 0; i < len; i++) d[dstOff + i] = (byte) s.readU8(srcOff + i);\n")
        sb.append(indent).append("        return;\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("    throw new IllegalStateException(\"MEM_COPY unsupported target combination\");\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static void __dynamoMemFill(Object targetObj, long offset, long length, byte fillByte) {\n")
        sb.append(indent).append("    Object t = __dynamoResolveTarget(targetObj);\n")
        sb.append(indent).append("    int off = (int) (__dynamoResolveBase(targetObj) + offset);\n")
        sb.append(indent).append("    int len = (int) length;\n")
        sb.append(indent).append("    if (t instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) { ((com.nexustools.jitdynamo.spi.DynamoLinearArena) t).fillBytes(off, len, fillByte); return; }\n")
        sb.append(indent).append("    if (t instanceof byte[]) { if (len > 0) java.util.Arrays.fill((byte[]) t, off, off + len, fillByte); return; }\n")
        sb.append(indent).append("    throw new IllegalStateException(\"MEM_FILL unsupported target\");\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private static long __dynamoMemLen(Object targetObj, long immLong) {\n")
        sb.append(indent).append("    Object t = __dynamoResolveTarget(targetObj);\n")
        sb.append(indent).append("    long rawBytes;\n")
        sb.append(indent).append("    if (t instanceof com.nexustools.jitdynamo.spi.DynamoLinearArena) rawBytes = (long) ((com.nexustools.jitdynamo.spi.DynamoLinearArena) t).getByteLength();\n")
        sb.append(indent).append("    else if (t instanceof byte[]) rawBytes = (long) ((byte[]) t).length;\n")
        sb.append(indent).append("    else if (t instanceof double[]) rawBytes = ((long) ((double[]) t).length) * 8L;\n")
        sb.append(indent).append("    else if (t instanceof int[]) rawBytes = ((long) ((int[]) t).length) * 4L;\n")
        sb.append(indent).append("    else if (t instanceof long[]) rawBytes = ((long) ((long[]) t).length) * 8L;\n")
        sb.append(indent).append("    else throw new IllegalStateException(\"MEM_LEN unsupported target\");\n")
        sb.append(indent).append("    int scale = com.nexustools.jitdynamo.ir.DynamoMemoryFlags.INSTANCE.byteScale(immLong);\n")
        sb.append(indent).append("    return (scale > 1) ? (rawBytes / scale) : rawBytes;\n")
        sb.append(indent).append("}\n")
    }

    private fun emitGeneratorFunctionBody(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        ownerClass: DynamoClassDecl?,
        isStatic: Boolean,
        context: ModuleEmitContext,
        indent: String
    ) {
        val elemType = if (fn.returnType == DynamoType.Void) "Object" else JavaTypeMapper.mapType(fn.returnType, boxed = true)
        val usesHooks = functionNeedsHooks(fn, context, ownerClass)
        if (usesHooks) {
            val resolverCall = if (isStatic && ownerClass != null) "__resolveStaticDynamoHooks()" else "__resolveDynamoHooks()"
            sb.append(indent).append("final com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __hooks = ").append(resolverCall).append(";\n")
        }
        val thisCapture = if (!isStatic && ownerClass != null) {
            val clsName = JavaIdentifierSanitizer.sanitizeTypeName(ownerClass.name)
            sb.append(indent).append("final ").append(clsName).append(" __self = this;\n")
            true
        } else false

        // Split blocks into resumable segments on YIELD
        data class GenSegment(val blockId: Int, val instrs: List<DynamoInstruction>, val nextStateOnYield: Int)
        val segments = ArrayList<GenSegment>()
        val blockStartState = IntArray(fn.blocks.size)
        for (bIdx in fn.blocks.indices) {
            blockStartState[bIdx] = segments.size
            val instrs = fn.blocks[bIdx].instructions
            var start = 0
            for (i in instrs.indices) {
                if (instrs[i].opcode == DynamoOpcode.YIELD) {
                    val segIdx = segments.size
                    segments.add(GenSegment(bIdx, instrs.subList(start, i + 1), segIdx + 1))
                    start = i + 1
                }
            }
            if (start < instrs.size || start == 0) {
                segments.add(GenSegment(bIdx, instrs.subList(start, instrs.size), -1))
            }
        }

        sb.append(indent).append("return new java.util.Iterator<").append(elemType).append(">() {\n")
        val bodyIndent = "$indent    "
        sb.append(bodyIndent).append("private int __state = ").append(if (fn.blocks.isEmpty()) -1 else blockStartState[0]).append(";\n")
        sb.append(bodyIndent).append("private boolean __hasNextReady = false;\n")
        sb.append(bodyIndent).append("private boolean __done = ").append(fn.blocks.isEmpty()).append(";\n")
        sb.append(bodyIndent).append("private ").append(elemType).append(" __nextValue = null;\n")
        for (reg in 0 until fn.registerCount) {
            val regType = fn.registerTypes[reg]
            val javaType = JavaTypeMapper.mapVariableType(regType)
            val initLit = JavaTypeMapper.defaultLiteral(regType)
            sb.append(bodyIndent).append("private ").append(javaType).append(" r").append(reg).append(" = ").append(initLit).append(";\n")
        }
        if (fn.icSlotNames.isNotEmpty()) {
            sb.append(bodyIndent).append("private final com.nexustools.jitdynamo.spi.DynamoPolymorphicIC[] __icSlots = new com.nexustools.jitdynamo.spi.DynamoPolymorphicIC[] {\n")
            fn.icSlotNames.forEachIndexed { idx, slotName ->
                val comma = if (idx == fn.icSlotNames.lastIndex) "" else ","
                sb.append(bodyIndent).append("    new com.nexustools.jitdynamo.spi.DynamoPolymorphicIC(\"")
                    .append(JavaIdentifierSanitizer.escapeStringLiteral(slotName))
                    .append("\")").append(comma).append("\n")
            }
            sb.append(bodyIndent).append("};\n")
        }

        sb.append("\n").append(bodyIndent).append("@Override\n")
        sb.append(bodyIndent).append("public boolean hasNext() {\n")
        sb.append(bodyIndent).append("    if (!__done && !__hasNextReady) __advance();\n")
        sb.append(bodyIndent).append("    return !__done;\n")
        sb.append(bodyIndent).append("}\n\n")

        sb.append(bodyIndent).append("@Override\n")
        sb.append(bodyIndent).append("public ").append(elemType).append(" next() {\n")
        sb.append(bodyIndent).append("    if (!hasNext()) throw new java.util.NoSuchElementException();\n")
        sb.append(bodyIndent).append("    __hasNextReady = false;\n")
        sb.append(bodyIndent).append("    return __nextValue;\n")
        sb.append(bodyIndent).append("}\n\n")

        sb.append(bodyIndent).append("private void __advance() {\n")
        val advIndent = "$bodyIndent    "
        val hasTry = fn.tryRegions.isNotEmpty()
        sb.append(advIndent).append("while (!__done && !__hasNextReady) {\n")
        val loopIndent = "$advIndent    "
        if (hasTry) {
            sb.append(loopIndent).append("Object __pendingException = null;\n")
            sb.append(loopIndent).append("try {\n")
        }
        val swIndent = if (hasTry) "$loopIndent    " else loopIndent
        sb.append(swIndent).append("switch (__state) {\n")

        val regThisSources = computeThisSourceRegs(fn, isStatic)
        val genCtx = EmitBodyOptions(
            fn = fn,
            ownerClass = ownerClass,
            isStatic = isStatic,
            isConstructor = false,
            hasCaptures = fn.captureNames.isNotEmpty(),
            paramsFromArgsArray = false,
            effectiveReturnType = fn.returnType,
            forceNullForVoidReturn = false,
            forceBoxedAsyncReturn = false,
            isGenerator = true,
            generatorElemType = if (fn.returnType == DynamoType.Void) DynamoType.Dynamic else fn.returnType,
            generatorBlockStartState = blockStartState,
            thisAlias = if (thisCapture) "__self" else "this",
            context = context
        )

        for (segIdx in segments.indices) {
            val seg = segments[segIdx]
            sb.append(swIndent).append("    case ").append(segIdx).append(": {\n")
            emitInstructionSlice(
                sb = sb,
                opts = genCtx,
                blockId = seg.blockId,
                instructions = seg.instrs,
                regThisSources = regThisSources,
                nextYieldState = seg.nextStateOnYield,
                indent = "$swIndent        ",
                isSingleBlock = false
            )
            if (seg.instrs.lastOrNull()?.opcode != DynamoOpcode.YIELD &&
                seg.instrs.lastOrNull()?.opcode?.isTerminator() != true
            ) {
                sb.append(swIndent).append("        __done = true;\n")
                sb.append(swIndent).append("        return;\n")
            }
            sb.append(swIndent).append("    }\n")
        }
        sb.append(swIndent).append("    default: __done = true; return;\n")
        sb.append(swIndent).append("}\n")
        if (hasTry) {
            emitStateMachineCatch(sb, fn, context, loopIndent, isGenerator = true, blockStartState = blockStartState)
        }
        sb.append(advIndent).append("}\n")
        sb.append(bodyIndent).append("}\n")
        sb.append(indent).append("};\n")
    }

    private fun lowerFunctionBody(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        ownerClass: DynamoClassDecl?,
        isStatic: Boolean,
        isConstructor: Boolean,
        hasCaptures: Boolean,
        paramsFromArgsArray: Boolean = false,
        forceBoxedReturn: Boolean = false,
        forceNullForVoidReturn: Boolean = false,
        forceBoxedAsyncReturn: Boolean = false,
        forceReturnTypeOverride: DynamoType? = null,
        context: ModuleEmitContext,
        indent: String
    ) {
        val usesHooks = functionNeedsHooks(fn, context, ownerClass)
        if (usesHooks) {
            val resolverCall = if (isStatic && ownerClass != null) "__resolveStaticDynamoHooks()" else "__resolveDynamoHooks()"
            sb.append(indent).append("final com.nexustools.jitdynamo.spi.DynamoRuntimeHooks __hooks = ").append(resolverCall).append(";\n")
        }

        if (fn.icSlotNames.isNotEmpty()) {
            sb.append(indent).append("final com.nexustools.jitdynamo.spi.DynamoPolymorphicIC[] __icSlots = new com.nexustools.jitdynamo.spi.DynamoPolymorphicIC[] {\n")
            fn.icSlotNames.forEachIndexed { idx, slotName ->
                val comma = if (idx == fn.icSlotNames.lastIndex) "" else ","
                sb.append(indent).append("    new com.nexustools.jitdynamo.spi.DynamoPolymorphicIC(\"")
                    .append(JavaIdentifierSanitizer.escapeStringLiteral(slotName))
                    .append("\")").append(comma).append("\n")
            }
            sb.append(indent).append("};\n")
        }

        for (reg in 0 until fn.registerCount) {
            val regType = fn.registerTypes[reg]
            val javaType = JavaTypeMapper.mapVariableType(regType)
            val initLit = JavaTypeMapper.defaultLiteral(regType)
            sb.append(indent).append(javaType).append(" r").append(reg).append(" = ").append(initLit).append(";\n")
        }

        val hasTryRegions = fn.tryRegions.isNotEmpty()
        val hasCatchInstr = fn.blocks.any { b -> b.instructions.any { it.opcode == DynamoOpcode.CATCH_EXCEPTION } }
        if (hasTryRegions || hasCatchInstr) {
            sb.append(indent).append("Object __pendingException = null;\n")
        }

        val effectiveReturnType = forceReturnTypeOverride ?: when {
            isConstructor -> DynamoType.Void
            forceBoxedReturn -> DynamoType.Dynamic
            else -> fn.returnType
        }

        val opts = EmitBodyOptions(
            fn = fn,
            ownerClass = ownerClass,
            isStatic = isStatic,
            isConstructor = isConstructor,
            hasCaptures = hasCaptures,
            paramsFromArgsArray = paramsFromArgsArray,
            effectiveReturnType = effectiveReturnType,
            forceNullForVoidReturn = forceNullForVoidReturn,
            forceBoxedAsyncReturn = forceBoxedAsyncReturn,
            isGenerator = false,
            generatorElemType = DynamoType.Dynamic,
            generatorBlockStartState = IntArray(0),
            thisAlias = "this",
            context = context
        )
        val regThisSources = computeThisSourceRegs(fn, isStatic)

        if (fn.blocks.size == 1 && fn.tryRegions.isEmpty()) {
            emitInstructionSlice(
                sb = sb,
                opts = opts,
                blockId = 0,
                instructions = fn.blocks[0].instructions,
                regThisSources = regThisSources,
                nextYieldState = -1,
                indent = indent,
                isSingleBlock = true
            )
            return
        }

        val structured = cfgStructurer.tryStructure(fn)
        if (structured != null) {
            emitStructuredNode(sb, structured, opts, regThisSources, indent, isFinallyBody = false)
            return
        }

        // State-machine fallback for irreducible CFGs
        emitStateMachineBody(sb, opts, regThisSources, hasTryRegions, indent)
    }

    private fun emitStructuredNode(
        sb: StringBuilder,
        node: DynamoCfgStructurer.CfgNode,
        opts: EmitBodyOptions,
        regThisSources: MutableSet<Int>,
        indent: String,
        isFinallyBody: Boolean
    ) {
        val fn = opts.fn
        when (node) {
            is DynamoCfgStructurer.CfgNode.Seq -> {
                for (child in node.nodes) {
                    emitStructuredNode(sb, child, opts, regThisSources, indent, isFinallyBody)
                }
            }
            is DynamoCfgStructurer.CfgNode.BlockStmts -> {
                val block = fn.blocks[node.blockId]
                val nonTerm = if (block.instructions.isNotEmpty() && block.instructions.last().opcode.isTerminator()) {
                    block.instructions.dropLast(1)
                } else {
                    block.instructions
                }
                emitInstructionSlice(
                    sb = sb,
                    opts = opts,
                    blockId = node.blockId,
                    instructions = nonTerm,
                    regThisSources = regThisSources,
                    nextYieldState = -1,
                    indent = indent,
                    isSingleBlock = true
                )
            }
            is DynamoCfgStructurer.CfgNode.If -> {
                val rawCond = buildBranchConditionExpr(opts, node.condInstr)
                val cond = if (node.invert) "!($rawCond)" else rawCond
                emitGuardDstAssignmentIfNeeded(sb, opts, node.condInstr, indent)
                sb.append(indent).append("if (").append(cond).append(") {\n")
                emitStructuredNode(sb, node.thenNode, opts, regThisSources, "$indent    ", isFinallyBody)
                val elseBranch = node.elseNode
                if (elseBranch != null && !isEmptyNode(elseBranch)) {
                    sb.append(indent).append("} else {\n")
                    emitStructuredNode(sb, elseBranch, opts, regThisSources, "$indent    ", isFinallyBody)
                }
                sb.append(indent).append("}\n")
            }
            is DynamoCfgStructurer.CfgNode.While -> {
                val headerBlock = fn.blocks[node.headerBlockId]
                val rawCond: String
                if (node.inlineCondCheck) {
                    val nonNops = headerBlock.instructions.dropLast(1).filter { it.opcode != DynamoOpcode.NOP }
                    rawCond = if (nonNops.size == 1) {
                        val cmp = inlineCmpExpr(fn, nonNops[0])
                        if (node.condInstr.opcode == DynamoOpcode.BRANCH_IF_FALSE) "!($cmp)" else cmp
                    } else {
                        buildBranchConditionExpr(opts, node.condInstr)
                    }
                    val cond = if (node.invert) "!($rawCond)" else rawCond
                    sb.append(indent).append("while (").append(cond).append(") {\n")
                    emitStructuredNode(sb, node.bodyNode, opts, regThisSources, "$indent    ", isFinallyBody)
                    sb.append(indent).append("}\n")
                } else {
                    sb.append(indent).append("while (true) {\n")
                    val bodyIndent = "$indent    "
                    val nonTerm = headerBlock.instructions.dropLast(1)
                    emitInstructionSlice(sb, opts, node.headerBlockId, nonTerm, regThisSources, -1, bodyIndent, isSingleBlock = true)
                    val cond = buildBranchConditionExpr(opts, node.condInstr)
                    val exitCond = if (node.invert) cond else "!($cond)"
                    sb.append(bodyIndent).append("if (").append(exitCond).append(") break;\n")
                    emitStructuredNode(sb, node.bodyNode, opts, regThisSources, bodyIndent, isFinallyBody)
                    sb.append(indent).append("}\n")
                }
            }
            is DynamoCfgStructurer.CfgNode.Loop -> {
                sb.append(indent).append("while (true) {\n")
                emitStructuredNode(sb, node.bodyNode, opts, regThisSources, "$indent    ", isFinallyBody)
                sb.append(indent).append("}\n")
            }
            is DynamoCfgStructurer.CfgNode.Switch -> {
                val keyExpr = readAsI64(fn, node.instr.srcA)
                val swVar = "__swKey_b${node.switchBlockId}"
                sb.append(indent).append("final long ").append(swVar).append(" = ").append(keyExpr).append(";\n")
                var first = true
                for (arm in node.arms) {
                    val cond = arm.keys.joinToString(" || ") { "$swVar == ${it}L" }
                    sb.append(indent).append(if (first) "if (" else "else if (").append(cond).append(") {\n")
                    emitStructuredNode(sb, arm.node, opts, regThisSources, "$indent    ", isFinallyBody)
                    sb.append(indent).append("}\n")
                    first = false
                }
                val defaultBranch = node.defaultNode
                if (defaultBranch != null && !isEmptyNode(defaultBranch)) {
                    if (first) {
                        emitStructuredNode(sb, defaultBranch, opts, regThisSources, indent, isFinallyBody)
                    } else {
                        sb.append(indent).append("else {\n")
                        emitStructuredNode(sb, defaultBranch, opts, regThisSources, "$indent    ", isFinallyBody)
                        sb.append(indent).append("}\n")
                    }
                }
            }
            is DynamoCfgStructurer.CfgNode.Try -> {
                val catchAllPresent = node.catches.any { it.catchTypeFqn == null }
                val allNativeThrowable = node.catches.all {
                    it.catchTypeFqn == null || isKnownJavaThrowableType(it.catchTypeFqn, opts.context) != null
                }

                sb.append(indent).append("try {\n")
                emitStructuredNode(sb, node.tryBody, opts, regThisSources, "$indent    ", isFinallyBody)

                if (node.catches.isNotEmpty()) {
                    if (allNativeThrowable) {
                        for (c in node.catches) {
                            val exType = if (c.catchTypeFqn == null) {
                                "Throwable"
                            } else {
                                isKnownJavaThrowableType(c.catchTypeFqn, opts.context) ?: "Throwable"
                            }
                            sb.append(indent).append("} catch (").append(exType).append(" __thrown) {\n")
                            val cIndent = "$indent    "
                            if (opts.fn.tryRegions.isNotEmpty()) {
                                val payloadExpr = if (functionNeedsHooks(fn, opts.context, opts.ownerClass)) {
                                    "__hooks.wrapException(__thrown)"
                                } else {
                                    "__thrown"
                                }
                                sb.append(cIndent).append("__pendingException = ").append(payloadExpr).append(";\n")
                            }
                            if (c.catchReg >= 0) {
                                val expr = JavaTypeMapper.coerceExpr("__pendingException", DynamoType.Dynamic, fn.registerTypes[c.catchReg])
                                sb.append(cIndent).append("r").append(c.catchReg).append(" = ").append(expr).append(";\n")
                            }
                            emitStructuredNode(sb, c.body, opts, regThisSources, cIndent, isFinallyBody)
                        }
                    } else {
                        sb.append(indent).append("} catch (Throwable __thrown) {\n")
                        val cIndent = "$indent    "
                        sb.append(cIndent).append("final Object __payload = __hooks.wrapException(__thrown);\n")
                        var firstCatch = true
                        for (c in node.catches) {
                            val matchExpr = buildCatchMatchExpr("__payload", c.catchTypeFqn, opts.context)
                            val kw = if (firstCatch) "if" else "else if"
                            sb.append(cIndent).append(kw).append(" (").append(matchExpr).append(") {\n")
                            sb.append(cIndent).append("    __pendingException = __payload;\n")
                            if (c.catchReg >= 0) {
                                val expr = JavaTypeMapper.coerceExpr("__payload", DynamoType.Dynamic, fn.registerTypes[c.catchReg])
                                sb.append(cIndent).append("    r").append(c.catchReg).append(" = ").append(expr).append(";\n")
                            }
                            emitStructuredNode(sb, c.body, opts, regThisSources, "$cIndent    ", isFinallyBody)
                            sb.append(cIndent).append("}\n")
                            firstCatch = false
                        }
                        if (!catchAllPresent) {
                            sb.append(cIndent).append("else {\n")
                            sb.append(cIndent).append("    if (__thrown instanceof RuntimeException) throw (RuntimeException) __thrown;\n")
                            sb.append(cIndent).append("    if (__thrown instanceof Error) throw (Error) __thrown;\n")
                            sb.append(cIndent).append("    throw new RuntimeException(__thrown);\n")
                            sb.append(cIndent).append("}\n")
                        }
                    }
                }

                val finallyBranch = node.finallyBody
                if (finallyBranch != null) {
                    sb.append(indent).append("} finally {\n")
                    emitStructuredNode(sb, finallyBranch, opts, regThisSources, "$indent    ", isFinallyBody = true)
                }
                sb.append(indent).append("}\n")
            }
            is DynamoCfgStructurer.CfgNode.Return -> {
                if (isFinallyBody && node.instr.opcode == DynamoOpcode.RETURN_VOID) {
                    // RETURN_VOID at end of finally block completes finally and resumes pending action
                    return
                }
                emitInstructionSlice(sb, opts, node.blockId, listOf(node.instr), regThisSources, -1, indent, isSingleBlock = true)
            }
            is DynamoCfgStructurer.CfgNode.Throw -> {
                emitInstructionSlice(sb, opts, node.blockId, listOf(node.instr), regThisSources, -1, indent, isSingleBlock = true)
            }
            DynamoCfgStructurer.CfgNode.Break -> sb.append(indent).append("break;\n")
            DynamoCfgStructurer.CfgNode.Continue -> sb.append(indent).append("continue;\n")
        }
    }

    private fun isEmptyNode(node: DynamoCfgStructurer.CfgNode): Boolean = when (node) {
        is DynamoCfgStructurer.CfgNode.Seq -> node.nodes.all { isEmptyNode(it) }
        else -> false
    }

    private fun emitStateMachineBody(
        sb: StringBuilder,
        opts: EmitBodyOptions,
        regThisSources: MutableSet<Int>,
        hasTryRegions: Boolean,
        indent: String
    ) {
        val fn = opts.fn
        sb.append(indent).append("int __bb = 0;\n")
        sb.append(indent).append("while (true) {\n")
        val loopIndent = "$indent    "
        if (hasTryRegions) {
            sb.append(loopIndent).append("try {\n")
        }
        val switchIndent = if (hasTryRegions) "$loopIndent    " else loopIndent
        sb.append(switchIndent).append("switch (__bb) {\n")

        for (block in fn.blocks) {
            sb.append(switchIndent).append("    case ").append(block.id).append(": {\n")
            emitInstructionSlice(
                sb = sb,
                opts = opts,
                blockId = block.id,
                instructions = block.instructions,
                regThisSources = regThisSources,
                nextYieldState = -1,
                indent = "$switchIndent        ",
                isSingleBlock = false
            )
            sb.append(switchIndent).append("    }\n")
        }

        sb.append(switchIndent).append("    default:\n")
        sb.append(switchIndent).append("        throw new IllegalStateException(\"Invalid basic block: \" + __bb);\n")
        sb.append(switchIndent).append("}\n")

        if (hasTryRegions) {
            emitStateMachineCatch(sb, fn, opts.context, loopIndent, isGenerator = false, blockStartState = IntArray(0))
        }

        sb.append(indent).append("}\n")
    }

    private fun emitStateMachineCatch(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        context: ModuleEmitContext,
        loopIndent: String,
        isGenerator: Boolean,
        blockStartState: IntArray
    ) {
        sb.append(loopIndent).append("} catch (Throwable __thrown) {\n")
        sb.append(loopIndent).append("    Object __payload = __hooks.wrapException(__thrown);\n")
        sb.append(loopIndent).append("    boolean __handled = false;\n")
        val sortedRegions = fn.tryRegions.sortedBy { it.tryEndBlock - it.tryStartBlock }
        val stateVar = if (isGenerator) "__state" else "__bb"
        for (region in sortedRegions) {
            val targetState = if (isGenerator) blockStartState[region.catchBlock] else region.catchBlock
            val matchExpr = buildCatchMatchExpr("__payload", region.catchTypeFqn, context)
            val condRange = if (isGenerator) "true" else "__bb >= ${region.tryStartBlock} && __bb <= ${region.tryEndBlock}"
            sb.append(loopIndent).append("    if (!__handled && ").append(condRange)
                .append(" && ").append(matchExpr).append(") {\n")
            sb.append(loopIndent).append("        __pendingException = __payload;\n")
            if (region.catchReg >= 0) {
                val catchRegExpr = JavaTypeMapper.coerceExpr("__payload", DynamoType.Dynamic, fn.registerTypes[region.catchReg])
                sb.append(loopIndent).append("        r").append(region.catchReg).append(" = ").append(catchRegExpr).append(";\n")
            }
            sb.append(loopIndent).append("        ").append(stateVar).append(" = ").append(targetState).append(";\n")
            sb.append(loopIndent).append("        __handled = true;\n")
            sb.append(loopIndent).append("    }\n")
        }
        sb.append(loopIndent).append("    if (!__handled) {\n")
        sb.append(loopIndent).append("        if (__thrown instanceof RuntimeException) throw (RuntimeException) __thrown;\n")
        sb.append(loopIndent).append("        if (__thrown instanceof Error) throw (Error) __thrown;\n")
        sb.append(loopIndent).append("        throw new RuntimeException(__thrown);\n")
        sb.append(loopIndent).append("    }\n")
        sb.append(loopIndent).append("}\n")
    }

    private fun emitInstructionSlice(
        sb: StringBuilder,
        opts: EmitBodyOptions,
        blockId: Int,
        instructions: List<DynamoInstruction>,
        regThisSources: MutableSet<Int>,
        nextYieldState: Int,
        indent: String,
        isSingleBlock: Boolean
    ) {
        val fn = opts.fn
        val pool = fn.constantPool
        val context = opts.context
        val ownerClass = opts.ownerClass
        val isStatic = opts.isStatic
        val isConstructor = opts.isConstructor
        val hasCaptures = opts.hasCaptures
        val paramsFromArgsArray = opts.paramsFromArgsArray
        val effectiveReturnType = opts.effectiveReturnType

        var closureCapSeq = 0
        for (instr in instructions) {
            when (instr.opcode) {
                DynamoOpcode.NOP -> Unit

                DynamoOpcode.MOVE -> {
                    val dstType = fn.registerTypes[instr.dst]
                    val srcType = fn.registerTypes[instr.srcA]
                    val expr = JavaTypeMapper.coerceExpr("r${instr.srcA}", srcType, dstType)
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                    if (instr.srcA in regThisSources) regThisSources.add(instr.dst) else regThisSources.remove(instr.dst)
                }

                DynamoOpcode.CONST_I32 -> {
                    val raw = (if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong).toInt()
                    val expr = JavaTypeMapper.coerceExpr(raw.toString(), DynamoType.I32, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.CONST_I64 -> {
                    val raw = if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong
                    val expr = JavaTypeMapper.coerceExpr("${raw}L", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.CONST_F64 -> {
                    val raw = if (instr.constIndex >= 0) pool.doubles[instr.constIndex] else instr.immDouble
                    val expr = JavaTypeMapper.coerceExpr(formatDoubleLiteral(raw), DynamoType.F64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.CONST_BOOL -> {
                    val expr = JavaTypeMapper.coerceExpr(instr.immBool.toString(), DynamoType.Bool, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.CONST_STR -> {
                    val strVal = pool.strings[instr.constIndex]
                    val literal = "\"${JavaIdentifierSanitizer.escapeStringLiteral(strVal)}\""
                    val expr = JavaTypeMapper.coerceExpr(literal, DynamoType.Str, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.CONST_BYTES -> {
                    val bytes = pool.byteBlobs[instr.constIndex]
                    val bytesLiteral = formatByteArrayLiteral(bytes)
                    val expr = JavaTypeMapper.coerceExpr(bytesLiteral, DynamoType.Ref("kotlin.ByteArray"), fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.CONST_NULL -> {
                    val dstType = fn.registerTypes[instr.dst]
                    val expr = if (dstType.isPrimitiveNumeric()) JavaTypeMapper.defaultLiteral(dstType) else "null"
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.LOAD_PRECOMPILED_REGEX -> {
                    val desc = pool.regexDescriptors[instr.constIndex]
                    val namedGroupsExpr = formatStringIntMapExpr(desc.namedGroups)
                    val charLit = formatJavaCharLiteral(desc.delimiter)
                    val descExpr = "new com.nexustools.jitdynamo.ir.DynamoRegexDescriptor(" +
                        "\"${JavaIdentifierSanitizer.escapeStringLiteral(desc.pattern)}\", " +
                        "\"${JavaIdentifierSanitizer.escapeStringLiteral(desc.flags)}\", " +
                        "com.nexustools.jitdynamo.ir.DynamoRegexDialect.${desc.dialect.name}, " +
                        "$charLit, $namedGroupsExpr)"
                    val call = "__hooks.resolvePrecompiledRegex($descExpr)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.LOAD_FORMAT_TEMPLATE -> {
                    val tpl = pool.formatTemplates[instr.constIndex]
                    val segsExpr = if (tpl.segments.isEmpty()) {
                        "java.util.Collections.<String>emptyList()"
                    } else {
                        val elems = tpl.segments.joinToString(", ") { "\"${JavaIdentifierSanitizer.escapeStringLiteral(it)}\"" }
                        "java.util.Arrays.asList($elems)"
                    }
                    val tplExpr = "new com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor(" +
                        "com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind.${tpl.kind.name}, " +
                        "\"${JavaIdentifierSanitizer.escapeStringLiteral(tpl.rawPattern)}\", $segsExpr)"
                    val call = "__hooks.resolveFormatTemplate($tplExpr)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                    val art = pool.precompiledArtifacts[instr.constIndex]
                    val payloadExpr = formatStringAnyMapExpr(art.payload)
                    val binExpr = formatByteArrayLiteral(art.binaryPayload)
                    val artExpr = "new com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor(" +
                        "\"${JavaIdentifierSanitizer.escapeStringLiteral(art.kindTag)}\", " +
                        "\"${JavaIdentifierSanitizer.escapeStringLiteral(art.key)}\", " +
                        "$payloadExpr, $binExpr)"
                    val call = "__hooks.resolvePrecompiledArtifact($artExpr)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.LOAD_PARAM -> {
                    val idx = instr.immLong.toInt()
                    val dstType = fn.registerTypes[instr.dst]
                    val expr = when {
                        paramsFromArgsArray && idx in fn.params.indices ->
                            JavaTypeMapper.coerceExpr("(__args != null && $idx < __args.length ? __args[$idx] : null)", DynamoType.Dynamic, dstType)
                        idx in fn.params.indices -> {
                            val param = fn.params[idx]
                            val pName = JavaIdentifierSanitizer.sanitizeIdentifier(param.name.ifEmpty { "p$idx" })
                            JavaTypeMapper.coerceExpr(pName, param.type, dstType)
                        }
                        hasCaptures && idx >= fn.params.size -> {
                            val capIdx = idx - fn.params.size
                            JavaTypeMapper.coerceExpr("(__captures != null && $capIdx < __captures.length ? __captures[$capIdx] : null)", DynamoType.Dynamic, dstType)
                        }
                        else -> JavaTypeMapper.defaultLiteral(dstType)
                    }
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.LOAD_THIS -> {
                    if (!isStatic) {
                        regThisSources.add(instr.dst)
                        val dstType = fn.registerTypes[instr.dst]
                        val expr = if (dstType == DynamoType.Dynamic || dstType is DynamoType.Ref) {
                            JavaTypeMapper.coerceExpr(opts.thisAlias, DynamoType.Dynamic, dstType)
                        } else {
                            opts.thisAlias
                        }
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                    } else {
                        sb.append(indent).append("r").append(instr.dst).append(" = null;\n")
                    }
                }

                DynamoOpcode.ADD_I64,
                DynamoOpcode.SUB_I64,
                DynamoOpcode.MUL_I64,
                DynamoOpcode.DIV_I64,
                DynamoOpcode.REM_I64,
                DynamoOpcode.AND_I64,
                DynamoOpcode.OR_I64,
                DynamoOpcode.XOR_I64 -> {
                    val op = when (instr.opcode) {
                        DynamoOpcode.ADD_I64 -> "+"
                        DynamoOpcode.SUB_I64 -> "-"
                        DynamoOpcode.MUL_I64 -> "*"
                        DynamoOpcode.DIV_I64 -> "/"
                        DynamoOpcode.REM_I64 -> "%"
                        DynamoOpcode.AND_I64 -> "&"
                        DynamoOpcode.OR_I64 -> "|"
                        else -> "^"
                    }
                    val lhs = readAsI64(fn, instr.srcA)
                    val rhs = readAsI64(fn, instr.srcB)
                    val resultExpr = JavaTypeMapper.coerceExpr("(($lhs) $op ($rhs))", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.SHL_I64,
                DynamoOpcode.SHR_I64,
                DynamoOpcode.USHR_I64 -> {
                    val op = when (instr.opcode) {
                        DynamoOpcode.SHL_I64 -> "<<"
                        DynamoOpcode.SHR_I64 -> ">>"
                        else -> ">>>"
                    }
                    val lhs = readAsI64(fn, instr.srcA)
                    val rhs = readAsI64(fn, instr.srcB)
                    val resultExpr = JavaTypeMapper.coerceExpr("(($lhs) $op (int) ($rhs))", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.NEG_I64 -> {
                    val src = readAsI64(fn, instr.srcA)
                    val resultExpr = JavaTypeMapper.coerceExpr("(-($src))", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.CMP_I64 -> {
                    val op = mapCmpPredicate(instr.predicate)
                    val lhs = readAsI64(fn, instr.srcA)
                    val rhs = readAsI64(fn, instr.srcB)
                    val resultExpr = JavaTypeMapper.coerceExpr("(($lhs) $op ($rhs))", DynamoType.Bool, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.ADD_F64,
                DynamoOpcode.SUB_F64,
                DynamoOpcode.MUL_F64,
                DynamoOpcode.DIV_F64,
                DynamoOpcode.REM_F64 -> {
                    val op = when (instr.opcode) {
                        DynamoOpcode.ADD_F64 -> "+"
                        DynamoOpcode.SUB_F64 -> "-"
                        DynamoOpcode.MUL_F64 -> "*"
                        DynamoOpcode.DIV_F64 -> "/"
                        else -> "%"
                    }
                    val lhs = readAsF64(fn, instr.srcA)
                    val rhs = readAsF64(fn, instr.srcB)
                    val resultExpr = JavaTypeMapper.coerceExpr("(($lhs) $op ($rhs))", DynamoType.F64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.NEG_F64 -> {
                    val src = readAsF64(fn, instr.srcA)
                    val resultExpr = JavaTypeMapper.coerceExpr("(-($src))", DynamoType.F64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.CMP_F64 -> {
                    val op = mapCmpPredicate(instr.predicate)
                    val lhs = readAsF64(fn, instr.srcA)
                    val rhs = readAsF64(fn, instr.srcB)
                    val resultExpr = JavaTypeMapper.coerceExpr("(($lhs) $op ($rhs))", DynamoType.Bool, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.CONV_I64_F64 -> {
                    val src = readAsI64(fn, instr.srcA)
                    val resultExpr = JavaTypeMapper.coerceExpr("((double) ($src))", DynamoType.F64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.CONV_F64_I64 -> {
                    val src = readAsF64(fn, instr.srcA)
                    val resultExpr = JavaTypeMapper.coerceExpr("((long) ($src))", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.CONV_I32_I64,
                DynamoOpcode.CONV_I64_I32 -> {
                    val src = readAsI64(fn, instr.srcA)
                    val rawExpr = if (instr.opcode == DynamoOpcode.CONV_I64_I32) "(int) ($src)" else "(long) (int) ($src)"
                    val rawType = if (instr.opcode == DynamoOpcode.CONV_I64_I32) DynamoType.I32 else DynamoType.I64
                    val resultExpr = JavaTypeMapper.coerceExpr("($rawExpr)", rawType, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.BOX -> {
                    val boxed = readAsBoxed(fn, instr.srcA)
                    val coerced = if (instr.typeArg != null) {
                        "com.nexustools.jitdynamo.spi.DynamoValueCodec.INSTANCE.coerceToType($boxed, ${JavaTypeMapper.dynamoTypeExpr(instr.typeArg!!)})"
                    } else {
                        boxed
                    }
                    val resultExpr = JavaTypeMapper.coerceExpr(coerced, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(resultExpr).append(";\n")
                }

                DynamoOpcode.UNBOX -> {
                    val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                    val boxed = readAsBoxed(fn, instr.srcA)
                    val resultExpr = JavaTypeMapper.coerceExpr(boxed, DynamoType.Dynamic, targetType)
                    val finalExpr = JavaTypeMapper.coerceExpr(resultExpr, targetType, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(finalExpr).append(";\n")
                }

                DynamoOpcode.DYN_ADD,
                DynamoOpcode.DYN_SUB,
                DynamoOpcode.DYN_MUL,
                DynamoOpcode.DYN_DIV,
                DynamoOpcode.DYN_MOD,
                DynamoOpcode.DYN_POW,
                DynamoOpcode.DYN_BIT_AND,
                DynamoOpcode.DYN_BIT_OR,
                DynamoOpcode.DYN_BIT_XOR,
                DynamoOpcode.DYN_SHL,
                DynamoOpcode.DYN_SHR,
                DynamoOpcode.DYN_USHR -> {
                    val lhs = readAsBoxed(fn, instr.srcA)
                    val rhs = readAsBoxed(fn, instr.srcB)
                    val call = "__hooks.dynamicBinary(com.nexustools.jitdynamo.ir.DynamoOpcode.${instr.opcode.name}, $lhs, $rhs)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.DYN_CONCAT -> {
                    val lhs = readAsBoxed(fn, instr.srcA)
                    val rhs = readAsBoxed(fn, instr.srcB)
                    emitOptionalDstAssign(sb, fn, instr.dst, "__hooks.dynamicConcat($lhs, $rhs)", indent)
                }

                DynamoOpcode.STR_CONCAT_N -> {
                    val arrExpr = formatBoxedArgsArray(fn, instr.argRegs)
                    val call = "__hooks.concatStrings($arrExpr)"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, call, DynamoType.Dynamic, indent)
                }

                DynamoOpcode.DYN_EQ,
                DynamoOpcode.DYN_NE,
                DynamoOpcode.DYN_STRICT_EQ,
                DynamoOpcode.DYN_STRICT_NE,
                DynamoOpcode.DYN_LT,
                DynamoOpcode.DYN_LE,
                DynamoOpcode.DYN_GT,
                DynamoOpcode.DYN_GE,
                DynamoOpcode.DYN_SPACESHIP -> {
                    val lhs = readAsBoxed(fn, instr.srcA)
                    val rhs = readAsBoxed(fn, instr.srcB)
                    val call = "__hooks.dynamicCompare(com.nexustools.jitdynamo.ir.DynamoOpcode.${instr.opcode.name}, $lhs, $rhs)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.DYN_NEG,
                DynamoOpcode.DYN_POS,
                DynamoOpcode.DYN_BIT_NOT,
                DynamoOpcode.DYN_NOT -> {
                    val src = readAsBoxed(fn, instr.srcA)
                    val call = "__hooks.dynamicUnary(com.nexustools.jitdynamo.ir.DynamoOpcode.${instr.opcode.name}, $src)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.DYN_TO_BOOL -> {
                    val call = "__hooks.isTruthy(${readAsBoxed(fn, instr.srcA)})"
                    val expr = JavaTypeMapper.coerceExpr(call, DynamoType.Bool, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.DYN_TYPEOF -> {
                    val call = "__hooks.typeOf(${readAsBoxed(fn, instr.srcA)})"
                    val expr = JavaTypeMapper.coerceExpr(call, DynamoType.Str, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.DYN_INSTANCEOF -> {
                    val symName = if (instr.symbolIndex >= 0) pool.symbols[instr.symbolIndex] else null
                    val resolvedType = if (symName != null && instr.srcB < 0) {
                        resolveKnownJavaInstanceOfType(symName, context)
                    } else if (symName != null) {
                        resolveKnownJavaInstanceOfType(symName, context)
                    } else null

                    val call = if (resolvedType != null) {
                        "(((Object) ${readAsBoxed(fn, instr.srcA)}) instanceof $resolvedType)"
                    } else {
                        val target = if (instr.srcB >= 0) readAsBoxed(fn, instr.srcB) else "null"
                        val typeName = symName?.let { "\"${JavaIdentifierSanitizer.escapeStringLiteral(it)}\"" } ?: "null"
                        "__hooks.instanceOf(${readAsBoxed(fn, instr.srcA)}, $target, $typeName)"
                    }
                    val expr = JavaTypeMapper.coerceExpr(call, DynamoType.Bool, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.DYN_CAST -> {
                    val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                    val resolvedRef = when (targetType) {
                        is DynamoType.Ref -> resolveKnownJavaInstanceOfType(targetType.fqn, context)
                        is DynamoType.GenericRef -> resolveKnownJavaInstanceOfType(targetType.fqn, context)
                        else -> null
                    }
                    val rawExpr = if (resolvedRef != null) {
                        "(($resolvedRef) ((Object) ${readAsBoxed(fn, instr.srcA)}))"
                    } else {
                        "__hooks.cast(${readAsBoxed(fn, instr.srcA)}, ${JavaTypeMapper.dynamoTypeExpr(targetType)})"
                    }
                    val expr = if (resolvedRef != null) {
                        JavaTypeMapper.coerceExpr(rawExpr, targetType, fn.registerTypes[instr.dst])
                    } else {
                        JavaTypeMapper.coerceExpr(rawExpr, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                    }
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.NEW_OBJECT -> {
                    val className = if (instr.symbolIndex >= 0) {
                        "\"${JavaIdentifierSanitizer.escapeStringLiteral(pool.symbols[instr.symbolIndex])}\""
                    } else {
                        "null"
                    }
                    val expr = JavaTypeMapper.coerceExpr("__hooks.newObject($className)", DynamoType.Dynamic, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.NEW_ARRAY -> {
                    val dstType = fn.registerTypes[instr.dst]
                    if (dstType is DynamoType.ArrayOf && dstType.elementType != DynamoType.Dynamic) {
                        val elemTypeName = JavaTypeMapper.mapVariableType(dstType.elementType)
                        val elems = instr.argRegs.joinToString(", ") { argReg ->
                            JavaTypeMapper.coerceExpr("r$argReg", fn.registerTypes[argReg], dstType.elementType)
                        }
                        sb.append(indent).append("r").append(instr.dst).append(" = new ").append(elemTypeName)
                            .append("[] { ").append(elems).append(" };\n")
                    } else {
                        val arrExpr = formatBoxedArgsArray(fn, instr.argRegs)
                        val expr = JavaTypeMapper.coerceExpr("__hooks.newArray($arrExpr)", DynamoType.Dynamic, dstType)
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                    }
                }

                DynamoOpcode.NEW_INSTANCE -> {
                    val className = pool.symbols[instr.symbolIndex]
                    val directCls = context.findClass(className)
                    val ctor = directCls?.constructors?.firstOrNull { it.function.params.size == instr.argRegs.size }
                    if (directCls != null && ctor != null) {
                        val targetTypeName = context.qualifyClass(directCls)
                        val argsStr = formatTypedCallArgs(fn, instr.argRegs, ctor.function.params)
                        val expr = JavaTypeMapper.coerceExpr(
                            "new $targetTypeName($argsStr)",
                            DynamoType.Ref(directCls.qualifiedName),
                            fn.registerTypes[instr.dst]
                        )
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                    } else {
                        val arrExpr = formatBoxedArgsArray(fn, instr.argRegs)
                        val call = "__hooks.newInstance(\"${JavaIdentifierSanitizer.escapeStringLiteral(className)}\", $arrExpr)"
                        val expr = JavaTypeMapper.coerceExpr(call, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                    }
                }

                DynamoOpcode.CONSTRUCT -> {
                    val arrExpr = formatBoxedArgsArray(fn, instr.argRegs)
                    val call = "__hooks.construct(${readAsBoxed(fn, instr.srcA)}, $arrExpr)"
                    val expr = JavaTypeMapper.coerceExpr(call, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                }

                DynamoOpcode.GET_FIELD -> {
                    val fieldName = pool.symbols[instr.symbolIndex]
                    val resolvedField = resolveKnownField(fn, instr.srcA, regThisSources, ownerClass, context, fieldName, opts.thisAlias)
                    if (resolvedField != null) {
                        val (targetExpr, fieldDecl) = resolvedField
                        val safeField = JavaIdentifierSanitizer.sanitizeIdentifier(fieldDecl.name)
                        emitOptionalDstAssignTyped(sb, fn, instr.dst, "$targetExpr.$safeField", fieldDecl.type, indent)
                    } else {
                        val call = "__hooks.getProperty(${readAsBoxed(fn, instr.srcA)}, \"${JavaIdentifierSanitizer.escapeStringLiteral(fieldName)}\")"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.SET_FIELD -> {
                    val fieldName = pool.symbols[instr.symbolIndex]
                    val resolvedField = resolveKnownField(fn, instr.srcA, regThisSources, ownerClass, context, fieldName, opts.thisAlias)
                    if (resolvedField != null) {
                        val (targetExpr, fieldDecl) = resolvedField
                        val safeField = JavaIdentifierSanitizer.sanitizeIdentifier(fieldDecl.name)
                        val rhs = JavaTypeMapper.coerceExpr("r${instr.srcB}", fn.registerTypes[instr.srcB], fieldDecl.type)
                        sb.append(indent).append(targetExpr).append(".").append(safeField).append(" = ").append(rhs).append(";\n")
                    } else {
                        val call = "__hooks.setProperty(${readAsBoxed(fn, instr.srcA)}, \"${JavaIdentifierSanitizer.escapeStringLiteral(fieldName)}\", ${readAsBoxed(fn, instr.srcB)})"
                        sb.append(indent).append(call).append(";\n")
                    }
                }

                DynamoOpcode.GET_PROP_IC -> {
                    val call = "__icSlots[${instr.icSlot}].getProperty(${readAsBoxed(fn, instr.srcA)}, __hooks)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.SET_PROP_IC -> {
                    sb.append(indent).append("__icSlots[").append(instr.icSlot).append("].setProperty(")
                        .append(readAsBoxed(fn, instr.srcA)).append(", ")
                        .append(readAsBoxed(fn, instr.srcB)).append(", __hooks);\n")
                }

                DynamoOpcode.GET_INDEX -> {
                    val arrType = fn.registerTypes[instr.srcA]
                    if (arrType is DynamoType.ArrayOf) {
                        val idxExpr = readAsI64(fn, instr.srcB)
                        emitOptionalDstAssignTyped(sb, fn, instr.dst, "r${instr.srcA}[(int) ($idxExpr)]", arrType.elementType, indent)
                    } else {
                        val call = "__hooks.getIndex(${readAsBoxed(fn, instr.srcA)}, ${readAsBoxed(fn, instr.srcB)})"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.SET_INDEX -> {
                    val arrType = fn.registerTypes[instr.srcA]
                    if (arrType is DynamoType.ArrayOf) {
                        val idxExpr = readAsI64(fn, instr.srcB)
                        val valExpr = JavaTypeMapper.coerceExpr("r${instr.srcC}", fn.registerTypes[instr.srcC], arrType.elementType)
                        sb.append(indent).append("r").append(instr.srcA).append("[(int) (").append(idxExpr).append(")] = ")
                            .append(valExpr).append(";\n")
                    } else {
                        sb.append(indent).append("__hooks.setIndex(").append(readAsBoxed(fn, instr.srcA)).append(", ")
                            .append(readAsBoxed(fn, instr.srcB)).append(", ").append(readAsBoxed(fn, instr.srcC)).append(");\n")
                    }
                }

                DynamoOpcode.DELETE_PROP -> {
                    val sym = JavaIdentifierSanitizer.escapeStringLiteral(pool.symbols[instr.symbolIndex])
                    val call = "__hooks.deleteProperty(${readAsBoxed(fn, instr.srcA)}, \"$sym\")"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, call, DynamoType.Bool, indent)
                }

                DynamoOpcode.DELETE_INDEX -> {
                    val call = "__hooks.deleteIndex(${readAsBoxed(fn, instr.srcA)}, ${readAsBoxed(fn, instr.srcB)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, call, DynamoType.Bool, indent)
                }

                DynamoOpcode.GET_STATIC -> {
                    val sym = pool.symbols[instr.symbolIndex]
                    val resolved = context.resolveStaticField(sym)
                    if (resolved != null) {
                        emitOptionalDstAssignTyped(sb, fn, instr.dst, resolved.first, resolved.second, indent)
                    } else {
                        val call = "__hooks.getStatic(\"${JavaIdentifierSanitizer.escapeStringLiteral(sym)}\")"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.SET_STATIC -> {
                    val sym = pool.symbols[instr.symbolIndex]
                    val resolved = context.resolveStaticField(sym)
                    if (resolved != null) {
                        val rhs = JavaTypeMapper.coerceExpr("r${instr.srcA}", fn.registerTypes[instr.srcA], resolved.second)
                        sb.append(indent).append(resolved.first).append(" = ").append(rhs).append(";\n")
                    } else {
                        sb.append(indent).append("__hooks.setStatic(\"")
                            .append(JavaIdentifierSanitizer.escapeStringLiteral(sym)).append("\", ")
                            .append(readAsBoxed(fn, instr.srcA)).append(");\n")
                    }
                }

                DynamoOpcode.CALL_DIRECT -> {
                    val sym = pool.symbols[instr.symbolIndex]
                    val target = context.resolveDirectCall(sym)
                    if (target != null) {
                        val argsStr = formatTypedCallArgs(fn, instr.argRegs, target.fn.params)
                        val callExpr = "${target.ownerQualifier}.${target.methodName}($argsStr)"
                        if (target.fn.returnType == DynamoType.Void) {
                            sb.append(indent).append(callExpr).append(";\n")
                        } else {
                            emitOptionalDstAssignTyped(sb, fn, instr.dst, callExpr, target.fn.returnType, indent)
                        }
                    } else {
                        val arrExpr = formatBoxedArgsArray(fn, instr.argRegs)
                        val call = "__hooks.callDirect(\"${JavaIdentifierSanitizer.escapeStringLiteral(sym)}\", $arrExpr)"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.CALL_VIRTUAL -> {
                    val methodName = pool.symbols[instr.symbolIndex]
                    val resolvedMethod = resolveKnownMethod(fn, instr.srcA, regThisSources, ownerClass, context, methodName, opts.thisAlias)
                    if (resolvedMethod != null) {
                        val (targetExpr, methodDecl) = resolvedMethod
                        val safeMethod = JavaIdentifierSanitizer.sanitizeIdentifier(methodDecl.name)
                        val argsStr = formatTypedCallArgs(fn, instr.argRegs, methodDecl.function.params)
                        val callExpr = "$targetExpr.$safeMethod($argsStr)"
                        if (methodDecl.function.returnType == DynamoType.Void) {
                            sb.append(indent).append(callExpr).append(";\n")
                        } else {
                            emitOptionalDstAssignTyped(sb, fn, instr.dst, callExpr, methodDecl.function.returnType, indent)
                        }
                    } else {
                        val arrExpr = formatBoxedArgsArray(fn, instr.argRegs)
                        val call = "__hooks.callMethod(${readAsBoxed(fn, instr.srcA)}, \"${JavaIdentifierSanitizer.escapeStringLiteral(methodName)}\", $arrExpr)"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.CALL_METHOD_IC -> {
                    val methodName = pool.symbols[instr.symbolIndex]
                    val arrExpr = formatBoxedArgsArray(fn, instr.argRegs)
                    val call = "__hooks.callMethod(${readAsBoxed(fn, instr.srcA)}, \"${JavaIdentifierSanitizer.escapeStringLiteral(methodName)}\", $arrExpr)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.CALL_DYNAMIC -> {
                    val calleeType = fn.registerTypes[instr.srcA]
                    val arrExpr = formatBoxedArgsArray(fn, instr.argRegs)
                    if (calleeType is DynamoType.FunctionType) {
                        val calleeExpr = JavaTypeMapper.coerceExpr("r${instr.srcA}", calleeType, calleeType)
                        val call = "($calleeExpr).apply($arrExpr)"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    } else {
                        val receiverExpr = if (instr.srcB >= 0) readAsBoxed(fn, instr.srcB) else "null"
                        val call = "__hooks.callDynamic(${readAsBoxed(fn, instr.srcA)}, $receiverExpr, $arrExpr)"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.MAKE_CLOSURE -> {
                    val fnId = pool.symbols[instr.symbolIndex]
                    val nested = fn.nestedFunctions.firstOrNull { it.id == fnId || it.name == fnId }
                    if (nested != null) {
                        val helperName = "__dynamoNested_${JavaIdentifierSanitizer.sanitizeIdentifier(nested.id)}"
                        val capArr = formatBoxedArgsArray(fn, instr.argRegs)
                        val capVar = "__cap_b${blockId}_i${closureCapSeq++}"
                        sb.append(indent).append("final Object[] ").append(capVar).append(" = ").append(capArr).append(";\n")
                        val dstType = fn.registerTypes[instr.dst]
                        val lambdaExpr = if (dstType is DynamoType.FunctionType) {
                            "((java.util.function.Function<Object[], Object>) (__callArgs -> $helperName($capVar, __callArgs)))"
                        } else {
                            "(new com.nexustools.jitdynamo.spi.DynamoCallable() { @Override public Object call(Object __recv, Object... __callArgs) { return $helperName($capVar, __callArgs); } })"
                        }
                        val coerced = JavaTypeMapper.coerceExpr(lambdaExpr, DynamoType.Dynamic, dstType)
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(coerced).append(";\n")
                    } else {
                        val call = "__hooks.loadEnv(\"${JavaIdentifierSanitizer.escapeStringLiteral(fnId)}\")"
                        val coerced = JavaTypeMapper.coerceExpr(call, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(coerced).append(";\n")
                    }
                }

                DynamoOpcode.ALLOC_CELL -> {
                    val initExpr = if (instr.srcA >= 0) readAsBoxed(fn, instr.srcA) else "null"
                    val call = "__hooks.allocCell($initExpr)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.LOAD_CELL -> {
                    val call = "__hooks.loadCell(${readAsBoxed(fn, instr.srcA)})"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.STORE_CELL -> {
                    sb.append(indent).append("__hooks.storeCell(")
                        .append(readAsBoxed(fn, instr.srcA)).append(", ")
                        .append(readAsBoxed(fn, instr.srcB)).append(");\n")
                }

                DynamoOpcode.LOAD_ENV -> {
                    val name = pool.symbols[instr.symbolIndex]
                    val capIdx = fn.captureNames.indexOf(name)
                    val expr = if (hasCaptures && capIdx >= 0) {
                        val byRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
                        val rawCap = "(__captures != null && $capIdx < __captures.length ? __captures[$capIdx] : null)"
                        if (byRef) "__hooks.loadCell($rawCap)" else rawCap
                    } else {
                        "__hooks.loadEnv(\"${JavaIdentifierSanitizer.escapeStringLiteral(name)}\")"
                    }
                    emitOptionalDstAssign(sb, fn, instr.dst, expr, indent)
                }

                DynamoOpcode.STORE_ENV -> {
                    val name = pool.symbols[instr.symbolIndex]
                    val capIdx = fn.captureNames.indexOf(name)
                    val valExpr = readAsBoxed(fn, instr.srcA)
                    if (hasCaptures && capIdx >= 0) {
                        val byRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
                        if (byRef) {
                            sb.append(indent).append("if (__captures != null && ").append(capIdx)
                                .append(" < __captures.length) __hooks.storeCell(__captures[").append(capIdx)
                                .append("], ").append(valExpr).append(");\n")
                        } else {
                            sb.append(indent).append("if (__captures != null && ").append(capIdx)
                                .append(" < __captures.length) __captures[").append(capIdx).append("] = ")
                                .append(valExpr).append(";\n")
                        }
                    } else {
                        sb.append(indent).append("__hooks.storeEnv(\"")
                            .append(JavaIdentifierSanitizer.escapeStringLiteral(name)).append("\", ")
                            .append(valExpr).append(");\n")
                    }
                }

                DynamoOpcode.DEFINE_ENV -> {
                    val name = JavaIdentifierSanitizer.escapeStringLiteral(pool.symbols[instr.symbolIndex])
                    sb.append(indent).append("__hooks.defineEnv(\"").append(name).append("\", ")
                        .append(readAsBoxed(fn, instr.srcA)).append(");\n")
                }

                DynamoOpcode.JUMP -> {
                    if (!isSingleBlock) {
                        val stateVar = if (opts.isGenerator) "__state" else "__bb"
                        val target = if (opts.isGenerator) opts.generatorBlockStartState[instr.targetBlock] else instr.targetBlock
                        sb.append(indent).append(stateVar).append(" = ").append(target).append(";\n")
                        sb.append(indent).append("continue;\n")
                    }
                }

                DynamoOpcode.BRANCH_IF_TRUE -> {
                    val cond = evalConditionExpr(fn, instr.srcA)
                    val stateVar = if (opts.isGenerator) "__state" else "__bb"
                    val t = if (opts.isGenerator) opts.generatorBlockStartState[instr.targetBlock] else instr.targetBlock
                    val f = if (opts.isGenerator) opts.generatorBlockStartState[instr.falseBlock] else instr.falseBlock
                    sb.append(indent).append(stateVar).append(" = (").append(cond).append(") ? ")
                        .append(t).append(" : ").append(f).append(";\n")
                    sb.append(indent).append("continue;\n")
                }

                DynamoOpcode.BRANCH_IF_FALSE -> {
                    val cond = evalConditionExpr(fn, instr.srcA)
                    val stateVar = if (opts.isGenerator) "__state" else "__bb"
                    val t = if (opts.isGenerator) opts.generatorBlockStartState[instr.targetBlock] else instr.targetBlock
                    val f = if (opts.isGenerator) opts.generatorBlockStartState[instr.falseBlock] else instr.falseBlock
                    sb.append(indent).append(stateVar).append(" = (!(").append(cond).append(")) ? ")
                        .append(t).append(" : ").append(f).append(";\n")
                    sb.append(indent).append("continue;\n")
                }

                DynamoOpcode.GUARD_TYPE -> {
                    emitGuardDstAssignmentIfNeeded(sb, opts, instr, indent)
                    val guardCond = buildBranchConditionExpr(opts, instr)
                    val stateVar = if (opts.isGenerator) "__state" else "__bb"
                    val t = if (opts.isGenerator) opts.generatorBlockStartState[instr.targetBlock] else instr.targetBlock
                    val f = if (opts.isGenerator) opts.generatorBlockStartState[instr.falseBlock] else instr.falseBlock
                    sb.append(indent).append(stateVar).append(" = (").append(guardCond).append(") ? ")
                        .append(t).append(" : ").append(f).append(";\n")
                    sb.append(indent).append("continue;\n")
                }

                DynamoOpcode.SWITCH_TABLE -> {
                    val keyExpr = readAsI64(fn, instr.srcA)
                    val stateVar = if (opts.isGenerator) "__state" else "__bb"
                    val defTarget = if (opts.isGenerator) opts.generatorBlockStartState[instr.targetBlock] else instr.targetBlock
                    sb.append(indent).append("long __swKey = ").append(keyExpr).append(";\n")
                    sb.append(indent).append(stateVar).append(" = ").append(defTarget).append(";\n")
                    for (i in instr.switchKeys.indices) {
                        val prefix = if (i == 0) "if" else "else if"
                        val armTarget = if (opts.isGenerator) opts.generatorBlockStartState[instr.switchTargets[i]] else instr.switchTargets[i]
                        sb.append(indent).append(prefix).append(" (__swKey == ").append(instr.switchKeys[i]).append("L) {\n")
                        sb.append(indent).append("    ").append(stateVar).append(" = ").append(armTarget).append(";\n")
                        sb.append(indent).append("}\n")
                    }
                    sb.append(indent).append("continue;\n")
                }

                DynamoOpcode.RETURN -> {
                    if (opts.isGenerator) {
                        sb.append(indent).append("__done = true;\n")
                        sb.append(indent).append("return;\n")
                    } else if (opts.forceNullForVoidReturn && (isConstructor || effectiveReturnType == DynamoType.Void)) {
                        sb.append(indent).append("return null;\n")
                    } else if (isConstructor || effectiveReturnType == DynamoType.Void) {
                        sb.append(indent).append("return;\n")
                    } else if (opts.forceBoxedAsyncReturn) {
                        val boxedTarget = JavaTypeMapper.mapType(effectiveReturnType, boxed = true)
                        val retExpr = JavaTypeMapper.coerceExpr("r${instr.srcA}", fn.registerTypes[instr.srcA], effectiveReturnType)
                        val wrapped = if (effectiveReturnType.isPrimitiveNumeric()) {
                            JavaTypeMapper.coerceExpr(retExpr, effectiveReturnType, DynamoType.Dynamic)
                        } else {
                            retExpr
                        }
                        sb.append(indent).append("return (").append(boxedTarget).append(") (").append(wrapped).append(");\n")
                    } else {
                        val retExpr = JavaTypeMapper.coerceExpr("r${instr.srcA}", fn.registerTypes[instr.srcA], effectiveReturnType)
                        sb.append(indent).append("return ").append(retExpr).append(";\n")
                    }
                }

                DynamoOpcode.RETURN_VOID -> {
                    if (opts.isGenerator) {
                        sb.append(indent).append("__done = true;\n")
                        sb.append(indent).append("return;\n")
                    } else if (opts.forceNullForVoidReturn && (isConstructor || effectiveReturnType == DynamoType.Void)) {
                        sb.append(indent).append("return null;\n")
                    } else if (isConstructor || effectiveReturnType == DynamoType.Void) {
                        sb.append(indent).append("return;\n")
                    } else {
                        sb.append(indent).append("return ").append(JavaTypeMapper.defaultLiteral(effectiveReturnType)).append(";\n")
                    }
                }

                DynamoOpcode.THROW -> {
                    val payload = readAsBoxed(fn, instr.srcA)
                    sb.append(indent).append("Throwable __throwable = __hooks.toThrowable(").append(payload).append(");\n")
                    sb.append(indent).append("if (__throwable instanceof RuntimeException) throw (RuntimeException) __throwable;\n")
                    sb.append(indent).append("if (__throwable instanceof Error) throw (Error) __throwable;\n")
                    sb.append(indent).append("throw new RuntimeException(__throwable);\n")
                }

                DynamoOpcode.CATCH_EXCEPTION -> {
                    val expr = JavaTypeMapper.coerceExpr("__pendingException", DynamoType.Dynamic, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
                    sb.append(indent).append("__pendingException = null;\n")
                }

                DynamoOpcode.YIELD -> {
                    if (opts.isGenerator) {
                        val yExpr = JavaTypeMapper.coerceExpr("r${instr.srcA}", fn.registerTypes[instr.srcA], opts.generatorElemType)
                        val boxedTarget = if (opts.generatorElemType == DynamoType.Void) "Object" else JavaTypeMapper.mapType(opts.generatorElemType, boxed = true)
                        val boxedYExpr = if (opts.generatorElemType.isPrimitiveNumeric()) {
                            JavaTypeMapper.coerceExpr(yExpr, opts.generatorElemType, DynamoType.Dynamic)
                        } else yExpr
                        sb.append(indent).append("__nextValue = (").append(boxedTarget).append(") (").append(boxedYExpr).append(");\n")
                        sb.append(indent).append("__hasNextReady = true;\n")
                        sb.append(indent).append("__state = ").append(nextYieldState).append(";\n")
                        sb.append(indent).append("return;\n")
                    } else {
                        emitOptionalDstAssign(sb, fn, instr.dst, readAsBoxed(fn, instr.srcA), indent)
                    }
                }

                DynamoOpcode.AWAIT -> {
                    val srcBoxed = readAsBoxed(fn, instr.srcA)
                    val tmpName = "__awaitIn_${blockId}"
                    val resName = "__awaitOut_${blockId}"
                    sb.append(indent).append("final Object ").append(tmpName).append(" = ").append(srcBoxed).append(";\n")
                    sb.append(indent).append("final Object ").append(resName).append(";\n")
                    sb.append(indent).append("if (").append(tmpName).append(" instanceof java.util.concurrent.CompletionStage) {\n")
                    sb.append(indent).append("    ").append(resName).append(" = ((java.util.concurrent.CompletionStage<?>) ").append(tmpName).append(").toCompletableFuture().join();\n")
                    sb.append(indent).append("} else if (").append(tmpName).append(" instanceof java.util.concurrent.Future) {\n")
                    sb.append(indent).append("    try { ").append(resName).append(" = ((java.util.concurrent.Future<?>) ").append(tmpName).append(").get(); }\n")
                    sb.append(indent).append("    catch (Exception __awaitEx) { if (__awaitEx instanceof InterruptedException) { Thread.currentThread().interrupt(); } throw new RuntimeException(__awaitEx); }\n")
                    sb.append(indent).append("} else {\n")
                    sb.append(indent).append("    ").append(resName).append(" = __hooks.awaitValue(").append(tmpName).append(");\n")
                    sb.append(indent).append("}\n")
                    emitOptionalDstAssign(sb, fn, instr.dst, resName, indent)
                }

                // ---- Typed unboxed 32-bit integer arithmetic, bitwise, comparison & F64 conversions ----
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
                DynamoOpcode.USHR_I32 -> {
                    val op = when (instr.opcode) {
                        DynamoOpcode.ADD_I32 -> "+"
                        DynamoOpcode.SUB_I32 -> "-"
                        DynamoOpcode.MUL_I32 -> "*"
                        DynamoOpcode.DIV_I32 -> "/"
                        DynamoOpcode.REM_I32 -> "%"
                        DynamoOpcode.AND_I32 -> "&"
                        DynamoOpcode.OR_I32 -> "|"
                        DynamoOpcode.XOR_I32 -> "^"
                        DynamoOpcode.SHL_I32 -> "<<"
                        DynamoOpcode.SHR_I32 -> ">>"
                        else -> ">>>"
                    }
                    val lhs = readAsI32(fn, instr.srcA)
                    val rhs = readAsI32(fn, instr.srcB)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "(($lhs) $op ($rhs))", DynamoType.I32, indent)
                }

                DynamoOpcode.NEG_I32 -> {
                    val src = readAsI32(fn, instr.srcA)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "(-($src))", DynamoType.I32, indent)
                }

                DynamoOpcode.CMP_I32 -> {
                    val op = mapCmpPredicate(instr.predicate)
                    val lhs = readAsI32(fn, instr.srcA)
                    val rhs = readAsI32(fn, instr.srcB)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "(($lhs) $op ($rhs))", DynamoType.Bool, indent)
                }

                DynamoOpcode.CONV_I32_F64 -> {
                    val src = readAsI32(fn, instr.srcA)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "((double) ($src))", DynamoType.F64, indent)
                }

                DynamoOpcode.CONV_F64_I32 -> {
                    val src = readAsF64(fn, instr.srcA)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "((int) ($src))", DynamoType.I32, indent)
                }

                // ---- Bitcasts & branchless select ----
                DynamoOpcode.F64_TO_BITS_I64 -> {
                    val src = readAsF64(fn, instr.srcA)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "Double.doubleToRawLongBits($src)", DynamoType.I64, indent)
                }

                DynamoOpcode.I64_BITS_TO_F64 -> {
                    val src = readAsI64(fn, instr.srcA)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "Double.longBitsToDouble($src)", DynamoType.F64, indent)
                }

                DynamoOpcode.SELECT_I32 -> {
                    val cond = evalConditionExpr(fn, instr.srcC)
                    val tExpr = readAsI32(fn, instr.srcA)
                    val fExpr = readAsI32(fn, instr.srcB)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "(($cond) ? ($tExpr) : ($fExpr))", DynamoType.I32, indent)
                }

                DynamoOpcode.SELECT_I64 -> {
                    val cond = evalConditionExpr(fn, instr.srcC)
                    val tExpr = readAsI64(fn, instr.srcA)
                    val fExpr = readAsI64(fn, instr.srcB)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "(($cond) ? ($tExpr) : ($fExpr))", DynamoType.I64, indent)
                }

                DynamoOpcode.SELECT_F64 -> {
                    val cond = evalConditionExpr(fn, instr.srcC)
                    val tExpr = readAsF64(fn, instr.srcA)
                    val fExpr = readAsF64(fn, instr.srcB)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "(($cond) ? ($tExpr) : ($fExpr))", DynamoType.F64, indent)
                }

                // ---- Hardware & transcendental FP math ----
                DynamoOpcode.SQRT_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.sqrt(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.ABS_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.abs(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.MIN_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.min(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)})", indent)
                DynamoOpcode.MAX_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.max(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)})", indent)
                DynamoOpcode.FLOOR_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.floor(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.CEIL_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.ceil(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.TRUNC_F64 -> {
                    val xExpr = readAsF64(fn, instr.srcA)
                    val expr = "((($xExpr) > 0.0) ? Math.floor($xExpr) : ((($xExpr) < 0.0) ? Math.ceil($xExpr) : ($xExpr)))"
                    emitMathExpr(sb, fn, instr.dst, expr, indent)
                }
                DynamoOpcode.COPYSIGN_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.copySign(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)})", indent)
                DynamoOpcode.FMA_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.fma(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)}, ${readAsF64(fn, instr.srcC)})", indent)
                DynamoOpcode.EXP_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.exp(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.EXPM1_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.expm1(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.LOG_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.log(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.LOG1P_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.log1p(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.POW_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.pow(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)})", indent)
                DynamoOpcode.SIN_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.sin(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.COS_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.cos(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.TANH_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.tanh(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.SINH_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.sinh(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.COSH_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.cosh(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.ATAN2_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.atan2(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)})", indent)
                DynamoOpcode.ERF_F64 -> emitMathExpr(sb, fn, instr.dst, "com.nexustools.jitdynamo.ir.ErfApproximation.INSTANCE.erf(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.HYPOT_F64 -> emitMathExpr(sb, fn, instr.dst, "Math.hypot(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)})", indent)

                // ---- Typed buffer / linear arena memory operations ----
                DynamoOpcode.MEM_LOAD_F64,
                DynamoOpcode.MEM_STORE_F64,
                DynamoOpcode.MEM_LOAD_I32,
                DynamoOpcode.MEM_STORE_I32,
                DynamoOpcode.MEM_LOAD_I64,
                DynamoOpcode.MEM_STORE_I64,
                DynamoOpcode.MEM_LOAD_U8,
                DynamoOpcode.MEM_STORE_U8,
                DynamoOpcode.MEM_COPY,
                DynamoOpcode.MEM_FILL,
                DynamoOpcode.MEM_LEN -> emitJavaMemoryOp(sb, fn, instr, indent)

                DynamoOpcode.UDIV_I32 -> {
                    val expr = "Integer.divideUnsigned(${readAsI32(fn, instr.srcA)}, ${readAsI32(fn, instr.srcB)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.UREM_I32 -> {
                    val expr = "Integer.remainderUnsigned(${readAsI32(fn, instr.srcA)}, ${readAsI32(fn, instr.srcB)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.UDIV_I64 -> {
                    val expr = "Long.divideUnsigned(${readAsI64(fn, instr.srcA)}, ${readAsI64(fn, instr.srcB)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I64, indent)
                }
                DynamoOpcode.UREM_I64 -> {
                    val expr = "Long.remainderUnsigned(${readAsI64(fn, instr.srcA)}, ${readAsI64(fn, instr.srcB)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I64, indent)
                }
                DynamoOpcode.CMP_U32 -> {
                    val op = when (instr.predicate) {
                        DynamoCmpPredicate.EQ -> "=="
                        DynamoCmpPredicate.NE -> "!="
                        DynamoCmpPredicate.LT -> "<"
                        DynamoCmpPredicate.LE -> "<="
                        DynamoCmpPredicate.GT -> ">"
                        DynamoCmpPredicate.GE -> ">="
                    }
                    val expr = "(Integer.compareUnsigned(${readAsI32(fn, instr.srcA)}, ${readAsI32(fn, instr.srcB)}) $op 0)"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.Bool, indent)
                }
                DynamoOpcode.CMP_U64 -> {
                    val op = when (instr.predicate) {
                        DynamoCmpPredicate.EQ -> "=="
                        DynamoCmpPredicate.NE -> "!="
                        DynamoCmpPredicate.LT -> "<"
                        DynamoCmpPredicate.LE -> "<="
                        DynamoCmpPredicate.GT -> ">"
                        DynamoCmpPredicate.GE -> ">="
                    }
                    val expr = "(Long.compareUnsigned(${readAsI64(fn, instr.srcA)}, ${readAsI64(fn, instr.srcB)}) $op 0)"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.Bool, indent)
                }
                DynamoOpcode.F64_TO_F32 -> {
                    val expr = "((double)(float)${readAsF64(fn, instr.srcA)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.F64, indent)
                }
                DynamoOpcode.F32_TO_F64 -> {
                    val expr = "((double)${readAsF64(fn, instr.srcA)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.F64, indent)
                }
                DynamoOpcode.MEM_LOAD_I8 -> {
                    val expr = "__requireDynamoArena().readI8(${formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.MEM_LOAD_I16 -> {
                    val expr = "__requireDynamoArena().readI16(${formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.MEM_LOAD_U16 -> {
                    val expr = "__requireDynamoArena().readU16(${formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.MEM_LOAD_F32 -> {
                    val expr = "((double)__requireDynamoArena().readF32(${formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)}))"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.F64, indent)
                }
                DynamoOpcode.MEM_STORE_I16 -> {
                    sb.append(indent).append("__requireDynamoArena().writeI16(")
                        .append(formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong))
                        .append(", (short)").append(readAsI32(fn, instr.srcC)).append(");\n")
                }
                DynamoOpcode.MEM_STORE_F32 -> {
                    sb.append(indent).append("__requireDynamoArena().writeF32(")
                        .append(formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong))
                        .append(", (float)").append(readAsF64(fn, instr.srcC)).append(");\n")
                }
                DynamoOpcode.MEM_GROW -> {
                    val expr = "__requireDynamoArena().grow(${readAsI32(fn, instr.srcB)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.CALL_INDIRECT_TABLE -> {
                    val arrExpr = formatBoxedArgsArray(fn, instr.argRegs)
                    val call = "__hooks.callDynamic(${readAsBoxed(fn, instr.srcA)}, null, $arrExpr)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.HOST_SYSCALL -> {
                    val target = pool.symbols[instr.symbolIndex]
                    val escapedTarget = JavaIdentifierSanitizer.escapeStringLiteral(target)
                    if (!instr.immBool) {
                        val arrExpr = formatBoxedArgsArray(fn, instr.argRegs)
                        val call = "__hooks.hostSyscall(\"$escapedTarget\", $arrExpr)"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    } else {
                        val capId = (instr.immLong ushr 32).toInt()
                        val opId = instr.immLong.toInt()
                        val reqOffExpr = readAsI32(fn, instr.srcA)
                        val reqLenExpr = readAsI32(fn, instr.srcB)
                        val respOffExpr = readAsI32(fn, instr.srcC)
                        val respCapExpr = readAsI32(fn, instr.argRegs[0])
                        val call = "__hooks.hostSyscallArena(\"$escapedTarget\", $capId, $opId, __requireDynamoArena(), $reqOffExpr, $reqLenExpr, $respOffExpr, $respCapExpr)"
                        emitOptionalDstAssignTyped(sb, fn, instr.dst, call, DynamoType.I32, indent)
                    }
                }
            }
        }
    }

    private fun isDirectArenaType(type: DynamoType?): Boolean =
        type is DynamoType.Ref && (type.fqn == "com.nexustools.jitdynamo.spi.DynamoLinearArena" || type.fqn == "DynamoLinearArena")

    private fun emitMathExpr(sb: StringBuilder, fn: DynamoFunctionDecl, dst: Int, expr: String, indent: String) {
        emitOptionalDstAssignTyped(sb, fn, dst, expr, DynamoType.F64, indent)
    }

    private fun formatJavaArenaByteOffsetExpr(fn: DynamoFunctionDecl, offsetReg: Int, immLong: Long): String {
        val scale = DynamoMemoryFlags.byteScale(immLong)
        val effScale = if (scale > 0) scale else 1
        val idxExpr = readAsI32(fn, offsetReg)
        return if (effScale == 1) idxExpr else "(($idxExpr) * $effScale)"
    }

    private fun formatJavaArrayIndexExpr(fn: DynamoFunctionDecl, offsetReg: Int, immLong: Long, elemBytes: Int): String {
        val scale = DynamoMemoryFlags.byteScale(immLong)
        val idxExpr = readAsI32(fn, offsetReg)
        return when (scale) {
            0, elemBytes -> idxExpr
            1 -> "(($idxExpr) / $elemBytes)"
            else -> "((($idxExpr) * $scale) / $elemBytes)"
        }
    }

    private fun emitJavaMemoryOp(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        instr: DynamoInstruction,
        indent: String
    ) {
        val baseType = if (instr.srcA >= 0) fn.registerTypes[instr.srcA] else null
        when (instr.opcode) {
            DynamoOpcode.MEM_LOAD_F64,
            DynamoOpcode.MEM_LOAD_I32,
            DynamoOpcode.MEM_LOAD_I64,
            DynamoOpcode.MEM_LOAD_U8 -> {
                val (expectedElem, elemBytes, resType, arenaFn, dynHelper) = when (instr.opcode) {
                    DynamoOpcode.MEM_LOAD_F64 -> listOf(DynamoType.F64, 8, DynamoType.F64, "readF64", "__dynamoMemLoadF64")
                    DynamoOpcode.MEM_LOAD_I32 -> listOf(DynamoType.I32, 4, DynamoType.I32, "readI32", "__dynamoMemLoadI32")
                    DynamoOpcode.MEM_LOAD_I64 -> listOf(DynamoType.I64, 8, DynamoType.I64, "readI64", "__dynamoMemLoadI64")
                    else -> listOf(DynamoType.U8, 1, DynamoType.I32, "readU8", "__dynamoMemLoadU8")
                }
                val expectedType = expectedElem as DynamoType
                val bytes = elemBytes as Int
                val outType = resType as DynamoType
                val arenaMethod = arenaFn as String
                val helperName = dynHelper as String
                val expr = when {
                    baseType == null ->
                        "__requireDynamoArena().$arenaMethod(${formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)})"
                    isDirectArenaType(baseType) ->
                        "r${instr.srcA}.$arenaMethod(${formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)})"
                    baseType is DynamoType.ArrayOf && baseType.elementType == expectedType && expectedType != DynamoType.U8 ->
                        "r${instr.srcA}[${formatJavaArrayIndexExpr(fn, instr.srcB, instr.immLong, bytes)}]"
                    baseType is DynamoType.ArrayOf &&
                        (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) &&
                        instr.opcode == DynamoOpcode.MEM_LOAD_U8 ->
                        "(r${instr.srcA}[${formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)}] & 0xFF)"
                    else ->
                        "$helperName(${readAsBoxed(fn, instr.srcA)}, ${readAsI64(fn, instr.srcB)}, ${instr.immLong}L)"
                }
                emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, outType, indent)
            }
            DynamoOpcode.MEM_STORE_F64,
            DynamoOpcode.MEM_STORE_I32,
            DynamoOpcode.MEM_STORE_I64,
            DynamoOpcode.MEM_STORE_U8 -> {
                val (expectedElem, elemBytes, valExpr, arenaFn, dynHelper) = when (instr.opcode) {
                    DynamoOpcode.MEM_STORE_F64 -> listOf(DynamoType.F64, 8, readAsF64(fn, instr.srcC), "writeF64", "__dynamoMemStoreF64")
                    DynamoOpcode.MEM_STORE_I32 -> listOf(DynamoType.I32, 4, readAsI32(fn, instr.srcC), "writeI32", "__dynamoMemStoreI32")
                    DynamoOpcode.MEM_STORE_I64 -> listOf(DynamoType.I64, 8, readAsI64(fn, instr.srcC), "writeI64", "__dynamoMemStoreI64")
                    else -> listOf(DynamoType.U8, 1, readAsI32(fn, instr.srcC), "writeU8", "__dynamoMemStoreU8")
                }
                val expectedType = expectedElem as DynamoType
                val bytes = elemBytes as Int
                val valueStr = valExpr as String
                val arenaMethod = arenaFn as String
                val helperName = dynHelper as String
                when {
                    baseType == null -> sb.append(indent).append("__requireDynamoArena().").append(arenaMethod)
                        .append("(").append(formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong))
                        .append(", ").append(valueStr).append(");\n")
                    isDirectArenaType(baseType) -> sb.append(indent).append("r").append(instr.srcA).append(".").append(arenaMethod)
                        .append("(").append(formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong))
                        .append(", ").append(valueStr).append(");\n")
                    baseType is DynamoType.ArrayOf && baseType.elementType == expectedType && expectedType != DynamoType.U8 ->
                        sb.append(indent).append("r").append(instr.srcA)
                            .append("[").append(formatJavaArrayIndexExpr(fn, instr.srcB, instr.immLong, bytes)).append("] = ")
                            .append(valueStr).append(";\n")
                    baseType is DynamoType.ArrayOf &&
                        (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) &&
                        instr.opcode == DynamoOpcode.MEM_STORE_U8 ->
                        sb.append(indent).append("r").append(instr.srcA)
                            .append("[").append(formatJavaArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)).append("] = (byte) ((")
                            .append(valueStr).append(") & 0xFF);\n")
                    else -> sb.append(indent).append(helperName).append("(").append(readAsBoxed(fn, instr.srcA)).append(", ")
                        .append(readAsI64(fn, instr.srcB)).append(", ").append(instr.immLong).append("L, ")
                        .append(valueStr).append(");\n")
                }
            }
            DynamoOpcode.MEM_COPY -> {
                if (instr.argRegs.isEmpty()) {
                    sb.append(indent).append("__requireDynamoArena().copyRange(")
                        .append(readAsI32(fn, instr.srcA)).append(", ")
                        .append(readAsI32(fn, instr.srcB)).append(", ")
                        .append(readAsI32(fn, instr.srcC)).append(");\n")
                } else {
                    val dstObj = if (instr.srcA >= 0) readAsBoxed(fn, instr.srcA) else "null"
                    val srcObj = if (instr.srcB >= 0) readAsBoxed(fn, instr.srcB) else "null"
                    sb.append(indent).append("__dynamoMemCopy(")
                        .append(dstObj).append(", ").append(readAsI64(fn, instr.argRegs[0])).append(", ")
                        .append(srcObj).append(", ").append(readAsI64(fn, instr.argRegs[1])).append(", ")
                        .append(readAsI64(fn, instr.srcC)).append(");\n")
                }
            }
            DynamoOpcode.MEM_FILL -> {
                val fillExpr = if (instr.argRegs.isNotEmpty()) {
                    "(byte) (${readAsI32(fn, instr.argRegs[0])})"
                } else {
                    "(byte) ${((instr.immLong ushr 8) and 0xFFL).toInt()}"
                }
                when {
                    baseType == null -> sb.append(indent).append("__requireDynamoArena().fillBytes(")
                        .append(readAsI32(fn, instr.srcB)).append(", ").append(readAsI32(fn, instr.srcC))
                        .append(", ").append(fillExpr).append(");\n")
                    isDirectArenaType(baseType) -> sb.append(indent).append("r").append(instr.srcA).append(".fillBytes(")
                        .append(readAsI32(fn, instr.srcB)).append(", ").append(readAsI32(fn, instr.srcC))
                        .append(", ").append(fillExpr).append(");\n")
                    baseType is DynamoType.ArrayOf && (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) -> {
                        val offExpr = readAsI32(fn, instr.srcB)
                        val lenExpr = readAsI32(fn, instr.srcC)
                        sb.append(indent).append("if (").append(lenExpr).append(" > 0) java.util.Arrays.fill(r").append(instr.srcA)
                            .append(", ").append(offExpr).append(", (").append(offExpr).append(") + (").append(lenExpr)
                            .append("), ").append(fillExpr).append(");\n")
                    }
                    else -> sb.append(indent).append("__dynamoMemFill(").append(readAsBoxed(fn, instr.srcA)).append(", ")
                        .append(readAsI64(fn, instr.srcB)).append(", ").append(readAsI64(fn, instr.srcC))
                        .append(", ").append(fillExpr).append(");\n")
                }
            }
            DynamoOpcode.MEM_LEN -> {
                val scale = DynamoMemoryFlags.byteScale(instr.immLong)
                val rawExpr = when {
                    baseType == null -> "(long) __requireDynamoArena().getByteLength()"
                    isDirectArenaType(baseType) -> "(long) r${instr.srcA}.getByteLength()"
                    baseType is DynamoType.ArrayOf -> {
                        val elemBytes = when (baseType.elementType) {
                            DynamoType.F64, DynamoType.I64 -> 8L
                            DynamoType.I32, DynamoType.F32 -> 4L
                            DynamoType.I16 -> 2L
                            else -> 1L
                        }
                        if (elemBytes == 1L) "(long) r${instr.srcA}.length" else "(((long) r${instr.srcA}.length) * ${elemBytes}L)"
                    }
                    else -> "__dynamoMemLen(${readAsBoxed(fn, instr.srcA)}, ${instr.immLong}L)"
                }
                val finalExpr = if (scale > 1 && baseType !is DynamoType.Dynamic && baseType?.isIntegerLike() != true) {
                    "(($rawExpr) / ${scale}L)"
                } else {
                    rawExpr
                }
                emitOptionalDstAssignTyped(sb, fn, instr.dst, finalExpr, DynamoType.I64, indent)
            }
            else -> Unit
        }
    }

    private fun emitGuardDstAssignmentIfNeeded(
        sb: StringBuilder,
        opts: EmitBodyOptions,
        instr: DynamoInstruction,
        indent: String
    ) {
        if (instr.opcode == DynamoOpcode.GUARD_TYPE && instr.dst >= 0 && instr.dst != instr.srcA) {
            val expr = JavaTypeMapper.coerceExpr("r${instr.srcA}", opts.fn.registerTypes[instr.srcA], opts.fn.registerTypes[instr.dst])
            sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append(";\n")
        }
    }

    private fun buildBranchConditionExpr(opts: EmitBodyOptions, instr: DynamoInstruction): String = when (instr.opcode) {
        DynamoOpcode.BRANCH_IF_TRUE -> evalConditionExpr(opts.fn, instr.srcA)
        DynamoOpcode.BRANCH_IF_FALSE -> "!(${evalConditionExpr(opts.fn, instr.srcA)})"
        DynamoOpcode.GUARD_TYPE -> buildJavaGuardExpr(opts.fn, instr.srcA, instr.typeArg ?: DynamoType.Dynamic, opts.context)
        else -> "false"
    }

    private fun inlineCmpExpr(fn: DynamoFunctionDecl, cmpInstr: DynamoInstruction): String {
        val op = mapCmpPredicate(cmpInstr.predicate)
        return when (cmpInstr.opcode) {
            DynamoOpcode.CMP_I32 -> "((${readAsI32(fn, cmpInstr.srcA)}) $op (${readAsI32(fn, cmpInstr.srcB)}))"
            DynamoOpcode.CMP_I64 -> "((${readAsI64(fn, cmpInstr.srcA)}) $op (${readAsI64(fn, cmpInstr.srcB)}))"
            else -> "((${readAsF64(fn, cmpInstr.srcA)}) $op (${readAsF64(fn, cmpInstr.srcB)}))"
        }
    }

    private fun buildJavaGuardExpr(
        fn: DynamoFunctionDecl,
        reg: Int,
        targetType: DynamoType,
        context: ModuleEmitContext
    ): String {
        val boxed = readAsBoxed(fn, reg)
        return buildJavaGuardExprOnBoxed(boxed, targetType, context)
    }

    private fun buildJavaGuardExprOnBoxed(
        boxedExpr: String,
        targetType: DynamoType,
        context: ModuleEmitContext
    ): String = when (targetType) {
        DynamoType.Void -> "(($boxedExpr) == null)"
        DynamoType.Dynamic -> "true"
        DynamoType.Bool -> "((($boxedExpr)) instanceof Boolean)"
        DynamoType.I8 -> "((($boxedExpr)) instanceof Byte)"
        DynamoType.U8 -> "((($boxedExpr)) instanceof Byte || ((($boxedExpr)) instanceof Integer && ((Integer) ($boxedExpr)) >= 0 && ((Integer) ($boxedExpr)) <= 255))"
        DynamoType.I16 -> "((($boxedExpr)) instanceof Short || (($boxedExpr)) instanceof Byte)"
        DynamoType.I32 -> "((($boxedExpr)) instanceof Integer || (($boxedExpr)) instanceof Short || (($boxedExpr)) instanceof Byte)"
        DynamoType.I64 -> "((($boxedExpr)) instanceof Long || (($boxedExpr)) instanceof Integer || (($boxedExpr)) instanceof Short || (($boxedExpr)) instanceof Byte)"
        DynamoType.F32 -> "((($boxedExpr)) instanceof Float)"
        DynamoType.F64 -> "((($boxedExpr)) instanceof Double || (($boxedExpr)) instanceof Float)"
        DynamoType.Str -> "((($boxedExpr)) instanceof String)"
        is DynamoType.ArrayOf -> "((($boxedExpr)) instanceof Object[] || (($boxedExpr)) instanceof java.util.List || (($boxedExpr)) instanceof int[] || (($boxedExpr)) instanceof long[] || (($boxedExpr)) instanceof double[] || (($boxedExpr)) instanceof byte[] || (($boxedExpr)) instanceof boolean[])"
        is DynamoType.MapOf -> "((($boxedExpr)) instanceof java.util.Map)"
        is DynamoType.ByRef -> "(($boxedExpr) != null)"
        is DynamoType.Nullable -> "(($boxedExpr) == null || ${buildJavaGuardExprOnBoxed(boxedExpr, targetType.inner, context)})"
        is DynamoType.Union -> if (targetType.types.isEmpty()) "false" else {
            "(" + targetType.types.joinToString(" || ") { buildJavaGuardExprOnBoxed(boxedExpr, it, context) } + ")"
        }
        is DynamoType.Ref -> {
            val resolved = resolveKnownJavaInstanceOfType(targetType.fqn, context)
            if (resolved != null) {
                "(((Object) ($boxedExpr)) instanceof $resolved)"
            } else {
                "__hooks.matchesGuardType($boxedExpr, ${JavaTypeMapper.dynamoTypeExpr(targetType)})"
            }
        }
        is DynamoType.GenericRef -> {
            val resolved = resolveKnownJavaInstanceOfType(targetType.fqn, context)
            if (resolved != null) {
                "(((Object) ($boxedExpr)) instanceof $resolved)"
            } else {
                "__hooks.matchesGuardType($boxedExpr, ${JavaTypeMapper.dynamoTypeExpr(targetType)})"
            }
        }
        is DynamoType.Tuple, is DynamoType.FunctionType, is DynamoType.TypeVar ->
            "__hooks.matchesGuardType($boxedExpr, ${JavaTypeMapper.dynamoTypeExpr(targetType)})"
    }

    private fun buildCatchMatchExpr(
        payloadExpr: String,
        catchTypeFqn: String?,
        context: ModuleEmitContext
    ): String {
        if (catchTypeFqn == null) return "true"
        val knownType = resolveKnownJavaInstanceOfType(catchTypeFqn, context)
        return if (knownType != null) {
            "(((Object) $payloadExpr) instanceof $knownType)"
        } else {
            "__hooks.matchesExceptionType($payloadExpr, \"${JavaIdentifierSanitizer.escapeStringLiteral(catchTypeFqn)}\")"
        }
    }

    private fun isKnownJavaThrowableType(fqn: String?, context: ModuleEmitContext): String? {
        if (fqn == null) return null
        val normalized = when (fqn) {
            "Throwable", "kotlin.Throwable", "java.lang.Throwable" -> "Throwable"
            "Exception", "kotlin.Exception", "java.lang.Exception" -> "Exception"
            "RuntimeException", "kotlin.RuntimeException", "java.lang.RuntimeException" -> "RuntimeException"
            "IllegalStateException", "kotlin.IllegalStateException", "java.lang.IllegalStateException" -> "IllegalStateException"
            "IllegalArgumentException", "kotlin.IllegalArgumentException", "java.lang.IllegalArgumentException" -> "IllegalArgumentException"
            "NullPointerException", "kotlin.NullPointerException", "java.lang.NullPointerException" -> "NullPointerException"
            "IndexOutOfBoundsException", "kotlin.IndexOutOfBoundsException", "java.lang.IndexOutOfBoundsException" -> "IndexOutOfBoundsException"
            "UnsupportedOperationException", "kotlin.UnsupportedOperationException", "java.lang.UnsupportedOperationException" -> "UnsupportedOperationException"
            "ArithmeticException", "java.lang.ArithmeticException" -> "ArithmeticException"
            "Error", "kotlin.Error", "java.lang.Error" -> "Error"
            "java.io.IOException", "IOException" -> "java.io.IOException"
            else -> null
        }
        if (normalized != null) return normalized

        var cur = context.findClass(fqn)
        val visited = HashSet<String>()
        while (cur != null && visited.add(cur.qualifiedName)) {
            val sup = cur.superClass ?: break
            if (isKnownJavaThrowableType(sup, context) != null) {
                return context.qualifyClass(context.findClass(fqn)!!)
            }
            cur = context.findClass(sup)
        }
        return null
    }

    private fun resolveKnownJavaInstanceOfType(fqn: String, context: ModuleEmitContext): String? {
        context.findClass(fqn)?.let { return context.qualifyClass(it) }
        context.findInterface(fqn)?.let { return context.qualifyInterface(it) }
        context.findEnum(fqn)?.let { return context.qualifyEnum(it) }
        return when (fqn) {
            "String", "kotlin.String", "java.lang.String" -> "String"
            "Int", "kotlin.Int", "java.lang.Integer" -> "Integer"
            "Long", "kotlin.Long", "java.lang.Long" -> "Long"
            "Double", "kotlin.Double", "java.lang.Double" -> "Double"
            "Float", "kotlin.Float", "java.lang.Float" -> "Float"
            "Short", "kotlin.Short", "java.lang.Short" -> "Short"
            "Byte", "kotlin.Byte", "java.lang.Byte" -> "Byte"
            "Boolean", "kotlin.Boolean", "java.lang.Boolean" -> "Boolean"
            "Throwable", "kotlin.Throwable", "java.lang.Throwable" -> "Throwable"
            "Exception", "kotlin.Exception", "java.lang.Exception" -> "Exception"
            "RuntimeException", "kotlin.RuntimeException", "java.lang.RuntimeException" -> "RuntimeException"
            "IllegalStateException", "kotlin.IllegalStateException", "java.lang.IllegalStateException" -> "IllegalStateException"
            "IllegalArgumentException", "kotlin.IllegalArgumentException", "java.lang.IllegalArgumentException" -> "IllegalArgumentException"
            "NullPointerException", "kotlin.NullPointerException", "java.lang.NullPointerException" -> "NullPointerException"
            "IndexOutOfBoundsException", "kotlin.IndexOutOfBoundsException", "java.lang.IndexOutOfBoundsException" -> "IndexOutOfBoundsException"
            "UnsupportedOperationException", "kotlin.UnsupportedOperationException", "java.lang.UnsupportedOperationException" -> "UnsupportedOperationException"
            "ArithmeticException", "java.lang.ArithmeticException" -> "ArithmeticException"
            "Error", "kotlin.Error", "java.lang.Error" -> "Error"
            "java.io.IOException", "IOException" -> "java.io.IOException"
            "java.io.Serializable" -> "java.io.Serializable"
            "java.util.List", "kotlin.collections.List", "kotlin.collections.MutableList" -> "java.util.List"
            "java.util.Map", "kotlin.collections.Map", "kotlin.collections.MutableMap" -> "java.util.Map"
            "java.util.Set", "kotlin.collections.Set", "kotlin.collections.MutableSet" -> "java.util.Set"
            else -> null
        }
    }

    private fun guardNeedsHooks(type: DynamoType, context: ModuleEmitContext): Boolean = when (type) {
        DynamoType.Void, DynamoType.Dynamic, DynamoType.Bool, DynamoType.I8, DynamoType.U8,
        DynamoType.I16, DynamoType.I32, DynamoType.I64, DynamoType.F32, DynamoType.F64,
        DynamoType.Str, is DynamoType.ArrayOf, is DynamoType.MapOf, is DynamoType.ByRef -> false
        is DynamoType.Nullable -> guardNeedsHooks(type.inner, context)
        is DynamoType.Union -> type.types.any { guardNeedsHooks(it, context) }
        is DynamoType.Ref -> resolveKnownJavaInstanceOfType(type.fqn, context) == null
        is DynamoType.GenericRef -> resolveKnownJavaInstanceOfType(type.fqn, context) == null
        is DynamoType.Tuple, is DynamoType.FunctionType, is DynamoType.TypeVar -> true
    }

    private fun functionNeedsHooks(
        fn: DynamoFunctionDecl,
        context: ModuleEmitContext,
        ownerClass: DynamoClassDecl?
    ): Boolean {
        if (fn.tryRegions.any { r ->
                r.catchTypeFqn != null && resolveKnownJavaInstanceOfType(r.catchTypeFqn!!, context) == null
            }
        ) {
            return true
        }
        if (fn.tryRegions.isNotEmpty()) {
            val hasThrowOrTry = fn.blocks.any { b ->
                b.instructions.any { it.opcode == DynamoOpcode.THROW || it.opcode == DynamoOpcode.CATCH_EXCEPTION }
            }
            if (hasThrowOrTry && fn.tryRegions.any { it.catchTypeFqn == null || isKnownJavaThrowableType(it.catchTypeFqn, context) == null }) {
                return true
            }
        }
        for (block in fn.blocks) {
            for (instr in block.instructions) {
                when (instr.opcode) {
                    DynamoOpcode.DYN_ADD,
                    DynamoOpcode.DYN_SUB,
                    DynamoOpcode.DYN_MUL,
                    DynamoOpcode.DYN_DIV,
                    DynamoOpcode.DYN_MOD,
                    DynamoOpcode.DYN_POW,
                    DynamoOpcode.DYN_CONCAT,
                    DynamoOpcode.STR_CONCAT_N,
                    DynamoOpcode.DYN_BIT_AND,
                    DynamoOpcode.DYN_BIT_OR,
                    DynamoOpcode.DYN_BIT_XOR,
                    DynamoOpcode.DYN_SHL,
                    DynamoOpcode.DYN_SHR,
                    DynamoOpcode.DYN_USHR,
                    DynamoOpcode.DYN_EQ,
                    DynamoOpcode.DYN_NE,
                    DynamoOpcode.DYN_STRICT_EQ,
                    DynamoOpcode.DYN_STRICT_NE,
                    DynamoOpcode.DYN_LT,
                    DynamoOpcode.DYN_LE,
                    DynamoOpcode.DYN_GT,
                    DynamoOpcode.DYN_GE,
                    DynamoOpcode.DYN_SPACESHIP,
                    DynamoOpcode.DYN_NEG,
                    DynamoOpcode.DYN_POS,
                    DynamoOpcode.DYN_BIT_NOT,
                    DynamoOpcode.DYN_NOT,
                    DynamoOpcode.DYN_TO_BOOL,
                    DynamoOpcode.DYN_TYPEOF,
                    DynamoOpcode.LOAD_PRECOMPILED_REGEX,
                    DynamoOpcode.LOAD_FORMAT_TEMPLATE,
                    DynamoOpcode.LOAD_PRECOMPILED_OBJECT,
                    DynamoOpcode.NEW_OBJECT,
                    DynamoOpcode.CONSTRUCT,
                    DynamoOpcode.GET_PROP_IC,
                    DynamoOpcode.SET_PROP_IC,
                    DynamoOpcode.DELETE_PROP,
                    DynamoOpcode.DELETE_INDEX,
                    DynamoOpcode.CALL_METHOD_IC,
                    DynamoOpcode.CALL_DYNAMIC,
                    DynamoOpcode.ALLOC_CELL,
                    DynamoOpcode.LOAD_CELL,
                    DynamoOpcode.STORE_CELL,
                    DynamoOpcode.DEFINE_ENV,
                    DynamoOpcode.THROW,
                    DynamoOpcode.AWAIT,
                    DynamoOpcode.HOST_SYSCALL -> return true
                    DynamoOpcode.DYN_INSTANCEOF -> {
                        val sym = if (instr.symbolIndex >= 0) fn.constantPool.symbols[instr.symbolIndex] else null
                        if (sym == null || resolveKnownJavaInstanceOfType(sym, context) == null) return true
                    }
                    DynamoOpcode.DYN_CAST -> {
                        val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                        val resolved = when (targetType) {
                            is DynamoType.Ref -> resolveKnownJavaInstanceOfType(targetType.fqn, context)
                            is DynamoType.GenericRef -> resolveKnownJavaInstanceOfType(targetType.fqn, context)
                            else -> null
                        }
                        if (resolved == null) return true
                    }
                    DynamoOpcode.GUARD_TYPE -> {
                        val targetType = instr.typeArg ?: DynamoType.Dynamic
                        if (guardNeedsHooks(targetType, context)) return true
                    }
                    DynamoOpcode.LOAD_ENV, DynamoOpcode.STORE_ENV -> {
                        val name = fn.constantPool.symbols[instr.symbolIndex]
                        val capIdx = fn.captureNames.indexOf(name)
                        if (capIdx < 0 || (fn.captureIsByRef.getOrNull(capIdx) == true)) {
                            return true
                        }
                    }
                    DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE -> {
                        val t = fn.registerTypes[instr.srcA]
                        if (!t.isPrimitiveNumeric()) return true
                    }
                    DynamoOpcode.NEW_ARRAY -> {
                        if (fn.registerTypes[instr.dst] !is DynamoType.ArrayOf) return true
                    }
                    DynamoOpcode.GET_INDEX, DynamoOpcode.SET_INDEX -> {
                        if (fn.registerTypes[instr.srcA] !is DynamoType.ArrayOf) return true
                    }
                    DynamoOpcode.NEW_INSTANCE -> {
                        val clsName = fn.constantPool.symbols[instr.symbolIndex]
                        val direct = context.findClass(clsName)
                        if (direct == null || direct.constructors.none { it.function.params.size == instr.argRegs.size }) {
                            return true
                        }
                    }
                    DynamoOpcode.CALL_DIRECT -> {
                        val sym = fn.constantPool.symbols[instr.symbolIndex]
                        if (context.resolveDirectCall(sym) == null) return true
                    }
                    DynamoOpcode.GET_STATIC, DynamoOpcode.SET_STATIC -> {
                        val sym = fn.constantPool.symbols[instr.symbolIndex]
                        if (context.resolveStaticField(sym) == null) return true
                    }
                    DynamoOpcode.GET_FIELD, DynamoOpcode.SET_FIELD -> {
                        val fieldName = fn.constantPool.symbols[instr.symbolIndex]
                        val regType = fn.registerTypes[instr.srcA]
                        val hasKnown = (ownerClass != null && ownerClass.fields.any { it.name == fieldName }) ||
                            (regType is DynamoType.Ref && context.findClass(regType.fqn)?.fields?.any { it.name == fieldName } == true)
                        if (!hasKnown) return true
                    }
                    DynamoOpcode.CALL_VIRTUAL -> {
                        val methodName = fn.constantPool.symbols[instr.symbolIndex]
                        val regType = fn.registerTypes[instr.srcA]
                        val hasKnown = (ownerClass != null && ownerClass.methods.any { it.name == methodName }) ||
                            (regType is DynamoType.Ref && context.findMethodOnType(regType.fqn, methodName) != null)
                        if (!hasKnown) return true
                    }
                    else -> Unit
                }
            }
        }
        if (fn.tryRegions.isNotEmpty()) return true
        return fn.nestedFunctions.any { functionNeedsHooks(it, context, ownerClass) }
    }

    private fun computeThisSourceRegs(fn: DynamoFunctionDecl, isStatic: Boolean): HashSet<Int> {
        val regThisSources = HashSet<Int>()
        for (b in fn.blocks) {
            for (ins in b.instructions) {
                if (ins.opcode == DynamoOpcode.LOAD_THIS && !isStatic && ins.dst >= 0) {
                    regThisSources.add(ins.dst)
                } else if (ins.opcode == DynamoOpcode.MOVE && ins.srcA in regThisSources && ins.dst >= 0) {
                    regThisSources.add(ins.dst)
                }
            }
        }
        return regThisSources
    }

    private fun resolveKnownField(
        fn: DynamoFunctionDecl,
        srcReg: Int,
        regThisSources: Set<Int>,
        ownerClass: DynamoClassDecl?,
        context: ModuleEmitContext,
        fieldName: String,
        thisAlias: String
    ): Pair<String, DynamoFieldDecl>? {
        val regType = fn.registerTypes[srcReg]
        if (regType is DynamoType.Ref) {
            val field = context.findClass(regType.fqn)?.fields?.firstOrNull { it.name == fieldName }
            if (field != null) return "r$srcReg" to field
        }
        if (srcReg in regThisSources && ownerClass != null) {
            val field = ownerClass.fields.firstOrNull { it.name == fieldName }
            if (field != null) return thisAlias to field
        }
        return null
    }

    private fun resolveKnownMethod(
        fn: DynamoFunctionDecl,
        srcReg: Int,
        regThisSources: Set<Int>,
        ownerClass: DynamoClassDecl?,
        context: ModuleEmitContext,
        methodName: String,
        thisAlias: String
    ): Pair<String, DynamoMethodDecl>? {
        val regType = fn.registerTypes[srcReg]
        if (regType is DynamoType.Ref) {
            val method = context.findMethodOnType(regType.fqn, methodName)
            if (method != null) return "r$srcReg" to method
        }
        if (srcReg in regThisSources && ownerClass != null) {
            val method = ownerClass.methods.firstOrNull { it.name == methodName }
            if (method != null) return thisAlias to method
        }
        return null
    }

    private fun emitOptionalDstAssign(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        dst: Int,
        expr: String,
        indent: String
    ) {
        if (dst >= 0) {
            val coerced = JavaTypeMapper.coerceExpr(expr, DynamoType.Dynamic, fn.registerTypes[dst])
            sb.append(indent).append("r").append(dst).append(" = ").append(coerced).append(";\n")
        } else {
            sb.append(indent).append(expr).append(";\n")
        }
    }

    private fun emitOptionalDstAssignTyped(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        dst: Int,
        expr: String,
        exprType: DynamoType,
        indent: String
    ) {
        if (dst >= 0) {
            val coerced = JavaTypeMapper.coerceExpr(expr, exprType, fn.registerTypes[dst])
            sb.append(indent).append("r").append(dst).append(" = ").append(coerced).append(";\n")
        } else {
            sb.append(indent).append(expr).append(";\n")
        }
    }

    private fun readAsI32(fn: DynamoFunctionDecl, reg: Int): String =
        JavaTypeMapper.coerceExpr("r$reg", fn.registerTypes[reg], DynamoType.I32)

    private fun readAsI64(fn: DynamoFunctionDecl, reg: Int): String =
        JavaTypeMapper.coerceExpr("r$reg", fn.registerTypes[reg], DynamoType.I64)

    private fun readAsF64(fn: DynamoFunctionDecl, reg: Int): String =
        JavaTypeMapper.coerceExpr("r$reg", fn.registerTypes[reg], DynamoType.F64)

    private fun readAsBoxed(fn: DynamoFunctionDecl, reg: Int): String =
        JavaTypeMapper.coerceExpr("r$reg", fn.registerTypes[reg], DynamoType.Dynamic)

    private fun evalConditionExpr(fn: DynamoFunctionDecl, reg: Int): String {
        val regType = fn.registerTypes[reg]
        return when {
            regType == DynamoType.Bool -> "r$reg"
            regType.isIntegerLike() -> "r$reg != 0"
            regType == DynamoType.F32 -> "(r$reg != 0.0f && !Float.isNaN(r$reg))"
            regType == DynamoType.F64 -> "(r$reg != 0.0 && !Double.isNaN(r$reg))"
            else -> "__hooks.isTruthy(r$reg)"
        }
    }

    private fun formatBoxedArgsArray(fn: DynamoFunctionDecl, argRegs: IntArray): String {
        if (argRegs.isEmpty()) return "new Object[0]"
        val elems = argRegs.joinToString(", ") { readAsBoxed(fn, it) }
        return "new Object[] { $elems }"
    }

    private fun formatTypedCallArgs(
        fn: DynamoFunctionDecl,
        argRegs: IntArray,
        params: List<DynamoParamDecl>
    ): String {
        return argRegs.indices.joinToString(", ") { i ->
            val reg = argRegs[i]
            val targetType = params.getOrNull(i)?.type ?: DynamoType.Dynamic
            JavaTypeMapper.coerceExpr("r$reg", fn.registerTypes[reg], targetType)
        }
    }

    private fun formatParamList(params: List<DynamoParamDecl>, allowVararg: Boolean = true): String {
        return params.mapIndexed { idx, param ->
            val pName = JavaIdentifierSanitizer.sanitizeIdentifier(param.name.ifEmpty { "p$idx" })
            val isLastVararg = allowVararg && param.isVariadic && idx == params.lastIndex
            val pType = if (isLastVararg) {
                val rawType = param.type
                val elemType = if (rawType is DynamoType.ArrayOf) rawType.elementType else rawType
                "${JavaTypeMapper.mapVariableType(elemType)}..."
            } else {
                JavaTypeMapper.mapVariableType(param.type)
            }
            val annPrefix = if (param.annotations.isEmpty()) {
                ""
            } else {
                param.annotations.joinToString(" ") { formatInlineAnnotation(it) } + " "
            }
            "$annPrefix$pType $pName"
        }.joinToString(", ")
    }

    private fun firstTrailingDefaultIndex(params: List<DynamoParamDecl>): Int {
        var idx = params.size
        for (i in params.lastIndex downTo 0) {
            if (params[i].hasDefaultValue && !params[i].isVariadic) {
                idx = i
            } else {
                break
            }
        }
        return idx
    }

    private fun formatDefaultForwardArgs(params: List<DynamoParamDecl>, suppliedCount: Int): String =
        params.mapIndexed { idx, param ->
            if (idx < suppliedCount) {
                JavaIdentifierSanitizer.sanitizeIdentifier(param.name.ifEmpty { "p$idx" })
            } else {
                formatLiteral(param.defaultValue, param.type)
            }
        }.joinToString(", ")

    private fun emitDefaultValueOverloads(
        sb: StringBuilder,
        vis: String,
        isStatic: Boolean,
        isFinal: Boolean,
        methodName: String,
        retType: String,
        params: List<DynamoParamDecl>,
        indent: String
    ) {
        val firstDef = firstTrailingDefaultIndex(params)
        if (firstDef !in 0 until params.size) return
        for (arity in (params.size - 1) downTo firstDef) {
            val subParams = formatParamList(params.take(arity), allowVararg = false)
            val callArgs = formatDefaultForwardArgs(params, arity)
            sb.append("\n").append(indent)
            if (vis.isNotEmpty()) sb.append(vis).append(" ")
            if (isStatic) sb.append("static ")
            if (isFinal && !isStatic) sb.append("final ")
            sb.append(retType).append(" ").append(methodName).append("(").append(subParams).append(") {\n")
            if (retType == "void") {
                sb.append(indent).append("    ").append(methodName).append("(").append(callArgs).append(");\n")
            } else {
                sb.append(indent).append("    return ").append(methodName).append("(").append(callArgs).append(");\n")
            }
            sb.append(indent).append("}\n")
        }
    }

    private fun emitDefaultValueInterfaceOverloads(
        sb: StringBuilder,
        methodName: String,
        retType: String,
        params: List<DynamoParamDecl>,
        indent: String
    ) {
        val firstDef = firstTrailingDefaultIndex(params)
        if (firstDef !in 0 until params.size) return
        for (arity in (params.size - 1) downTo firstDef) {
            val subParams = formatParamList(params.take(arity), allowVararg = false)
            val callArgs = formatDefaultForwardArgs(params, arity)
            sb.append(indent).append("default ").append(retType).append(" ").append(methodName)
                .append("(").append(subParams).append(") {\n")
            if (retType == "void") {
                sb.append(indent).append("    ").append(methodName).append("(").append(callArgs).append(");\n")
            } else {
                sb.append(indent).append("    return ").append(methodName).append("(").append(callArgs).append(");\n")
            }
            sb.append(indent).append("}\n")
        }
    }

    private fun mapEffectiveReturnType(returnType: DynamoType, isAsync: Boolean, isGenerator: Boolean): String = when {
        isGenerator -> {
            val boxed = if (returnType == DynamoType.Void) "Object" else JavaTypeMapper.mapType(returnType, boxed = true)
            "java.util.Iterator<$boxed>"
        }
        isAsync -> {
            val boxed = if (returnType == DynamoType.Void) "Void" else JavaTypeMapper.mapType(returnType, boxed = true)
            "java.util.concurrent.CompletableFuture<$boxed>"
        }
        else -> JavaTypeMapper.mapType(returnType)
    }

    private fun mapTypeVisibility(visibility: DynamoVisibility, isNested: Boolean): String = when (visibility) {
        DynamoVisibility.PUBLIC -> "public "
        DynamoVisibility.PROTECTED -> if (isNested) "protected " else "public "
        DynamoVisibility.PRIVATE -> if (isNested) "private " else ""
        DynamoVisibility.INTERNAL -> ""
    }

    private fun mapMemberVisibility(visibility: DynamoVisibility): String = when (visibility) {
        DynamoVisibility.PUBLIC -> "public"
        DynamoVisibility.PROTECTED -> "protected"
        DynamoVisibility.PRIVATE -> "private"
        DynamoVisibility.INTERNAL -> ""
    }

    private fun emitDocComment(sb: StringBuilder, docComment: String?, indent: String) {
        if (docComment.isNullOrBlank()) return
        val safe = docComment.trim().replace("*/", "* /")
        val lines = safe.lines()
        if (lines.size == 1) {
            sb.append(indent).append("/** ").append(lines[0]).append(" */\n")
        } else {
            sb.append(indent).append("/**\n")
            for (line in lines) {
                sb.append(indent).append(" * ").append(line).append("\n")
            }
            sb.append(indent).append(" */\n")
        }
    }

    private fun emitAnnotations(sb: StringBuilder, annotations: List<DynamoAnnotation>, indent: String) {
        for (ann in annotations) {
            sb.append(indent).append(formatInlineAnnotation(ann)).append("\n")
        }
    }

    private fun formatInlineAnnotation(ann: DynamoAnnotation): String {
        val fqn = JavaIdentifierSanitizer.sanitizeQualifiedTypeName(ann.fqn)
        if (ann.arguments.isEmpty()) return "@$fqn"
        val args = ann.arguments.entries.joinToString(", ") { (k, v) ->
            val key = JavaIdentifierSanitizer.sanitizeIdentifier(k)
            "$key = ${formatAnyLiteral(v)}"
        }
        return "@$fqn($args)"
    }

    private fun sanitizeTypeRef(raw: String): String {
        val trimmed = raw.trim()
        val lt = trimmed.indexOf('<')
        if (lt < 0 || !trimmed.endsWith('>')) {
            return JavaIdentifierSanitizer.sanitizeQualifiedTypeName(trimmed)
        }
        val base = JavaIdentifierSanitizer.sanitizeQualifiedTypeName(trimmed.substring(0, lt))
        val inner = trimmed.substring(lt + 1, trimmed.length - 1)
        val args = splitTopLevelTypeArgs(inner).joinToString(", ") { sanitizeTypeRef(it) }
        return "$base<$args>"
    }

    private fun splitTopLevelTypeArgs(raw: String): List<String> {
        val result = ArrayList<String>()
        var depth = 0
        var start = 0
        for (i in raw.indices) {
            when (raw[i]) {
                '<' -> depth++
                '>' -> depth--
                ',' -> if (depth == 0) {
                    result.add(raw.substring(start, i))
                    start = i + 1
                }
            }
        }
        result.add(raw.substring(start))
        return result
    }

    private fun mapCmpPredicate(predicate: DynamoCmpPredicate): String = when (predicate) {
        DynamoCmpPredicate.EQ -> "=="
        DynamoCmpPredicate.NE -> "!="
        DynamoCmpPredicate.LT -> "<"
        DynamoCmpPredicate.LE -> "<="
        DynamoCmpPredicate.GT -> ">"
        DynamoCmpPredicate.GE -> ">="
    }

    private fun enumValueEqualsExpr(lhs: String, rhs: String, backingType: DynamoType): String = when (backingType) {
        DynamoType.Bool, DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.I64 -> "$lhs == $rhs"
        DynamoType.F32 -> "Float.compare($lhs, $rhs) == 0"
        DynamoType.F64 -> "Double.compare($lhs, $rhs) == 0"
        else -> "java.util.Objects.equals($lhs, $rhs)"
    }

    private fun inferConstantType(value: Any?): DynamoType = when (DynamoPlatformNumbers.numericKindOrNull(value)) {
        DynamoNumericKind.BYTE -> DynamoType.I8
        DynamoNumericKind.SHORT -> DynamoType.I16
        DynamoNumericKind.INT -> DynamoType.I32
        DynamoNumericKind.LONG -> DynamoType.I64
        DynamoNumericKind.FLOAT -> DynamoType.F32
        DynamoNumericKind.DOUBLE -> DynamoType.F64
        null -> when (value) {
            is Boolean -> DynamoType.Bool
            is String -> DynamoType.Str
            else -> DynamoType.Dynamic
        }
    }

    private fun formatLiteral(value: Any?, targetType: DynamoType): String {
        if (value == null) return JavaTypeMapper.defaultLiteral(targetType)
        return when (targetType) {
            DynamoType.Bool -> (value as? Boolean ?: (value.toString() == "true")).toString()
            DynamoType.I8 -> "((byte) ${((value as? Number)?.toInt() ?: value.toString().toIntOrNull() ?: 0)})"
            DynamoType.U8 -> (((value as? Number)?.toInt() ?: value.toString().toIntOrNull() ?: 0) and 0xFF).toString()
            DynamoType.I16 -> "((short) ${((value as? Number)?.toInt() ?: value.toString().toIntOrNull() ?: 0)})"
            DynamoType.I32 -> ((value as? Number)?.toInt() ?: value.toString().toIntOrNull() ?: 0).toString()
            DynamoType.I64 -> "${(value as? Number)?.toLong() ?: value.toString().toLongOrNull() ?: 0L}L"
            DynamoType.F32 -> formatFloatLiteral((value as? Number)?.toFloat() ?: value.toString().toFloatOrNull() ?: 0.0f)
            DynamoType.F64 -> formatDoubleLiteral((value as? Number)?.toDouble() ?: value.toString().toDoubleOrNull() ?: 0.0)
            DynamoType.Str -> "\"${JavaIdentifierSanitizer.escapeStringLiteral(value.toString())}\""
            else -> formatAnyLiteral(value)
        }
    }

    private fun formatAnyLiteral(value: Any?): String = when (DynamoPlatformNumbers.numericKindOrNull(value)) {
        DynamoNumericKind.BYTE -> "((byte) ${(value as Number).toInt()})"
        DynamoNumericKind.SHORT -> "((short) ${(value as Number).toInt()})"
        DynamoNumericKind.INT -> (value as Number).toInt().toString()
        DynamoNumericKind.LONG -> "${value as Long}L"
        DynamoNumericKind.FLOAT -> formatFloatLiteral((value as Number).toFloat())
        DynamoNumericKind.DOUBLE -> formatDoubleLiteral((value as Number).toDouble())
        null -> when (value) {
            null -> "null"
            is Boolean -> value.toString()
            is String -> "\"${JavaIdentifierSanitizer.escapeStringLiteral(value)}\""
            is ByteArray -> formatByteArrayLiteral(value)
            is List<*> -> "java.util.Arrays.asList(${value.joinToString(", ") { formatAnyLiteral(it) }})"
            is Map<*, *> -> {
                val strMap = LinkedHashMap<String, Any?>()
                for ((k, v) in value) {
                    if (k != null) strMap[k.toString()] = v
                }
                formatStringAnyMapExpr(strMap)
            }
            else -> "null"
        }
    }

    private fun formatByteArrayLiteral(bytes: ByteArray): String {
        if (bytes.isEmpty()) return "new byte[0]"
        return "new byte[] { ${bytes.joinToString(", ") { "(byte) ${it.toInt()}" }} }"
    }

    private fun formatStringIntMapExpr(map: Map<String, Int>): String {
        if (map.isEmpty()) return "java.util.Collections.<String, Integer>emptyMap()"
        val entries = map.entries.joinToString(", ") { (k, v) ->
            "java.util.Map.entry(\"${JavaIdentifierSanitizer.escapeStringLiteral(k)}\", $v)"
        }
        return "new java.util.LinkedHashMap<>(java.util.Map.ofEntries($entries))"
    }

    private fun formatStringAnyMapExpr(map: Map<String, Any?>): String {
        if (map.isEmpty()) return "java.util.Collections.<String, Object>emptyMap()"
        val puts = map.entries.joinToString("; ") { (k, v) ->
            "__m.put(\"${JavaIdentifierSanitizer.escapeStringLiteral(k)}\", ${formatAnyLiteral(v)})"
        }
        return "new java.util.function.Supplier<java.util.Map<String, Object>>() { public java.util.Map<String, Object> get() { java.util.Map<String, Object> __m = new java.util.LinkedHashMap<>(); $puts; return __m; } }.get()"
    }

    private fun formatJavaCharLiteral(ch: Char): String = when (ch) {
        '\'' -> "'\\''"
        '\\' -> "'\\\\'"
        '\n' -> "'\\n'"
        '\r' -> "'\\r'"
        '\t' -> "'\\t'"
        else -> "'$ch'"
    }

    private fun formatFloatLiteral(value: Float): String = when {
        value.isNaN() -> "Float.NaN"
        value == Float.POSITIVE_INFINITY -> "Float.POSITIVE_INFINITY"
        value == Float.NEGATIVE_INFINITY -> "Float.NEGATIVE_INFINITY"
        else -> "${value}f"
    }

    private fun formatDoubleLiteral(value: Double): String = when {
        value.isNaN() -> "Double.NaN"
        value == Double.POSITIVE_INFINITY -> "Double.POSITIVE_INFINITY"
        value == Double.NEGATIVE_INFINITY -> "Double.NEGATIVE_INFINITY"
        else -> DynamoPlatformNumbers.formatF64Canonical(value)
    }

    private fun fileKey(packageName: String, simpleTypeName: String): String {
        val sanitizedPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
        return if (sanitizedPkg.isEmpty()) {
            "$simpleTypeName.java"
        } else {
            "${sanitizedPkg.replace('.', '/')}/$simpleTypeName.java"
        }
    }

    private data class EmitBodyOptions(
        val fn: DynamoFunctionDecl,
        val ownerClass: DynamoClassDecl?,
        val isStatic: Boolean,
        val isConstructor: Boolean,
        val hasCaptures: Boolean,
        val paramsFromArgsArray: Boolean,
        val effectiveReturnType: DynamoType,
        val forceNullForVoidReturn: Boolean,
        val forceBoxedAsyncReturn: Boolean,
        val isGenerator: Boolean,
        val generatorElemType: DynamoType,
        val generatorBlockStartState: IntArray,
        val thisAlias: String,
        val context: ModuleEmitContext
    )

    private class ResolvedCallTarget(
        val ownerQualifier: String,
        val methodName: String,
        val fn: DynamoFunctionDecl
    )

    private class ModuleEmitContext(val module: DynamoModule) {
        val defaultHooksExpr: String = resolveDefaultHooksExpr(module.defaultHooksFactoryFqn)

        val scriptClassName: String = run {
            val base = JavaIdentifierSanitizer.sanitizeTypeName(
                module.name.ifBlank { "DynamoScript" }.replaceFirstChar { it.uppercaseChar() }
            )
            val existingNames = buildSet {
                module.classes.forEach { add(JavaIdentifierSanitizer.sanitizeTypeName(it.name)) }
                module.interfaces.forEach { add(JavaIdentifierSanitizer.sanitizeTypeName(it.name)) }
                module.enums.forEach { add(JavaIdentifierSanitizer.sanitizeTypeName(it.name)) }
                module.namespaces.forEach { add(JavaIdentifierSanitizer.sanitizeTypeName(it.name)) }
            }
            val cand = "${base}Module"
            if (cand in existingNames) "${base}ScriptModule" else cand
        }

        private val classesByName = LinkedHashMap<String, DynamoClassDecl>()
        private val classQualifiers = LinkedHashMap<DynamoClassDecl, String>()
        private val interfacesByName = LinkedHashMap<String, DynamoInterfaceDecl>()
        private val interfaceQualifiers = LinkedHashMap<DynamoInterfaceDecl, String>()
        private val enumsByName = LinkedHashMap<String, DynamoEnumDecl>()
        private val enumQualifiers = LinkedHashMap<DynamoEnumDecl, String>()
        private val functionsById = LinkedHashMap<String, DynamoFunctionDecl>()
        private val directCalls = LinkedHashMap<String, ResolvedCallTarget>()
        private val staticFields = LinkedHashMap<String, Pair<String, DynamoType>>()

        init {
            for (iface in module.interfaces) {
                registerInterface(iface, qualifiedJavaName(iface.packageName.ifEmpty { module.packageName }, iface.name), null)
            }
            for (en in module.enums) {
                registerEnum(en, qualifiedJavaName(en.packageName.ifEmpty { module.packageName }, en.name), null)
            }
            for (cls in module.classes) {
                registerClass(cls, qualifiedJavaName(cls.packageName.ifEmpty { module.packageName }, cls.name), null)
            }
            for (ns in module.namespaces) {
                val nsQual = qualifiedJavaName(module.packageName, ns.name)
                registerNamespace(ns, nsQual, ns.name)
            }
            val scriptQualifier = qualifiedJavaName(module.packageName, scriptClassName)
            for (fn in module.functions) {
                registerFnById(fn)
                val fName = JavaIdentifierSanitizer.sanitizeIdentifier(fn.name)
                directCalls[fn.id] = ResolvedCallTarget(scriptQualifier, fName, fn)
                if (!directCalls.containsKey(fn.name)) {
                    directCalls[fn.name] = ResolvedCallTarget(scriptQualifier, fName, fn)
                }
            }
            module.topLevelInit?.let { registerFnById(it) }
        }

        private fun registerFnById(fn: DynamoFunctionDecl) {
            functionsById[fn.id] = fn
            for (n in fn.nestedFunctions) registerFnById(n)
        }

        private fun registerInterface(iface: DynamoInterfaceDecl, qualifier: String, nsPrefix: String?) {
            if (iface.name !in interfacesByName) interfacesByName[iface.name] = iface
            interfacesByName[iface.qualifiedName] = iface
            interfacesByName[qualifier] = iface
            if (nsPrefix != null) interfacesByName["$nsPrefix.${iface.name}"] = iface
            interfaceQualifiers[iface] = qualifier
        }

        private fun registerEnum(en: DynamoEnumDecl, qualifier: String, nsPrefix: String?) {
            if (en.name !in enumsByName) enumsByName[en.name] = en
            enumsByName[en.qualifiedName] = en
            enumsByName[qualifier] = en
            if (nsPrefix != null) enumsByName["$nsPrefix.${en.name}"] = en
            enumQualifiers[en] = qualifier
            for (m in en.methods) registerFnById(m.function)
            for (sm in en.staticMethods) {
                registerFnById(sm.function)
                val mName = JavaIdentifierSanitizer.sanitizeIdentifier(sm.name)
                directCalls[sm.function.id] = ResolvedCallTarget(qualifier, mName, sm.function)
                directCalls["${en.name}.${sm.name}"] = ResolvedCallTarget(qualifier, mName, sm.function)
                if (nsPrefix != null) directCalls["$nsPrefix.${en.name}.${sm.name}"] = ResolvedCallTarget(qualifier, mName, sm.function)
            }
        }

        private fun registerClass(cls: DynamoClassDecl, qualifier: String, nsPrefix: String?) {
            if (cls.name !in classesByName) classesByName[cls.name] = cls
            classesByName[cls.qualifiedName] = cls
            classesByName[qualifier] = cls
            if (nsPrefix != null) classesByName["$nsPrefix.${cls.name}"] = cls
            classQualifiers[cls] = qualifier
            for (c in cls.constructors) registerFnById(c.function)
            for (m in cls.methods) registerFnById(m.function)
            for (sf in cls.staticFields) {
                val fName = JavaIdentifierSanitizer.sanitizeIdentifier(sf.name)
                staticFields["${cls.name}.${sf.name}"] = "$qualifier.$fName" to sf.type
                staticFields["${cls.qualifiedName}.${sf.name}"] = "$qualifier.$fName" to sf.type
                if (nsPrefix != null) staticFields["$nsPrefix.${cls.name}.${sf.name}"] = "$qualifier.$fName" to sf.type
            }
            for (sm in cls.staticMethods) {
                registerFnById(sm.function)
                val mName = JavaIdentifierSanitizer.sanitizeIdentifier(sm.name)
                directCalls[sm.function.id] = ResolvedCallTarget(qualifier, mName, sm.function)
                directCalls["${cls.name}.${sm.name}"] = ResolvedCallTarget(qualifier, mName, sm.function)
                directCalls["${cls.qualifiedName}.${sm.name}"] = ResolvedCallTarget(qualifier, mName, sm.function)
                if (nsPrefix != null) directCalls["$nsPrefix.${cls.name}.${sm.name}"] = ResolvedCallTarget(qualifier, mName, sm.function)
            }
            for (nested in cls.nestedClasses) {
                val nestedQual = "$qualifier.${JavaIdentifierSanitizer.sanitizeTypeName(nested.name)}"
                val nestedPrefix = if (nsPrefix == null) cls.name else "$nsPrefix.${cls.name}"
                registerClass(nested, nestedQual, nestedPrefix)
            }
        }

        private fun registerNamespace(ns: DynamoNamespaceDecl, qualifier: String, nsPrefix: String) {
            for (prop in ns.properties) {
                val fName = JavaIdentifierSanitizer.sanitizeIdentifier(prop.name)
                staticFields["$nsPrefix.${prop.name}"] = "$qualifier.$fName" to prop.type
                staticFields["${ns.canonicalName}.${prop.name}"] = "$qualifier.$fName" to prop.type
            }
            for (fn in ns.functions) {
                registerFnById(fn)
                val fName = JavaIdentifierSanitizer.sanitizeIdentifier(fn.name)
                directCalls[fn.id] = ResolvedCallTarget(qualifier, fName, fn)
                directCalls["$nsPrefix.${fn.name}"] = ResolvedCallTarget(qualifier, fName, fn)
                directCalls["${ns.canonicalName}.${fn.name}"] = ResolvedCallTarget(qualifier, fName, fn)
            }
            for (iface in ns.interfaces) {
                registerInterface(iface, "$qualifier.${JavaIdentifierSanitizer.sanitizeTypeName(iface.name)}", nsPrefix)
            }
            for (en in ns.enums) {
                registerEnum(en, "$qualifier.${JavaIdentifierSanitizer.sanitizeTypeName(en.name)}", nsPrefix)
            }
            for (cls in ns.classes) {
                registerClass(cls, "$qualifier.${JavaIdentifierSanitizer.sanitizeTypeName(cls.name)}", nsPrefix)
            }
            for (sub in ns.namespaces) {
                val subQual = "$qualifier.${JavaIdentifierSanitizer.sanitizeTypeName(sub.name)}"
                registerNamespace(sub, subQual, "$nsPrefix.${sub.name}")
            }
        }

        fun findClass(nameOrFqn: String): DynamoClassDecl? = classesByName[nameOrFqn]
        fun findInterface(nameOrFqn: String): DynamoInterfaceDecl? = interfacesByName[nameOrFqn]
        fun findEnum(nameOrFqn: String): DynamoEnumDecl? = enumsByName[nameOrFqn]
        fun findFunctionById(id: String): DynamoFunctionDecl? = functionsById[id]

        fun qualifyClass(cls: DynamoClassDecl): String =
            classQualifiers[cls] ?: qualifiedJavaName(cls.packageName.ifEmpty { module.packageName }, cls.name)

        fun qualifyInterface(iface: DynamoInterfaceDecl): String =
            interfaceQualifiers[iface] ?: qualifiedJavaName(iface.packageName.ifEmpty { module.packageName }, iface.name)

        fun qualifyEnum(en: DynamoEnumDecl): String =
            enumQualifiers[en] ?: qualifiedJavaName(en.packageName.ifEmpty { module.packageName }, en.name)

        fun findMethodOnType(nameOrFqn: String, methodName: String): DynamoMethodDecl? {
            classesByName[nameOrFqn]?.methods?.firstOrNull { it.name == methodName }?.let { return it }
            interfacesByName[nameOrFqn]?.methods?.firstOrNull { it.name == methodName }?.let { return it }
            enumsByName[nameOrFqn]?.methods?.firstOrNull { it.name == methodName }?.let { return it }
            return null
        }

        fun resolveDirectCall(symbol: String): ResolvedCallTarget? = directCalls[symbol]

        fun resolveStaticField(symbol: String): Pair<String, DynamoType>? = staticFields[symbol]

        private fun qualifiedJavaName(pkg: String, simpleName: String): String {
            val sPkg = JavaIdentifierSanitizer.sanitizePackageName(pkg)
            val sName = JavaIdentifierSanitizer.sanitizeTypeName(simpleName)
            return if (sPkg.isEmpty()) sName else "$sPkg.$sName"
        }

        private fun resolveDefaultHooksExpr(factoryFqn: String?): String {
            val raw = factoryFqn?.trim()?.takeIf { it.isNotEmpty() }
                ?: return "new com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks()"
            val normalized = raw.replace("::", ".").replace("#", ".")
            if (normalized.endsWith("()")) {
                val base = normalized.removeSuffix("()")
                return "${JavaIdentifierSanitizer.sanitizeQualifiedTypeName(base)}()"
            }
            if (normalized.endsWith(".INSTANCE")) {
                return normalized
            }
            val lastSeg = normalized.substringAfterLast('.')
            return if (lastSeg.isNotEmpty() && lastSeg[0].isLowerCase()) {
                "${JavaIdentifierSanitizer.sanitizeQualifiedTypeName(normalized)}()"
            } else {
                "new ${JavaIdentifierSanitizer.sanitizeQualifiedTypeName(normalized)}()"
            }
        }
    }
}
