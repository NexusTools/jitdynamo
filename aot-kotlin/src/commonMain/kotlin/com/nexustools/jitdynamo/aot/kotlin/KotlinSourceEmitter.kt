package com.nexustools.jitdynamo.aot.kotlin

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
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry

/**
 * Emits compilable Kotlin Multiplatform source files (`Map<String, String>` keyed by `pkg/ClassName.kt`)
 * for all interfaces, enums, open classes, nested namespaces, companion objects, properties,
 * `Sequence` generators, and `suspend fun` methods in a [DynamoModule], defaulting to [DynamoOptimizationLevel.O3].
 */
class KotlinSourceEmitter(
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
            val key = fileKey(effectivePkg, KotlinIdentifierSanitizer.sanitizeTypeName(iface.name))
            out[key] = emitInterfaceFile(iface, effectivePkg)
        }

        for (en in optimized.enums) {
            val effectivePkg = en.packageName.ifEmpty { optimized.packageName }
            val key = fileKey(effectivePkg, KotlinIdentifierSanitizer.sanitizeTypeName(en.name))
            out[key] = emitEnumFile(en, effectivePkg, context)
        }

        for (cls in optimized.classes) {
            val effectivePkg = cls.packageName.ifEmpty { optimized.packageName }
            val key = fileKey(effectivePkg, KotlinIdentifierSanitizer.sanitizeTypeName(cls.name))
            out[key] = emitClassFile(cls, effectivePkg, context)
        }

        for (ns in optimized.namespaces) {
            val key = fileKey(optimized.packageName, KotlinIdentifierSanitizer.sanitizeTypeName(ns.name))
            out[key] = emitNamespaceFile(ns, optimized.packageName, context)
        }

        if (optimized.functions.isNotEmpty() || optimized.topLevelInit != null || optimized.constants.isNotEmpty()) {
            val scriptName = context.scriptObjectName
            val key = fileKey(optimized.packageName, scriptName)
            out[key] = emitScriptObject(optimized, scriptName, context)
        }

        return out
    }

    private fun emitInterfaceFile(iface: DynamoInterfaceDecl, packageName: String): String {
        val sb = StringBuilder()
        val sanitizedPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
        if (sanitizedPkg.isNotEmpty()) {
            sb.append("package ").append(sanitizedPkg).append("\n\n")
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
        val vis = mapTypeVisibility(iface.visibility, isNested)
        val ifaceName = KotlinIdentifierSanitizer.sanitizeTypeName(iface.name)
        sb.append(indent).append(vis).append("interface ").append(ifaceName)
        if (iface.typeParameters.isNotEmpty()) {
            sb.append("<").append(iface.typeParameters.joinToString(", ") { KotlinIdentifierSanitizer.sanitizeTypeName(it) }).append(">")
        }
        if (iface.superInterfaces.isNotEmpty()) {
            val supers = iface.superInterfaces.joinToString(", ") { sanitizeTypeRef(it) }
            sb.append(" : ").append(supers)
        }
        sb.append(" {\n")
        val memberIndent = "$indent    "

        for (prop in iface.properties) {
            val pName = KotlinIdentifierSanitizer.sanitizeIdentifier(prop.name)
            val pType = KotlinTypeMapper.mapVariableType(prop.type)
            val isRo = DynamoModifier.READONLY in prop.modifiers || DynamoModifier.FINAL in prop.modifiers
            sb.append(memberIndent).append(if (isRo) "val " else "var ").append(pName).append(": ").append(pType).append("\n")
        }

        for (method in iface.methods) {
            val fn = method.function
            emitDocComment(sb, fn.docComment, memberIndent)
            emitAnnotations(sb, method.annotations + fn.annotations, memberIndent)
            val methodName = KotlinIdentifierSanitizer.sanitizeIdentifier(method.name)
            val isAsync = fn.isAsync || DynamoModifier.ASYNC in method.modifiers
            val isGen = fn.isGenerator || DynamoModifier.GENERATOR in method.modifiers
            val suspendPrefix = if (isAsync && !isGen) "suspend " else ""
            val typeParams = if (fn.typeParameters.isNotEmpty()) {
                "<${fn.typeParameters.joinToString(", ") { KotlinIdentifierSanitizer.sanitizeTypeName(it) }}> "
            } else ""
            val params = formatParamList(fn.params, includeDefaults = true)
            val retType = mapEffectiveReturnType(fn.returnType, isGen)
            sb.append(memberIndent).append(suspendPrefix).append("fun ").append(typeParams).append(methodName)
                .append("(").append(params).append("): ").append(retType).append("\n")
        }

        if (iface.constants.isNotEmpty()) {
            if (iface.methods.isNotEmpty() || iface.properties.isNotEmpty()) sb.append("\n")
            sb.append(memberIndent).append("companion object {\n")
            for ((constName, constVal) in iface.constants) {
                val safeName = KotlinIdentifierSanitizer.sanitizeIdentifier(constName)
                val inferred = inferConstantType(constVal)
                val mod = if (inferred.isPrimitiveNumeric() || inferred == DynamoType.Str) "const val " else "val "
                sb.append(memberIndent).append("    ").append(mod).append(safeName).append(": ")
                    .append(KotlinTypeMapper.mapVariableType(inferred))
                    .append(" = ").append(formatLiteral(constVal, inferred)).append("\n")
            }
            sb.append(memberIndent).append("}\n")
        }

        sb.append(indent).append("}\n")
    }

    private fun emitEnumFile(
        en: DynamoEnumDecl,
        packageName: String,
        context: ModuleEmitContext
    ): String {
        val sb = StringBuilder()
        val sanitizedPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
        if (sanitizedPkg.isNotEmpty()) {
            sb.append("package ").append(sanitizedPkg).append("\n\n")
        }
        val allFns = en.methods.map { it.function } + en.staticMethods.map { it.function }
        emitFileImports(sb, allFns)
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
        val vis = mapTypeVisibility(en.visibility, isNested)
        val enumName = KotlinIdentifierSanitizer.sanitizeTypeName(en.name)
        val hasBacking = en.backingType != null
        val backingTypeStr = en.backingType?.let { KotlinTypeMapper.mapVariableType(it) }

        sb.append(indent).append(vis).append("enum class ").append(enumName)
        if (hasBacking && backingTypeStr != null) {
            sb.append("(val value: ").append(backingTypeStr).append(")")
        }
        if (en.interfaces.isNotEmpty()) {
            val impls = en.interfaces.joinToString(", ") { sanitizeTypeRef(it) }
            sb.append(" : ").append(impls)
        }
        sb.append(" {\n")
        val memberIndent = "$indent    "

        if (en.entries.isEmpty()) {
            sb.append(memberIndent).append(";\n")
        } else {
            en.entries.forEachIndexed { idx, entry ->
                val entryName = KotlinIdentifierSanitizer.sanitizeIdentifier(entry.name)
                sb.append(memberIndent).append(entryName)
                if (hasBacking) {
                    sb.append("(").append(formatLiteral(entry.backingValue, en.backingType!!)).append(")")
                }
                sb.append(if (idx == en.entries.lastIndex) ";\n" else ",\n")
            }
        }

        val allFns = en.methods.map { it.function } + en.staticMethods.map { it.function }
        val needsHooks = allFns.any { functionNeedsHooks(it, context, null) }

        for (method in en.methods) {
            sb.append("\n")
            emitMethod(sb, method, ownerClass = null, isStatic = false, isOpenClass = false, context = context, indent = memberIndent)
        }

        sb.append("\n").append(memberIndent).append("companion object {\n")
        val compIndent = "$memberIndent    "
        if (hasBacking && backingTypeStr != null) {
            sb.append(compIndent).append("fun from(value: ").append(backingTypeStr).append("): ").append(enumName).append(" =\n")
            sb.append(compIndent).append("    tryFrom(value) ?: throw IllegalArgumentException(\"Unknown ").append(enumName).append(" value: \$value\")\n\n")
            sb.append(compIndent).append("fun tryFrom(value: ").append(backingTypeStr).append("): ").append(enumName).append("? =\n")
            sb.append(compIndent).append("    entries.firstOrNull { it.value == value }\n")
        } else {
            sb.append(compIndent).append("fun from(name: String): ").append(enumName).append(" =\n")
            sb.append(compIndent).append("    tryFrom(name) ?: throw IllegalArgumentException(\"Unknown ").append(enumName).append(" entry: \$name\")\n\n")
            sb.append(compIndent).append("fun tryFrom(name: String): ").append(enumName).append("? =\n")
            sb.append(compIndent).append("    entries.firstOrNull { it.name == name }\n")
        }

        for ((constName, constVal) in en.constants) {
            val safeName = KotlinIdentifierSanitizer.sanitizeIdentifier(constName)
            val inferred = inferConstantType(constVal)
            sb.append("\n").append(compIndent).append("val ").append(safeName).append(": ")
                .append(KotlinTypeMapper.mapVariableType(inferred))
                .append(" = ").append(formatLiteral(constVal, inferred)).append("\n")
        }

        if (needsHooks) {
            emitHooksInfrastructure(sb, instanceMember = false, context = context, indent = compIndent)
        }
        if (allFns.any { functionNeedsMemoryHelpers(it) }) {
            emitMemoryInfrastructure(sb, compIndent)
        }

        for (method in en.staticMethods) {
            sb.append("\n")
            emitMethod(sb, method, ownerClass = null, isStatic = true, isOpenClass = false, context = context, indent = compIndent)
        }

        for (fn in allFns) {
            emitNestedFunctions(sb, fn, ownerClass = null, context = context, indent = compIndent)
        }

        sb.append(memberIndent).append("}\n")
        sb.append(indent).append("}\n")
    }

    private fun emitClassFile(
        cls: DynamoClassDecl,
        packageName: String,
        context: ModuleEmitContext
    ): String {
        val sb = StringBuilder()
        val sanitizedPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
        if (sanitizedPkg.isNotEmpty()) {
            sb.append("package ").append(sanitizedPkg).append("\n\n")
        }
        emitFileImports(sb, collectClassFunctions(cls))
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
        val vis = mapTypeVisibility(cls.visibility, isNested)
        val className = KotlinIdentifierSanitizer.sanitizeTypeName(cls.name)
        val isAbstract = DynamoModifier.ABSTRACT in cls.modifiers
        val isSealed = DynamoModifier.SEALED in cls.modifiers
        val isFinal = DynamoModifier.FINAL in cls.modifiers && DynamoModifier.OPEN !in cls.modifiers
        val isOpenClass = !isAbstract && !isSealed && !isFinal

        val classMod = when {
            isAbstract -> "abstract "
            isSealed -> "sealed "
            isOpenClass -> "open "
            else -> ""
        }
        sb.append(indent).append(vis).append(classMod).append("class ").append(className)

        if (cls.typeParameters.isNotEmpty()) {
            val typeParams = cls.typeParameters.joinToString(", ") {
                KotlinIdentifierSanitizer.sanitizeTypeName(it)
            }
            sb.append("<").append(typeParams).append(">")
        }

        val hasSecondaryCtors = cls.constructors.isNotEmpty()
        val supertypes = buildList {
            cls.superClass?.takeIf { it.isNotBlank() }?.let {
                val baseRef = sanitizeTypeRef(it)
                if (hasSecondaryCtors) add(baseRef) else add("$baseRef()")
            }
            cls.interfaces.forEach { iface ->
                add(sanitizeTypeRef(iface))
            }
        }
        if (supertypes.isNotEmpty()) {
            sb.append(" : ").append(supertypes.joinToString(", "))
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
            emitHooksInfrastructure(sb, instanceMember = true, context = context, indent = memberIndent)
        }

        for (field in cls.fields) {
            emitProperty(sb, field, isOpenClass = isOpenClass, ownerClass = cls, context = context, indent = memberIndent)
        }

        for (ctor in cls.constructors) {
            sb.append("\n")
            emitConstructor(sb, ctor, cls, context, memberIndent)
        }

        for (method in cls.methods) {
            sb.append("\n")
            emitMethod(sb, method, ownerClass = cls, isStatic = false, isOpenClass = isOpenClass, context = context, indent = memberIndent)
        }

        val hasCompanionItems = cls.constants.isNotEmpty() || cls.staticFields.isNotEmpty() ||
            cls.staticMethods.isNotEmpty() || allFns.any { it.nestedFunctions.isNotEmpty() } || needsHooks ||
            allFns.any { functionNeedsMemoryHelpers(it) }
        if (hasCompanionItems) {
            sb.append("\n").append(memberIndent).append("companion object {\n")
            val compIndent = "$memberIndent    "
            for ((constName, constVal) in cls.constants) {
                val safeName = KotlinIdentifierSanitizer.sanitizeIdentifier(constName)
                val inferred = inferConstantType(constVal)
                sb.append(compIndent).append("val ").append(safeName).append(": ")
                    .append(KotlinTypeMapper.mapVariableType(inferred))
                    .append(" = ").append(formatLiteral(constVal, inferred)).append("\n")
            }
            for (sf in cls.staticFields) {
                emitProperty(sb, sf, isOpenClass = false, ownerClass = cls, context = context, indent = compIndent)
            }
            if (needsHooks) {
                sb.append(compIndent).append("@kotlin.concurrent.Volatile\n")
                sb.append(compIndent).append("private var __staticDynamoHooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks? = null\n\n")
                sb.append(compIndent).append("fun setStaticDynamoHooks(hooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks?) {\n")
                sb.append(compIndent).append("    __staticDynamoHooks = hooks\n")
                sb.append(compIndent).append("}\n\n")
                sb.append(compIndent).append("fun __resolveStaticDynamoHooks(): com.nexustools.jitdynamo.spi.DynamoRuntimeHooks =\n")
                sb.append(compIndent).append("    __staticDynamoHooks ?: __defaultDynamoHooks()\n\n")
                emitDefaultHooksObject(sb, context, indent = compIndent)
            }
            for (sm in cls.staticMethods) {
                sb.append("\n")
                emitMethod(sb, sm, ownerClass = cls, isStatic = true, isOpenClass = false, context = context, indent = compIndent)
            }
            for (fn in allFns) {
                emitNestedFunctions(sb, fn, ownerClass = cls, context = context, indent = compIndent)
            }
            if (allFns.any { functionNeedsMemoryHelpers(it) }) {
                emitMemoryInfrastructure(sb, compIndent)
            }
            sb.append(memberIndent).append("}\n")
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
        val sanitizedPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
        if (sanitizedPkg.isNotEmpty()) {
            sb.append("package ").append(sanitizedPkg).append("\n\n")
        }
        emitFileImports(sb, collectNamespaceFunctions(ns))
        emitNamespaceBody(sb, ns, indent = "", context = context)
        return sb.toString()
    }

    private fun emitNamespaceBody(
        sb: StringBuilder,
        ns: DynamoNamespaceDecl,
        indent: String,
        context: ModuleEmitContext
    ) {
        emitDocComment(sb, ns.docComment, indent)
        val nsName = KotlinIdentifierSanitizer.sanitizeTypeName(ns.name)
        sb.append(indent).append("object ").append(nsName).append(" {\n")
        val memberIndent = "$indent    "

        for ((constName, constVal) in ns.constants) {
            val safeName = KotlinIdentifierSanitizer.sanitizeIdentifier(constName)
            val inferred = inferConstantType(constVal)
            sb.append(memberIndent).append("val ").append(safeName).append(": ")
                .append(KotlinTypeMapper.mapVariableType(inferred))
                .append(" = ").append(formatLiteral(constVal, inferred)).append("\n")
        }

        for (prop in ns.properties) {
            emitProperty(sb, prop, isOpenClass = false, ownerClass = null, context = context, indent = memberIndent)
        }

        val needsHooks = ns.functions.any { functionNeedsHooks(it, context, null) }
        if (needsHooks) {
            emitHooksInfrastructure(sb, instanceMember = false, context = context, indent = memberIndent)
        }
        if (ns.functions.any { functionNeedsMemoryHelpers(it) }) {
            emitMemoryInfrastructure(sb, memberIndent)
        }

        for (fn in ns.functions) {
            sb.append("\n")
            val fnName = KotlinIdentifierSanitizer.sanitizeIdentifier(fn.name)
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
            emitNamespaceBody(sb, subNs, indent = memberIndent, context = context)
        }

        sb.append(indent).append("}\n")
    }

    private fun emitScriptObject(
        module: DynamoModule,
        scriptName: String,
        context: ModuleEmitContext
    ): String {
        val sb = StringBuilder()
        val sanitizedPkg = KotlinIdentifierSanitizer.sanitizePackageName(module.packageName)
        if (sanitizedPkg.isNotEmpty()) {
            sb.append("package ").append(sanitizedPkg).append("\n\n")
        }

        val allFns = buildList {
            module.topLevelInit?.let { add(it) }
            addAll(module.functions)
        }
        emitFileImports(sb, allFns)

        sb.append("object ").append(scriptName).append(" {\n")
        for ((constName, constVal) in module.constants) {
            val safeName = KotlinIdentifierSanitizer.sanitizeIdentifier(constName)
            val inferred = inferConstantType(constVal)
            sb.append("    val ").append(safeName).append(": ")
                .append(KotlinTypeMapper.mapVariableType(inferred))
                .append(" = ").append(formatLiteral(constVal, inferred)).append("\n")
        }

        val needsHooks = allFns.any { functionNeedsHooks(it, context, null) }
        if (needsHooks) {
            emitHooksInfrastructure(sb, instanceMember = false, context = context, indent = "    ")
        }
        if (allFns.any { functionNeedsMemoryHelpers(it) }) {
            emitMemoryInfrastructure(sb, "    ")
        }

        module.topLevelInit?.let { initFn ->
            sb.append("\n")
            emitTopLevelFunction(sb, initFn, "topLevelInit", context, "    ")
        }

        for (fn in module.functions) {
            sb.append("\n")
            val fnName = KotlinIdentifierSanitizer.sanitizeIdentifier(fn.name)
            emitTopLevelFunction(sb, fn, fnName, context, "    ")
        }

        for (fn in allFns) {
            emitNestedFunctions(sb, fn, ownerClass = null, context = context, indent = "    ")
        }

        sb.append("}\n")
        return sb.toString()
    }

    private fun emitProperty(
        sb: StringBuilder,
        field: DynamoFieldDecl,
        isOpenClass: Boolean,
        ownerClass: DynamoClassDecl?,
        context: ModuleEmitContext,
        indent: String
    ) {
        emitDocComment(sb, field.docComment, indent)
        emitAnnotations(sb, field.annotations, indent)
        val vis = mapVisibility(field.visibility)
        val isReadonly = DynamoModifier.READONLY in field.modifiers || DynamoModifier.FINAL in field.modifiers
        val canBeOpen = isOpenClass && field.visibility != DynamoVisibility.PRIVATE && DynamoModifier.FINAL !in field.modifiers
        val openMod = if (canBeOpen) "open " else ""
        val propName = KotlinIdentifierSanitizer.sanitizeIdentifier(field.name)
        val propType = KotlinTypeMapper.mapVariableType(field.type)
        val initExpr = if (field.hasExplicitInitializer || field.initialValue != null) {
            formatLiteral(field.initialValue, field.type)
        } else {
            KotlinTypeMapper.initialPropertyLiteral(field.type)
        }

        val effectiveType = if (initExpr == "null" && !propType.endsWith("?") && propType != "Any?") {
            "$propType?"
        } else {
            propType
        }

        val getterFn = field.getterFunctionId?.let { context.findFunctionById(it) }
        val setterFn = field.setterFunctionId?.let { context.findFunctionById(it) }

        sb.append(indent).append(vis).append(openMod).append("var ").append(propName)
            .append(": ").append(effectiveType).append(" = ").append(initExpr).append("\n")

        if (getterFn != null) {
            sb.append(indent).append("    get() {\n")
            lowerFunctionBody(
                sb = sb,
                fn = getterFn,
                ownerClass = ownerClass,
                isStatic = DynamoModifier.STATIC in field.modifiers,
                isConstructor = false,
                hasCaptures = getterFn.captureNames.isNotEmpty(),
                forceReturnTypeOverride = field.type,
                context = context,
                indent = "$indent        "
            )
            sb.append(indent).append("    }\n")
        }

        if (setterFn != null && !isReadonly) {
            val setterParam = setterFn.params.firstOrNull()?.name ?: "value"
            val safeParam = KotlinIdentifierSanitizer.sanitizeIdentifier(setterParam)
            sb.append(indent).append("    set(").append(safeParam).append(") {\n")
            lowerFunctionBody(
                sb = sb,
                fn = setterFn,
                ownerClass = ownerClass,
                isStatic = DynamoModifier.STATIC in field.modifiers,
                isConstructor = false,
                hasCaptures = setterFn.captureNames.isNotEmpty(),
                forceReturnTypeOverride = DynamoType.Void,
                context = context,
                indent = "$indent        "
            )
            sb.append(indent).append("    }\n")
        } else if (isReadonly && field.visibility != DynamoVisibility.PRIVATE) {
            sb.append(indent).append("    internal set\n")
        }
    }

    private fun emitConstructor(
        sb: StringBuilder,
        ctor: DynamoConstructorDecl,
        cls: DynamoClassDecl,
        context: ModuleEmitContext,
        indent: String
    ) {
        val fn = ctor.function
        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, ctor.annotations + fn.annotations, indent)
        if (hasAnyDefaultParam(fn.params)) {
            sb.append(indent).append("@kotlin.jvm.JvmOverloads\n")
        }
        val vis = mapVisibility(ctor.visibility)
        val params = formatParamList(fn.params, includeDefaults = true)
        sb.append(indent).append(vis).append("constructor(").append(params).append(")")
        if (!cls.superClass.isNullOrBlank()) {
            val superArgs = if (ctor.superArgCount > 0) {
                fn.params.take(ctor.superArgCount).mapIndexed { idx, p ->
                    KotlinIdentifierSanitizer.sanitizeIdentifier(p.name.ifEmpty { "p$idx" })
                }.joinToString(", ")
            } else ""
            sb.append(" : super(").append(superArgs).append(")")
        }
        sb.append(" {\n")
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
    }

    private fun emitMethod(
        sb: StringBuilder,
        method: DynamoMethodDecl,
        ownerClass: DynamoClassDecl?,
        isStatic: Boolean,
        isOpenClass: Boolean,
        context: ModuleEmitContext,
        indent: String = "    "
    ) {
        val fn = method.function
        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, method.annotations + fn.annotations, indent)
        val vis = mapVisibility(method.visibility)
        val isAbstract = DynamoModifier.ABSTRACT in method.modifiers
        val isExtern = DynamoModifier.EXTERN in method.modifiers
        val isFinal = DynamoModifier.FINAL in method.modifiers
        val isOverride = DynamoModifier.OVERRIDE in method.modifiers
        val isGen = fn.isGenerator || DynamoModifier.GENERATOR in method.modifiers
        val isSuspend = (fn.isAsync || DynamoModifier.ASYNC in method.modifiers) && !isGen

        if (!isAbstract && !isOverride && hasAnyDefaultParam(fn.params)) {
            sb.append(indent).append("@kotlin.jvm.JvmOverloads\n")
        }

        val modality = when {
            isStatic -> ""
            isAbstract -> "abstract "
            isOverride && isFinal -> "final override "
            isOverride -> "override "
            isFinal -> ""
            isOpenClass && method.visibility != DynamoVisibility.PRIVATE && !isExtern -> "open "
            else -> ""
        }
        val externMod = if (isExtern) "external " else ""
        val suspendMod = if (isSuspend) "suspend " else ""
        val typeParams = if (fn.typeParameters.isNotEmpty()) {
            "<${fn.typeParameters.joinToString(", ") { KotlinIdentifierSanitizer.sanitizeTypeName(it) }}> "
        } else ""
        val methodName = KotlinIdentifierSanitizer.sanitizeIdentifier(method.name)
        val params = formatParamList(fn.params, includeDefaults = !isOverride)
        val retType = mapEffectiveReturnType(fn.returnType, isGen)

        sb.append(indent).append(vis).append(modality).append(externMod).append(suspendMod)
            .append("fun ").append(typeParams).append(methodName).append("(").append(params).append("): ").append(retType)
        if (isAbstract || isExtern) {
            sb.append("\n")
            return
        }
        sb.append(" {\n")
        emitWrappedFunctionBody(
            sb = sb,
            fn = fn,
            ownerClass = ownerClass,
            isStatic = isStatic,
            isConstructor = false,
            isGenerator = isGen,
            isSuspend = isSuspend,
            context = context,
            indent = "$indent    "
        )
        sb.append(indent).append("}\n")
    }

    private fun emitTopLevelFunction(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        methodName: String,
        context: ModuleEmitContext,
        indent: String = "    "
    ) {
        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, fn.annotations, indent)
        if (hasAnyDefaultParam(fn.params)) {
            sb.append(indent).append("@kotlin.jvm.JvmOverloads\n")
        }
        val vis = mapVisibility(fn.visibility)
        val isGen = fn.isGenerator
        val suspendMod = if (fn.isAsync && !isGen) "suspend " else ""
        val typeParams = if (fn.typeParameters.isNotEmpty()) {
            "<${fn.typeParameters.joinToString(", ") { KotlinIdentifierSanitizer.sanitizeTypeName(it) }}> "
        } else ""
        val params = formatParamList(fn.params, includeDefaults = true)
        val retType = mapEffectiveReturnType(fn.returnType, isGen)
        sb.append(indent).append(vis).append(suspendMod).append("fun ").append(typeParams).append(methodName)
            .append("(").append(params).append("): ").append(retType).append(" {\n")
        emitWrappedFunctionBody(
            sb = sb,
            fn = fn,
            ownerClass = null,
            isStatic = true,
            isConstructor = false,
            isGenerator = isGen,
            isSuspend = fn.isAsync && !isGen,
            context = context,
            indent = "$indent    "
        )
        sb.append(indent).append("}\n")
    }

    private fun emitWrappedFunctionBody(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        ownerClass: DynamoClassDecl?,
        isStatic: Boolean,
        isConstructor: Boolean,
        isGenerator: Boolean,
        isSuspend: Boolean = false,
        context: ModuleEmitContext,
        indent: String
    ) {
        if (isGenerator) {
            val elemType = if (fn.returnType == DynamoType.Void) "Any?" else KotlinTypeMapper.mapType(fn.returnType)
            sb.append(indent).append("return sequence<").append(elemType).append("> {\n")
            lowerFunctionBody(
                sb = sb,
                fn = fn,
                ownerClass = ownerClass,
                isStatic = isStatic,
                isConstructor = false,
                hasCaptures = fn.captureNames.isNotEmpty(),
                isGenerator = true,
                generatorElemType = if (fn.returnType == DynamoType.Void) DynamoType.Dynamic else fn.returnType,
                isSuspend = false,
                context = context,
                indent = "$indent    "
            )
            sb.append(indent).append("}\n")
            return
        }
        lowerFunctionBody(
            sb = sb,
            fn = fn,
            ownerClass = ownerClass,
            isStatic = isStatic,
            isConstructor = isConstructor,
            hasCaptures = fn.captureNames.isNotEmpty(),
            isSuspend = isSuspend,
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
            val helperName = "__dynamoNested_${KotlinIdentifierSanitizer.sanitizeRawIdentifier(nested.id)}"
            sb.append("\n").append(indent).append("private fun ").append(helperName)
                .append("(__captures: Array<Any?>, __args: Array<Any?>): Any? {\n")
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
        instanceMember: Boolean,
        context: ModuleEmitContext,
        indent: String
    ) {
        if (instanceMember) {
            sb.append(indent).append("@kotlin.concurrent.Volatile\n")
            sb.append(indent).append("private var __dynamoHooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks? = null\n\n")
            sb.append(indent).append("fun setDynamoHooks(hooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks?) {\n")
            sb.append(indent).append("    this.__dynamoHooks = hooks\n")
            sb.append(indent).append("}\n\n")
            sb.append(indent).append("protected fun __resolveDynamoHooks(): com.nexustools.jitdynamo.spi.DynamoRuntimeHooks =\n")
            sb.append(indent).append("    this.__dynamoHooks ?: __resolveStaticDynamoHooks()\n\n")
        } else {
            sb.append(indent).append("@kotlin.concurrent.Volatile\n")
            sb.append(indent).append("private var __staticDynamoHooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks? = null\n\n")
            sb.append(indent).append("fun setDynamoHooks(hooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks?) {\n")
            sb.append(indent).append("    __staticDynamoHooks = hooks\n")
            sb.append(indent).append("}\n\n")
            sb.append(indent).append("private fun __resolveDynamoHooks(): com.nexustools.jitdynamo.spi.DynamoRuntimeHooks =\n")
            sb.append(indent).append("    __staticDynamoHooks ?: __defaultDynamoHooks()\n\n")
            emitDefaultHooksObject(sb, context, indent)
        }
    }

    private fun emitDefaultHooksObject(sb: StringBuilder, context: ModuleEmitContext, indent: String) {
        sb.append(indent).append("private val __DEFAULT_DYNAMO_HOOKS: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks = ")
            .append(context.defaultHooksExpr).append("\n\n")
        sb.append(indent).append("private fun __defaultDynamoHooks(): com.nexustools.jitdynamo.spi.DynamoRuntimeHooks = __DEFAULT_DYNAMO_HOOKS\n")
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
        isGenerator: Boolean = false,
        generatorElemType: DynamoType = DynamoType.Dynamic,
        forceReturnTypeOverride: DynamoType? = null,
        isSuspend: Boolean = false,
        context: ModuleEmitContext,
        indent: String
    ) {
        val usesHooks = functionNeedsHooks(fn, context, ownerClass)
        if (usesHooks) {
            sb.append(indent).append("val __hooks = __resolveDynamoHooks()\n")
        }

        if (fn.icSlotNames.isNotEmpty()) {
            sb.append(indent).append("val __icSlots = arrayOf(\n")
            fn.icSlotNames.forEachIndexed { idx, slotName ->
                val comma = if (idx == fn.icSlotNames.lastIndex) "" else ","
                sb.append(indent).append("    com.nexustools.jitdynamo.spi.DynamoPolymorphicIC(\"")
                    .append(KotlinIdentifierSanitizer.escapeStringLiteral(slotName))
                    .append("\")").append(comma).append("\n")
            }
            sb.append(indent).append(")\n")
        }

        for (reg in 0 until fn.registerCount) {
            val regType = fn.registerTypes[reg]
            val ktType = KotlinTypeMapper.mapVariableType(regType)
            val initLit = KotlinTypeMapper.defaultLiteral(regType)
            val declType = if (initLit == "null" && !ktType.endsWith("?")) "$ktType?" else ktType
            sb.append(indent).append("var r").append(reg).append(": ").append(declType)
                .append(" = ").append(initLit).append("\n")
        }

        val hasTryRegions = fn.tryRegions.isNotEmpty()
        val hasCatchInstr = fn.blocks.any { b -> b.instructions.any { it.opcode == DynamoOpcode.CATCH_EXCEPTION } }
        if (hasTryRegions || hasCatchInstr) {
            sb.append(indent).append("var __pendingException: Any? = null\n")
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
            isGenerator = isGenerator,
            generatorElemType = generatorElemType,
            isSuspend = isSuspend,
            context = context
        )
        val regThisSources = computeThisSourceRegs(fn, isStatic)

        if (fn.blocks.size == 1 && fn.tryRegions.isEmpty()) {
            emitInstructionSlice(
                sb = sb,
                opts = opts,
                instructions = fn.blocks[0].instructions,
                regThisSources = regThisSources,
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
                emitInstructionSlice(sb, opts, nonTerm, regThisSources, indent, isSingleBlock = true)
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
                if (node.inlineCondCheck) {
                    val nonNops = headerBlock.instructions.dropLast(1).filter { it.opcode != DynamoOpcode.NOP }
                    val rawCond = if (nonNops.size == 1) {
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
                    emitInstructionSlice(sb, opts, nonTerm, regThisSources, bodyIndent, isSingleBlock = true)
                    val cond = buildBranchConditionExpr(opts, node.condInstr)
                    val exitCond = if (node.invert) cond else "!($cond)"
                    sb.append(bodyIndent).append("if (").append(exitCond).append(") break\n")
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
                sb.append(indent).append("when (").append(keyExpr).append(") {\n")
                for (arm in node.arms) {
                    val keysStr = arm.keys.joinToString(", ") { "${it}L" }
                    sb.append(indent).append("    ").append(keysStr).append(" -> {\n")
                    emitStructuredNode(sb, arm.node, opts, regThisSources, "$indent        ", isFinallyBody)
                    sb.append(indent).append("    }\n")
                }
                val defaultBranch = node.defaultNode
                if (defaultBranch != null && !isEmptyNode(defaultBranch)) {
                    sb.append(indent).append("    else -> {\n")
                    emitStructuredNode(sb, defaultBranch, opts, regThisSources, "$indent        ", isFinallyBody)
                    sb.append(indent).append("    }\n")
                }
                sb.append(indent).append("}\n")
            }
            is DynamoCfgStructurer.CfgNode.Try -> {
                val catchAllPresent = node.catches.any { it.catchTypeFqn == null }
                val allNativeThrowable = node.catches.all {
                    it.catchTypeFqn == null || isKnownKotlinThrowableType(it.catchTypeFqn, opts.context) != null
                }

                sb.append(indent).append("try {\n")
                emitStructuredNode(sb, node.tryBody, opts, regThisSources, "$indent    ", isFinallyBody)

                if (node.catches.isNotEmpty()) {
                    if (allNativeThrowable) {
                        for (c in node.catches) {
                            val exType = if (c.catchTypeFqn == null) {
                                "Throwable"
                            } else {
                                isKnownKotlinThrowableType(c.catchTypeFqn, opts.context) ?: "Throwable"
                            }
                            sb.append(indent).append("} catch (__thrown: ").append(exType).append(") {\n")
                            val cIndent = "$indent    "
                            if (opts.isSuspend && exType in SUSPEND_CANCELLATION_SUPERTYPES) {
                                sb.append(cIndent).append("if (__thrown::class.qualifiedName == \"kotlinx.coroutines.CancellationException\") throw __thrown\n")
                            }
                            val payloadExpr = if (functionNeedsHooks(fn, opts.context, opts.ownerClass)) {
                                "__hooks.wrapException(__thrown)"
                            } else {
                                "__thrown"
                            }
                            sb.append(cIndent).append("__pendingException = ").append(payloadExpr).append("\n")
                            if (c.catchReg >= 0) {
                                val expr = KotlinTypeMapper.coerceExpr("__pendingException", DynamoType.Dynamic, fn.registerTypes[c.catchReg])
                                sb.append(cIndent).append("r").append(c.catchReg).append(" = ").append(expr).append("\n")
                            }
                            emitStructuredNode(sb, c.body, opts, regThisSources, cIndent, isFinallyBody)
                        }
                    } else {
                        sb.append(indent).append("} catch (__thrown: Throwable) {\n")
                        val cIndent = "$indent    "
                        if (opts.isSuspend) {
                            sb.append(cIndent).append("if (__thrown::class.qualifiedName == \"kotlinx.coroutines.CancellationException\") throw __thrown\n")
                        }
                        sb.append(cIndent).append("val __payload = __hooks.wrapException(__thrown)\n")
                        var firstCatch = true
                        for (c in node.catches) {
                            val matchExpr = buildCatchMatchExpr("__payload", c.catchTypeFqn, opts.context)
                            val kw = if (firstCatch) "if" else "else if"
                            sb.append(cIndent).append(kw).append(" (").append(matchExpr).append(") {\n")
                            sb.append(cIndent).append("    __pendingException = __payload\n")
                            if (c.catchReg >= 0) {
                                val expr = KotlinTypeMapper.coerceExpr("__payload", DynamoType.Dynamic, fn.registerTypes[c.catchReg])
                                sb.append(cIndent).append("    r").append(c.catchReg).append(" = ").append(expr).append("\n")
                            }
                            emitStructuredNode(sb, c.body, opts, regThisSources, "$cIndent    ", isFinallyBody)
                            sb.append(cIndent).append("}\n")
                            firstCatch = false
                        }
                        if (!catchAllPresent) {
                            sb.append(cIndent).append("else throw __thrown\n")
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
                    return
                }
                emitInstructionSlice(sb, opts, listOf(node.instr), regThisSources, indent, isSingleBlock = true)
            }
            is DynamoCfgStructurer.CfgNode.Throw -> {
                emitInstructionSlice(sb, opts, listOf(node.instr), regThisSources, indent, isSingleBlock = true)
            }
            DynamoCfgStructurer.CfgNode.Break -> sb.append(indent).append("break\n")
            DynamoCfgStructurer.CfgNode.Continue -> sb.append(indent).append("continue\n")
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
        sb.append(indent).append("var __bb = 0\n")
        sb.append(indent).append("while (true) {\n")
        val loopIndent = "$indent    "
        if (hasTryRegions) {
            sb.append(loopIndent).append("try {\n")
        }
        val whenIndent = if (hasTryRegions) "$loopIndent    " else loopIndent
        sb.append(whenIndent).append("when (__bb) {\n")

        for (block in fn.blocks) {
            sb.append(whenIndent).append("    ").append(block.id).append(" -> {\n")
            emitInstructionSlice(
                sb = sb,
                opts = opts,
                instructions = block.instructions,
                regThisSources = regThisSources,
                indent = "$whenIndent        ",
                isSingleBlock = false
            )
            sb.append(whenIndent).append("    }\n")
        }

        sb.append(whenIndent).append("    else -> throw IllegalStateException(\"Invalid basic block: \$__bb\")\n")
        sb.append(whenIndent).append("}\n")

        if (hasTryRegions) {
            sb.append(loopIndent).append("} catch (__thrown: Throwable) {\n")
            if (opts.isSuspend) {
                sb.append(loopIndent).append("    if (__thrown::class.qualifiedName == \"kotlinx.coroutines.CancellationException\") throw __thrown\n")
            }
            sb.append(loopIndent).append("    val __payload = __hooks.wrapException(__thrown)\n")
            sb.append(loopIndent).append("    var __handled = false\n")
            val sortedRegions = fn.tryRegions.sortedBy { it.tryEndBlock - it.tryStartBlock }
            for (region in sortedRegions) {
                val matchExpr = buildCatchMatchExpr("__payload", region.catchTypeFqn, opts.context)
                sb.append(loopIndent).append("    if (!__handled && __bb in ").append(region.tryStartBlock)
                    .append("..").append(region.tryEndBlock)
                    .append(" && ").append(matchExpr).append(") {\n")
                sb.append(loopIndent).append("        __pendingException = __payload\n")
                if (region.catchReg >= 0) {
                    val catchExpr = KotlinTypeMapper.coerceExpr("__payload", DynamoType.Dynamic, fn.registerTypes[region.catchReg])
                    sb.append(loopIndent).append("        r").append(region.catchReg).append(" = ").append(catchExpr).append("\n")
                }
                sb.append(loopIndent).append("        __bb = ").append(region.catchBlock).append("\n")
                sb.append(loopIndent).append("        __handled = true\n")
                sb.append(loopIndent).append("    }\n")
            }
            sb.append(loopIndent).append("    if (!__handled) throw __thrown\n")
            sb.append(loopIndent).append("}\n")
        }

        sb.append(indent).append("}\n")
    }

    private fun emitInstructionSlice(
        sb: StringBuilder,
        opts: EmitBodyOptions,
        instructions: List<DynamoInstruction>,
        regThisSources: MutableSet<Int>,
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

        for (instr in instructions) {
            when (instr.opcode) {
                DynamoOpcode.NOP -> Unit

                DynamoOpcode.MOVE -> {
                    val expr = KotlinTypeMapper.coerceExpr("r${instr.srcA}", fn.registerTypes[instr.srcA], fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                    if (instr.srcA in regThisSources) regThisSources.add(instr.dst) else regThisSources.remove(instr.dst)
                }

                DynamoOpcode.CONST_I32 -> {
                    val raw = (if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong).toInt()
                    val expr = KotlinTypeMapper.coerceExpr(raw.toString(), DynamoType.I32, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CONST_I64 -> {
                    val raw = if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong
                    val expr = KotlinTypeMapper.coerceExpr("${raw}L", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CONST_F64 -> {
                    val raw = if (instr.constIndex >= 0) pool.doubles[instr.constIndex] else instr.immDouble
                    val expr = KotlinTypeMapper.coerceExpr(formatDoubleLiteral(raw), DynamoType.F64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CONST_BOOL -> {
                    val expr = KotlinTypeMapper.coerceExpr(instr.immBool.toString(), DynamoType.Bool, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CONST_STR -> {
                    val strVal = pool.strings[instr.constIndex]
                    val literal = "\"${KotlinIdentifierSanitizer.escapeStringLiteral(strVal)}\""
                    val expr = KotlinTypeMapper.coerceExpr(literal, DynamoType.Str, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CONST_BYTES -> {
                    val bytes = pool.byteBlobs[instr.constIndex]
                    val bytesLit = formatByteArrayLiteral(bytes)
                    val expr = KotlinTypeMapper.coerceExpr(bytesLit, DynamoType.Ref("kotlin.ByteArray"), fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CONST_NULL -> {
                    val dstType = fn.registerTypes[instr.dst]
                    val expr = if (dstType == DynamoType.Dynamic || dstType is DynamoType.Nullable) "null" else KotlinTypeMapper.defaultLiteral(dstType)
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.LOAD_PRECOMPILED_REGEX -> {
                    val desc = pool.regexDescriptors[instr.constIndex]
                    val namedGroups = if (desc.namedGroups.isEmpty()) "emptyMap()" else {
                        "mapOf(" + desc.namedGroups.entries.joinToString(", ") { (k, v) ->
                            "\"${KotlinIdentifierSanitizer.escapeStringLiteral(k)}\" to $v"
                        } + ")"
                    }
                    val charLit = formatKtCharLiteral(desc.delimiter)
                    val descExpr = "com.nexustools.jitdynamo.ir.DynamoRegexDescriptor(" +
                        "pattern = \"${KotlinIdentifierSanitizer.escapeStringLiteral(desc.pattern)}\", " +
                        "flags = \"${KotlinIdentifierSanitizer.escapeStringLiteral(desc.flags)}\", " +
                        "dialect = com.nexustools.jitdynamo.ir.DynamoRegexDialect.${desc.dialect.name}, " +
                        "delimiter = $charLit, namedGroups = $namedGroups)"
                    emitOptionalDstAssign(sb, fn, instr.dst, "__hooks.resolvePrecompiledRegex($descExpr)", indent)
                }

                DynamoOpcode.LOAD_FORMAT_TEMPLATE -> {
                    val tpl = pool.formatTemplates[instr.constIndex]
                    val segs = if (tpl.segments.isEmpty()) "emptyList()" else {
                        "listOf(" + tpl.segments.joinToString(", ") { "\"${KotlinIdentifierSanitizer.escapeStringLiteral(it)}\"" } + ")"
                    }
                    val tplExpr = "com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor(" +
                        "kind = com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind.${tpl.kind.name}, " +
                        "rawPattern = \"${KotlinIdentifierSanitizer.escapeStringLiteral(tpl.rawPattern)}\", segments = $segs)"
                    emitOptionalDstAssign(sb, fn, instr.dst, "__hooks.resolveFormatTemplate($tplExpr)", indent)
                }

                DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                    val art = pool.precompiledArtifacts[instr.constIndex]
                    val payloadExpr = formatStringAnyMapExpr(art.payload)
                    val binExpr = formatByteArrayLiteral(art.binaryPayload)
                    val artExpr = "com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor(" +
                        "kindTag = \"${KotlinIdentifierSanitizer.escapeStringLiteral(art.kindTag)}\", " +
                        "key = \"${KotlinIdentifierSanitizer.escapeStringLiteral(art.key)}\", " +
                        "payload = $payloadExpr, binaryPayload = $binExpr)"
                    emitOptionalDstAssign(sb, fn, instr.dst, "__hooks.resolvePrecompiledArtifact($artExpr)", indent)
                }

                DynamoOpcode.LOAD_PARAM -> {
                    val idx = instr.immLong.toInt()
                    val dstType = fn.registerTypes[instr.dst]
                    val expr = when {
                        paramsFromArgsArray && idx in fn.params.indices ->
                            KotlinTypeMapper.coerceExpr("__args.getOrNull($idx)", DynamoType.Dynamic, dstType)
                        idx in fn.params.indices -> {
                            val param = fn.params[idx]
                            val pName = KotlinIdentifierSanitizer.sanitizeIdentifier(param.name.ifEmpty { "p$idx" })
                            val paramType = param.type
                            if (param.isVariadic && paramType is DynamoType.ArrayOf) {
                                if (isPrimitiveArrayElement(paramType.elementType)) {
                                    KotlinTypeMapper.coerceExpr(pName, paramType, dstType)
                                } else {
                                    val boxedArr = if (dstType == DynamoType.Dynamic) pName else "(arrayOf(*$pName))"
                                    KotlinTypeMapper.coerceExpr(boxedArr, DynamoType.Dynamic, dstType)
                                }
                            } else {
                                KotlinTypeMapper.coerceExpr(pName, paramType, dstType)
                            }
                        }
                        hasCaptures && idx >= fn.params.size -> {
                            val capIdx = idx - fn.params.size
                            KotlinTypeMapper.coerceExpr("__captures.getOrNull($capIdx)", DynamoType.Dynamic, dstType)
                        }
                        else -> KotlinTypeMapper.defaultLiteral(dstType)
                    }
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.LOAD_THIS -> {
                    if (!isStatic) {
                        regThisSources.add(instr.dst)
                        val dstType = fn.registerTypes[instr.dst]
                        val expr = KotlinTypeMapper.coerceExpr("this", DynamoType.Dynamic, dstType)
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                    } else {
                        sb.append(indent).append("r").append(instr.dst).append(" = null\n")
                    }
                }

                DynamoOpcode.ADD_I64,
                DynamoOpcode.SUB_I64,
                DynamoOpcode.MUL_I64,
                DynamoOpcode.DIV_I64,
                DynamoOpcode.REM_I64 -> {
                    val op = when (instr.opcode) {
                        DynamoOpcode.ADD_I64 -> "+"
                        DynamoOpcode.SUB_I64 -> "-"
                        DynamoOpcode.MUL_I64 -> "*"
                        DynamoOpcode.DIV_I64 -> "/"
                        else -> "%"
                    }
                    val lhs = readAsI64(fn, instr.srcA)
                    val rhs = readAsI64(fn, instr.srcB)
                    val expr = KotlinTypeMapper.coerceExpr("(($lhs) $op ($rhs))", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.AND_I64,
                DynamoOpcode.OR_I64,
                DynamoOpcode.XOR_I64 -> {
                    val op = when (instr.opcode) {
                        DynamoOpcode.AND_I64 -> "and"
                        DynamoOpcode.OR_I64 -> "or"
                        else -> "xor"
                    }
                    val lhs = readAsI64(fn, instr.srcA)
                    val rhs = readAsI64(fn, instr.srcB)
                    val expr = KotlinTypeMapper.coerceExpr("(($lhs) $op ($rhs))", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.SHL_I64,
                DynamoOpcode.SHR_I64,
                DynamoOpcode.USHR_I64 -> {
                    val op = when (instr.opcode) {
                        DynamoOpcode.SHL_I64 -> "shl"
                        DynamoOpcode.SHR_I64 -> "shr"
                        else -> "ushr"
                    }
                    val lhs = readAsI64(fn, instr.srcA)
                    val rhs = readAsI64(fn, instr.srcB)
                    val expr = KotlinTypeMapper.coerceExpr("(($lhs) $op ($rhs).toInt())", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.NEG_I64 -> {
                    val src = readAsI64(fn, instr.srcA)
                    val expr = KotlinTypeMapper.coerceExpr("(-($src))", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CMP_I64 -> {
                    val op = mapCmpPredicate(instr.predicate)
                    val lhs = readAsI64(fn, instr.srcA)
                    val rhs = readAsI64(fn, instr.srcB)
                    val expr = KotlinTypeMapper.coerceExpr("(($lhs) $op ($rhs))", DynamoType.Bool, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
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
                    val expr = KotlinTypeMapper.coerceExpr("(($lhs) $op ($rhs))", DynamoType.F64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.NEG_F64 -> {
                    val src = readAsF64(fn, instr.srcA)
                    val expr = KotlinTypeMapper.coerceExpr("(-($src))", DynamoType.F64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CMP_F64 -> {
                    val op = mapCmpPredicate(instr.predicate)
                    val lhs = readAsF64(fn, instr.srcA)
                    val rhs = readAsF64(fn, instr.srcB)
                    val expr = KotlinTypeMapper.coerceExpr("(($lhs) $op ($rhs))", DynamoType.Bool, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CONV_I64_F64 -> {
                    val src = readAsI64(fn, instr.srcA)
                    val expr = KotlinTypeMapper.coerceExpr("($src).toDouble()", DynamoType.F64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CONV_F64_I64 -> {
                    val src = readAsF64(fn, instr.srcA)
                    val expr = KotlinTypeMapper.coerceExpr("($src).toLong()", DynamoType.I64, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.CONV_I32_I64,
                DynamoOpcode.CONV_I64_I32 -> {
                    val src = readAsI64(fn, instr.srcA)
                    val rawExpr = if (instr.opcode == DynamoOpcode.CONV_I64_I32) "($src).toInt()" else "($src).toInt().toLong()"
                    val rawType = if (instr.opcode == DynamoOpcode.CONV_I64_I32) DynamoType.I32 else DynamoType.I64
                    val expr = KotlinTypeMapper.coerceExpr(rawExpr, rawType, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.BOX -> {
                    val coerced = if (instr.typeArg != null) {
                        "com.nexustools.jitdynamo.spi.DynamoValueCodec.coerceToType(r${instr.srcA}, ${KotlinTypeMapper.dynamoTypeExpr(instr.typeArg!!)})"
                    } else {
                        "r${instr.srcA}"
                    }
                    val expr = KotlinTypeMapper.coerceExpr(coerced, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.UNBOX -> {
                    val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                    val expr = KotlinTypeMapper.coerceExpr("r${instr.srcA}", DynamoType.Dynamic, targetType)
                    val finalExpr = KotlinTypeMapper.coerceExpr(expr, targetType, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(finalExpr).append("\n")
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
                    val call = "__hooks.dynamicBinary(com.nexustools.jitdynamo.ir.DynamoOpcode.${instr.opcode.name}, r${instr.srcA}, r${instr.srcB})"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.DYN_CONCAT -> {
                    emitOptionalDstAssign(sb, fn, instr.dst, "__hooks.dynamicConcat(r${instr.srcA}, r${instr.srcB})", indent)
                }

                DynamoOpcode.STR_CONCAT_N -> {
                    val arrExpr = formatBoxedArgsArray(instr.argRegs)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "__hooks.concatStrings($arrExpr)", DynamoType.Dynamic, indent)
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
                    val call = "__hooks.dynamicCompare(com.nexustools.jitdynamo.ir.DynamoOpcode.${instr.opcode.name}, r${instr.srcA}, r${instr.srcB})"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.DYN_NEG,
                DynamoOpcode.DYN_POS,
                DynamoOpcode.DYN_BIT_NOT,
                DynamoOpcode.DYN_NOT -> {
                    val call = "__hooks.dynamicUnary(com.nexustools.jitdynamo.ir.DynamoOpcode.${instr.opcode.name}, r${instr.srcA})"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.DYN_TO_BOOL -> {
                    val call = "__hooks.isTruthy(r${instr.srcA})"
                    val expr = KotlinTypeMapper.coerceExpr(call, DynamoType.Bool, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.DYN_TYPEOF -> {
                    val call = "__hooks.typeOf(r${instr.srcA})"
                    val expr = KotlinTypeMapper.coerceExpr(call, DynamoType.Str, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.DYN_INSTANCEOF -> {
                    val symName = if (instr.symbolIndex >= 0) pool.symbols[instr.symbolIndex] else null
                    val resolvedType = symName?.let { resolveKnownKotlinInstanceOfType(it, context) }
                    val call = if (resolvedType != null) {
                        "((r${instr.srcA} as Any?) is $resolvedType)"
                    } else {
                        val target = if (instr.srcB >= 0) "r${instr.srcB}" else "null"
                        val typeName = symName?.let { "\"${KotlinIdentifierSanitizer.escapeStringLiteral(it)}\"" } ?: "null"
                        "__hooks.instanceOf(r${instr.srcA}, $target, $typeName)"
                    }
                    val expr = KotlinTypeMapper.coerceExpr(call, DynamoType.Bool, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.DYN_CAST -> {
                    val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                    val resolvedRef = when (targetType) {
                        is DynamoType.Ref -> resolveKnownKotlinInstanceOfType(targetType.fqn, context)
                        is DynamoType.GenericRef -> resolveKnownKotlinInstanceOfType(targetType.fqn, context)
                        else -> null
                    }
                    val rawExpr = if (resolvedRef != null) {
                        "((r${instr.srcA} as Any?) as $resolvedRef)"
                    } else {
                        "__hooks.cast(r${instr.srcA}, ${KotlinTypeMapper.dynamoTypeExpr(targetType)})"
                    }
                    val expr = if (resolvedRef != null) {
                        KotlinTypeMapper.coerceExpr(rawExpr, targetType, fn.registerTypes[instr.dst])
                    } else {
                        KotlinTypeMapper.coerceExpr(rawExpr, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                    }
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.NEW_OBJECT -> {
                    val className = if (instr.symbolIndex >= 0) {
                        "\"${KotlinIdentifierSanitizer.escapeStringLiteral(pool.symbols[instr.symbolIndex])}\""
                    } else {
                        "null"
                    }
                    val expr = KotlinTypeMapper.coerceExpr("__hooks.newObject($className)", DynamoType.Dynamic, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.NEW_ARRAY -> {
                    val dstType = fn.registerTypes[instr.dst]
                    if (dstType is DynamoType.ArrayOf && dstType.elementType != DynamoType.Dynamic) {
                        val arrayFactory = when (dstType.elementType) {
                            DynamoType.F64 -> "doubleArrayOf"
                            DynamoType.I32 -> "intArrayOf"
                            DynamoType.I64 -> "longArrayOf"
                            DynamoType.F32 -> "floatArrayOf"
                            DynamoType.I8, DynamoType.U8 -> "byteArrayOf"
                            else -> "arrayOf"
                        }
                        val coerceTarget = if (dstType.elementType == DynamoType.U8) DynamoType.I8 else dstType.elementType
                        val elems = instr.argRegs.joinToString(", ") { argReg ->
                            KotlinTypeMapper.coerceExpr("r$argReg", fn.registerTypes[argReg], coerceTarget)
                        }
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(arrayFactory).append("(").append(elems).append(")\n")
                    } else {
                        val arrExpr = formatBoxedArgsArray(instr.argRegs)
                        val expr = KotlinTypeMapper.coerceExpr("__hooks.newArray($arrExpr)", DynamoType.Dynamic, dstType)
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                    }
                }

                DynamoOpcode.NEW_INSTANCE -> {
                    val className = pool.symbols[instr.symbolIndex]
                    val directCls = context.findClass(className)
                    val ctor = directCls?.constructors?.firstOrNull { it.function.params.size == instr.argRegs.size }
                    if (directCls != null && ctor != null) {
                        val targetName = context.qualifyClass(directCls)
                        val argsStr = formatTypedCallArgs(fn, instr.argRegs, ctor.function.params)
                        val expr = KotlinTypeMapper.coerceExpr(
                            "$targetName($argsStr)",
                            DynamoType.Ref(directCls.qualifiedName),
                            fn.registerTypes[instr.dst]
                        )
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                    } else {
                        val arrExpr = formatBoxedArgsArray(instr.argRegs)
                        val call = "__hooks.newInstance(\"${KotlinIdentifierSanitizer.escapeStringLiteral(className)}\", $arrExpr)"
                        val expr = KotlinTypeMapper.coerceExpr(call, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                    }
                }

                DynamoOpcode.CONSTRUCT -> {
                    val arrExpr = formatBoxedArgsArray(instr.argRegs)
                    val call = "__hooks.construct(r${instr.srcA}, $arrExpr)"
                    val expr = KotlinTypeMapper.coerceExpr(call, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                }

                DynamoOpcode.GET_FIELD -> {
                    val fieldName = pool.symbols[instr.symbolIndex]
                    val resolvedField = resolveKnownField(fn, instr.srcA, regThisSources, ownerClass, context, fieldName)
                    if (resolvedField != null) {
                        val (targetExpr, fieldDecl) = resolvedField
                        val safeField = KotlinIdentifierSanitizer.sanitizeIdentifier(fieldDecl.name)
                        emitOptionalDstAssignTyped(sb, fn, instr.dst, "$targetExpr.$safeField", fieldDecl.type, indent)
                    } else {
                        val call = "__hooks.getProperty(r${instr.srcA}, \"${KotlinIdentifierSanitizer.escapeStringLiteral(fieldName)}\")"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.SET_FIELD -> {
                    val fieldName = pool.symbols[instr.symbolIndex]
                    val resolvedField = resolveKnownField(fn, instr.srcA, regThisSources, ownerClass, context, fieldName)
                    if (resolvedField != null) {
                        val (targetExpr, fieldDecl) = resolvedField
                        val safeField = KotlinIdentifierSanitizer.sanitizeIdentifier(fieldDecl.name)
                        val rhs = KotlinTypeMapper.coerceExpr("r${instr.srcB}", fn.registerTypes[instr.srcB], fieldDecl.type)
                        sb.append(indent).append(targetExpr).append(".").append(safeField).append(" = ").append(rhs).append("\n")
                    } else {
                        val call = "__hooks.setProperty(r${instr.srcA}, \"${KotlinIdentifierSanitizer.escapeStringLiteral(fieldName)}\", r${instr.srcB})"
                        sb.append(indent).append(call).append("\n")
                    }
                }

                DynamoOpcode.GET_PROP_IC -> {
                    val call = "__icSlots[${instr.icSlot}].getProperty(r${instr.srcA}, __hooks)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.SET_PROP_IC -> {
                    sb.append(indent).append("__icSlots[").append(instr.icSlot).append("].setProperty(r")
                        .append(instr.srcA).append(", r").append(instr.srcB).append(", __hooks)\n")
                }

                DynamoOpcode.GET_INDEX -> {
                    val arrType = fn.registerTypes[instr.srcA]
                    if (arrType is DynamoType.ArrayOf) {
                        val idxExpr = readAsI32(fn, instr.srcB)
                        if (arrType.elementType == DynamoType.U8) {
                            emitOptionalDstAssignTyped(sb, fn, instr.dst, "r${instr.srcA}[$idxExpr].toUByte()", DynamoType.U8, indent)
                        } else {
                            emitOptionalDstAssignTyped(sb, fn, instr.dst, "r${instr.srcA}[$idxExpr]", arrType.elementType, indent)
                        }
                    } else {
                        val call = "__hooks.getIndex(r${instr.srcA}, r${instr.srcB})"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.SET_INDEX -> {
                    val arrType = fn.registerTypes[instr.srcA]
                    if (arrType is DynamoType.ArrayOf) {
                        val idxExpr = readAsI32(fn, instr.srcB)
                        val valTarget = if (arrType.elementType == DynamoType.U8) DynamoType.I8 else arrType.elementType
                        val valExpr = KotlinTypeMapper.coerceExpr("r${instr.srcC}", fn.registerTypes[instr.srcC], valTarget)
                        sb.append(indent).append("r").append(instr.srcA).append("[").append(idxExpr).append("] = ")
                            .append(valExpr).append("\n")
                    } else {
                        sb.append(indent).append("__hooks.setIndex(r").append(instr.srcA).append(", r")
                            .append(instr.srcB).append(", r").append(instr.srcC).append(")\n")
                    }
                }

                DynamoOpcode.DELETE_PROP -> {
                    val sym = KotlinIdentifierSanitizer.escapeStringLiteral(pool.symbols[instr.symbolIndex])
                    val call = "__hooks.deleteProperty(r${instr.srcA}, \"$sym\")"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, call, DynamoType.Bool, indent)
                }

                DynamoOpcode.DELETE_INDEX -> {
                    val call = "__hooks.deleteIndex(r${instr.srcA}, r${instr.srcB})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, call, DynamoType.Bool, indent)
                }

                DynamoOpcode.GET_STATIC -> {
                    val sym = pool.symbols[instr.symbolIndex]
                    val resolved = context.resolveStaticField(sym)
                    if (resolved != null) {
                        emitOptionalDstAssignTyped(sb, fn, instr.dst, resolved.first, resolved.second, indent)
                    } else {
                        val call = "__hooks.getStatic(\"${KotlinIdentifierSanitizer.escapeStringLiteral(sym)}\")"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.SET_STATIC -> {
                    val sym = pool.symbols[instr.symbolIndex]
                    val resolved = context.resolveStaticField(sym)
                    if (resolved != null) {
                        val rhs = KotlinTypeMapper.coerceExpr("r${instr.srcA}", fn.registerTypes[instr.srcA], resolved.second)
                        sb.append(indent).append(resolved.first).append(" = ").append(rhs).append("\n")
                    } else {
                        sb.append(indent).append("__hooks.setStatic(\"")
                            .append(KotlinIdentifierSanitizer.escapeStringLiteral(sym)).append("\", r")
                            .append(instr.srcA).append(")\n")
                    }
                }

                DynamoOpcode.CALL_DIRECT -> {
                    val sym = pool.symbols[instr.symbolIndex]
                    val target = context.resolveDirectCall(sym)
                    if (target != null) {
                        val argsStr = formatTypedCallArgs(fn, instr.argRegs, target.fn.params)
                        val callExpr = "${target.ownerQualifier}.${target.methodName}($argsStr)"
                        if (target.fn.returnType == DynamoType.Void) {
                            sb.append(indent).append(callExpr).append("\n")
                        } else {
                            emitOptionalDstAssignTyped(sb, fn, instr.dst, callExpr, target.fn.returnType, indent)
                        }
                    } else {
                        val arrExpr = formatBoxedArgsArray(instr.argRegs)
                        val call = "__hooks.callDirect(\"${KotlinIdentifierSanitizer.escapeStringLiteral(sym)}\", $arrExpr)"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.CALL_VIRTUAL -> {
                    val methodName = pool.symbols[instr.symbolIndex]
                    val resolvedMethod = resolveKnownMethod(fn, instr.srcA, regThisSources, ownerClass, context, methodName)
                    if (resolvedMethod != null) {
                        val (targetExpr, methodDecl) = resolvedMethod
                        val safeMethod = KotlinIdentifierSanitizer.sanitizeIdentifier(methodDecl.name)
                        val argsStr = formatTypedCallArgs(fn, instr.argRegs, methodDecl.function.params)
                        val callExpr = "$targetExpr.$safeMethod($argsStr)"
                        if (methodDecl.function.returnType == DynamoType.Void) {
                            sb.append(indent).append(callExpr).append("\n")
                        } else {
                            emitOptionalDstAssignTyped(sb, fn, instr.dst, callExpr, methodDecl.function.returnType, indent)
                        }
                    } else {
                        val arrExpr = formatBoxedArgsArray(instr.argRegs)
                        val call = "__hooks.callMethod(r${instr.srcA}, \"${KotlinIdentifierSanitizer.escapeStringLiteral(methodName)}\", $arrExpr)"
                        emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                    }
                }

                DynamoOpcode.CALL_METHOD_IC -> {
                    val methodName = pool.symbols[instr.symbolIndex]
                    val arrExpr = formatBoxedArgsArray(instr.argRegs)
                    val call = "__hooks.callMethod(r${instr.srcA}, \"${KotlinIdentifierSanitizer.escapeStringLiteral(methodName)}\", $arrExpr)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.CALL_DYNAMIC -> {
                    val receiverExpr = if (instr.srcB >= 0) "r${instr.srcB}" else "null"
                    val arrExpr = formatBoxedArgsArray(instr.argRegs)
                    val call = "__hooks.callDynamic(r${instr.srcA}, $receiverExpr, $arrExpr)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.MAKE_CLOSURE -> {
                    val fnId = pool.symbols[instr.symbolIndex]
                    val nested = fn.nestedFunctions.firstOrNull { it.id == fnId || it.name == fnId }
                    if (nested != null) {
                        val helperName = "__dynamoNested_${KotlinIdentifierSanitizer.sanitizeRawIdentifier(nested.id)}"
                        val capArr = formatBoxedArgsArray(instr.argRegs)
                        val lambdaExpr = "{ __callArgs: Array<Any?> -> $helperName($capArr, __callArgs) }"
                        val coerced = KotlinTypeMapper.coerceExpr(lambdaExpr, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(coerced).append("\n")
                    } else {
                        val call = "__hooks.loadEnv(\"${KotlinIdentifierSanitizer.escapeStringLiteral(fnId)}\")"
                        val coerced = KotlinTypeMapper.coerceExpr(call, DynamoType.Dynamic, fn.registerTypes[instr.dst])
                        sb.append(indent).append("r").append(instr.dst).append(" = ").append(coerced).append("\n")
                    }
                }

                DynamoOpcode.ALLOC_CELL -> {
                    val initExpr = if (instr.srcA >= 0) "r${instr.srcA}" else "null"
                    emitOptionalDstAssign(sb, fn, instr.dst, "__hooks.allocCell($initExpr)", indent)
                }

                DynamoOpcode.LOAD_CELL -> {
                    emitOptionalDstAssign(sb, fn, instr.dst, "__hooks.loadCell(r${instr.srcA})", indent)
                }

                DynamoOpcode.STORE_CELL -> {
                    sb.append(indent).append("__hooks.storeCell(r").append(instr.srcA)
                        .append(", r").append(instr.srcB).append(")\n")
                }

                DynamoOpcode.LOAD_ENV -> {
                    val name = pool.symbols[instr.symbolIndex]
                    val capIdx = fn.captureNames.indexOf(name)
                    val expr = if (hasCaptures && capIdx >= 0) {
                        val byRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
                        val rawCap = "__captures.getOrNull($capIdx)"
                        if (byRef) "__hooks.loadCell($rawCap)" else rawCap
                    } else {
                        "__hooks.loadEnv(\"${KotlinIdentifierSanitizer.escapeStringLiteral(name)}\")"
                    }
                    emitOptionalDstAssign(sb, fn, instr.dst, expr, indent)
                }

                DynamoOpcode.STORE_ENV -> {
                    val name = pool.symbols[instr.symbolIndex]
                    val capIdx = fn.captureNames.indexOf(name)
                    val valExpr = "r${instr.srcA}"
                    if (hasCaptures && capIdx >= 0) {
                        val byRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
                        if (byRef) {
                            sb.append(indent).append("if (").append(capIdx).append(" < __captures.size) __hooks.storeCell(__captures[")
                                .append(capIdx).append("], ").append(valExpr).append(")\n")
                        } else {
                            sb.append(indent).append("if (").append(capIdx).append(" < __captures.size) __captures[")
                                .append(capIdx).append("] = ").append(valExpr).append("\n")
                        }
                    } else {
                        sb.append(indent).append("__hooks.storeEnv(\"")
                            .append(KotlinIdentifierSanitizer.escapeStringLiteral(name)).append("\", ")
                            .append(valExpr).append(")\n")
                    }
                }

                DynamoOpcode.DEFINE_ENV -> {
                    val name = KotlinIdentifierSanitizer.escapeStringLiteral(pool.symbols[instr.symbolIndex])
                    sb.append(indent).append("__hooks.defineEnv(\"").append(name).append("\", r")
                        .append(instr.srcA).append(")\n")
                }

                DynamoOpcode.JUMP -> {
                    if (!isSingleBlock) {
                        sb.append(indent).append("__bb = ").append(instr.targetBlock).append("\n")
                        sb.append(indent).append("continue\n")
                    }
                }

                DynamoOpcode.BRANCH_IF_TRUE -> {
                    val cond = evalConditionExpr(fn, instr.srcA)
                    sb.append(indent).append("__bb = if (").append(cond).append(") ")
                        .append(instr.targetBlock).append(" else ").append(instr.falseBlock).append("\n")
                    sb.append(indent).append("continue\n")
                }

                DynamoOpcode.BRANCH_IF_FALSE -> {
                    val cond = evalConditionExpr(fn, instr.srcA)
                    sb.append(indent).append("__bb = if (!(").append(cond).append(")) ")
                        .append(instr.targetBlock).append(" else ").append(instr.falseBlock).append("\n")
                    sb.append(indent).append("continue\n")
                }

                DynamoOpcode.GUARD_TYPE -> {
                    emitGuardDstAssignmentIfNeeded(sb, opts, instr, indent)
                    val guardCond = buildBranchConditionExpr(opts, instr)
                    sb.append(indent).append("__bb = if (").append(guardCond).append(") ")
                        .append(instr.targetBlock).append(" else ").append(instr.falseBlock).append("\n")
                    sb.append(indent).append("continue\n")
                }

                DynamoOpcode.SWITCH_TABLE -> {
                    val keyExpr = readAsI64(fn, instr.srcA)
                    sb.append(indent).append("__bb = when (").append(keyExpr).append(") {\n")
                    for (i in instr.switchKeys.indices) {
                        sb.append(indent).append("    ").append(instr.switchKeys[i]).append("L -> ")
                            .append(instr.switchTargets[i]).append("\n")
                    }
                    sb.append(indent).append("    else -> ").append(instr.targetBlock).append("\n")
                    sb.append(indent).append("}\n")
                    sb.append(indent).append("continue\n")
                }

                DynamoOpcode.RETURN -> {
                    if (opts.isGenerator) {
                        sb.append(indent).append("return@sequence\n")
                    } else if (isConstructor || effectiveReturnType == DynamoType.Void) {
                        sb.append(indent).append("return\n")
                    } else {
                        val retExpr = KotlinTypeMapper.coerceExpr("r${instr.srcA}", fn.registerTypes[instr.srcA], effectiveReturnType)
                        sb.append(indent).append("return ").append(retExpr).append("\n")
                    }
                }

                DynamoOpcode.RETURN_VOID -> {
                    if (opts.isGenerator) {
                        sb.append(indent).append("return@sequence\n")
                    } else if (isConstructor || effectiveReturnType == DynamoType.Void) {
                        sb.append(indent).append("return\n")
                    } else {
                        sb.append(indent).append("return ").append(KotlinTypeMapper.defaultLiteral(effectiveReturnType)).append("\n")
                    }
                }

                DynamoOpcode.THROW -> {
                    sb.append(indent).append("throw __hooks.toThrowable(r").append(instr.srcA).append(")\n")
                }

                DynamoOpcode.CATCH_EXCEPTION -> {
                    val expr = KotlinTypeMapper.coerceExpr("__pendingException", DynamoType.Dynamic, fn.registerTypes[instr.dst])
                    sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
                    sb.append(indent).append("__pendingException = null\n")
                }

                DynamoOpcode.YIELD -> {
                    if (opts.isGenerator) {
                        val yExpr = KotlinTypeMapper.coerceExpr("r${instr.srcA}", fn.registerTypes[instr.srcA], opts.generatorElemType)
                        sb.append(indent).append("yield(").append(yExpr).append(")\n")
                        if (instr.dst >= 0) {
                            val dstType = fn.registerTypes[instr.dst]
                            val resetExpr = if (dstType == DynamoType.Dynamic || dstType is DynamoType.Nullable) "null" else KotlinTypeMapper.defaultLiteral(dstType)
                            sb.append(indent).append("r").append(instr.dst).append(" = ").append(resetExpr).append("\n")
                        }
                    } else {
                        emitOptionalDstAssign(sb, fn, instr.dst, "r${instr.srcA}", indent)
                    }
                }

                DynamoOpcode.AWAIT -> {
                    val call = "__hooks.awaitValue(r${instr.srcA})"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                // ---- Typed 32-bit integer arithmetic, bitwise, comparison & F64 conversions ----
                DynamoOpcode.ADD_I32,
                DynamoOpcode.SUB_I32,
                DynamoOpcode.MUL_I32,
                DynamoOpcode.DIV_I32,
                DynamoOpcode.REM_I32 -> {
                    val op = when (instr.opcode) {
                        DynamoOpcode.ADD_I32 -> "+"
                        DynamoOpcode.SUB_I32 -> "-"
                        DynamoOpcode.MUL_I32 -> "*"
                        DynamoOpcode.DIV_I32 -> "/"
                        else -> "%"
                    }
                    val lhs = readAsI32(fn, instr.srcA)
                    val rhs = readAsI32(fn, instr.srcB)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "(($lhs) $op ($rhs))", DynamoType.I32, indent)
                }

                DynamoOpcode.AND_I32,
                DynamoOpcode.OR_I32,
                DynamoOpcode.XOR_I32,
                DynamoOpcode.SHL_I32,
                DynamoOpcode.SHR_I32,
                DynamoOpcode.USHR_I32 -> {
                    val op = when (instr.opcode) {
                        DynamoOpcode.AND_I32 -> "and"
                        DynamoOpcode.OR_I32 -> "or"
                        DynamoOpcode.XOR_I32 -> "xor"
                        DynamoOpcode.SHL_I32 -> "shl"
                        DynamoOpcode.SHR_I32 -> "shr"
                        else -> "ushr"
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
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "($src).toDouble()", DynamoType.F64, indent)
                }

                DynamoOpcode.CONV_F64_I32 -> {
                    val src = readAsF64(fn, instr.srcA)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "($src).toInt()", DynamoType.I32, indent)
                }

                // ---- Bitcasts & branchless select ----
                DynamoOpcode.F64_TO_BITS_I64 -> {
                    val src = readAsF64(fn, instr.srcA)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "($src).toRawBits()", DynamoType.I64, indent)
                }

                DynamoOpcode.I64_BITS_TO_F64 -> {
                    val src = readAsI64(fn, instr.srcA)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "Double.fromBits($src)", DynamoType.F64, indent)
                }

                DynamoOpcode.SELECT_I32 -> {
                    val cond = evalConditionExpr(fn, instr.srcC)
                    val tExpr = readAsI32(fn, instr.srcA)
                    val fExpr = readAsI32(fn, instr.srcB)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "(if ($cond) $tExpr else $fExpr)", DynamoType.I32, indent)
                }

                DynamoOpcode.SELECT_I64 -> {
                    val cond = evalConditionExpr(fn, instr.srcC)
                    val tExpr = readAsI64(fn, instr.srcA)
                    val fExpr = readAsI64(fn, instr.srcB)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "(if ($cond) $tExpr else $fExpr)", DynamoType.I64, indent)
                }

                DynamoOpcode.SELECT_F64 -> {
                    val cond = evalConditionExpr(fn, instr.srcC)
                    val tExpr = readAsF64(fn, instr.srcA)
                    val fExpr = readAsF64(fn, instr.srcB)
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, "(if ($cond) $tExpr else $fExpr)", DynamoType.F64, indent)
                }

                // ---- Hardware & transcendental FP math ----
                DynamoOpcode.SQRT_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.sqrt(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.ABS_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.abs(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.MIN_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.min(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)})", indent)
                DynamoOpcode.MAX_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.max(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)})", indent)
                DynamoOpcode.FLOOR_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.floor(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.CEIL_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.ceil(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.TRUNC_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.truncate(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.COPYSIGN_F64 -> {
                    val mag = readAsF64(fn, instr.srcA)
                    val sgn = readAsF64(fn, instr.srcB)
                    val expr = "Double.fromBits((($mag).toRawBits() and Long.MAX_VALUE) or (($sgn).toRawBits() and Long.MIN_VALUE))"
                    emitMathExpr(sb, fn, instr.dst, expr, indent)
                }
                DynamoOpcode.FMA_F64 -> emitMathExpr(
                    sb,
                    fn,
                    instr.dst,
                    "com.nexustools.jitdynamo.ir.DynamoFma.fma(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)}, ${readAsF64(fn, instr.srcC)})",
                    indent
                )
                DynamoOpcode.EXP_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.exp(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.EXPM1_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.expm1(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.LOG_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.ln(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.LOG1P_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.ln1p(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.POW_F64 -> emitMathExpr(sb, fn, instr.dst, "(${readAsF64(fn, instr.srcA)}).pow(${readAsF64(fn, instr.srcB)})", indent)
                DynamoOpcode.SIN_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.sin(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.COS_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.cos(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.TANH_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.tanh(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.SINH_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.sinh(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.COSH_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.cosh(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.ATAN2_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.atan2(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)})", indent)
                DynamoOpcode.ERF_F64 -> emitMathExpr(sb, fn, instr.dst, "com.nexustools.jitdynamo.ir.ErfApproximation.erf(${readAsF64(fn, instr.srcA)})", indent)
                DynamoOpcode.HYPOT_F64 -> emitMathExpr(sb, fn, instr.dst, "kotlin.math.hypot(${readAsF64(fn, instr.srcA)}, ${readAsF64(fn, instr.srcB)})", indent)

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
                DynamoOpcode.MEM_LEN -> emitKotlinMemoryOp(sb, fn, instr, indent)

                DynamoOpcode.UDIV_I32 -> {
                    val expr = "(${readAsI32(fn, instr.srcA)}.toUInt() / ${readAsI32(fn, instr.srcB)}.toUInt()).toInt()"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.UREM_I32 -> {
                    val expr = "(${readAsI32(fn, instr.srcA)}.toUInt() % ${readAsI32(fn, instr.srcB)}.toUInt()).toInt()"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.UDIV_I64 -> {
                    val expr = "(${readAsI64(fn, instr.srcA)}.toULong() / ${readAsI64(fn, instr.srcB)}.toULong()).toLong()"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I64, indent)
                }
                DynamoOpcode.UREM_I64 -> {
                    val expr = "(${readAsI64(fn, instr.srcA)}.toULong() % ${readAsI64(fn, instr.srcB)}.toULong()).toLong()"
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
                    val expr = "(${readAsI32(fn, instr.srcA)}.toUInt() $op ${readAsI32(fn, instr.srcB)}.toUInt())"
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
                    val expr = "(${readAsI64(fn, instr.srcA)}.toULong() $op ${readAsI64(fn, instr.srcB)}.toULong())"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.Bool, indent)
                }
                DynamoOpcode.F64_TO_F32 -> {
                    val expr = "${readAsF64(fn, instr.srcA)}.toFloat().toDouble()"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.F64, indent)
                }
                DynamoOpcode.F32_TO_F64 -> {
                    val expr = "${readAsF64(fn, instr.srcA)}"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.F64, indent)
                }
                DynamoOpcode.MEM_LOAD_I8 -> {
                    val expr = "__requireDynamoArena().readI8(${formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.MEM_LOAD_I16 -> {
                    val expr = "__requireDynamoArena().readI16(${formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.MEM_LOAD_U16 -> {
                    val expr = "__requireDynamoArena().readU16(${formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.MEM_LOAD_F32 -> {
                    val expr = "__requireDynamoArena().readF32(${formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)}).toDouble()"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.F64, indent)
                }
                DynamoOpcode.MEM_STORE_I16 -> {
                    sb.append(indent).append("__requireDynamoArena().writeI16(")
                        .append(formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong))
                        .append(", ").append(readAsI32(fn, instr.srcC)).append(".toShort())\n")
                }
                DynamoOpcode.MEM_STORE_F32 -> {
                    sb.append(indent).append("__requireDynamoArena().writeF32(")
                        .append(formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong))
                        .append(", ").append(readAsF64(fn, instr.srcC)).append(".toFloat())\n")
                }
                DynamoOpcode.MEM_GROW -> {
                    val expr = "__requireDynamoArena().grow(${readAsI32(fn, instr.srcB)})"
                    emitOptionalDstAssignTyped(sb, fn, instr.dst, expr, DynamoType.I32, indent)
                }
                DynamoOpcode.CALL_INDIRECT_TABLE -> {
                    val arrExpr = formatBoxedArgsArray(instr.argRegs)
                    val call = "__hooks.callDynamic(r${instr.srcA}, null, $arrExpr)"
                    emitOptionalDstAssign(sb, fn, instr.dst, call, indent)
                }

                DynamoOpcode.HOST_SYSCALL -> {
                    val target = pool.symbols[instr.symbolIndex]
                    val escapedTarget = KotlinIdentifierSanitizer.escapeStringLiteral(target)
                    if (!instr.immBool) {
                        val arrExpr = formatBoxedArgsArray(instr.argRegs)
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

    private fun emitGuardDstAssignmentIfNeeded(
        sb: StringBuilder,
        opts: EmitBodyOptions,
        instr: DynamoInstruction,
        indent: String
    ) {
        if (instr.opcode == DynamoOpcode.GUARD_TYPE && instr.dst >= 0 && instr.dst != instr.srcA) {
            val expr = KotlinTypeMapper.coerceExpr("r${instr.srcA}", opts.fn.registerTypes[instr.srcA], opts.fn.registerTypes[instr.dst])
            sb.append(indent).append("r").append(instr.dst).append(" = ").append(expr).append("\n")
        }
    }

    private fun buildBranchConditionExpr(opts: EmitBodyOptions, instr: DynamoInstruction): String = when (instr.opcode) {
        DynamoOpcode.BRANCH_IF_TRUE -> evalConditionExpr(opts.fn, instr.srcA)
        DynamoOpcode.BRANCH_IF_FALSE -> "!(${evalConditionExpr(opts.fn, instr.srcA)})"
        DynamoOpcode.GUARD_TYPE -> buildKotlinGuardExpr("r${instr.srcA}", instr.typeArg ?: DynamoType.Dynamic, opts.context)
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

    private fun buildKotlinGuardExpr(
        valueExpr: String,
        targetType: DynamoType,
        context: ModuleEmitContext
    ): String = when (targetType) {
        DynamoType.Void -> "($valueExpr == null || $valueExpr === Unit)"
        DynamoType.Dynamic -> "true"
        DynamoType.Bool -> "(($valueExpr as Any?) is Boolean)"
        DynamoType.I8 -> "(($valueExpr as Any?) is Byte)"
        DynamoType.U8 -> "(($valueExpr as Any?) is UByte || (($valueExpr as Any?) is Int && ($valueExpr as Int) in 0..255) || (($valueExpr as Any?) is Byte && ($valueExpr as Byte) >= 0))"
        DynamoType.I16 -> "(($valueExpr as Any?) is Short || ($valueExpr as Any?) is Byte)"
        DynamoType.I32 -> "(($valueExpr as Any?) is Int || ($valueExpr as Any?) is Short || ($valueExpr as Any?) is Byte)"
        DynamoType.I64 -> "(($valueExpr as Any?) is Long || ($valueExpr as Any?) is Int || ($valueExpr as Any?) is Short || ($valueExpr as Any?) is Byte)"
        DynamoType.F32 -> "(($valueExpr as Any?) is Float)"
        DynamoType.F64 -> "(($valueExpr as Any?) is Double || ($valueExpr as Any?) is Float)"
        DynamoType.Str -> "(($valueExpr as Any?) is String)"
        is DynamoType.ArrayOf -> "(($valueExpr as Any?) is Array<*> || ($valueExpr as Any?) is List<*> || ($valueExpr as Any?) is IntArray || ($valueExpr as Any?) is LongArray || ($valueExpr as Any?) is DoubleArray || ($valueExpr as Any?) is FloatArray || ($valueExpr as Any?) is ByteArray || ($valueExpr as Any?) is ShortArray || ($valueExpr as Any?) is BooleanArray)"
        is DynamoType.MapOf -> "(($valueExpr as Any?) is Map<*, *>)"
        is DynamoType.ByRef -> "(($valueExpr as Any?) != null)"
        is DynamoType.Nullable -> "(($valueExpr as Any?) == null || ${buildKotlinGuardExpr(valueExpr, targetType.inner, context)})"
        is DynamoType.Union -> if (targetType.types.isEmpty()) "false" else {
            "(" + targetType.types.joinToString(" || ") { buildKotlinGuardExpr(valueExpr, it, context) } + ")"
        }
        is DynamoType.Ref -> {
            val resolved = resolveKnownKotlinInstanceOfType(targetType.fqn, context)
            if (resolved != null) {
                "(($valueExpr as Any?) is $resolved)"
            } else {
                "__hooks.matchesGuardType($valueExpr, ${KotlinTypeMapper.dynamoTypeExpr(targetType)})"
            }
        }
        is DynamoType.GenericRef -> {
            val resolved = resolveKnownKotlinInstanceOfType(targetType.fqn, context)
            if (resolved != null) {
                "(($valueExpr as Any?) is $resolved)"
            } else {
                "__hooks.matchesGuardType($valueExpr, ${KotlinTypeMapper.dynamoTypeExpr(targetType)})"
            }
        }
        is DynamoType.Tuple, is DynamoType.FunctionType, is DynamoType.TypeVar ->
            "__hooks.matchesGuardType($valueExpr, ${KotlinTypeMapper.dynamoTypeExpr(targetType)})"
    }

    private fun buildCatchMatchExpr(
        payloadExpr: String,
        catchTypeFqn: String?,
        context: ModuleEmitContext
    ): String {
        if (catchTypeFqn == null) return "true"
        val known = resolveKnownKotlinInstanceOfType(catchTypeFqn, context)
        return if (known != null) {
            "(($payloadExpr as Any?) is $known)"
        } else {
            "__hooks.matchesExceptionType($payloadExpr, \"${KotlinIdentifierSanitizer.escapeStringLiteral(catchTypeFqn)}\")"
        }
    }

    private fun isKnownKotlinThrowableType(fqn: String?, context: ModuleEmitContext): String? {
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
            "NoSuchElementException", "kotlin.NoSuchElementException", "java.util.NoSuchElementException" -> "NoSuchElementException"
            "Error", "kotlin.Error", "java.lang.Error" -> "Error"
            "AssertionError", "kotlin.AssertionError", "java.lang.AssertionError" -> "AssertionError"
            else -> null
        }
        if (normalized != null) return normalized

        var cur = context.findClass(fqn)
        val visited = HashSet<String>()
        while (cur != null && visited.add(cur.qualifiedName)) {
            val sup = cur.superClass ?: break
            if (isKnownKotlinThrowableType(sup, context) != null) {
                return context.qualifyClass(context.findClass(fqn)!!)
            }
            cur = context.findClass(sup)
        }
        return null
    }

    private fun resolveKnownKotlinInstanceOfType(fqn: String, context: ModuleEmitContext): String? {
        context.findClass(fqn)?.let { return context.qualifyClass(it) }
        context.findInterface(fqn)?.let { return context.qualifyInterface(it) }
        context.findEnum(fqn)?.let { return context.qualifyEnum(it) }
        return when (fqn) {
            "String", "kotlin.String", "java.lang.String" -> "String"
            "Int", "kotlin.Int", "java.lang.Integer" -> "Int"
            "Long", "kotlin.Long", "java.lang.Long" -> "Long"
            "Double", "kotlin.Double", "java.lang.Double" -> "Double"
            "Float", "kotlin.Float", "java.lang.Float" -> "Float"
            "Short", "kotlin.Short", "java.lang.Short" -> "Short"
            "Byte", "kotlin.Byte", "java.lang.Byte" -> "Byte"
            "UByte", "kotlin.UByte" -> "UByte"
            "Boolean", "kotlin.Boolean", "java.lang.Boolean" -> "Boolean"
            "Throwable", "kotlin.Throwable", "java.lang.Throwable" -> "Throwable"
            "Exception", "kotlin.Exception", "java.lang.Exception" -> "Exception"
            "RuntimeException", "kotlin.RuntimeException", "java.lang.RuntimeException" -> "RuntimeException"
            "IllegalStateException", "kotlin.IllegalStateException", "java.lang.IllegalStateException" -> "IllegalStateException"
            "IllegalArgumentException", "kotlin.IllegalArgumentException", "java.lang.IllegalArgumentException" -> "IllegalArgumentException"
            "NullPointerException", "kotlin.NullPointerException", "java.lang.NullPointerException" -> "NullPointerException"
            "IndexOutOfBoundsException", "kotlin.IndexOutOfBoundsException", "java.lang.IndexOutOfBoundsException" -> "IndexOutOfBoundsException"
            "UnsupportedOperationException", "kotlin.UnsupportedOperationException", "java.lang.UnsupportedOperationException" -> "UnsupportedOperationException"
            "NoSuchElementException", "kotlin.NoSuchElementException", "java.util.NoSuchElementException" -> "NoSuchElementException"
            "Error", "kotlin.Error", "java.lang.Error" -> "Error"
            "AssertionError", "kotlin.AssertionError", "java.lang.AssertionError" -> "AssertionError"
            "Number", "kotlin.Number", "java.lang.Number" -> "Number"
            "CharSequence", "kotlin.CharSequence", "java.lang.CharSequence" -> "CharSequence"
            "List", "kotlin.collections.List", "java.util.List" -> "List<*>"
            "Map", "kotlin.collections.Map", "java.util.Map" -> "Map<*, *>"
            "Set", "kotlin.collections.Set", "java.util.Set" -> "Set<*>"
            else -> null
        }
    }

    private fun guardNeedsHooks(type: DynamoType, context: ModuleEmitContext): Boolean = when (type) {
        DynamoType.Void, DynamoType.Dynamic, DynamoType.Bool, DynamoType.I8, DynamoType.U8,
        DynamoType.I16, DynamoType.I32, DynamoType.I64, DynamoType.F32, DynamoType.F64,
        DynamoType.Str, is DynamoType.ArrayOf, is DynamoType.MapOf, is DynamoType.ByRef -> false
        is DynamoType.Nullable -> guardNeedsHooks(type.inner, context)
        is DynamoType.Union -> type.types.any { guardNeedsHooks(it, context) }
        is DynamoType.Ref -> resolveKnownKotlinInstanceOfType(type.fqn, context) == null
        is DynamoType.GenericRef -> resolveKnownKotlinInstanceOfType(type.fqn, context) == null
        is DynamoType.Tuple, is DynamoType.FunctionType, is DynamoType.TypeVar -> true
    }

    private fun functionNeedsHooks(
        fn: DynamoFunctionDecl,
        context: ModuleEmitContext,
        ownerClass: DynamoClassDecl?
    ): Boolean {
        if (fn.tryRegions.isNotEmpty()) return true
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
                        if (sym == null || resolveKnownKotlinInstanceOfType(sym, context) == null) return true
                    }
                    DynamoOpcode.DYN_CAST -> {
                        val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                        val resolved = when (targetType) {
                            is DynamoType.Ref -> resolveKnownKotlinInstanceOfType(targetType.fqn, context)
                            is DynamoType.GenericRef -> resolveKnownKotlinInstanceOfType(targetType.fqn, context)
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
                        if (!fn.registerTypes[instr.srcA].isPrimitiveNumeric()) return true
                    }
                    DynamoOpcode.SELECT_I32, DynamoOpcode.SELECT_I64, DynamoOpcode.SELECT_F64 -> {
                        if (!fn.registerTypes[instr.srcC].isPrimitiveNumeric()) return true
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
        fieldName: String
    ): Pair<String, DynamoFieldDecl>? {
        val regType = fn.registerTypes[srcReg]
        if (regType is DynamoType.Ref) {
            val field = context.findClass(regType.fqn)?.fields?.firstOrNull { it.name == fieldName }
            if (field != null) return "r$srcReg" to field
        }
        if (srcReg in regThisSources && ownerClass != null) {
            val field = ownerClass.fields.firstOrNull { it.name == fieldName }
            if (field != null) return "this" to field
        }
        return null
    }

    private fun resolveKnownMethod(
        fn: DynamoFunctionDecl,
        srcReg: Int,
        regThisSources: Set<Int>,
        ownerClass: DynamoClassDecl?,
        context: ModuleEmitContext,
        methodName: String
    ): Pair<String, DynamoMethodDecl>? {
        val regType = fn.registerTypes[srcReg]
        if (regType is DynamoType.Ref) {
            val method = context.findMethodOnType(regType.fqn, methodName)
            if (method != null) return "r$srcReg" to method
        }
        if (srcReg in regThisSources && ownerClass != null) {
            val method = ownerClass.methods.firstOrNull { it.name == methodName }
            if (method != null) return "this" to method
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
            val coerced = KotlinTypeMapper.coerceExpr(expr, DynamoType.Dynamic, fn.registerTypes[dst])
            sb.append(indent).append("r").append(dst).append(" = ").append(coerced).append("\n")
        } else {
            sb.append(indent).append(expr).append("\n")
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
            val coerced = KotlinTypeMapper.coerceExpr(expr, exprType, fn.registerTypes[instrSafeDst(dst)])
            sb.append(indent).append("r").append(dst).append(" = ").append(coerced).append("\n")
        } else {
            sb.append(indent).append(expr).append("\n")
        }
    }

    private fun instrSafeDst(dst: Int): Int = dst

    private fun readAsI32(fn: DynamoFunctionDecl, reg: Int): String =
        KotlinTypeMapper.coerceExpr("r$reg", fn.registerTypes[reg], DynamoType.I32)

    private fun readAsI64(fn: DynamoFunctionDecl, reg: Int): String =
        KotlinTypeMapper.coerceExpr("r$reg", fn.registerTypes[reg], DynamoType.I64)

    private fun readAsF64(fn: DynamoFunctionDecl, reg: Int): String =
        KotlinTypeMapper.coerceExpr("r$reg", fn.registerTypes[reg], DynamoType.F64)

    private fun evalConditionExpr(fn: DynamoFunctionDecl, reg: Int): String {
        val regType = fn.registerTypes[reg]
        return when {
            regType == DynamoType.Bool -> "r$reg"
            regType == DynamoType.U8 -> "(r$reg != 0u.toUByte())"
            regType.isIntegerLike() -> "r$reg.toLong() != 0L"
            regType == DynamoType.F32 -> "(r$reg != 0.0f && !r$reg.isNaN())"
            regType == DynamoType.F64 -> "(r$reg != 0.0 && !r$reg.isNaN())"
            else -> "__hooks.isTruthy(r$reg)"
        }
    }

    private fun formatBoxedArgsArray(argRegs: IntArray): String {
        if (argRegs.isEmpty()) return "emptyArray()"
        return "arrayOf(${argRegs.joinToString(", ") { "r$it" }})"
    }

    private fun formatTypedCallArgs(
        fn: DynamoFunctionDecl,
        argRegs: IntArray,
        params: List<DynamoParamDecl>
    ): String {
        return argRegs.indices.joinToString(", ") { i ->
            val reg = argRegs[i]
            val targetType = params.getOrNull(i)?.type ?: DynamoType.Dynamic
            KotlinTypeMapper.coerceExpr("r$reg", fn.registerTypes[reg], targetType)
        }
    }

    private fun hasAnyDefaultParam(params: List<DynamoParamDecl>): Boolean =
        params.any { it.hasDefaultValue && !it.isVariadic }

    private fun formatParamList(params: List<DynamoParamDecl>, includeDefaults: Boolean): String {
        return params.mapIndexed { idx, param ->
            val pName = KotlinIdentifierSanitizer.sanitizeIdentifier(param.name.ifEmpty { "p$idx" })
            val annPrefix = if (param.annotations.isEmpty()) {
                ""
            } else {
                param.annotations.joinToString(" ") { formatInlineAnnotation(it) } + " "
            }
            if (param.isVariadic) {
                val rawType = param.type
                val elemType = if (rawType is DynamoType.ArrayOf) rawType.elementType else rawType
                val pType = KotlinTypeMapper.mapVariableType(elemType)
                "${annPrefix}vararg $pName: $pType"
            } else {
                val pType = KotlinTypeMapper.mapVariableType(param.type)
                val defSuffix = if (includeDefaults && param.hasDefaultValue) {
                    " = ${formatLiteral(param.defaultValue, param.type)}"
                } else ""
                "$annPrefix$pName: $pType$defSuffix"
            }
        }.joinToString(", ")
    }

    private fun mapEffectiveReturnType(returnType: DynamoType, isGenerator: Boolean): String = if (isGenerator) {
        val elem = if (returnType == DynamoType.Void) "Any?" else KotlinTypeMapper.mapType(returnType)
        "Sequence<$elem>"
    } else {
        KotlinTypeMapper.mapType(returnType)
    }

    private fun mapTypeVisibility(visibility: DynamoVisibility, isNested: Boolean): String = when (visibility) {
        DynamoVisibility.PUBLIC -> ""
        DynamoVisibility.PROTECTED -> if (isNested) "protected " else ""
        DynamoVisibility.PRIVATE -> "private "
        DynamoVisibility.INTERNAL -> "internal "
    }

    private fun mapVisibility(visibility: DynamoVisibility): String = when (visibility) {
        DynamoVisibility.PUBLIC -> ""
        DynamoVisibility.PROTECTED -> "protected "
        DynamoVisibility.PRIVATE -> "private "
        DynamoVisibility.INTERNAL -> "internal "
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
        val fqn = KotlinIdentifierSanitizer.sanitizeQualifiedTypeName(ann.fqn)
        if (ann.arguments.isEmpty()) return "@$fqn"
        val args = ann.arguments.entries.joinToString(", ") { (k, v) ->
            val key = KotlinIdentifierSanitizer.sanitizeIdentifier(k)
            "$key = ${formatAnyLiteral(v)}"
        }
        return "@$fqn($args)"
    }

    private fun sanitizeTypeRef(raw: String): String {
        val trimmed = raw.trim()
        val lt = trimmed.indexOf('<')
        if (lt < 0 || !trimmed.endsWith('>')) {
            return KotlinIdentifierSanitizer.sanitizeQualifiedTypeName(trimmed)
        }
        val base = KotlinIdentifierSanitizer.sanitizeQualifiedTypeName(trimmed.substring(0, lt))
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
        if (value == null) return KotlinTypeMapper.defaultLiteral(targetType)
        return when (targetType) {
            DynamoType.Bool -> (value as? Boolean ?: (value.toString() == "true")).toString()
            DynamoType.I8 -> "${(value as? Number)?.toInt() ?: value.toString().toIntOrNull() ?: 0}.toByte()"
            DynamoType.U8 -> "${((value as? Number)?.toInt() ?: value.toString().toIntOrNull() ?: 0) and 0xFF}u.toUByte()"
            DynamoType.I16 -> "${(value as? Number)?.toInt() ?: value.toString().toIntOrNull() ?: 0}.toShort()"
            DynamoType.I32 -> ((value as? Number)?.toInt() ?: value.toString().toIntOrNull() ?: 0).toString()
            DynamoType.I64 -> "${(value as? Number)?.toLong() ?: value.toString().toLongOrNull() ?: 0L}L"
            DynamoType.F32 -> formatFloatLiteral((value as? Number)?.toFloat() ?: value.toString().toFloatOrNull() ?: 0.0f)
            DynamoType.F64 -> formatDoubleLiteral((value as? Number)?.toDouble() ?: value.toString().toDoubleOrNull() ?: 0.0)
            DynamoType.Str -> "\"${KotlinIdentifierSanitizer.escapeStringLiteral(value.toString())}\""
            else -> formatAnyLiteral(value)
        }
    }

    private fun formatAnyLiteral(value: Any?): String = when (DynamoPlatformNumbers.numericKindOrNull(value)) {
        DynamoNumericKind.BYTE -> "${(value as Number).toInt()}.toByte()"
        DynamoNumericKind.SHORT -> "${(value as Number).toInt()}.toShort()"
        DynamoNumericKind.INT -> (value as Number).toInt().toString()
        DynamoNumericKind.LONG -> "${value as Long}L"
        DynamoNumericKind.FLOAT -> formatFloatLiteral((value as Number).toFloat())
        DynamoNumericKind.DOUBLE -> formatDoubleLiteral((value as Number).toDouble())
        null -> when (value) {
            null -> "null"
            is Boolean -> value.toString()
            is String -> "\"${KotlinIdentifierSanitizer.escapeStringLiteral(value)}\""
            is ByteArray -> formatByteArrayLiteral(value)
            is List<*> -> "listOf(${value.joinToString(", ") { formatAnyLiteral(it) }})"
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
        if (bytes.isEmpty()) return "ByteArray(0)"
        return "byteArrayOf(${bytes.joinToString(", ") { "${it.toInt()}.toByte()" }})"
    }

    private fun formatStringAnyMapExpr(map: Map<String, Any?>): String {
        if (map.isEmpty()) return "emptyMap()"
        val entries = map.entries.joinToString(", ") { (k, v) ->
            "\"${KotlinIdentifierSanitizer.escapeStringLiteral(k)}\" to ${formatAnyLiteral(v)}"
        }
        return "mapOf($entries)"
    }

    private fun formatKtCharLiteral(ch: Char): String = when (ch) {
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
        val sanitizedPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
            .replace("`", "")
        return if (sanitizedPkg.isEmpty()) {
            "$simpleTypeName.kt"
        } else {
            "${sanitizedPkg.replace('.', '/')}/$simpleTypeName.kt"
        }
    }

    private fun isPrimitiveArrayElement(type: DynamoType): Boolean = when (type) {
        DynamoType.F64,
        DynamoType.I32,
        DynamoType.I64,
        DynamoType.F32,
        DynamoType.I8,
        DynamoType.U8 -> true
        else -> false
    }

    private fun isDirectArenaType(type: DynamoType?): Boolean =
        type is DynamoType.Ref && (
            type.fqn == "com.nexustools.jitdynamo.spi.DynamoLinearArena" ||
                type.fqn == "DynamoLinearArena"
            )

    private fun collectClassFunctions(cls: DynamoClassDecl): List<DynamoFunctionDecl> = buildList {
        cls.constructors.forEach { add(it.function) }
        cls.methods.forEach { add(it.function) }
        cls.staticMethods.forEach { add(it.function) }
        cls.nestedClasses.forEach { addAll(collectClassFunctions(it)) }
    }

    private fun collectNamespaceFunctions(ns: DynamoNamespaceDecl): List<DynamoFunctionDecl> = buildList {
        addAll(ns.functions)
        ns.classes.forEach { addAll(collectClassFunctions(it)) }
        ns.enums.forEach { en ->
            en.methods.forEach { add(it.function) }
            en.staticMethods.forEach { add(it.function) }
        }
        ns.namespaces.forEach { addAll(collectNamespaceFunctions(it)) }
    }

    private fun functionUsesOpcode(fn: DynamoFunctionDecl, opcode: DynamoOpcode): Boolean {
        if (fn.blocks.any { b -> b.instructions.any { it.opcode == opcode } }) return true
        return fn.nestedFunctions.any { functionUsesOpcode(it, opcode) }
    }

    private fun emitFileImports(sb: StringBuilder, functions: List<DynamoFunctionDecl>) {
        if (functions.any { functionUsesOpcode(it, DynamoOpcode.POW_F64) }) {
            sb.append("import kotlin.math.pow\n\n")
        }
    }

    private fun functionNeedsMemoryHelpers(fn: DynamoFunctionDecl): Boolean {
        for (b in fn.blocks) {
            for (ins in b.instructions) {
                when (ins.opcode) {
                    DynamoOpcode.MEM_LOAD_F64,
                    DynamoOpcode.MEM_STORE_F64,
                    DynamoOpcode.MEM_LOAD_I32,
                    DynamoOpcode.MEM_STORE_I32,
                    DynamoOpcode.MEM_LOAD_I64,
                    DynamoOpcode.MEM_STORE_I64,
                    DynamoOpcode.MEM_LOAD_U8,
                    DynamoOpcode.MEM_STORE_U8,
                    DynamoOpcode.MEM_FILL,
                    DynamoOpcode.MEM_LEN -> {
                        val baseType = if (ins.srcA >= 0) fn.registerTypes[ins.srcA] else null
                        if (baseType == null || baseType.isIntegerLike() || baseType == DynamoType.Dynamic ||
                            (baseType is DynamoType.ArrayOf && (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) &&
                                ins.opcode in setOf(
                                    DynamoOpcode.MEM_LOAD_F64, DynamoOpcode.MEM_STORE_F64,
                                    DynamoOpcode.MEM_LOAD_I32, DynamoOpcode.MEM_STORE_I32,
                                    DynamoOpcode.MEM_LOAD_I64, DynamoOpcode.MEM_STORE_I64
                                ))
                        ) {
                            return true
                        }
                    }
                    DynamoOpcode.MEM_COPY -> return true
                    DynamoOpcode.HOST_SYSCALL -> if (ins.immBool) return true
                    else -> Unit
                }
            }
        }
        return fn.nestedFunctions.any { functionNeedsMemoryHelpers(it) }
    }

    private fun emitMemoryInfrastructure(sb: StringBuilder, indent: String) {
        sb.append(indent).append("@kotlin.concurrent.Volatile\n")
        sb.append(indent).append("private var __activeDynamoArena: com.nexustools.jitdynamo.spi.DynamoLinearArena? = null\n\n")
        sb.append(indent).append("fun setDynamoArena(arena: com.nexustools.jitdynamo.spi.DynamoLinearArena?) {\n")
        sb.append(indent).append("    __activeDynamoArena = arena\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __requireDynamoArena(): com.nexustools.jitdynamo.spi.DynamoLinearArena =\n")
        sb.append(indent).append("    __activeDynamoArena ?: throw IllegalStateException(\"Memory operation requires active DynamoLinearArena\")\n\n")
        sb.append(indent).append("private fun __dynamoArenaOff(baseOff: Long, idxOrOff: Long, immLong: Long): Int {\n")
        sb.append(indent).append("    val scale = com.nexustools.jitdynamo.ir.DynamoMemoryFlags.byteScale(immLong)\n")
        sb.append(indent).append("    val eff = if (scale > 0) scale.toLong() else 1L\n")
        sb.append(indent).append("    return (baseOff + idxOrOff * eff).toInt()\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoArrayIdx(baseOff: Long, idxOrOff: Long, immLong: Long, elemBytes: Int): Int {\n")
        sb.append(indent).append("    val scale = com.nexustools.jitdynamo.ir.DynamoMemoryFlags.byteScale(immLong)\n")
        sb.append(indent).append("    return when (scale) {\n")
        sb.append(indent).append("        0, elemBytes -> (baseOff / elemBytes + idxOrOff).toInt()\n")
        sb.append(indent).append("        1 -> ((baseOff + idxOrOff) / elemBytes).toInt()\n")
        sb.append(indent).append("        else -> ((baseOff + idxOrOff * scale) / elemBytes).toInt()\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoResolveTarget(obj: Any?): Pair<Any?, Long> = when (obj) {\n")
        sb.append(indent).append("    is com.nexustools.jitdynamo.spi.DynamoLinearArena, is DoubleArray, is IntArray, is LongArray, is ByteArray -> obj to 0L\n")
        sb.append(indent).append("    is Number -> __requireDynamoArena() to obj.toLong()\n")
        sb.append(indent).append("    null -> __requireDynamoArena() to 0L\n")
        sb.append(indent).append("    else -> throw IllegalStateException(\"Unsupported memory buffer: \${obj::class.simpleName}\")\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoReadI32Bytes(b: ByteArray, o: Int): Int =\n")
        sb.append(indent).append("    (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)\n\n")
        sb.append(indent).append("private fun __dynamoWriteI32Bytes(b: ByteArray, o: Int, v: Int) {\n")
        sb.append(indent).append("    b[o] = (v and 0xFF).toByte(); b[o + 1] = ((v ushr 8) and 0xFF).toByte(); b[o + 2] = ((v ushr 16) and 0xFF).toByte(); b[o + 3] = ((v ushr 24) and 0xFF).toByte()\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoReadI64Bytes(b: ByteArray, o: Int): Long =\n")
        sb.append(indent).append("    (b[o].toLong() and 0xFFL) or ((b[o + 1].toLong() and 0xFFL) shl 8) or ((b[o + 2].toLong() and 0xFFL) shl 16) or ((b[o + 3].toLong() and 0xFFL) shl 24) or ((b[o + 4].toLong() and 0xFFL) shl 32) or ((b[o + 5].toLong() and 0xFFL) shl 40) or ((b[o + 6].toLong() and 0xFFL) shl 48) or ((b[o + 7].toLong() and 0xFFL) shl 56)\n\n")
        sb.append(indent).append("private fun __dynamoWriteI64Bytes(b: ByteArray, o: Int, v: Long) {\n")
        sb.append(indent).append("    for (i in 0 until 8) b[o + i] = ((v ushr (i * 8)) and 0xFFL).toByte()\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemLoadF64(targetObj: Any?, idxOrOff: Long, immLong: Long): Double {\n")
        sb.append(indent).append("    val (t, base) = __dynamoResolveTarget(targetObj)\n")
        sb.append(indent).append("    return when (t) {\n")
        sb.append(indent).append("        is com.nexustools.jitdynamo.spi.DynamoLinearArena -> t.readF64(__dynamoArenaOff(base, idxOrOff, immLong))\n")
        sb.append(indent).append("        is DoubleArray -> t[__dynamoArrayIdx(base, idxOrOff, immLong, 8)]\n")
        sb.append(indent).append("        is ByteArray -> Double.fromBits(__dynamoReadI64Bytes(t, __dynamoArenaOff(base, idxOrOff, immLong)))\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_LOAD_F64 unsupported target\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemStoreF64(targetObj: Any?, idxOrOff: Long, immLong: Long, value: Double) {\n")
        sb.append(indent).append("    val (t, base) = __dynamoResolveTarget(targetObj)\n")
        sb.append(indent).append("    when (t) {\n")
        sb.append(indent).append("        is com.nexustools.jitdynamo.spi.DynamoLinearArena -> t.writeF64(__dynamoArenaOff(base, idxOrOff, immLong), value)\n")
        sb.append(indent).append("        is DoubleArray -> t[__dynamoArrayIdx(base, idxOrOff, immLong, 8)] = value\n")
        sb.append(indent).append("        is ByteArray -> __dynamoWriteI64Bytes(t, __dynamoArenaOff(base, idxOrOff, immLong), value.toRawBits())\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_STORE_F64 unsupported target\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemLoadI32(targetObj: Any?, idxOrOff: Long, immLong: Long): Int {\n")
        sb.append(indent).append("    val (t, base) = __dynamoResolveTarget(targetObj)\n")
        sb.append(indent).append("    return when (t) {\n")
        sb.append(indent).append("        is com.nexustools.jitdynamo.spi.DynamoLinearArena -> t.readI32(__dynamoArenaOff(base, idxOrOff, immLong))\n")
        sb.append(indent).append("        is IntArray -> t[__dynamoArrayIdx(base, idxOrOff, immLong, 4)]\n")
        sb.append(indent).append("        is ByteArray -> __dynamoReadI32Bytes(t, __dynamoArenaOff(base, idxOrOff, immLong))\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_LOAD_I32 unsupported target\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemStoreI32(targetObj: Any?, idxOrOff: Long, immLong: Long, value: Int) {\n")
        sb.append(indent).append("    val (t, base) = __dynamoResolveTarget(targetObj)\n")
        sb.append(indent).append("    when (t) {\n")
        sb.append(indent).append("        is com.nexustools.jitdynamo.spi.DynamoLinearArena -> t.writeI32(__dynamoArenaOff(base, idxOrOff, immLong), value)\n")
        sb.append(indent).append("        is IntArray -> t[__dynamoArrayIdx(base, idxOrOff, immLong, 4)] = value\n")
        sb.append(indent).append("        is ByteArray -> __dynamoWriteI32Bytes(t, __dynamoArenaOff(base, idxOrOff, immLong), value)\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_STORE_I32 unsupported target\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemLoadI64(targetObj: Any?, idxOrOff: Long, immLong: Long): Long {\n")
        sb.append(indent).append("    val (t, base) = __dynamoResolveTarget(targetObj)\n")
        sb.append(indent).append("    return when (t) {\n")
        sb.append(indent).append("        is com.nexustools.jitdynamo.spi.DynamoLinearArena -> t.readI64(__dynamoArenaOff(base, idxOrOff, immLong))\n")
        sb.append(indent).append("        is LongArray -> t[__dynamoArrayIdx(base, idxOrOff, immLong, 8)]\n")
        sb.append(indent).append("        is ByteArray -> __dynamoReadI64Bytes(t, __dynamoArenaOff(base, idxOrOff, immLong))\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_LOAD_I64 unsupported target\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemStoreI64(targetObj: Any?, idxOrOff: Long, immLong: Long, value: Long) {\n")
        sb.append(indent).append("    val (t, base) = __dynamoResolveTarget(targetObj)\n")
        sb.append(indent).append("    when (t) {\n")
        sb.append(indent).append("        is com.nexustools.jitdynamo.spi.DynamoLinearArena -> t.writeI64(__dynamoArenaOff(base, idxOrOff, immLong), value)\n")
        sb.append(indent).append("        is LongArray -> t[__dynamoArrayIdx(base, idxOrOff, immLong, 8)] = value\n")
        sb.append(indent).append("        is ByteArray -> __dynamoWriteI64Bytes(t, __dynamoArenaOff(base, idxOrOff, immLong), value)\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_STORE_I64 unsupported target\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemLoadU8(targetObj: Any?, idxOrOff: Long, immLong: Long): Int {\n")
        sb.append(indent).append("    val (t, base) = __dynamoResolveTarget(targetObj)\n")
        sb.append(indent).append("    val off = __dynamoArenaOff(base, idxOrOff, immLong)\n")
        sb.append(indent).append("    return when (t) {\n")
        sb.append(indent).append("        is com.nexustools.jitdynamo.spi.DynamoLinearArena -> t.readU8(off)\n")
        sb.append(indent).append("        is ByteArray -> t[off].toInt() and 0xFF\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_LOAD_U8 unsupported target\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemStoreU8(targetObj: Any?, idxOrOff: Long, immLong: Long, value: Int) {\n")
        sb.append(indent).append("    val (t, base) = __dynamoResolveTarget(targetObj)\n")
        sb.append(indent).append("    val off = __dynamoArenaOff(base, idxOrOff, immLong)\n")
        sb.append(indent).append("    when (t) {\n")
        sb.append(indent).append("        is com.nexustools.jitdynamo.spi.DynamoLinearArena -> t.writeU8(off, value)\n")
        sb.append(indent).append("        is ByteArray -> t[off] = (value and 0xFF).toByte()\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_STORE_U8 unsupported target\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemCopy(dstObj: Any?, dstOffIn: Long, srcObj: Any?, srcOffIn: Long, length: Long) {\n")
        sb.append(indent).append("    val len = length.toInt()\n")
        sb.append(indent).append("    val (dt, db) = __dynamoResolveTarget(dstObj)\n")
        sb.append(indent).append("    val (st, sb2) = __dynamoResolveTarget(srcObj)\n")
        sb.append(indent).append("    val dstOff = (db + dstOffIn).toInt()\n")
        sb.append(indent).append("    val srcOff = (sb2 + srcOffIn).toInt()\n")
        sb.append(indent).append("    when {\n")
        sb.append(indent).append("        dt is com.nexustools.jitdynamo.spi.DynamoLinearArena && st === dt -> dt.copyRange(dstOff, srcOff, len)\n")
        sb.append(indent).append("        dt is ByteArray && st is ByteArray -> st.copyInto(dt, destinationOffset = dstOff, startIndex = srcOff, endIndex = srcOff + len)\n")
        sb.append(indent).append("        dt is com.nexustools.jitdynamo.spi.DynamoLinearArena && st is com.nexustools.jitdynamo.spi.DynamoLinearArena -> for (i in 0 until len) dt.writeU8(dstOff + i, st.readU8(srcOff + i))\n")
        sb.append(indent).append("        dt is com.nexustools.jitdynamo.spi.DynamoLinearArena && st is ByteArray -> for (i in 0 until len) dt.writeU8(dstOff + i, st[srcOff + i].toInt() and 0xFF)\n")
        sb.append(indent).append("        dt is ByteArray && st is com.nexustools.jitdynamo.spi.DynamoLinearArena -> for (i in 0 until len) dt[dstOff + i] = st.readU8(srcOff + i).toByte()\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_COPY unsupported target combination\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemFill(targetObj: Any?, offset: Long, length: Long, fillByte: Byte) {\n")
        sb.append(indent).append("    val (t, base) = __dynamoResolveTarget(targetObj)\n")
        sb.append(indent).append("    val off = (base + offset).toInt()\n")
        sb.append(indent).append("    val len = length.toInt()\n")
        sb.append(indent).append("    when (t) {\n")
        sb.append(indent).append("        is com.nexustools.jitdynamo.spi.DynamoLinearArena -> t.fillBytes(off, len, fillByte)\n")
        sb.append(indent).append("        is ByteArray -> if (len > 0) t.fill(fillByte, off, off + len)\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_FILL unsupported target\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("}\n\n")
        sb.append(indent).append("private fun __dynamoMemLen(targetObj: Any?, immLong: Long): Long {\n")
        sb.append(indent).append("    val (t, _) = __dynamoResolveTarget(targetObj)\n")
        sb.append(indent).append("    val rawBytes: Long = when (t) {\n")
        sb.append(indent).append("        is com.nexustools.jitdynamo.spi.DynamoLinearArena -> t.byteLength.toLong()\n")
        sb.append(indent).append("        is ByteArray -> t.size.toLong()\n")
        sb.append(indent).append("        is DoubleArray -> t.size.toLong() * 8L\n")
        sb.append(indent).append("        is IntArray -> t.size.toLong() * 4L\n")
        sb.append(indent).append("        is LongArray -> t.size.toLong() * 8L\n")
        sb.append(indent).append("        else -> throw IllegalStateException(\"MEM_LEN unsupported target\")\n")
        sb.append(indent).append("    }\n")
        sb.append(indent).append("    val scale = com.nexustools.jitdynamo.ir.DynamoMemoryFlags.byteScale(immLong)\n")
        sb.append(indent).append("    return if (scale > 1) rawBytes / scale else rawBytes\n")
        sb.append(indent).append("}\n\n")
    }

    private fun emitMathExpr(sb: StringBuilder, fn: DynamoFunctionDecl, dst: Int, expr: String, indent: String) {
        emitOptionalDstAssignTyped(sb, fn, dst, expr, DynamoType.F64, indent)
    }

    private fun formatKtArenaByteOffsetExpr(fn: DynamoFunctionDecl, offsetReg: Int, immLong: Long): String {
        val scale = DynamoMemoryFlags.byteScale(immLong)
        val effScale = if (scale > 0) scale else 1
        val idxExpr = readAsI32(fn, offsetReg)
        return if (effScale == 1) idxExpr else "(($idxExpr) * $effScale)"
    }

    private fun formatKtArrayIndexExpr(fn: DynamoFunctionDecl, offsetReg: Int, immLong: Long, elemBytes: Int): String {
        val scale = DynamoMemoryFlags.byteScale(immLong)
        val idxExpr = readAsI32(fn, offsetReg)
        return when (scale) {
            0, elemBytes -> idxExpr
            1 -> "(($idxExpr) / $elemBytes)"
            else -> "((($idxExpr) * $scale) / $elemBytes)"
        }
    }

    private fun emitKotlinMemoryOp(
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
                        "__requireDynamoArena().$arenaMethod(${formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)})"
                    isDirectArenaType(baseType) ->
                        "r${instr.srcA}.$arenaMethod(${formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)})"
                    baseType is DynamoType.ArrayOf && baseType.elementType == expectedType && expectedType != DynamoType.U8 ->
                        "r${instr.srcA}[${formatKtArrayIndexExpr(fn, instr.srcB, instr.immLong, bytes)}]"
                    baseType is DynamoType.ArrayOf &&
                        (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) &&
                        instr.opcode == DynamoOpcode.MEM_LOAD_U8 ->
                        "(r${instr.srcA}[${formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)}].toInt() and 0xFF)"
                    else ->
                        "$helperName(r${instr.srcA}, ${readAsI64(fn, instr.srcB)}, ${instr.immLong}L)"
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
                        .append("(").append(formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong))
                        .append(", ").append(valueStr).append(")\n")
                    isDirectArenaType(baseType) -> sb.append(indent).append("r").append(instr.srcA).append(".").append(arenaMethod)
                        .append("(").append(formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong))
                        .append(", ").append(valueStr).append(")\n")
                    baseType is DynamoType.ArrayOf && baseType.elementType == expectedType && expectedType != DynamoType.U8 ->
                        sb.append(indent).append("r").append(instr.srcA)
                            .append("[").append(formatKtArrayIndexExpr(fn, instr.srcB, instr.immLong, bytes)).append("] = ")
                            .append(valueStr).append("\n")
                    baseType is DynamoType.ArrayOf &&
                        (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) &&
                        instr.opcode == DynamoOpcode.MEM_STORE_U8 ->
                        sb.append(indent).append("r").append(instr.srcA)
                            .append("[").append(formatKtArenaByteOffsetExpr(fn, instr.srcB, instr.immLong)).append("] = ((")
                            .append(valueStr).append(") and 0xFF).toByte()\n")
                    else -> sb.append(indent).append(helperName).append("(r").append(instr.srcA).append(", ")
                        .append(readAsI64(fn, instr.srcB)).append(", ").append(instr.immLong).append("L, ")
                        .append(valueStr).append(")\n")
                }
            }
            DynamoOpcode.MEM_COPY -> {
                if (instr.argRegs.isEmpty()) {
                    sb.append(indent).append("__requireDynamoArena().copyRange(")
                        .append(readAsI32(fn, instr.srcA)).append(", ")
                        .append(readAsI32(fn, instr.srcB)).append(", ")
                        .append(readAsI32(fn, instr.srcC)).append(")\n")
                } else {
                    val dstObj = if (instr.srcA >= 0) "r${instr.srcA}" else "null"
                    val srcObj = if (instr.srcB >= 0) "r${instr.srcB}" else "null"
                    sb.append(indent).append("__dynamoMemCopy(")
                        .append(dstObj).append(", ").append(readAsI64(fn, instr.argRegs[0])).append(", ")
                        .append(srcObj).append(", ").append(readAsI64(fn, instr.argRegs[1])).append(", ")
                        .append(readAsI64(fn, instr.srcC)).append(")\n")
                }
            }
            DynamoOpcode.MEM_FILL -> {
                val fillExpr = if (instr.argRegs.isNotEmpty()) {
                    "(${readAsI32(fn, instr.argRegs[0])}).toByte()"
                } else {
                    "${((instr.immLong ushr 8) and 0xFFL).toByte()}.toByte()"
                }
                when {
                    baseType == null -> sb.append(indent).append("__requireDynamoArena().fillBytes(")
                        .append(readAsI32(fn, instr.srcB)).append(", ").append(readAsI32(fn, instr.srcC))
                        .append(", ").append(fillExpr).append(")\n")
                    isDirectArenaType(baseType) -> sb.append(indent).append("r").append(instr.srcA).append(".fillBytes(")
                        .append(readAsI32(fn, instr.srcB)).append(", ").append(readAsI32(fn, instr.srcC))
                        .append(", ").append(fillExpr).append(")\n")
                    baseType is DynamoType.ArrayOf && (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) -> {
                        val offExpr = readAsI32(fn, instr.srcB)
                        val lenExpr = readAsI32(fn, instr.srcC)
                        sb.append(indent).append("if (").append(lenExpr).append(" > 0) r").append(instr.srcA)
                            .append(".fill(").append(fillExpr).append(", ").append(offExpr).append(", (")
                            .append(offExpr).append(") + (").append(lenExpr).append("))\n")
                    }
                    else -> sb.append(indent).append("__dynamoMemFill(r").append(instr.srcA).append(", ")
                        .append(readAsI64(fn, instr.srcB)).append(", ").append(readAsI64(fn, instr.srcC))
                        .append(", ").append(fillExpr).append(")\n")
                }
            }
            DynamoOpcode.MEM_LEN -> {
                val scale = DynamoMemoryFlags.byteScale(instr.immLong)
                val rawExpr = when {
                    baseType == null -> "__requireDynamoArena().byteLength.toLong()"
                    isDirectArenaType(baseType) -> "r${instr.srcA}.byteLength.toLong()"
                    baseType is DynamoType.ArrayOf -> {
                        val elemBytes = when (baseType.elementType) {
                            DynamoType.F64, DynamoType.I64 -> 8L
                            DynamoType.I32, DynamoType.F32 -> 4L
                            DynamoType.I16 -> 2L
                            else -> 1L
                        }
                        if (elemBytes == 1L) "r${instr.srcA}.size.toLong()" else "(r${instr.srcA}.size.toLong() * ${elemBytes}L)"
                    }
                    else -> "__dynamoMemLen(r${instr.srcA}, ${instr.immLong}L)"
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

    private data class EmitBodyOptions(
        val fn: DynamoFunctionDecl,
        val ownerClass: DynamoClassDecl?,
        val isStatic: Boolean,
        val isConstructor: Boolean,
        val hasCaptures: Boolean,
        val paramsFromArgsArray: Boolean,
        val effectiveReturnType: DynamoType,
        val isGenerator: Boolean,
        val generatorElemType: DynamoType,
        val isSuspend: Boolean = false,
        val context: ModuleEmitContext
    )

    private companion object {
        val SUSPEND_CANCELLATION_SUPERTYPES = setOf(
            "Throwable",
            "Exception",
            "RuntimeException",
            "IllegalStateException"
        )
    }

    private class ResolvedCallTarget(
        val ownerQualifier: String,
        val methodName: String,
        val fn: DynamoFunctionDecl
    )

    private class ModuleEmitContext(val module: DynamoModule) {
        val defaultHooksExpr: String = resolveDefaultHooksExpr(module.defaultHooksFactoryFqn)

        val scriptObjectName: String = run {
            val base = KotlinIdentifierSanitizer.sanitizeTypeName(
                module.name.ifBlank { "DynamoScript" }.replaceFirstChar { it.uppercaseChar() }
            )
            val existingNames = buildSet {
                module.classes.forEach { add(KotlinIdentifierSanitizer.sanitizeTypeName(it.name)) }
                module.interfaces.forEach { add(KotlinIdentifierSanitizer.sanitizeTypeName(it.name)) }
                module.enums.forEach { add(KotlinIdentifierSanitizer.sanitizeTypeName(it.name)) }
                module.namespaces.forEach { add(KotlinIdentifierSanitizer.sanitizeTypeName(it.name)) }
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
                registerInterface(iface, qualifiedKtName(iface.packageName.ifEmpty { module.packageName }, iface.name), null)
            }
            for (en in module.enums) {
                registerEnum(en, qualifiedKtName(en.packageName.ifEmpty { module.packageName }, en.name), null)
            }
            for (cls in module.classes) {
                registerClass(cls, qualifiedKtName(cls.packageName.ifEmpty { module.packageName }, cls.name), null)
            }
            for (ns in module.namespaces) {
                val nsQual = qualifiedKtName(module.packageName, ns.name)
                registerNamespace(ns, nsQual, ns.name)
            }
            val scriptQualifier = qualifiedKtName(module.packageName, scriptObjectName)
            for (fn in module.functions) {
                registerFnById(fn)
                val fName = KotlinIdentifierSanitizer.sanitizeIdentifier(fn.name)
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
                val mName = KotlinIdentifierSanitizer.sanitizeIdentifier(sm.name)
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
                val fName = KotlinIdentifierSanitizer.sanitizeIdentifier(sf.name)
                staticFields["${cls.name}.${sf.name}"] = "$qualifier.$fName" to sf.type
                staticFields["${cls.qualifiedName}.${sf.name}"] = "$qualifier.$fName" to sf.type
                if (nsPrefix != null) staticFields["$nsPrefix.${cls.name}.${sf.name}"] = "$qualifier.$fName" to sf.type
            }
            for (sm in cls.staticMethods) {
                registerFnById(sm.function)
                val mName = KotlinIdentifierSanitizer.sanitizeIdentifier(sm.name)
                directCalls[sm.function.id] = ResolvedCallTarget(qualifier, mName, sm.function)
                directCalls["${cls.name}.${sm.name}"] = ResolvedCallTarget(qualifier, mName, sm.function)
                directCalls["${cls.qualifiedName}.${sm.name}"] = ResolvedCallTarget(qualifier, mName, sm.function)
                if (nsPrefix != null) directCalls["$nsPrefix.${cls.name}.${sm.name}"] = ResolvedCallTarget(qualifier, mName, sm.function)
            }
            for (nested in cls.nestedClasses) {
                val nestedQual = "$qualifier.${KotlinIdentifierSanitizer.sanitizeTypeName(nested.name)}"
                val nestedPrefix = if (nsPrefix == null) cls.name else "$nsPrefix.${cls.name}"
                registerClass(nested, nestedQual, nestedPrefix)
            }
        }

        private fun registerNamespace(ns: DynamoNamespaceDecl, qualifier: String, nsPrefix: String) {
            for (prop in ns.properties) {
                val fName = KotlinIdentifierSanitizer.sanitizeIdentifier(prop.name)
                staticFields["$nsPrefix.${prop.name}"] = "$qualifier.$fName" to prop.type
                staticFields["${ns.canonicalName}.${prop.name}"] = "$qualifier.$fName" to prop.type
            }
            for (fn in ns.functions) {
                registerFnById(fn)
                val fName = KotlinIdentifierSanitizer.sanitizeIdentifier(fn.name)
                directCalls[fn.id] = ResolvedCallTarget(qualifier, fName, fn)
                directCalls["$nsPrefix.${fn.name}"] = ResolvedCallTarget(qualifier, fName, fn)
                directCalls["${ns.canonicalName}.${fn.name}"] = ResolvedCallTarget(qualifier, fName, fn)
            }
            for (iface in ns.interfaces) {
                registerInterface(iface, "$qualifier.${KotlinIdentifierSanitizer.sanitizeTypeName(iface.name)}", nsPrefix)
            }
            for (en in ns.enums) {
                registerEnum(en, "$qualifier.${KotlinIdentifierSanitizer.sanitizeTypeName(en.name)}", nsPrefix)
            }
            for (cls in ns.classes) {
                registerClass(cls, "$qualifier.${KotlinIdentifierSanitizer.sanitizeTypeName(cls.name)}", nsPrefix)
            }
            for (sub in ns.namespaces) {
                val subQual = "$qualifier.${KotlinIdentifierSanitizer.sanitizeTypeName(sub.name)}"
                registerNamespace(sub, subQual, "$nsPrefix.${sub.name}")
            }
        }

        fun findClass(nameOrFqn: String): DynamoClassDecl? = classesByName[nameOrFqn]
        fun findInterface(nameOrFqn: String): DynamoInterfaceDecl? = interfacesByName[nameOrFqn]
        fun findEnum(nameOrFqn: String): DynamoEnumDecl? = enumsByName[nameOrFqn]
        fun findFunctionById(id: String): DynamoFunctionDecl? = functionsById[id]

        fun qualifyClass(cls: DynamoClassDecl): String =
            classQualifiers[cls] ?: qualifiedKtName(cls.packageName.ifEmpty { module.packageName }, cls.name)

        fun qualifyInterface(iface: DynamoInterfaceDecl): String =
            interfaceQualifiers[iface] ?: qualifiedKtName(iface.packageName.ifEmpty { module.packageName }, iface.name)

        fun qualifyEnum(en: DynamoEnumDecl): String =
            enumQualifiers[en] ?: qualifiedKtName(en.packageName.ifEmpty { module.packageName }, en.name)

        fun findMethodOnType(nameOrFqn: String, methodName: String): DynamoMethodDecl? {
            classesByName[nameOrFqn]?.methods?.firstOrNull { it.name == methodName }?.let { return it }
            interfacesByName[nameOrFqn]?.methods?.firstOrNull { it.name == methodName }?.let { return it }
            enumsByName[nameOrFqn]?.methods?.firstOrNull { it.name == methodName }?.let { return it }
            return null
        }

        fun resolveDirectCall(symbol: String): ResolvedCallTarget? = directCalls[symbol]

        fun resolveStaticField(symbol: String): Pair<String, DynamoType>? = staticFields[symbol]

        private fun qualifiedKtName(pkg: String, simpleName: String): String {
            val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(pkg)
            val sName = KotlinIdentifierSanitizer.sanitizeTypeName(simpleName)
            return if (sPkg.isEmpty()) sName else "$sPkg.$sName"
        }

        private fun resolveDefaultHooksExpr(factoryFqn: String?): String {
            val raw = factoryFqn?.trim()?.takeIf { it.isNotEmpty() }
                ?: return "com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks()"
            val normalized = raw.replace("::", ".").replace("#", ".")
            if (normalized.endsWith("()")) {
                val base = normalized.removeSuffix("()")
                return "${KotlinIdentifierSanitizer.sanitizeQualifiedTypeName(base)}()"
            }
            if (normalized.endsWith(".INSTANCE")) {
                return normalized.removeSuffix(".INSTANCE")
            }
            return "${KotlinIdentifierSanitizer.sanitizeQualifiedTypeName(normalized)}()"
        }
    }
}
