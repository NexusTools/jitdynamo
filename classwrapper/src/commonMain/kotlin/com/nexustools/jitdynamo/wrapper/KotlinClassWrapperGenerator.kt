package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.aot.kotlin.KotlinIdentifierSanitizer
import com.nexustools.jitdynamo.aot.kotlin.KotlinSourceEmitter
import com.nexustools.jitdynamo.aot.kotlin.KotlinTypeMapper
import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoExportDecl
import com.nexustools.jitdynamo.ir.DynamoExportKind
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoNumericKind
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPlatformNumbers
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline

/**
 * Generates 1:1 Kotlin Multiplatform wrapper classes for a [DynamoModule] in either
 * [DynamoWrapperMode.COMPILED_BACKED] (delegating into live JVM/Native/Interpreter tiers
 * via [DynamoClassController] and an auto-generated `<Lib>Runtime` facade) or
 * [DynamoWrapperMode.STANDALONE_AOT].
 */
class KotlinClassWrapperGenerator @kotlin.jvm.JvmOverloads constructor(
    private val aotEmitter: KotlinSourceEmitter = KotlinSourceEmitter(),
    private val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3
) {
    fun generate(
        module: DynamoModule,
        mode: DynamoWrapperMode = DynamoWrapperMode.COMPILED_BACKED
    ): Map<String, String> {
        val optimized = if (optimizationLevel == DynamoOptimizationLevel.O0) {
            module
        } else {
            DynamoOptimizationPipeline(optimizationLevel).optimizeModule(module)
        }
        if (mode == DynamoWrapperMode.STANDALONE_AOT) {
            return aotEmitter.emitModule(optimized)
        }
        return emitCompiledBackedModule(optimized)
    }

    private fun emitCompiledBackedModule(module: DynamoModule): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val rootPackage = module.packageName
        val stem = deriveStem(module.name)
        val occupiedInRoot = collectOccupiedRootNames(module)

        val runtimeClassName = disambiguateName("${stem}Runtime", occupiedInRoot)
        occupiedInRoot.add(runtimeClassName)
        val moduleObjectName = disambiguateName("${stem}Module", occupiedInRoot)

        val runtimeFqn = qualifiedType(rootPackage, runtimeClassName)
        val moduleExports = buildExportIndex(module.exportDecls, module.exports)

        out[fileKey(rootPackage, runtimeClassName)] = emitRuntimeFacade(module, runtimeClassName, rootPackage)

        for (iface in module.interfaces) {
            if (!isDeclarationExposed(iface.name, iface.isExported, iface.visibility, moduleExports)) continue
            val pkg = iface.packageName.ifEmpty { rootPackage }
            val safeName = KotlinIdentifierSanitizer.sanitizeTypeName(iface.name)
            out[fileKey(pkg, safeName)] = emitInterface(iface, pkg, indent = "")
        }

        for (en in module.enums) {
            if (!isDeclarationExposed(en.name, en.isExported, en.visibility, moduleExports)) continue
            val pkg = en.packageName.ifEmpty { rootPackage }
            val safeName = KotlinIdentifierSanitizer.sanitizeTypeName(en.name)
            out[fileKey(pkg, safeName)] = emitEnum(en, pkg, runtimeFqn, indent = "", lookupName = en.name)
        }

        for (cls in module.classes) {
            if (!isDeclarationExposed(cls.name, cls.isExported, cls.visibility, moduleExports)) continue
            val pkg = cls.packageName.ifEmpty { rootPackage }
            val safeName = KotlinIdentifierSanitizer.sanitizeTypeName(cls.name)
            out[fileKey(pkg, safeName)] = emitBackedClass(
                module = module,
                cls = cls,
                packageName = pkg,
                runtimeFqn = runtimeFqn,
                indent = "",
                lookupPrefix = ""
            )
        }

        for (ns in module.namespaces) {
            val safeNs = KotlinIdentifierSanitizer.sanitizeTypeName(ns.name)
            out[fileKey(rootPackage, safeNs)] = emitNamespaceFile(module, ns, rootPackage, runtimeFqn)
        }

        val exposedFunctions = filterExposedFunctions(module.functions, moduleExports)
        val aliasFunctions = collectExportAliasFunctions(module.functions, moduleExports)
        val exposedConstants = filterExposedConstants(module.constants, moduleExports)
        if (exposedFunctions.isNotEmpty() || aliasFunctions.isNotEmpty() || module.topLevelInit != null || exposedConstants.isNotEmpty()) {
            out[fileKey(rootPackage, moduleObjectName)] = emitBackedModuleObject(
                module = module,
                objectName = moduleObjectName,
                runtimeFqn = runtimeFqn,
                functions = exposedFunctions,
                aliasFunctions = aliasFunctions,
                constants = exposedConstants
            )
        }

        return out
    }

    private fun emitRuntimeFacade(
        module: DynamoModule,
        runtimeClassName: String,
        packageName: String
    ): String {
        val sb = StringBuilder()
        val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
        if (sPkg.isNotEmpty()) {
            sb.append("package ").append(sPkg).append("\n\n")
        }

        val chunks = DynamoModuleCodec.encodeToBase64Chunks(module, 16384)
        val hooksFactory = resolveHooksFactoryExpr(module.defaultHooksFactoryFqn)

        sb.append("/**\n")
        sb.append(" * Multi-tenant runtime facade owning a [com.nexustools.jitdynamo.wrapper.DynamoClassController]\n")
        sb.append(" * for module `").append(module.name).append("`. Use `").append(runtimeClassName).append(".shared`\n")
        sb.append(" * for zero-setup calls or instantiate an isolated `").append(runtimeClassName).append("()` per tenant.\n")
        sb.append(" */\n")
        sb.append("class ").append(runtimeClassName).append("(\n")
        sb.append("    val controller: com.nexustools.jitdynamo.wrapper.DynamoClassController\n")
        sb.append(") {\n")
        sb.append("    constructor(\n")
        sb.append("        hooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks = defaultHooks(),\n")
        sb.append("        tier: com.nexustools.jitdynamo.spi.DynamoExecutionTier? = null,\n")
        sb.append("        tieringPolicy: com.nexustools.jitdynamo.spi.DynamoTieringPolicy = com.nexustools.jitdynamo.spi.DynamoTieringPolicy()\n")
        sb.append("    ) : this(\n")
        sb.append("        if (tier == null) {\n")
        sb.append("            com.nexustools.jitdynamo.wrapper.DynamoClassController(\n")
        sb.append("                initialModule = loadEmbeddedModule(),\n")
        sb.append("                hooks = hooks,\n")
        sb.append("                tieringPolicy = tieringPolicy\n")
        sb.append("            )\n")
        sb.append("        } else {\n")
        sb.append("            com.nexustools.jitdynamo.wrapper.DynamoClassController(\n")
        sb.append("                initialModule = loadEmbeddedModule(),\n")
        sb.append("                hooks = hooks,\n")
        sb.append("                initialTier = tier,\n")
        sb.append("                tieringPolicy = tieringPolicy\n")
        sb.append("            )\n")
        sb.append("        }\n")
        sb.append("    )\n\n")
        sb.append("    val hooks: com.nexustools.jitdynamo.spi.DynamoRuntimeHooks\n")
        sb.append("        get() = controller.hooks\n\n")
        sb.append("    fun switchTier(newTier: com.nexustools.jitdynamo.spi.DynamoExecutionTier): com.nexustools.jitdynamo.spi.DynamoCompiledModule =\n")
        sb.append("        controller.switchTier(newTier)\n\n")
        sb.append("    fun hotReload(updatedModule: com.nexustools.jitdynamo.ir.DynamoModule): com.nexustools.jitdynamo.spi.DynamoCompiledModule =\n")
        sb.append("        controller.hotReload(updatedModule)\n")
        if (module.topLevelInit != null) {
            val retType = KotlinTypeMapper.mapType(module.topLevelInit!!.returnType)
            sb.append("\n    fun topLevelInit(): ").append(retType).append(" {\n")
            emitReturnCoerced(sb, "controller.compiledModule.executeTopLevelInit()", module.topLevelInit!!.returnType, "        ")
            sb.append("    }\n")
        }
        sb.append("\n    companion object {\n")
        sb.append("        private val encodedChunks: Array<String> = arrayOf(\n")
        chunks.forEachIndexed { idx, chunk ->
            val comma = if (idx == chunks.lastIndex) "" else ","
            sb.append("            \"").append(KotlinIdentifierSanitizer.escapeStringLiteral(chunk)).append("\"").append(comma).append("\n")
        }
        sb.append("        )\n\n")
        sb.append("        val shared: ").append(runtimeClassName).append(" by lazy { ").append(runtimeClassName).append("() }\n\n")
        sb.append("        fun defaultController(): com.nexustools.jitdynamo.wrapper.DynamoClassController =\n")
        sb.append("            shared.controller\n\n")
        sb.append("        fun defaultHooks(): com.nexustools.jitdynamo.spi.DynamoRuntimeHooks =\n")
        sb.append("            ").append(hooksFactory).append("\n\n")
        sb.append("        fun loadEmbeddedModule(): com.nexustools.jitdynamo.ir.DynamoModule =\n")
        sb.append("            com.nexustools.jitdynamo.wrapper.DynamoModuleCodec.decodeFromBase64Chunks(*encodedChunks)\n")
        sb.append("    }\n")
        sb.append("}\n")
        return sb.toString()
    }

    private fun emitNamespaceFile(
        module: DynamoModule,
        ns: DynamoNamespaceDecl,
        packageName: String,
        runtimeFqn: String
    ): String {
        val sb = StringBuilder()
        val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
        if (sPkg.isNotEmpty()) {
            sb.append("package ").append(sPkg).append("\n\n")
        }
        emitNamespaceObject(module, ns, packageName, runtimeFqn, sb, indent = "", lookupPrefix = "")
        return sb.toString()
    }

    private fun emitNamespaceObject(
        module: DynamoModule,
        ns: DynamoNamespaceDecl,
        packageName: String,
        runtimeFqn: String,
        sb: StringBuilder,
        indent: String,
        lookupPrefix: String
    ) {
        val nsName = KotlinIdentifierSanitizer.sanitizeTypeName(ns.name)
        val currentPrefix = if (lookupPrefix.isEmpty()) ns.name else "$lookupPrefix.${ns.name}"
        val nsExports = buildExportIndex(ns.exports, emptyList())

        emitDocComment(sb, ns.docComment, indent)
        sb.append(indent).append("object ").append(nsName).append(" {\n")
        val memberIndent = "$indent    "

        for ((k, v) in filterExposedConstants(ns.constants, nsExports)) {
            val safe = KotlinIdentifierSanitizer.sanitizeIdentifier(k)
            val t = inferConstType(v)
            sb.append(memberIndent).append("val ").append(safe).append(": ")
                .append(KotlinTypeMapper.mapVariableType(t)).append(" = ")
                .append(formatConstLiteral(v, t)).append("\n")
        }

        for (prop in ns.properties) {
            if (prop.visibility == DynamoVisibility.PRIVATE) continue
            emitNamespaceProperty(sb, prop, currentPrefix, runtimeFqn, memberIndent)
        }

        for (fn in filterExposedFunctions(ns.functions, nsExports)) {
            emitStaticFunctionOverloads(
                sb = sb,
                fn = fn,
                dispatchKind = DispatchKind.DIRECT_FUNCTION,
                ownerLookupName = currentPrefix,
                runtimeFqn = runtimeFqn,
                indent = memberIndent,
                visibility = mapVisibility(fn.visibility),
                exposedNameOverride = null
            )
        }
        for ((aliasName, fn) in collectExportAliasFunctions(ns.functions, nsExports)) {
            emitStaticFunctionOverloads(
                sb = sb,
                fn = fn,
                dispatchKind = DispatchKind.DIRECT_FUNCTION,
                ownerLookupName = currentPrefix,
                runtimeFqn = runtimeFqn,
                indent = memberIndent,
                visibility = mapVisibility(fn.visibility),
                exposedNameOverride = aliasName
            )
        }

        for (iface in ns.interfaces) {
            if (!isDeclarationExposed(iface.name, iface.isExported, iface.visibility, nsExports)) continue
            sb.append("\n")
            sb.append(emitInterface(iface, packageName = "", indent = memberIndent))
        }

        for (en in ns.enums) {
            if (!isDeclarationExposed(en.name, en.isExported, en.visibility, nsExports)) continue
            sb.append("\n")
            sb.append(emitEnum(en, packageName = "", runtimeFqn = runtimeFqn, indent = memberIndent, lookupName = "$currentPrefix.${en.name}"))
        }

        for (cls in ns.classes) {
            if (!isDeclarationExposed(cls.name, cls.isExported, cls.visibility, nsExports)) continue
            sb.append("\n")
            sb.append(emitBackedClass(module, cls, packageName = "", runtimeFqn = runtimeFqn, indent = memberIndent, lookupPrefix = currentPrefix))
        }

        for (childNs in ns.namespaces) {
            sb.append("\n")
            emitNamespaceObject(module, childNs, packageName, runtimeFqn, sb, indent = memberIndent, lookupPrefix = currentPrefix)
        }

        sb.append(indent).append("}\n")
    }

    private fun emitNamespaceProperty(
        sb: StringBuilder,
        field: DynamoFieldDecl,
        nsPrefix: String,
        runtimeFqn: String,
        indent: String
    ) {
        val vis = mapVisibility(field.visibility)
        val isReadonly = DynamoModifier.READONLY in field.modifiers || DynamoModifier.FINAL in field.modifiers
        val propName = KotlinIdentifierSanitizer.sanitizeIdentifier(field.name)
        val propType = KotlinTypeMapper.mapVariableType(field.type)
        val escapedNs = KotlinIdentifierSanitizer.escapeStringLiteral(nsPrefix)
        val escapedField = KotlinIdentifierSanitizer.escapeStringLiteral(field.name)
        val getExpr = if (field.getterFunctionId != null) {
            "$runtimeFqn.defaultController().invokeFunction(\"${KotlinIdentifierSanitizer.escapeStringLiteral(field.getterFunctionId!!)}\", emptyArray(), null)"
        } else {
            "$runtimeFqn.defaultController().readStaticField(\"$escapedNs\", \"$escapedField\")"
        }
        val coercedRead = KotlinTypeMapper.coerceExpr(getExpr, DynamoType.Dynamic, field.type)
        emitDocComment(sb, field.docComment, indent)
        emitAnnotations(sb, field.annotations, indent)
        sb.append("\n").append(indent).append(vis).append(if (isReadonly) "val " else "var ")
            .append(propName).append(": ").append(propType).append("\n")
        sb.append(indent).append("    get() = ").append(coercedRead).append("\n")
        if (!isReadonly) {
            val setStmt = if (field.setterFunctionId != null) {
                "$runtimeFqn.defaultController().invokeFunction(\"${KotlinIdentifierSanitizer.escapeStringLiteral(field.setterFunctionId!!)}\", arrayOf(value), null)"
            } else {
                "$runtimeFqn.defaultController().writeStaticField(\"$escapedNs\", \"$escapedField\", value)"
            }
            sb.append(indent).append("    set(value) { ").append(setStmt).append(" }\n")
        }
    }

    private fun emitInterface(
        iface: DynamoInterfaceDecl,
        packageName: String,
        indent: String
    ): String {
        val sb = StringBuilder()
        if (indent.isEmpty()) {
            val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
            if (sPkg.isNotEmpty()) sb.append("package ").append(sPkg).append("\n\n")
        }

        emitDocComment(sb, iface.docComment, indent)
        emitAnnotations(sb, iface.annotations, indent)

        val vis = mapVisibility(iface.visibility)
        val name = KotlinIdentifierSanitizer.sanitizeTypeName(iface.name)
        sb.append(indent).append(vis).append("interface ").append(name)
        if (iface.typeParameters.isNotEmpty()) {
            sb.append("<").append(iface.typeParameters.joinToString(", ") { KotlinIdentifierSanitizer.sanitizeTypeName(it) }).append(">")
        }
        if (iface.superInterfaces.isNotEmpty()) {
            sb.append(" : ").append(iface.superInterfaces.joinToString(", ") { sanitizeTypeRef(it) })
        }
        sb.append(" {\n")
        val memberIndent = "$indent    "

        for (prop in iface.properties) {
            if (prop.visibility == DynamoVisibility.PRIVATE) continue
            val isReadonly = DynamoModifier.READONLY in prop.modifiers || DynamoModifier.FINAL in prop.modifiers
            val pName = KotlinIdentifierSanitizer.sanitizeIdentifier(prop.name)
            val pType = KotlinTypeMapper.mapVariableType(prop.type)
            emitDocComment(sb, prop.docComment, memberIndent)
            sb.append(memberIndent).append(if (isReadonly) "val " else "var ").append(pName).append(": ").append(pType).append("\n")
        }

        for (m in iface.methods) {
            if (m.visibility == DynamoVisibility.PRIVATE) continue
            val fn = m.function
            val suspendPrefix = if (fn.isAsync || DynamoModifier.ASYNC in m.modifiers) "suspend " else ""
            val (opMod, mappedName) = resolveKotlinOperator(m.name, fn, isOverride = false)
            emitDocComment(sb, fn.docComment, memberIndent)
            emitAnnotations(sb, m.annotations + fn.annotations, memberIndent)
            sb.append(memberIndent).append(opMod).append(suspendPrefix).append("fun ").append(mappedName)
                .append("(").append(formatParams(fn.params, includeDefaults = false)).append("): ")
                .append(KotlinTypeMapper.mapType(fn.returnType)).append("\n")
        }

        if (iface.constants.isNotEmpty()) {
            sb.append("\n").append(memberIndent).append("companion object {\n")
            for ((k, v) in iface.constants) {
                val safe = KotlinIdentifierSanitizer.sanitizeIdentifier(k)
                val t = inferConstType(v)
                val constKw = if (isKotlinConstType(t)) "const val " else "val "
                sb.append(memberIndent).append("    ").append(constKw).append(safe).append(": ")
                    .append(KotlinTypeMapper.mapVariableType(t)).append(" = ")
                    .append(formatConstLiteral(v, t)).append("\n")
            }
            sb.append(memberIndent).append("}\n")
        }
        sb.append(indent).append("}\n")
        return sb.toString()
    }

    private fun emitEnum(
        en: DynamoEnumDecl,
        packageName: String,
        runtimeFqn: String,
        indent: String,
        lookupName: String
    ): String {
        val sb = StringBuilder()
        if (indent.isEmpty()) {
            val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
            if (sPkg.isNotEmpty()) sb.append("package ").append(sPkg).append("\n\n")
        }

        emitDocComment(sb, en.docComment, indent)
        emitAnnotations(sb, en.annotations, indent)

        val vis = mapVisibility(en.visibility)
        val name = KotlinIdentifierSanitizer.sanitizeTypeName(en.name)
        val hasBacking = en.backingType != null
        val backingTypeStr = en.backingType?.let { KotlinTypeMapper.mapVariableType(it) }

        sb.append(indent).append(vis).append("enum class ").append(name)
        if (hasBacking && backingTypeStr != null) {
            sb.append("(val value: ").append(backingTypeStr).append(")")
        }
        if (en.interfaces.isNotEmpty()) {
            sb.append(" : ").append(en.interfaces.joinToString(", ") { sanitizeTypeRef(it) })
        }
        sb.append(" {\n")
        val memberIndent = "$indent    "

        if (en.entries.isEmpty()) {
            sb.append(memberIndent).append(";\n")
        } else {
            en.entries.forEachIndexed { idx, entry ->
                val eName = KotlinIdentifierSanitizer.sanitizeIdentifier(entry.name)
                sb.append(memberIndent).append(eName)
                if (hasBacking) sb.append("(").append(formatConstLiteral(entry.backingValue, en.backingType!!)).append(")")
                sb.append(if (idx == en.entries.lastIndex) ";\n" else ",\n")
            }
        }

        val escapedEnumLookup = KotlinIdentifierSanitizer.escapeStringLiteral(lookupName)
        val visibleMethods = en.methods.filter { it.visibility != DynamoVisibility.PRIVATE }
        if (visibleMethods.isNotEmpty()) {
            sb.append("\n").append(memberIndent).append("private fun dynamoHandle(controller: com.nexustools.jitdynamo.wrapper.DynamoClassController): com.nexustools.jitdynamo.wrapper.DynamoInstanceHandle =\n")
            sb.append(memberIndent).append("    controller.createInstanceHandle(\"").append(escapedEnumLookup).append("\", this)\n")
            for (m in visibleMethods) {
                emitEnumInstanceMethod(sb, m, runtimeFqn, memberIndent)
            }
        }

        sb.append("\n").append(memberIndent).append("companion object {\n")
        val compIndent = "$memberIndent    "
        for ((k, v) in en.constants) {
            val safe = KotlinIdentifierSanitizer.sanitizeIdentifier(k)
            val t = inferConstType(v)
            val constKw = if (isKotlinConstType(t)) "const val " else "val "
            sb.append(compIndent).append(constKw).append(safe).append(": ")
                .append(KotlinTypeMapper.mapVariableType(t)).append(" = ")
                .append(formatConstLiteral(v, t)).append("\n")
        }
        if (hasBacking && backingTypeStr != null) {
            sb.append(compIndent).append("fun from(value: ").append(backingTypeStr).append("): ").append(name).append(" =\n")
            sb.append(compIndent).append("    tryFrom(value) ?: throw IllegalArgumentException(\"Unknown ").append(name).append(" value: \$value\")\n\n")
            sb.append(compIndent).append("fun tryFrom(value: ").append(backingTypeStr).append("): ").append(name).append("? =\n")
            sb.append(compIndent).append("    entries.firstOrNull { it.value == value }\n")
        } else {
            sb.append(compIndent).append("fun from(name: String): ").append(name).append(" =\n")
            sb.append(compIndent).append("    tryFrom(name) ?: throw IllegalArgumentException(\"Unknown ").append(name).append(" entry: \$name\")\n\n")
            sb.append(compIndent).append("fun tryFrom(name: String): ").append(name).append("? =\n")
            sb.append(compIndent).append("    entries.firstOrNull { it.name == name }\n")
        }
        for (sm in en.staticMethods) {
            if (sm.visibility == DynamoVisibility.PRIVATE) continue
            emitStaticFunctionOverloads(
                sb = sb,
                fn = sm.function,
                dispatchKind = DispatchKind.STATIC_METHOD,
                ownerLookupName = lookupName,
                runtimeFqn = runtimeFqn,
                indent = compIndent,
                visibility = mapVisibility(sm.visibility),
                exposedNameOverride = sm.name
            )
        }
        sb.append(memberIndent).append("}\n")
        sb.append(indent).append("}\n")
        return sb.toString()
    }

    private fun emitEnumInstanceMethod(
        sb: StringBuilder,
        method: DynamoMethodDecl,
        runtimeFqn: String,
        indent: String
    ) {
        val fn = method.function
        val vis = mapVisibility(method.visibility)
        val isSuspend = fn.isAsync || DynamoModifier.ASYNC in method.modifiers
        val isOverride = DynamoModifier.OVERRIDE in method.modifiers
        val suspendMod = if (isSuspend) "suspend " else ""
        val overrideMod = if (isOverride) "override " else ""
        val (opMod, mName) = resolveKotlinOperator(method.name, fn, isOverride)
        val retType = KotlinTypeMapper.mapType(fn.returnType)
        val escapedMethodName = KotlinIdentifierSanitizer.escapeStringLiteral(method.name)
        val argExpr = formatArgsArray(fn.params)

        val defaultOverloadAnn = if (!isOverride && hasDefaultedParams(fn.params)) "@kotlin.jvm.JvmOverloads\n$indent" else ""
        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, method.annotations + fn.annotations, indent)
        sb.append("\n").append(indent).append(defaultOverloadAnn)
            .append(vis).append(overrideMod).append(opMod).append(suspendMod).append("fun ").append(mName)
            .append("(").append(formatParams(fn.params, includeDefaults = !isOverride)).append("): ").append(retType).append(" {\n")
        val defaultCall = "$runtimeFqn.defaultController().invokeMethod(dynamoHandle($runtimeFqn.defaultController()), \"$escapedMethodName\", $argExpr)"
        emitReturnCoerced(sb, defaultCall, fn.returnType, "$indent    ")
        sb.append(indent).append("}\n")

        if (!isOverride && !startsWithControllerOrRuntime(fn.params)) {
            val ctrlParams = joinControllerParam("controller: com.nexustools.jitdynamo.wrapper.DynamoClassController", fn.params, includeDefaults = true)
            val jvmOverload = if (hasDefaultedParams(fn.params)) "@kotlin.jvm.JvmOverloads\n$indent" else ""
            sb.append("\n").append(indent).append(jvmOverload)
                .append(vis).append(suspendMod).append("fun ").append(mName)
                .append("(").append(ctrlParams).append("): ").append(retType).append(" {\n")
            val ctrlCall = "controller.invokeMethod(dynamoHandle(controller), \"$escapedMethodName\", $argExpr)"
            emitReturnCoerced(sb, ctrlCall, fn.returnType, "$indent    ")
            sb.append(indent).append("}\n")

            val rtParams = joinControllerParam("runtime: $runtimeFqn", fn.params, includeDefaults = true)
            sb.append("\n").append(indent).append(jvmOverload)
                .append(vis).append(suspendMod).append("fun ").append(mName)
                .append("(").append(rtParams).append("): ").append(retType).append(" {\n")
            val rtForward = forwardCallExpr("$mName(", "runtime.controller", fn.params, ")")
            if (fn.returnType == DynamoType.Void) {
                sb.append(indent).append("    ").append(rtForward).append("\n")
            } else {
                sb.append(indent).append("    return ").append(rtForward).append("\n")
            }
            sb.append(indent).append("}\n")
        }
    }

    private fun emitBackedClass(
        module: DynamoModule,
        cls: DynamoClassDecl,
        packageName: String,
        runtimeFqn: String,
        indent: String,
        lookupPrefix: String
    ): String {
        val sb = StringBuilder()
        if (indent.isEmpty()) {
            val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
            if (sPkg.isNotEmpty()) sb.append("package ").append(sPkg).append("\n\n")
        }

        emitDocComment(sb, cls.docComment, indent)
        emitAnnotations(sb, cls.annotations, indent)

        val vis = mapVisibility(cls.visibility)
        val className = KotlinIdentifierSanitizer.sanitizeTypeName(cls.name)
        val lookupName = if (lookupPrefix.isEmpty()) cls.name else "$lookupPrefix.${cls.name}"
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

        val superDecl = cls.superClass?.takeIf { it.isNotBlank() }?.let { findClassDeclInModule(module, it) }
        val hasSuperClass = !cls.superClass.isNullOrBlank()

        sb.append(indent).append(vis).append(classMod).append("class ").append(className)
        if (cls.typeParameters.isNotEmpty()) {
            sb.append("<").append(cls.typeParameters.joinToString(", ") { KotlinIdentifierSanitizer.sanitizeTypeName(it) }).append(">")
        }
        val supers = buildList {
            cls.superClass?.takeIf { it.isNotBlank() }?.let { add(sanitizeTypeRef(it)) }
            cls.interfaces.forEach { add(sanitizeTypeRef(it)) }
        }
        if (supers.isNotEmpty()) {
            sb.append(" : ").append(supers.joinToString(", "))
        }
        sb.append(" {\n")

        val memberIndent = "$indent    "
        val escapedLookup = KotlinIdentifierSanitizer.escapeStringLiteral(lookupName)

        if (!hasSuperClass) {
            sb.append(memberIndent).append("protected var _dynamoController: com.nexustools.jitdynamo.wrapper.DynamoClassController? = null\n")
            sb.append(memberIndent).append("protected var _dynamoHandle: com.nexustools.jitdynamo.wrapper.DynamoInstanceHandle? = null\n\n")
            sb.append(memberIndent).append("open val dynamoController: com.nexustools.jitdynamo.wrapper.DynamoClassController\n")
            sb.append(memberIndent).append("    get() = _dynamoController ?: throw IllegalStateException(\"dynamoController not initialized\")\n\n")
            sb.append(memberIndent).append("open val dynamoHandle: com.nexustools.jitdynamo.wrapper.DynamoInstanceHandle\n")
            sb.append(memberIndent).append("    get() = _dynamoHandle ?: throw IllegalStateException(\"dynamoHandle not initialized\")\n\n")
        }

        val ctorHandleVis = if (isSealed) "protected " else ""
        sb.append(memberIndent).append(ctorHandleVis).append("constructor(\n")
        sb.append(memberIndent).append("    controller: com.nexustools.jitdynamo.wrapper.DynamoClassController,\n")
        sb.append(memberIndent).append("    existingHandle: com.nexustools.jitdynamo.wrapper.DynamoInstanceHandle\n")
        sb.append(memberIndent).append(")")
        if (hasSuperClass) {
            sb.append(" : super(controller, existingHandle) {\n")
            sb.append(memberIndent).append("    this._dynamoController = controller\n")
            sb.append(memberIndent).append("    this._dynamoHandle = existingHandle\n")
            sb.append(memberIndent).append("}\n")
        } else {
            sb.append(" {\n")
            sb.append(memberIndent).append("    this._dynamoController = controller\n")
            sb.append(memberIndent).append("    this._dynamoHandle = existingHandle\n")
            sb.append(memberIndent).append("}\n")
        }

        val superHasZeroArg = superDecl == null ||
            superDecl.constructors.isEmpty() ||
            superDecl.constructors.any { ctor -> minRequiredArgs(ctor.function) == 0 }

        val visibleCtors = cls.constructors.filter { it.visibility != DynamoVisibility.PRIVATE }
        if (cls.constructors.isEmpty()) {
            emitDefaultBackedConstructor(sb, lookupName, runtimeFqn, hasSuperClass, superHasZeroArg, isSealed, memberIndent)
        } else {
            for (ctor in visibleCtors) {
                emitBackedConstructor(sb, lookupName, ctor, runtimeFqn, hasSuperClass, superHasZeroArg, isSealed, memberIndent)
            }
        }

        for (field in cls.fields) {
            if (field.visibility == DynamoVisibility.PRIVATE) continue
            emitBackedProperty(sb, field, isOpenClass || isAbstract || isSealed, memberIndent)
        }

        for (method in cls.methods) {
            if (method.visibility == DynamoVisibility.PRIVATE) continue
            emitBackedMethod(sb, method, isOpenClass || isAbstract || isSealed, runtimeFqn, memberIndent)
        }

        if (!hasSuperClass) {
            sb.append("\n").append(memberIndent).append("open fun readDynamicProperty(name: String): Any? =\n")
            sb.append(memberIndent).append("    dynamoController.readDynamicProperty(dynamoHandle, name)\n\n")
            sb.append(memberIndent).append("open fun writeDynamicProperty(name: String, value: Any?) {\n")
            sb.append(memberIndent).append("    dynamoController.writeDynamicProperty(dynamoHandle, name, value)\n")
            sb.append(memberIndent).append("}\n\n")
            sb.append(memberIndent).append("open fun invokeDynamicMethod(name: String, vararg args: Any?): Any? =\n")
            sb.append(memberIndent).append("    dynamoController.invokeDynamicMethod(dynamoHandle, name, *args)\n")
        }

        val visibleStaticFields = cls.staticFields.filter { it.visibility != DynamoVisibility.PRIVATE }
        val visibleStaticMethods = cls.staticMethods.filter { it.visibility != DynamoVisibility.PRIVATE }
        if (cls.constants.isNotEmpty() || visibleStaticMethods.isNotEmpty() || visibleStaticFields.isNotEmpty()) {
            sb.append("\n").append(memberIndent).append("companion object {\n")
            val compIndent = "$memberIndent    "
            for ((k, v) in cls.constants) {
                val safe = KotlinIdentifierSanitizer.sanitizeIdentifier(k)
                val t = inferConstType(v)
                val constKw = if (isKotlinConstType(t)) "const val " else "val "
                sb.append(compIndent).append(constKw).append(safe).append(": ")
                    .append(KotlinTypeMapper.mapVariableType(t)).append(" = ")
                    .append(formatConstLiteral(v, t)).append("\n")
            }
            for (sf in visibleStaticFields) {
                emitClassStaticField(sb, sf, escapedLookup, runtimeFqn, compIndent)
            }
            for (sm in visibleStaticMethods) {
                emitStaticFunctionOverloads(
                    sb = sb,
                    fn = sm.function,
                    dispatchKind = DispatchKind.STATIC_METHOD,
                    ownerLookupName = lookupName,
                    runtimeFqn = runtimeFqn,
                    indent = compIndent,
                    visibility = mapVisibility(sm.visibility),
                    exposedNameOverride = sm.name
                )
            }
            sb.append(memberIndent).append("}\n")
        }

        for (nested in cls.nestedClasses) {
            if (!nested.isExported || nested.visibility == DynamoVisibility.PRIVATE) continue
            sb.append("\n")
            sb.append(emitBackedClass(module, nested, packageName = "", runtimeFqn = runtimeFqn, indent = memberIndent, lookupPrefix = lookupName))
        }

        sb.append(indent).append("}\n")
        return sb.toString()
    }

    private fun emitDefaultBackedConstructor(
        sb: StringBuilder,
        lookupName: String,
        runtimeFqn: String,
        hasSuperClass: Boolean,
        superHasZeroArg: Boolean,
        isSealed: Boolean,
        indent: String
    ) {
        val ctorVis = if (isSealed) "protected " else ""
        val escapedLookup = KotlinIdentifierSanitizer.escapeStringLiteral(lookupName)
        sb.append("\n").append(indent).append("@kotlin.jvm.JvmOverloads\n")
        sb.append(indent).append(ctorVis).append("constructor(\n")
        sb.append(indent).append("    controller: com.nexustools.jitdynamo.wrapper.DynamoClassController = ").append(runtimeFqn).append(".defaultController()\n")
        sb.append(indent).append(")")
        if (hasSuperClass) {
            if (superHasZeroArg) {
                sb.append(" : super(controller)")
            } else {
                sb.append(" : super(controller, controller.createInstanceHandle(\"").append(escapedLookup).append("\"))")
            }
        }
        sb.append(" {\n")
        sb.append(indent).append("    this._dynamoController = controller\n")
        sb.append(indent).append("    this._dynamoHandle = controller.createInstanceHandle(\"").append(escapedLookup).append("\", this)\n")
        sb.append(indent).append("    controller.invokeConstructor(this.dynamoHandle, \"").append(escapedLookup).append("\", emptyArray())\n")
        sb.append(indent).append("}\n")

        sb.append("\n").append(indent).append(ctorVis).append("constructor(runtime: ").append(runtimeFqn).append(") : this(runtime.controller)\n")
    }

    private fun emitBackedConstructor(
        sb: StringBuilder,
        lookupName: String,
        ctor: DynamoConstructorDecl,
        runtimeFqn: String,
        hasSuperClass: Boolean,
        superHasZeroArg: Boolean,
        isSealed: Boolean,
        indent: String
    ) {
        val fn = ctor.function
        val vis = if (isSealed && ctor.visibility == DynamoVisibility.PUBLIC) "protected " else mapVisibility(ctor.visibility)
        val escapedLookup = KotlinIdentifierSanitizer.escapeStringLiteral(lookupName)
        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, ctor.annotations + fn.annotations, indent)

        if (fn.params.isEmpty()) {
            sb.append("\n").append(indent).append("@kotlin.jvm.JvmOverloads\n")
            sb.append(indent).append(vis).append("constructor(\n")
            sb.append(indent).append("    controller: com.nexustools.jitdynamo.wrapper.DynamoClassController = ").append(runtimeFqn).append(".defaultController()\n")
            sb.append(indent).append(")")
            appendSuperDelegate(sb, escapedLookup, hasSuperClass, superHasZeroArg, ctor.superArgCount, fn.params)
            sb.append(" {\n")
            sb.append(indent).append("    this._dynamoController = controller\n")
            sb.append(indent).append("    this._dynamoHandle = controller.createInstanceHandle(\"").append(escapedLookup).append("\", this)\n")
            sb.append(indent).append("    controller.invokeConstructor(this.dynamoHandle, \"").append(escapedLookup).append("\", emptyArray())\n")
            sb.append(indent).append("}\n")

            sb.append("\n").append(indent).append(vis).append("constructor(runtime: ").append(runtimeFqn).append(") : this(runtime.controller)\n")
            return
        }

        val ctrlParams = "controller: com.nexustools.jitdynamo.wrapper.DynamoClassController, ${formatParams(fn.params, includeDefaults = true)}"
        val jvmOverload = if (hasDefaultedParams(fn.params)) "@kotlin.jvm.JvmOverloads\n$indent" else ""
        sb.append("\n").append(indent).append(jvmOverload).append(vis).append("constructor(").append(ctrlParams).append(")")
        appendSuperDelegate(sb, escapedLookup, hasSuperClass, superHasZeroArg, ctor.superArgCount, fn.params)
        sb.append(" {\n")
        sb.append(indent).append("    this._dynamoController = controller\n")
        sb.append(indent).append("    this._dynamoHandle = controller.createInstanceHandle(\"").append(escapedLookup).append("\", this)\n")
        sb.append(indent).append("    controller.invokeConstructor(this.dynamoHandle, \"").append(escapedLookup).append("\", ")
            .append(formatArgsArray(fn.params)).append(")\n")
        sb.append(indent).append("}\n")

        val rtParams = "runtime: $runtimeFqn, ${formatParams(fn.params, includeDefaults = true)}"
        sb.append("\n").append(indent).append(jvmOverload).append(vis).append("constructor(").append(rtParams).append(") : this(")
            .append(forwardArgsList("runtime.controller", fn.params)).append(")\n")

        if (!startsWithControllerOrRuntime(fn.params)) {
            sb.append("\n").append(indent).append(jvmOverload).append(vis).append("constructor(")
                .append(formatParams(fn.params, includeDefaults = true)).append(") : this(")
                .append(forwardArgsList("$runtimeFqn.defaultController()", fn.params)).append(")\n")
        }
    }

    private fun appendSuperDelegate(
        sb: StringBuilder,
        escapedLookup: String,
        hasSuperClass: Boolean,
        superHasZeroArg: Boolean,
        superArgCount: Int,
        params: List<DynamoParamDecl>
    ) {
        if (!hasSuperClass) return
        if (superArgCount > 0) {
            val count = minOf(superArgCount, params.size)
            val argNames = (0 until count).map { idx ->
                KotlinIdentifierSanitizer.sanitizeIdentifier(params[idx].name.ifEmpty { "p$idx" })
            }
            sb.append(" : super(controller")
            for (name in argNames) {
                sb.append(", ").append(name)
            }
            sb.append(")")
        } else if (superHasZeroArg) {
            sb.append(" : super(controller)")
        } else {
            sb.append(" : super(controller, controller.createInstanceHandle(\"").append(escapedLookup).append("\"))")
        }
    }

    private fun emitClassStaticField(
        sb: StringBuilder,
        field: DynamoFieldDecl,
        escapedOwner: String,
        runtimeFqn: String,
        indent: String
    ) {
        val vis = mapVisibility(field.visibility)
        val isReadonly = DynamoModifier.READONLY in field.modifiers || DynamoModifier.FINAL in field.modifiers
        val propName = KotlinIdentifierSanitizer.sanitizeIdentifier(field.name)
        val propType = KotlinTypeMapper.mapVariableType(field.type)
        val escapedField = KotlinIdentifierSanitizer.escapeStringLiteral(field.name)
        val pascal = propName.replace("`", "").replaceFirstChar { it.uppercaseChar() }

        emitDocComment(sb, field.docComment, indent)
        emitAnnotations(sb, field.annotations, indent)
        sb.append("\n").append(indent).append(vis).append(if (isReadonly) "val " else "var ")
            .append(propName).append(": ").append(propType).append("\n")
        val defaultRead = KotlinTypeMapper.coerceExpr(
            "$runtimeFqn.defaultController().readStaticField(\"$escapedOwner\", \"$escapedField\")",
            DynamoType.Dynamic,
            field.type
        )
        sb.append(indent).append("    get() = ").append(defaultRead).append("\n")
        if (!isReadonly) {
            sb.append(indent).append("    set(value) { ").append(runtimeFqn)
                .append(".defaultController().writeStaticField(\"$escapedOwner\", \"$escapedField\", value) }\n")
        }

        val getterFn = KotlinIdentifierSanitizer.sanitizeIdentifier("get$pascal")
        val explicitRead = KotlinTypeMapper.coerceExpr(
            "controller.readStaticField(\"$escapedOwner\", \"$escapedField\")",
            DynamoType.Dynamic,
            field.type
        )
        sb.append("\n").append(indent).append(vis).append("fun ").append(getterFn)
            .append("(controller: com.nexustools.jitdynamo.wrapper.DynamoClassController): ").append(propType).append(" =\n")
        sb.append(indent).append("    ").append(explicitRead).append("\n")
        sb.append("\n").append(indent).append(vis).append("fun ").append(getterFn)
            .append("(runtime: ").append(runtimeFqn).append("): ").append(propType).append(" =\n")
        sb.append(indent).append("    ").append(getterFn).append("(runtime.controller)\n")

        if (!isReadonly) {
            val setterFn = KotlinIdentifierSanitizer.sanitizeIdentifier("set$pascal")
            sb.append("\n").append(indent).append(vis).append("fun ").append(setterFn)
                .append("(controller: com.nexustools.jitdynamo.wrapper.DynamoClassController, value: ").append(propType).append(") {\n")
            sb.append(indent).append("    controller.writeStaticField(\"$escapedOwner\", \"$escapedField\", value)\n")
            sb.append(indent).append("}\n")
            sb.append("\n").append(indent).append(vis).append("fun ").append(setterFn)
                .append("(runtime: ").append(runtimeFqn).append(", value: ").append(propType).append(") {\n")
            sb.append(indent).append("    ").append(setterFn).append("(runtime.controller, value)\n")
            sb.append(indent).append("}\n")
        }
    }

    private fun emitBackedProperty(
        sb: StringBuilder,
        field: DynamoFieldDecl,
        canBeOpen: Boolean,
        indent: String
    ) {
        val vis = mapVisibility(field.visibility)
        val isReadonly = DynamoModifier.READONLY in field.modifiers || DynamoModifier.FINAL in field.modifiers
        val isOverride = DynamoModifier.OVERRIDE in field.modifiers
        val isOpen = canBeOpen && field.visibility != DynamoVisibility.PRIVATE && DynamoModifier.FINAL !in field.modifiers
        val modality = when {
            isOverride && DynamoModifier.FINAL in field.modifiers -> "final override "
            isOverride -> "override "
            isOpen -> "open "
            else -> ""
        }
        val propName = KotlinIdentifierSanitizer.sanitizeIdentifier(field.name)
        val propType = KotlinTypeMapper.mapVariableType(field.type)
        val escapedField = KotlinIdentifierSanitizer.escapeStringLiteral(field.name)
        val rawRead = if (field.getterFunctionId != null) {
            "dynamoController.invokeFunction(\"${KotlinIdentifierSanitizer.escapeStringLiteral(field.getterFunctionId!!)}\", emptyArray(), dynamoHandle)"
        } else {
            "dynamoHandle.readProperty(\"$escapedField\")"
        }
        val readExpr = KotlinTypeMapper.coerceExpr(rawRead, DynamoType.Dynamic, field.type)

        emitDocComment(sb, field.docComment, indent)
        emitAnnotations(sb, field.annotations, indent)
        sb.append("\n").append(indent).append(vis).append(modality).append(if (isReadonly) "val " else "var ")
            .append(propName).append(": ").append(propType).append("\n")
        sb.append(indent).append("    get() = ").append(readExpr).append("\n")
        if (!isReadonly) {
            val writeStmt = if (field.setterFunctionId != null) {
                "dynamoController.invokeFunction(\"${KotlinIdentifierSanitizer.escapeStringLiteral(field.setterFunctionId!!)}\", arrayOf(value), dynamoHandle)"
            } else {
                "dynamoHandle.writeProperty(\"$escapedField\", value)"
            }
            sb.append(indent).append("    set(value) { ").append(writeStmt).append(" }\n")
        }
    }

    private fun emitBackedMethod(
        sb: StringBuilder,
        method: DynamoMethodDecl,
        canBeOpen: Boolean,
        runtimeFqn: String,
        indent: String
    ) {
        val fn = method.function
        val vis = mapVisibility(method.visibility)
        val isAbstract = DynamoModifier.ABSTRACT in method.modifiers
        val isFinal = DynamoModifier.FINAL in method.modifiers
        val isOverride = DynamoModifier.OVERRIDE in method.modifiers
        val isSuspend = fn.isAsync || DynamoModifier.ASYNC in method.modifiers

        val modality = when {
            isAbstract -> "abstract "
            isOverride && isFinal -> "final override "
            isOverride -> "override "
            isFinal -> ""
            canBeOpen && method.visibility != DynamoVisibility.PRIVATE -> "open "
            else -> ""
        }
        val suspendMod = if (isSuspend) "suspend " else ""
        val (opMod, methodName) = resolveKotlinOperator(method.name, fn, isOverride)
        val effectiveReturnType = if (opMod == "operator " && methodName == "set") DynamoType.Void else fn.returnType
        val retType = KotlinTypeMapper.mapType(effectiveReturnType)

        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, method.annotations + fn.annotations, indent)
        val jvmOverloads = if (!isAbstract && !isOverride && hasDefaultedParams(fn.params)) {
            "@kotlin.jvm.JvmOverloads\n$indent"
        } else {
            ""
        }

        sb.append("\n").append(indent).append(jvmOverloads)
            .append(vis).append(modality).append(opMod).append(suspendMod).append("fun ").append(methodName)
            .append("(").append(formatParams(fn.params, includeDefaults = !isOverride && !isAbstract)).append("): ").append(retType)
        if (isAbstract) {
            sb.append("\n")
            return
        }
        sb.append(" {\n")
        val call = "dynamoController.invokeMethod(dynamoHandle, \"${KotlinIdentifierSanitizer.escapeStringLiteral(method.name)}\", ${formatArgsArray(fn.params)})"
        emitReturnCoerced(sb, call, effectiveReturnType, "$indent    ")
        sb.append(indent).append("}\n")
    }

    private fun emitBackedModuleObject(
        module: DynamoModule,
        objectName: String,
        runtimeFqn: String,
        functions: List<DynamoFunctionDecl>,
        aliasFunctions: List<Pair<String, DynamoFunctionDecl>>,
        constants: Map<String, Any?>
    ): String {
        val sb = StringBuilder()
        val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(module.packageName)
        if (sPkg.isNotEmpty()) sb.append("package ").append(sPkg).append("\n\n")

        sb.append("object ").append(objectName).append(" {\n")
        for ((k, v) in constants) {
            val safe = KotlinIdentifierSanitizer.sanitizeIdentifier(k)
            val t = inferConstType(v)
            val constKw = if (isKotlinConstType(t)) "const val " else "val "
            sb.append("    ").append(constKw).append(safe).append(": ")
                .append(KotlinTypeMapper.mapVariableType(t)).append(" = ")
                .append(formatConstLiteral(v, t)).append("\n")
        }
        module.topLevelInit?.let { initFn ->
            val retType = KotlinTypeMapper.mapType(initFn.returnType)
            sb.append("\n    fun topLevelInit(): ").append(retType).append(" =\n")
            sb.append("        topLevelInit(").append(runtimeFqn).append(".defaultController())\n")

            sb.append("\n    fun topLevelInit(runtime: ").append(runtimeFqn).append("): ").append(retType).append(" =\n")
            sb.append("        topLevelInit(runtime.controller)\n")

            sb.append("\n    fun topLevelInit(controller: com.nexustools.jitdynamo.wrapper.DynamoClassController): ")
                .append(retType).append(" {\n")
            val call = "controller.compiledModule.executeTopLevelInit()"
            emitReturnCoerced(sb, call, initFn.returnType, "        ")
            sb.append("    }\n")
        }
        for (fn in functions) {
            emitStaticFunctionOverloads(
                sb = sb,
                fn = fn,
                dispatchKind = DispatchKind.MODULE_FUNCTION,
                ownerLookupName = "",
                runtimeFqn = runtimeFqn,
                indent = "    ",
                visibility = mapVisibility(fn.visibility),
                exposedNameOverride = null
            )
        }
        for ((aliasName, fn) in aliasFunctions) {
            emitStaticFunctionOverloads(
                sb = sb,
                fn = fn,
                dispatchKind = DispatchKind.MODULE_FUNCTION,
                ownerLookupName = "",
                runtimeFqn = runtimeFqn,
                indent = "    ",
                visibility = mapVisibility(fn.visibility),
                exposedNameOverride = aliasName
            )
        }
        sb.append("}\n")
        return sb.toString()
    }

    private enum class DispatchKind {
        MODULE_FUNCTION,
        DIRECT_FUNCTION,
        STATIC_METHOD
    }

    private fun emitStaticFunctionOverloads(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        dispatchKind: DispatchKind,
        ownerLookupName: String,
        runtimeFqn: String,
        indent: String,
        visibility: String,
        exposedNameOverride: String?
    ) {
        val rawName = exposedNameOverride ?: fn.name
        val fName = KotlinIdentifierSanitizer.sanitizeIdentifier(rawName)
        val suspendMod = if (fn.isAsync) "suspend " else ""
        val retType = KotlinTypeMapper.mapType(fn.returnType)
        val argArray = formatArgsArray(fn.params)
        val escapedTarget = when (dispatchKind) {
            DispatchKind.MODULE_FUNCTION -> KotlinIdentifierSanitizer.escapeStringLiteral(fn.id)
            DispatchKind.DIRECT_FUNCTION -> {
                val qualified = if (ownerLookupName.isEmpty()) fn.id else "$ownerLookupName.${fn.name}"
                KotlinIdentifierSanitizer.escapeStringLiteral(qualified)
            }
            DispatchKind.STATIC_METHOD -> KotlinIdentifierSanitizer.escapeStringLiteral(fn.name)
        }
        val escapedOwner = KotlinIdentifierSanitizer.escapeStringLiteral(ownerLookupName)

        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, fn.annotations, indent)

        val jvmOverload = if (hasDefaultedParams(fn.params)) "@kotlin.jvm.JvmOverloads\n$indent" else ""

        // 1. Explicit controller overload
        if (!startsWithControllerOrRuntime(fn.params)) {
            val ctrlParams = joinControllerParam(
                "controller: com.nexustools.jitdynamo.wrapper.DynamoClassController",
                fn.params,
                includeDefaults = true
            )
            sb.append("\n").append(indent).append(jvmOverload).append(visibility).append(suspendMod)
                .append("fun ").append(fName).append("(").append(ctrlParams).append("): ").append(retType).append(" {\n")
            val ctrlCall = when (dispatchKind) {
                DispatchKind.MODULE_FUNCTION -> "controller.invokeFunction(\"$escapedTarget\", $argArray)"
                DispatchKind.DIRECT_FUNCTION -> {
                    val escapedId = KotlinIdentifierSanitizer.escapeStringLiteral(fn.id)
                    if (fn.id != rawName && ownerLookupName.isNotEmpty()) {
                        "(controller.compiledModule.getFunction(\"$escapedId\") ?: controller.compiledModule.getFunction(\"$escapedTarget\"))?.invoke($argArray, null) ?: controller.invokeFunction(\"$escapedId\", $argArray)"
                    } else {
                        "controller.invokeFunction(\"$escapedId\", $argArray)"
                    }
                }
                DispatchKind.STATIC_METHOD -> "controller.invokeStatic(\"$escapedOwner\", \"$escapedTarget\", $argArray)"
            }
            emitReturnCoerced(sb, ctrlCall, fn.returnType, "$indent    ")
            sb.append(indent).append("}\n")

            // 2. Multi-tenant runtime overload
            val rtParams = joinControllerParam("runtime: $runtimeFqn", fn.params, includeDefaults = true)
            sb.append("\n").append(indent).append(jvmOverload).append(visibility).append(suspendMod)
                .append("fun ").append(fName).append("(").append(rtParams).append("): ").append(retType).append(" {\n")
            val rtForward = forwardCallExpr("$fName(", "runtime.controller", fn.params, ")")
            if (fn.returnType == DynamoType.Void) {
                sb.append(indent).append("    ").append(rtForward).append("\n")
            } else {
                sb.append(indent).append("    return ").append(rtForward).append("\n")
            }
            sb.append(indent).append("}\n")
        }

        // 3. Zero-controller shared runtime overload
        sb.append("\n").append(indent).append(jvmOverload).append(visibility).append(suspendMod)
            .append("fun ").append(fName).append("(").append(formatParams(fn.params, includeDefaults = true))
            .append("): ").append(retType).append(" {\n")
        val defaultCall = when (dispatchKind) {
            DispatchKind.MODULE_FUNCTION ->
                "$runtimeFqn.defaultController().invokeFunction(\"$escapedTarget\", $argArray)"
            DispatchKind.DIRECT_FUNCTION ->
                "$runtimeFqn.defaultController().invokeFunction(\"${KotlinIdentifierSanitizer.escapeStringLiteral(fn.id)}\", $argArray)"
            DispatchKind.STATIC_METHOD ->
                "$runtimeFqn.defaultController().invokeStatic(\"$escapedOwner\", \"$escapedTarget\", $argArray)"
        }
        emitReturnCoerced(sb, defaultCall, fn.returnType, "$indent    ")
        sb.append(indent).append("}\n")
    }

    private fun resolveKotlinOperator(
        rawName: String,
        fn: DynamoFunctionDecl,
        isOverride: Boolean
    ): Pair<String, String> {
        val attrOp = fn.reflection?.attributes?.get("operator")?.lowercase()
        val kind = attrOp ?: when (rawName) {
            "__get", "operator[]", "__indexGet", "get" -> if (fn.params.isNotEmpty()) "get" else null
            "__set", "operator[]=", "__indexSet", "set" -> if (fn.params.size >= 2 && (fn.returnType == DynamoType.Void || rawName != "set")) "set" else null
            "__invoke", "operator()", "invoke" -> "invoke"
            else -> null
        }
        return when (kind) {
            "get" -> if (fn.params.isNotEmpty()) "operator " to "get" else "" to KotlinIdentifierSanitizer.sanitizeIdentifier(rawName)
            "set" -> if (fn.params.size >= 2) "operator " to "set" else "" to KotlinIdentifierSanitizer.sanitizeIdentifier(rawName)
            "invoke" -> "operator " to "invoke"
            else -> "" to KotlinIdentifierSanitizer.sanitizeIdentifier(rawName)
        }
    }

    private fun emitReturnCoerced(sb: StringBuilder, expr: String, returnType: DynamoType, indent: String) {
        if (returnType == DynamoType.Void) {
            sb.append(indent).append(expr).append("\n")
        } else {
            val coerced = KotlinTypeMapper.coerceExpr(expr, DynamoType.Dynamic, returnType)
            sb.append(indent).append("return ").append(coerced).append("\n")
        }
    }

    private fun formatParams(params: List<DynamoParamDecl>, includeDefaults: Boolean): String = params.mapIndexed { idx, p ->
        val pName = KotlinIdentifierSanitizer.sanitizeIdentifier(p.name.ifEmpty { "p$idx" })
        val pType = p.type
        val declType = if (p.isVariadic && pType is DynamoType.ArrayOf) {
            KotlinTypeMapper.mapVariableType(pType.elementType)
        } else {
            KotlinTypeMapper.mapVariableType(pType)
        }
        val varargPrefix = if (p.isVariadic) "vararg " else ""
        val defaultSuffix = if (includeDefaults && !p.isVariadic) formatParamDefault(p) else ""
        "$varargPrefix$pName: $declType$defaultSuffix"
    }.joinToString(", ")

    private fun formatParamDefault(param: DynamoParamDecl): String {
        if (!param.hasDefaultValue) return ""
        val v = param.defaultValue
        val literal = when (val pType = param.type) {
            DynamoType.Bool -> ((v as? Boolean) ?: false).toString()
            DynamoType.I8 -> "((${((v as? Number)?.toInt() ?: 0)}).toByte())"
            DynamoType.U8 -> "((${((v as? Number)?.toInt() ?: 0) and 0xFF}).toUByte())"
            DynamoType.I16 -> "((${((v as? Number)?.toInt() ?: 0)}).toShort())"
            DynamoType.I32 -> ((v as? Number)?.toInt() ?: 0).toString()
            DynamoType.I64 -> "${(v as? Number)?.toLong() ?: 0L}L"
            DynamoType.F32 -> "${(v as? Number)?.toFloat() ?: 0.0f}f"
            DynamoType.F64 -> formatDoubleLiteral((v as? Number)?.toDouble() ?: 0.0)
            DynamoType.Str -> if (v == null) "\"\"" else "\"${KotlinIdentifierSanitizer.escapeStringLiteral(v.toString())}\""
            is DynamoType.Nullable -> if (v == null) "null" else formatAnyKotlinLiteral(v, pType.inner) ?: "null"
            DynamoType.Dynamic -> formatAnyKotlinLiteral(v, DynamoType.Dynamic) ?: "null"
            else -> return ""
        }
        return " = $literal"
    }

    private fun formatAnyKotlinLiteral(v: Any?, targetType: DynamoType): String? = when (DynamoPlatformNumbers.numericKindOrNull(v)) {
        DynamoNumericKind.BYTE, DynamoNumericKind.SHORT, DynamoNumericKind.INT -> (v as Number).toInt().toString()
        DynamoNumericKind.LONG -> "${v as Long}L"
        DynamoNumericKind.FLOAT -> "${(v as Number).toFloat()}f"
        DynamoNumericKind.DOUBLE -> formatDoubleLiteral((v as Number).toDouble())
        null -> when (v) {
            null -> "null"
            is Boolean -> v.toString()
            is String -> "\"${KotlinIdentifierSanitizer.escapeStringLiteral(v)}\""
            else -> null
        }
    }

    private fun formatDoubleLiteral(value: Double): String = when {
        value.isNaN() -> "Double.NaN"
        value == Double.POSITIVE_INFINITY -> "Double.POSITIVE_INFINITY"
        value == Double.NEGATIVE_INFINITY -> "Double.NEGATIVE_INFINITY"
        else -> DynamoPlatformNumbers.formatF64Canonical(value)
    }

    private fun formatArgsArray(params: List<DynamoParamDecl>): String {
        if (params.isEmpty()) return "emptyArray()"
        val names = params.mapIndexed { idx, p ->
            val pName = KotlinIdentifierSanitizer.sanitizeIdentifier(p.name.ifEmpty { "p$idx" })
            if (p.isVariadic) {
                val pType = p.type
                val isPrimitiveArray = pType is DynamoType.ArrayOf && (
                    pType.elementType == DynamoType.Bool ||
                        pType.elementType == DynamoType.I8 ||
                        pType.elementType == DynamoType.I16 ||
                        pType.elementType == DynamoType.I32 ||
                        pType.elementType == DynamoType.I64 ||
                        pType.elementType == DynamoType.F32 ||
                        pType.elementType == DynamoType.F64
                    )
                if (isPrimitiveArray) "$pName.toTypedArray()" else pName
            } else {
                pName
            }
        }
        return "arrayOf(${names.joinToString(", ")})"
    }

    private fun joinControllerParam(
        prefix: String,
        params: List<DynamoParamDecl>,
        includeDefaults: Boolean
    ): String = if (params.isEmpty()) prefix else "$prefix, ${formatParams(params, includeDefaults)}"

    private fun forwardCallExpr(
        callPrefix: String,
        firstArg: String,
        params: List<DynamoParamDecl>,
        suffix: String
    ): String = "$callPrefix${forwardArgsList(firstArg, params)}$suffix"

    private fun forwardArgsList(firstArg: String, params: List<DynamoParamDecl>): String {
        if (params.isEmpty()) return firstArg
        val forwarded = params.mapIndexed { idx, p ->
            val pName = KotlinIdentifierSanitizer.sanitizeIdentifier(p.name.ifEmpty { "p$idx" })
            if (p.isVariadic) "*$pName" else pName
        }
        return "$firstArg, ${forwarded.joinToString(", ")}"
    }

    private fun hasDefaultedParams(params: List<DynamoParamDecl>): Boolean =
        params.any { !it.isVariadic && it.hasDefaultValue && formatParamDefault(it).isNotEmpty() }

    private fun minRequiredArgs(fn: DynamoFunctionDecl): Int =
        fn.params.count { !it.isVariadic && !it.hasDefaultValue && it.defaultValueFunctionId == null }

    private fun startsWithControllerOrRuntime(params: List<DynamoParamDecl>): Boolean {
        val first = params.firstOrNull()?.type ?: return false
        return first is DynamoType.Ref && (
            first.fqn.endsWith("DynamoClassController") ||
                first.fqn.endsWith("Runtime")
            )
    }

    private fun sanitizeTypeRef(rawRef: String): String {
        val trimmed = rawRef.trim()
        val lt = trimmed.indexOf('<')
        if (lt < 0 || !trimmed.endsWith('>')) {
            return KotlinIdentifierSanitizer.sanitizeQualifiedTypeName(trimmed)
        }
        val base = KotlinIdentifierSanitizer.sanitizeQualifiedTypeName(trimmed.substring(0, lt).trim())
        val inner = trimmed.substring(lt + 1, trimmed.length - 1)
        val args = splitGenericArgs(inner).map { sanitizeTypeRef(it) }
        return "$base<${args.joinToString(", ")}>"
    }

    private fun splitGenericArgs(inner: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var start = 0
        for (i in inner.indices) {
            when (inner[i]) {
                '<' -> depth++
                '>' -> if (depth > 0) depth--
                ',' -> if (depth == 0) {
                    out.add(inner.substring(start, i).trim())
                    start = i + 1
                }
            }
        }
        if (start <= inner.length) {
            val tail = inner.substring(start).trim()
            if (tail.isNotEmpty()) out.add(tail)
        }
        return out
    }

    private fun findClassDeclInModule(module: DynamoModule, rawName: String): DynamoClassDecl? {
        val target = rawName.substringBefore('<').trim()
        for (cls in module.classes) {
            findClassInTree(cls, target)?.let { return it }
        }
        for (ns in module.namespaces) {
            findClassInNamespace(ns, target)?.let { return it }
        }
        return null
    }

    private fun findClassInTree(cls: DynamoClassDecl, target: String): DynamoClassDecl? {
        if (cls.qualifiedName == target || cls.name == target) return cls
        for (nested in cls.nestedClasses) {
            findClassInTree(nested, target)?.let { return it }
        }
        return null
    }

    private fun findClassInNamespace(ns: DynamoNamespaceDecl, target: String): DynamoClassDecl? {
        for (cls in ns.classes) {
            findClassInTree(cls, target)?.let { return it }
        }
        for (child in ns.namespaces) {
            findClassInNamespace(child, target)?.let { return it }
        }
        return null
    }

    private fun buildExportIndex(
        exportDecls: List<DynamoExportDecl>,
        exports: List<String>
    ): ExportIndex {
        val byLocal = LinkedHashMap<String, MutableList<DynamoExportDecl>>()
        for (decl in exportDecls) {
            byLocal.getOrPut(decl.localSymbolName) { ArrayList() }.add(decl)
        }
        return ExportIndex(byLocal, exports.toSet())
    }

    private fun isDeclarationExposed(
        name: String,
        isExported: Boolean,
        visibility: DynamoVisibility,
        exports: ExportIndex
    ): Boolean {
        val directlyExported = exports.byLocal[name].orEmpty().any { it.exportedName == name } ||
            exports.legacyNames.contains(name)
        if (directlyExported) {
            return visibility != DynamoVisibility.PRIVATE
        }
        return isExported && visibility != DynamoVisibility.PRIVATE
    }

    private fun filterExposedFunctions(
        functions: List<DynamoFunctionDecl>,
        exports: ExportIndex
    ): List<DynamoFunctionDecl> = functions.filter { fn ->
        val directlyExportedById = exports.byLocal[fn.id].orEmpty().any { it.exportedName == fn.name }
        isDeclarationExposed(fn.name, fn.isExported, fn.visibility, exports) ||
            (directlyExportedById && fn.visibility != DynamoVisibility.PRIVATE)
    }

    private fun collectExportAliasFunctions(
        functions: List<DynamoFunctionDecl>,
        exports: ExportIndex
    ): List<Pair<String, DynamoFunctionDecl>> {
        val out = ArrayList<Pair<String, DynamoFunctionDecl>>()
        val existingNames = functions.mapTo(HashSet()) { it.name }
        for (fn in functions) {
            val matching = (exports.byLocal[fn.name].orEmpty() + exports.byLocal[fn.id].orEmpty())
                .distinctBy { it.exportedName }
            for (decl in matching) {
                if (decl.kind == DynamoExportKind.FUNCTION || decl.kind == DynamoExportKind.VALUE) {
                    if (decl.exportedName != fn.name && decl.exportedName !in existingNames) {
                        out.add(decl.exportedName to fn)
                        existingNames.add(decl.exportedName)
                    }
                }
            }
        }
        return out
    }

    private fun filterExposedConstants(
        constants: Map<String, Any?>,
        exports: ExportIndex
    ): Map<String, Any?> {
        if (exports.byLocal.isEmpty()) return constants
        val out = LinkedHashMap<String, Any?>(constants)
        for ((localName, decls) in exports.byLocal) {
            val value = constants[localName] ?: continue
            for (decl in decls) {
                if ((decl.kind == DynamoExportKind.CONSTANT || decl.kind == DynamoExportKind.VALUE) &&
                    decl.exportedName !in out
                ) {
                    out[decl.exportedName] = value
                }
            }
        }
        return out
    }

    private data class ExportIndex(
        val byLocal: Map<String, List<DynamoExportDecl>>,
        val legacyNames: Set<String>
    )

    private fun collectOccupiedRootNames(module: DynamoModule): MutableSet<String> {
        val used = LinkedHashSet<String>()
        val rootPkg = module.packageName
        for (c in module.classes) {
            if (c.packageName.isEmpty() || c.packageName == rootPkg) {
                used.add(KotlinIdentifierSanitizer.sanitizeTypeName(c.name))
            }
        }
        for (i in module.interfaces) {
            if (i.packageName.isEmpty() || i.packageName == rootPkg) {
                used.add(KotlinIdentifierSanitizer.sanitizeTypeName(i.name))
            }
        }
        for (e in module.enums) {
            if (e.packageName.isEmpty() || e.packageName == rootPkg) {
                used.add(KotlinIdentifierSanitizer.sanitizeTypeName(e.name))
            }
        }
        for (ns in module.namespaces) {
            used.add(KotlinIdentifierSanitizer.sanitizeTypeName(ns.name))
        }
        return used
    }

    private fun disambiguateName(preferred: String, occupied: Set<String>): String {
        if (preferred !in occupied) return preferred
        val alt = "${preferred}Facade"
        if (alt !in occupied) return alt
        var idx = 2
        while ("$preferred$idx" in occupied) idx++
        return "$preferred$idx"
    }

    private fun deriveStem(rawName: String): String {
        val cleaned = rawName.ifBlank { "DynamoScript" }.replaceFirstChar { it.uppercaseChar() }
        return KotlinIdentifierSanitizer.sanitizeTypeName(cleaned)
    }

    private fun qualifiedType(packageName: String, simpleName: String): String {
        val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName)
        return if (sPkg.isEmpty()) simpleName else "$sPkg.$simpleName"
    }

    private fun resolveHooksFactoryExpr(factoryFqn: String?): String {
        val trimmed = factoryFqn?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return "com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks()"
        }
        return if (trimmed.endsWith("()")) trimmed else "$trimmed()"
    }

    private fun emitDocComment(sb: StringBuilder, docComment: String?, indent: String) {
        val trimmed = docComment?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        val lines = trimmed.lines()
        if (lines.size == 1 && !trimmed.contains("*/")) {
            sb.append(indent).append("/** ").append(trimmed).append(" */\n")
            return
        }
        sb.append(indent).append("/**\n")
        for (line in lines) {
            sb.append(indent).append(" * ").append(line.replace("*/", "* /")).append("\n")
        }
        sb.append(indent).append(" */\n")
    }

    private fun emitAnnotations(sb: StringBuilder, annotations: List<DynamoAnnotation>, indent: String) {
        for (ann in annotations) {
            val fqn = sanitizeAnnotationFqn(ann.fqn) ?: continue
            sb.append(indent).append("@").append(fqn)
            if (ann.arguments.isNotEmpty()) {
                val args = ann.arguments.entries.joinToString(", ") { (k, v) ->
                    val argVal = formatAnnotationArg(v)
                    if (k.isBlank() || k == "value") argVal else "${KotlinIdentifierSanitizer.sanitizeIdentifier(k)} = $argVal"
                }
                sb.append("(").append(args).append(")")
            }
            sb.append("\n")
        }
    }

    private fun sanitizeAnnotationFqn(fqn: String): String? {
        val trimmed = fqn.trim().removePrefix("@")
        if (trimmed.isEmpty()) return null
        return when (trimmed) {
            "Deprecated", "kotlin.Deprecated", "java.lang.Deprecated" -> "kotlin.Deprecated"
            "Suppress", "kotlin.Suppress" -> "kotlin.Suppress"
            else -> if (trimmed.all { it.isLetterOrDigit() || it == '.' || it == '_' }) trimmed else null
        }
    }

    private fun formatAnnotationArg(value: Any?): String = when (DynamoPlatformNumbers.numericKindOrNull(value)) {
        DynamoNumericKind.BYTE, DynamoNumericKind.SHORT, DynamoNumericKind.INT -> (value as Number).toInt().toString()
        DynamoNumericKind.LONG -> "${value as Long}L"
        DynamoNumericKind.FLOAT -> "${(value as Number).toFloat()}f"
        DynamoNumericKind.DOUBLE -> formatDoubleLiteral((value as Number).toDouble())
        null -> when (value) {
            null -> "null"
            is Boolean -> value.toString()
            is String -> "\"${KotlinIdentifierSanitizer.escapeStringLiteral(value)}\""
            else -> "\"${KotlinIdentifierSanitizer.escapeStringLiteral(value.toString())}\""
        }
    }

    private fun mapVisibility(visibility: DynamoVisibility): String = when (visibility) {
        DynamoVisibility.PUBLIC -> ""
        DynamoVisibility.PROTECTED -> "protected "
        DynamoVisibility.PRIVATE -> "private "
        DynamoVisibility.INTERNAL -> "internal "
    }

    private fun isKotlinConstType(type: DynamoType): Boolean = when (type) {
        DynamoType.Bool, DynamoType.I8, DynamoType.I16, DynamoType.I32, DynamoType.I64,
        DynamoType.F32, DynamoType.F64, DynamoType.Str -> true
        else -> false
    }

    private fun inferConstType(v: Any?): DynamoType = when (DynamoPlatformNumbers.numericKindOrNull(v)) {
        DynamoNumericKind.INT -> DynamoType.I32
        DynamoNumericKind.LONG -> DynamoType.I64
        DynamoNumericKind.FLOAT -> DynamoType.F32
        DynamoNumericKind.DOUBLE -> DynamoType.F64
        DynamoNumericKind.BYTE, DynamoNumericKind.SHORT -> DynamoType.Dynamic
        null -> when (v) {
            is Boolean -> DynamoType.Bool
            is String -> DynamoType.Str
            else -> DynamoType.Dynamic
        }
    }

    private fun formatConstLiteral(v: Any?, type: DynamoType): String = when (type) {
        DynamoType.Bool -> (v as? Boolean ?: false).toString()
        DynamoType.I8 -> "(${(v as? Number)?.toInt() ?: 0}).toByte()"
        DynamoType.U8 -> "(${((v as? Number)?.toInt() ?: 0) and 0xFF}).toUByte()"
        DynamoType.I16 -> "(${(v as? Number)?.toInt() ?: 0}).toShort()"
        DynamoType.I32 -> ((v as? Number)?.toInt() ?: 0).toString()
        DynamoType.I64 -> "${(v as? Number)?.toLong() ?: 0L}L"
        DynamoType.F32 -> "${(v as? Number)?.toFloat() ?: 0.0f}f"
        DynamoType.F64 -> formatDoubleLiteral((v as? Number)?.toDouble() ?: 0.0)
        DynamoType.Str -> "\"${KotlinIdentifierSanitizer.escapeStringLiteral(v?.toString() ?: "")}\""
        else -> "null"
    }

    private fun fileKey(packageName: String, simpleTypeName: String): String {
        val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName).replace("`", "")
        return if (sPkg.isEmpty()) "$simpleTypeName.kt" else "${sPkg.replace('.', '/')}/$simpleTypeName.kt"
    }
}
