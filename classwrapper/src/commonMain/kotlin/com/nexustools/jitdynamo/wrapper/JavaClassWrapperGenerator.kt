package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.aot.java.JavaIdentifierSanitizer
import com.nexustools.jitdynamo.aot.java.JavaSourceEmitter
import com.nexustools.jitdynamo.aot.java.JavaTypeMapper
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
 * Generates 1:1 compilable Java 11+ wrapper classes for a [DynamoModule] in either
 * [DynamoWrapperMode.COMPILED_BACKED] (delegating into live JVM/Native/Interpreter tiers
 * via [DynamoClassController] and an auto-generated `<Lib>Runtime` facade) or
 * [DynamoWrapperMode.STANDALONE_AOT].
 */
class JavaClassWrapperGenerator @kotlin.jvm.JvmOverloads constructor(
    private val aotEmitter: JavaSourceEmitter = JavaSourceEmitter(),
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
        val moduleClassName = disambiguateName("${stem}Module", occupiedInRoot)

        val runtimeFqn = qualifiedType(rootPackage, runtimeClassName)
        val moduleExports = buildExportIndex(module.exportDecls, module.exports)

        out[fileKey(rootPackage, runtimeClassName)] = emitRuntimeFacade(module, runtimeClassName, rootPackage)

        for (iface in module.interfaces) {
            if (!isDeclarationExposed(iface.name, iface.isExported, iface.visibility, moduleExports)) continue
            val pkg = iface.packageName.ifEmpty { rootPackage }
            val safeName = JavaIdentifierSanitizer.sanitizeTypeName(iface.name)
            out[fileKey(pkg, safeName)] = emitInterface(iface, pkg, isNested = false, indent = "")
        }

        for (en in module.enums) {
            if (!isDeclarationExposed(en.name, en.isExported, en.visibility, moduleExports)) continue
            val pkg = en.packageName.ifEmpty { rootPackage }
            val safeName = JavaIdentifierSanitizer.sanitizeTypeName(en.name)
            out[fileKey(pkg, safeName)] = emitEnum(en, pkg, runtimeFqn, isNested = false, indent = "", lookupName = en.name)
        }

        for (cls in module.classes) {
            if (!isDeclarationExposed(cls.name, cls.isExported, cls.visibility, moduleExports)) continue
            val pkg = cls.packageName.ifEmpty { rootPackage }
            val safeName = JavaIdentifierSanitizer.sanitizeTypeName(cls.name)
            out[fileKey(pkg, safeName)] = emitBackedClass(
                module = module,
                cls = cls,
                packageName = pkg,
                runtimeFqn = runtimeFqn,
                isNested = false,
                indent = "",
                lookupPrefix = ""
            )
        }

        for (ns in module.namespaces) {
            val safeNs = JavaIdentifierSanitizer.sanitizeTypeName(ns.name)
            out[fileKey(rootPackage, safeNs)] = emitNamespaceFile(module, ns, rootPackage, runtimeFqn)
        }

        val exposedFunctions = filterExposedFunctions(module.functions, moduleExports)
        val aliasFunctions = collectExportAliasFunctions(module.functions, moduleExports)
        val exposedConstants = filterExposedConstants(module.constants, moduleExports)
        if (exposedFunctions.isNotEmpty() || aliasFunctions.isNotEmpty() || module.topLevelInit != null || exposedConstants.isNotEmpty()) {
            out[fileKey(rootPackage, moduleClassName)] = emitBackedModuleClass(
                module = module,
                className = moduleClassName,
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
        val sPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
        if (sPkg.isNotEmpty()) {
            sb.append("package ").append(sPkg).append(";\n\n")
        }

        val chunks = DynamoModuleCodec.encodeToBase64Chunks(module, 16384)
        val hooksFactory = resolveHooksFactoryExpr(module.defaultHooksFactoryFqn)

        sb.append("/**\n")
        sb.append(" * Multi-tenant runtime facade owning a {@link com.nexustools.jitdynamo.wrapper.DynamoClassController}\n")
        sb.append(" * for module ").append(module.name).append(". Use {@code ").append(runtimeClassName).append(".shared()}\n")
        sb.append(" * for zero-setup calls or construct {@code new ").append(runtimeClassName).append("()} per tenant.\n")
        sb.append(" */\n")
        sb.append("public final class ").append(runtimeClassName).append(" {\n")
        sb.append("    private static final String[] ENCODED_CHUNKS = new String[] {\n")
        chunks.forEachIndexed { idx, chunk ->
            val comma = if (idx == chunks.lastIndex) "" else ","
            sb.append("        \"").append(JavaIdentifierSanitizer.escapeStringLiteral(chunk)).append("\"").append(comma).append("\n")
        }
        sb.append("    };\n\n")
        sb.append("    private final com.nexustools.jitdynamo.wrapper.DynamoClassController controller;\n\n")
        sb.append("    public ").append(runtimeClassName).append("(com.nexustools.jitdynamo.wrapper.DynamoClassController controller) {\n")
        sb.append("        this.controller = controller;\n")
        sb.append("    }\n\n")
        sb.append("    public ").append(runtimeClassName).append("() {\n")
        sb.append("        this(defaultHooks());\n")
        sb.append("    }\n\n")
        sb.append("    public ").append(runtimeClassName).append("(com.nexustools.jitdynamo.spi.DynamoRuntimeHooks hooks) {\n")
        sb.append("        this(new com.nexustools.jitdynamo.wrapper.DynamoClassController(loadEmbeddedModule(), hooks));\n")
        sb.append("    }\n\n")
        sb.append("    public ").append(runtimeClassName).append("(")
            .append("com.nexustools.jitdynamo.spi.DynamoRuntimeHooks hooks, ")
            .append("com.nexustools.jitdynamo.spi.DynamoExecutionTier tier) {\n")
        sb.append("        this(new com.nexustools.jitdynamo.wrapper.DynamoClassController(loadEmbeddedModule(), hooks, tier));\n")
        sb.append("    }\n\n")
        sb.append("    public ").append(runtimeClassName).append("(")
            .append("com.nexustools.jitdynamo.spi.DynamoRuntimeHooks hooks, ")
            .append("com.nexustools.jitdynamo.spi.DynamoExecutionTier tier, ")
            .append("com.nexustools.jitdynamo.spi.DynamoTieringPolicy tieringPolicy) {\n")
        sb.append("        this(new com.nexustools.jitdynamo.wrapper.DynamoClassController(loadEmbeddedModule(), hooks, tier, tieringPolicy));\n")
        sb.append("    }\n\n")
        sb.append("    public com.nexustools.jitdynamo.wrapper.DynamoClassController getController() {\n")
        sb.append("        return this.controller;\n")
        sb.append("    }\n\n")
        sb.append("    public com.nexustools.jitdynamo.spi.DynamoRuntimeHooks getHooks() {\n")
        sb.append("        return this.controller.getHooks();\n")
        sb.append("    }\n\n")
        sb.append("    public com.nexustools.jitdynamo.spi.DynamoCompiledModule switchTier(com.nexustools.jitdynamo.spi.DynamoExecutionTier newTier) {\n")
        sb.append("        return this.controller.switchTier(newTier);\n")
        sb.append("    }\n\n")
        sb.append("    public com.nexustools.jitdynamo.spi.DynamoCompiledModule hotReload(com.nexustools.jitdynamo.ir.DynamoModule updatedModule) {\n")
        sb.append("        return this.controller.hotReload(updatedModule);\n")
        sb.append("    }\n")
        if (module.topLevelInit != null) {
            val initFn = module.topLevelInit!!
            val retType = mapCallableReturnType(initFn)
            sb.append("\n    public ").append(retType).append(" topLevelInit() {\n")
            emitReturnCoerced(sb, "this.controller.getCompiledModule().executeTopLevelInit()", initFn.returnType, initFn.isAsync, "        ")
            sb.append("    }\n")
        }
        sb.append("\n    private static final class SharedHolder {\n")
        sb.append("        private static final ").append(runtimeClassName).append(" INSTANCE = new ").append(runtimeClassName).append("();\n")
        sb.append("    }\n\n")
        sb.append("    public static ").append(runtimeClassName).append(" shared() {\n")
        sb.append("        return SharedHolder.INSTANCE;\n")
        sb.append("    }\n\n")
        sb.append("    public static com.nexustools.jitdynamo.wrapper.DynamoClassController defaultController() {\n")
        sb.append("        return shared().getController();\n")
        sb.append("    }\n\n")
        sb.append("    public static com.nexustools.jitdynamo.spi.DynamoRuntimeHooks defaultHooks() {\n")
        sb.append("        return ").append(hooksFactory).append(";\n")
        sb.append("    }\n\n")
        sb.append("    public static com.nexustools.jitdynamo.ir.DynamoModule loadEmbeddedModule() {\n")
        sb.append("        return com.nexustools.jitdynamo.wrapper.DynamoModuleCodec.decodeFromBase64Chunks(ENCODED_CHUNKS);\n")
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
        val sPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
        if (sPkg.isNotEmpty()) {
            sb.append("package ").append(sPkg).append(";\n\n")
        }
        emitNamespaceClass(module, ns, runtimeFqn, sb, isNested = false, indent = "", lookupPrefix = "")
        return sb.toString()
    }

    private fun emitNamespaceClass(
        module: DynamoModule,
        ns: DynamoNamespaceDecl,
        runtimeFqn: String,
        sb: StringBuilder,
        isNested: Boolean,
        indent: String,
        lookupPrefix: String
    ) {
        val nsName = JavaIdentifierSanitizer.sanitizeTypeName(ns.name)
        val currentPrefix = if (lookupPrefix.isEmpty()) ns.name else "$lookupPrefix.${ns.name}"
        val nsExports = buildExportIndex(ns.exports, emptyList())

        emitDocComment(sb, ns.docComment, indent)
        val staticMod = if (isNested) "static " else ""
        sb.append(indent).append("public ").append(staticMod).append("final class ").append(nsName).append(" {\n")
        val memberIndent = "$indent    "
        sb.append(memberIndent).append("private ").append(nsName).append("() {}\n")

        for ((k, v) in filterExposedConstants(ns.constants, nsExports)) {
            val safe = JavaIdentifierSanitizer.sanitizeIdentifier(k)
            val t = inferConstType(v)
            sb.append("\n").append(memberIndent).append("public static final ")
                .append(JavaTypeMapper.mapVariableType(t)).append(" ").append(safe)
                .append(" = ").append(formatConstLiteral(v, t)).append(";\n")
        }

        val emittedSigs = LinkedHashSet<String>()
        for (prop in ns.properties) {
            if (prop.visibility == DynamoVisibility.PRIVATE) continue
            emitNamespacePropertyAccessors(sb, prop, currentPrefix, runtimeFqn, memberIndent, emittedSigs)
        }

        for (fn in filterExposedFunctions(ns.functions, nsExports)) {
            emitStaticFunctionOverloads(
                sb = sb,
                fn = fn,
                dispatchKind = DispatchKind.DIRECT_FUNCTION,
                ownerLookupName = currentPrefix,
                runtimeFqn = runtimeFqn,
                indent = memberIndent,
                visibility = mapVisibilityPrefix(fn.visibility),
                exposedNameOverride = null,
                emittedSigs = emittedSigs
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
                visibility = mapVisibilityPrefix(fn.visibility),
                exposedNameOverride = aliasName,
                emittedSigs = emittedSigs
            )
        }

        for (iface in ns.interfaces) {
            if (!isDeclarationExposed(iface.name, iface.isExported, iface.visibility, nsExports)) continue
            sb.append("\n")
            sb.append(emitInterface(iface, packageName = "", isNested = true, indent = memberIndent))
        }

        for (en in ns.enums) {
            if (!isDeclarationExposed(en.name, en.isExported, en.visibility, nsExports)) continue
            sb.append("\n")
            sb.append(emitEnum(en, packageName = "", runtimeFqn = runtimeFqn, isNested = true, indent = memberIndent, lookupName = "$currentPrefix.${en.name}"))
        }

        for (cls in ns.classes) {
            if (!isDeclarationExposed(cls.name, cls.isExported, cls.visibility, nsExports)) continue
            sb.append("\n")
            sb.append(emitBackedClass(module, cls, packageName = "", runtimeFqn = runtimeFqn, isNested = true, indent = memberIndent, lookupPrefix = currentPrefix))
        }

        for (childNs in ns.namespaces) {
            sb.append("\n")
            emitNamespaceClass(module, childNs, runtimeFqn, sb, isNested = true, indent = memberIndent, lookupPrefix = currentPrefix)
        }

        sb.append(indent).append("}\n")
    }

    private fun emitNamespacePropertyAccessors(
        sb: StringBuilder,
        field: DynamoFieldDecl,
        nsPrefix: String,
        runtimeFqn: String,
        indent: String,
        emittedSigs: MutableSet<String>
    ) {
        val visPrefix = mapVisibilityPrefix(field.visibility)
        val propType = JavaTypeMapper.mapVariableType(field.type)
        val pascal = field.name.replaceFirstChar { it.uppercaseChar() }
        val getterName = JavaIdentifierSanitizer.sanitizeIdentifier("get$pascal")
        val setterName = JavaIdentifierSanitizer.sanitizeIdentifier("set$pascal")
        val escapedNs = JavaIdentifierSanitizer.escapeStringLiteral(nsPrefix)
        val escapedField = JavaIdentifierSanitizer.escapeStringLiteral(field.name)
        val isReadonly = DynamoModifier.READONLY in field.modifiers || DynamoModifier.FINAL in field.modifiers

        if (emittedSigs.add("$getterName(DynamoClassController)")) {
            emitDocComment(sb, field.docComment, indent)
            sb.append("\n").append(indent).append(visPrefix).append("static ").append(propType).append(" ").append(getterName)
                .append("(com.nexustools.jitdynamo.wrapper.DynamoClassController controller) {\n")
            val rawRead = if (field.getterFunctionId != null) {
                "controller.invokeFunction(\"${JavaIdentifierSanitizer.escapeStringLiteral(field.getterFunctionId!!)}\", new Object[0], null)"
            } else {
                "controller.readStaticField(\"$escapedNs\", \"$escapedField\")"
            }
            sb.append(indent).append("    return ").append(JavaTypeMapper.coerceExpr(rawRead, DynamoType.Dynamic, field.type)).append(";\n")
            sb.append(indent).append("}\n")
        }
        if (emittedSigs.add("$getterName($runtimeFqn)")) {
            sb.append("\n").append(indent).append(visPrefix).append("static ").append(propType).append(" ").append(getterName)
                .append("(").append(runtimeFqn).append(" runtime) {\n")
            sb.append(indent).append("    return ").append(getterName).append("(runtime.getController());\n")
            sb.append(indent).append("}\n")
        }
        if (emittedSigs.add("$getterName()")) {
            sb.append("\n").append(indent).append(visPrefix).append("static ").append(propType).append(" ").append(getterName).append("() {\n")
            sb.append(indent).append("    return ").append(getterName).append("(").append(runtimeFqn).append(".defaultController());\n")
            sb.append(indent).append("}\n")
        }

        if (!isReadonly) {
            val erasedVal = eraseType(propType)
            if (emittedSigs.add("$setterName(DynamoClassController,$erasedVal)")) {
                sb.append("\n").append(indent).append(visPrefix).append("static void ").append(setterName)
                    .append("(com.nexustools.jitdynamo.wrapper.DynamoClassController controller, ").append(propType).append(" value) {\n")
                if (field.setterFunctionId != null) {
                    val boxed = JavaTypeMapper.coerceExpr("value", field.type, DynamoType.Dynamic)
                    sb.append(indent).append("    controller.invokeFunction(\"")
                        .append(JavaIdentifierSanitizer.escapeStringLiteral(field.setterFunctionId!!))
                        .append("\", new Object[] { ").append(boxed).append(" }, null);\n")
                } else {
                    val boxed = JavaTypeMapper.coerceExpr("value", field.type, DynamoType.Dynamic)
                    sb.append(indent).append("    controller.writeStaticField(\"$escapedNs\", \"$escapedField\", ").append(boxed).append(");\n")
                }
                sb.append(indent).append("}\n")
            }
            if (emittedSigs.add("$setterName($runtimeFqn,$erasedVal)")) {
                sb.append("\n").append(indent).append(visPrefix).append("static void ").append(setterName)
                    .append("(").append(runtimeFqn).append(" runtime, ").append(propType).append(" value) {\n")
                sb.append(indent).append("    ").append(setterName).append("(runtime.getController(), value);\n")
                sb.append(indent).append("}\n")
            }
            if (emittedSigs.add("$setterName($erasedVal)")) {
                sb.append("\n").append(indent).append(visPrefix).append("static void ").append(setterName)
                    .append("(").append(propType).append(" value) {\n")
                sb.append(indent).append("    ").append(setterName).append("(").append(runtimeFqn).append(".defaultController(), value);\n")
                sb.append(indent).append("}\n")
            }
        }
    }

    private fun emitInterface(
        iface: DynamoInterfaceDecl,
        packageName: String,
        isNested: Boolean,
        indent: String
    ): String {
        val sb = StringBuilder()
        if (!isNested) {
            val sPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
            if (sPkg.isNotEmpty()) sb.append("package ").append(sPkg).append(";\n\n")
        }

        emitDocComment(sb, iface.docComment, indent)
        emitAnnotations(sb, iface.annotations, indent)

        val visPrefix = mapVisibilityPrefix(iface.visibility)
        val staticMod = if (isNested) "static " else ""
        val name = JavaIdentifierSanitizer.sanitizeTypeName(iface.name)
        sb.append(indent).append(visPrefix).append(staticMod).append("interface ").append(name)
        if (iface.typeParameters.isNotEmpty()) {
            sb.append("<").append(iface.typeParameters.joinToString(", ") { JavaIdentifierSanitizer.sanitizeTypeName(it) }).append(">")
        }
        if (iface.superInterfaces.isNotEmpty()) {
            sb.append(" extends ").append(iface.superInterfaces.joinToString(", ") { sanitizeTypeRef(it) })
        }
        sb.append(" {\n")
        val memberIndent = "$indent    "

        for ((k, v) in iface.constants) {
            val safe = JavaIdentifierSanitizer.sanitizeIdentifier(k)
            val t = inferConstType(v)
            sb.append(memberIndent).append(JavaTypeMapper.mapVariableType(t)).append(" ").append(safe)
                .append(" = ").append(formatConstLiteral(v, t)).append(";\n")
        }
        for (prop in iface.properties) {
            if (prop.visibility == DynamoVisibility.PRIVATE) continue
            val propType = JavaTypeMapper.mapVariableType(prop.type)
            val pascal = prop.name.replaceFirstChar { it.uppercaseChar() }
            val getterName = JavaIdentifierSanitizer.sanitizeIdentifier("get$pascal")
            sb.append(memberIndent).append(propType).append(" ").append(getterName).append("();\n")
            if (DynamoModifier.READONLY !in prop.modifiers && DynamoModifier.FINAL !in prop.modifiers) {
                val setterName = JavaIdentifierSanitizer.sanitizeIdentifier("set$pascal")
                sb.append(memberIndent).append("void ").append(setterName).append("(").append(propType).append(" value);\n")
            }
        }
        for (m in iface.methods) {
            if (m.visibility == DynamoVisibility.PRIVATE) continue
            val fn = m.function
            val mName = JavaIdentifierSanitizer.sanitizeIdentifier(m.name)
            emitDocComment(sb, fn.docComment, memberIndent)
            emitAnnotations(sb, m.annotations + fn.annotations, memberIndent)
            sb.append(memberIndent).append(mapCallableReturnType(fn)).append(" ").append(mName)
                .append("(").append(formatParams(fn.params)).append(");\n")
        }
        sb.append(indent).append("}\n")
        return sb.toString()
    }

    private fun emitEnum(
        en: DynamoEnumDecl,
        packageName: String,
        runtimeFqn: String,
        isNested: Boolean,
        indent: String,
        lookupName: String
    ): String {
        val sb = StringBuilder()
        if (!isNested) {
            val sPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
            if (sPkg.isNotEmpty()) sb.append("package ").append(sPkg).append(";\n\n")
        }

        emitDocComment(sb, en.docComment, indent)
        emitAnnotations(sb, en.annotations, indent)

        val visPrefix = mapVisibilityPrefix(en.visibility)
        val staticMod = if (isNested) "static " else ""
        val name = JavaIdentifierSanitizer.sanitizeTypeName(en.name)
        val hasBacking = en.backingType != null
        val backingTypeStr = en.backingType?.let { JavaTypeMapper.mapVariableType(it) }

        sb.append(indent).append(visPrefix).append(staticMod).append("enum ").append(name)
        if (en.interfaces.isNotEmpty()) {
            sb.append(" implements ").append(en.interfaces.joinToString(", ") { sanitizeTypeRef(it) })
        }
        sb.append(" {\n")
        val memberIndent = "$indent    "

        if (en.entries.isEmpty()) {
            sb.append(memberIndent).append(";\n")
        } else {
            en.entries.forEachIndexed { idx, entry ->
                val eName = JavaIdentifierSanitizer.sanitizeIdentifier(entry.name)
                sb.append(memberIndent).append(eName)
                if (hasBacking) sb.append("(").append(formatConstLiteral(entry.backingValue, en.backingType!!)).append(")")
                sb.append(if (idx == en.entries.lastIndex) ";\n" else ",\n")
            }
        }

        for ((k, v) in en.constants) {
            val safe = JavaIdentifierSanitizer.sanitizeIdentifier(k)
            val t = inferConstType(v)
            sb.append("\n").append(memberIndent).append("public static final ").append(JavaTypeMapper.mapVariableType(t))
                .append(" ").append(safe).append(" = ").append(formatConstLiteral(v, t)).append(";\n")
        }

        if (hasBacking && backingTypeStr != null && en.backingType != null) {
            sb.append("\n").append(memberIndent).append("private final ").append(backingTypeStr).append(" value;\n\n")
            sb.append(memberIndent).append(name).append("(").append(backingTypeStr).append(" value) {\n")
            sb.append(memberIndent).append("    this.value = value;\n")
            sb.append(memberIndent).append("}\n\n")
            sb.append(memberIndent).append("public ").append(backingTypeStr).append(" getValue() {\n")
            sb.append(memberIndent).append("    return this.value;\n")
            sb.append(memberIndent).append("}\n\n")
            val eqExpr = when (en.backingType) {
                DynamoType.Bool, DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.I64 -> "item.value == value"
                DynamoType.F32 -> "Float.compare(item.value, value) == 0"
                DynamoType.F64 -> "Double.compare(item.value, value) == 0"
                else -> "java.util.Objects.equals(item.value, value)"
            }
            sb.append(memberIndent).append("public static ").append(name).append(" from(").append(backingTypeStr).append(" value) {\n")
            sb.append(memberIndent).append("    ").append(name).append(" found = tryFrom(value);\n")
            sb.append(memberIndent).append("    if (found == null) throw new IllegalArgumentException(\"Unknown ").append(name).append(" value: \" + value);\n")
            sb.append(memberIndent).append("    return found;\n")
            sb.append(memberIndent).append("}\n\n")
            sb.append(memberIndent).append("public static ").append(name).append(" tryFrom(").append(backingTypeStr).append(" value) {\n")
            sb.append(memberIndent).append("    for (").append(name).append(" item : values()) {\n")
            sb.append(memberIndent).append("        if (").append(eqExpr).append(") return item;\n")
            sb.append(memberIndent).append("    }\n")
            sb.append(memberIndent).append("    return null;\n")
            sb.append(memberIndent).append("}\n")
        } else {
            sb.append("\n").append(memberIndent).append("public static ").append(name).append(" from(String name) {\n")
            sb.append(memberIndent).append("    ").append(name).append(" found = tryFrom(name);\n")
            sb.append(memberIndent).append("    if (found == null) throw new IllegalArgumentException(\"Unknown ").append(name).append(" entry: \" + name);\n")
            sb.append(memberIndent).append("    return found;\n")
            sb.append(memberIndent).append("}\n\n")
            sb.append(memberIndent).append("public static ").append(name).append(" tryFrom(String name) {\n")
            sb.append(memberIndent).append("    if (name == null) return null;\n")
            sb.append(memberIndent).append("    for (").append(name).append(" item : values()) {\n")
            sb.append(memberIndent).append("        if (item.name().equals(name)) return item;\n")
            sb.append(memberIndent).append("    }\n")
            sb.append(memberIndent).append("    return null;\n")
            sb.append(memberIndent).append("}\n")
        }

        val escapedLookup = JavaIdentifierSanitizer.escapeStringLiteral(lookupName)
        val visibleMethods = en.methods.filter { it.visibility != DynamoVisibility.PRIVATE }
        if (visibleMethods.isNotEmpty()) {
            sb.append("\n").append(memberIndent).append("private com.nexustools.jitdynamo.wrapper.DynamoInstanceHandle dynamoHandle(com.nexustools.jitdynamo.wrapper.DynamoClassController controller) {\n")
            sb.append(memberIndent).append("    return controller.createInstanceHandle(\"").append(escapedLookup).append("\", this);\n")
            sb.append(memberIndent).append("}\n")
            val methodSigs = LinkedHashSet<String>()
            for (m in visibleMethods) {
                emitEnumInstanceMethod(sb, m, runtimeFqn, memberIndent, methodSigs)
            }
        }

        val staticSigs = LinkedHashSet<String>()
        for (sm in en.staticMethods) {
            if (sm.visibility == DynamoVisibility.PRIVATE) continue
            emitStaticFunctionOverloads(
                sb = sb,
                fn = sm.function,
                dispatchKind = DispatchKind.STATIC_METHOD,
                ownerLookupName = lookupName,
                runtimeFqn = runtimeFqn,
                indent = memberIndent,
                visibility = mapVisibilityPrefix(sm.visibility),
                exposedNameOverride = sm.name,
                emittedSigs = staticSigs
            )
        }
        sb.append(indent).append("}\n")
        return sb.toString()
    }

    private fun emitEnumInstanceMethod(
        sb: StringBuilder,
        method: DynamoMethodDecl,
        runtimeFqn: String,
        indent: String,
        emittedSigs: MutableSet<String>
    ) {
        val fn = method.function
        val visPrefix = mapVisibilityPrefix(method.visibility)
        val mName = JavaIdentifierSanitizer.sanitizeIdentifier(method.name)
        val retType = mapCallableReturnType(fn)
        val escapedName = JavaIdentifierSanitizer.escapeStringLiteral(method.name)

        // Controller overload
        if (!startsWithControllerOrRuntime(fn.params)) {
            val ctrlParams = if (fn.params.isEmpty()) {
                "com.nexustools.jitdynamo.wrapper.DynamoClassController controller"
            } else {
                "com.nexustools.jitdynamo.wrapper.DynamoClassController controller, ${formatParams(fn.params)}"
            }
            val ctrlSig = "$mName(DynamoClassController,${fn.params.joinToString(",") { eraseType(paramDeclType(it)) }})"
            if (emittedSigs.add(ctrlSig)) {
                sb.append("\n").append(indent).append(visPrefix).append(retType).append(" ").append(mName)
                    .append("(").append(ctrlParams).append(") {\n")
                emitMethodInvocationBody(sb, fn, escapedName, "controller", "dynamoHandle(controller)", "$indent    ")
                sb.append(indent).append("}\n")
            }

            // Runtime overload
            val rtParams = if (fn.params.isEmpty()) {
                "$runtimeFqn runtime"
            } else {
                "$runtimeFqn runtime, ${formatParams(fn.params)}"
            }
            val rtSig = "$mName($runtimeFqn,${fn.params.joinToString(",") { eraseType(paramDeclType(it)) }})"
            if (emittedSigs.add(rtSig)) {
                sb.append("\n").append(indent).append(visPrefix).append(retType).append(" ").append(mName)
                    .append("(").append(rtParams).append(") {\n")
                val fwd = forwardArgsList("runtime.getController()", fn.params)
                if (fn.returnType == DynamoType.Void && !fn.isAsync) {
                    sb.append(indent).append("    ").append(mName).append("(").append(fwd).append(");\n")
                } else {
                    sb.append(indent).append("    return ").append(mName).append("(").append(fwd).append(");\n")
                }
                sb.append(indent).append("}\n")
            }
        }

        // Zero-controller overload
        val zeroSig = "$mName(${fn.params.joinToString(",") { eraseType(paramDeclType(it)) }})"
        if (emittedSigs.add(zeroSig)) {
            emitDocComment(sb, fn.docComment, indent)
            emitAnnotations(sb, method.annotations + fn.annotations, indent)
            sb.append("\n").append(indent).append(visPrefix).append(retType).append(" ").append(mName)
                .append("(").append(formatParams(fn.params)).append(") {\n")
            val fwd = if (fn.params.isEmpty()) {
                "$runtimeFqn.defaultController()"
            } else {
                forwardArgsList("$runtimeFqn.defaultController()", fn.params)
            }
            if (startsWithControllerOrRuntime(fn.params)) {
                emitMethodInvocationBody(
                    sb,
                    fn,
                    escapedName,
                    "$runtimeFqn.defaultController()",
                    "dynamoHandle($runtimeFqn.defaultController())",
                    "$indent    "
                )
            } else if (fn.returnType == DynamoType.Void && !fn.isAsync) {
                sb.append(indent).append("    ").append(mName).append("(").append(fwd).append(");\n")
            } else {
                sb.append(indent).append("    return ").append(mName).append("(").append(fwd).append(");\n")
            }
            sb.append(indent).append("}\n")
        }
    }

    private fun emitBackedClass(
        module: DynamoModule,
        cls: DynamoClassDecl,
        packageName: String,
        runtimeFqn: String,
        isNested: Boolean,
        indent: String,
        lookupPrefix: String
    ): String {
        val sb = StringBuilder()
        if (!isNested) {
            val sPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
            if (sPkg.isNotEmpty()) sb.append("package ").append(sPkg).append(";\n\n")
        }

        emitDocComment(sb, cls.docComment, indent)
        emitAnnotations(sb, cls.annotations, indent)

        val visPrefix = mapVisibilityPrefix(cls.visibility)
        val staticMod = if (isNested) "static " else ""
        val className = JavaIdentifierSanitizer.sanitizeTypeName(cls.name)
        val lookupName = if (lookupPrefix.isEmpty()) cls.name else "$lookupPrefix.${cls.name}"
        val escapedLookup = JavaIdentifierSanitizer.escapeStringLiteral(lookupName)

        sb.append(indent).append(visPrefix).append(staticMod)
        if (DynamoModifier.ABSTRACT in cls.modifiers) {
            sb.append("abstract ")
        } else if (DynamoModifier.FINAL in cls.modifiers && DynamoModifier.OPEN !in cls.modifiers) {
            sb.append("final ")
        }
        sb.append("class ").append(className)
        if (cls.typeParameters.isNotEmpty()) {
            sb.append("<").append(cls.typeParameters.joinToString(", ") { JavaIdentifierSanitizer.sanitizeTypeName(it) }).append(">")
        }
        cls.superClass?.takeIf { it.isNotBlank() }?.let {
            sb.append(" extends ").append(sanitizeTypeRef(it))
        }
        if (cls.interfaces.isNotEmpty()) {
            sb.append(" implements ").append(cls.interfaces.joinToString(", ") { sanitizeTypeRef(it) })
        }
        sb.append(" {\n")

        val memberIndent = "$indent    "
        val hasSuperClass = !cls.superClass.isNullOrBlank()
        val superDecl = cls.superClass?.takeIf { it.isNotBlank() }?.let { findClassDeclInModule(module, it) }
        val superHasZeroArg = superDecl == null ||
            superDecl.constructors.isEmpty() ||
            superDecl.constructors.any { ctor -> minRequiredArgs(ctor.function) == 0 }

        if (!hasSuperClass) {
            sb.append(memberIndent).append("protected com.nexustools.jitdynamo.wrapper.DynamoClassController dynamoController;\n")
            sb.append(memberIndent).append("protected com.nexustools.jitdynamo.wrapper.DynamoInstanceHandle dynamoHandle;\n\n")
            sb.append(memberIndent).append("public com.nexustools.jitdynamo.wrapper.DynamoClassController getDynamoController() {\n")
            sb.append(memberIndent).append("    return this.dynamoController;\n")
            sb.append(memberIndent).append("}\n\n")
            sb.append(memberIndent).append("public com.nexustools.jitdynamo.wrapper.DynamoInstanceHandle getDynamoHandle() {\n")
            sb.append(memberIndent).append("    return this.dynamoHandle;\n")
            sb.append(memberIndent).append("}\n\n")
        }

        sb.append(memberIndent).append("public ").append(className)
            .append("(com.nexustools.jitdynamo.wrapper.DynamoClassController controller, com.nexustools.jitdynamo.wrapper.DynamoInstanceHandle existingHandle) {\n")
        if (hasSuperClass) {
            sb.append(memberIndent).append("    super(controller, existingHandle);\n")
        }
        sb.append(memberIndent).append("    this.dynamoController = controller;\n")
        sb.append(memberIndent).append("    this.dynamoHandle = existingHandle;\n")
        sb.append(memberIndent).append("}\n")

        val ctorSigs = LinkedHashSet<String>()
        ctorSigs.add("DynamoClassController,DynamoInstanceHandle")

        val visibleCtors = cls.constructors.filter { it.visibility != DynamoVisibility.PRIVATE }
        if (cls.constructors.isEmpty()) {
            emitDefaultBackedConstructor(sb, className, escapedLookup, runtimeFqn, hasSuperClass, superHasZeroArg, memberIndent, ctorSigs)
        } else {
            for (ctor in visibleCtors) {
                emitBackedConstructor(sb, className, escapedLookup, ctor, runtimeFqn, hasSuperClass, superHasZeroArg, memberIndent, ctorSigs)
            }
        }

        for (field in cls.fields) {
            if (field.visibility == DynamoVisibility.PRIVATE) continue
            emitBackedFieldAccessors(sb, field, memberIndent)
        }

        val methodSigs = LinkedHashSet<String>()
        for (method in cls.methods) {
            if (method.visibility == DynamoVisibility.PRIVATE) continue
            emitBackedMethod(sb, method, memberIndent, methodSigs)
        }

        if (!hasSuperClass) {
            sb.append("\n").append(memberIndent).append("public Object readDynamicProperty(String name) {\n")
            sb.append(memberIndent).append("    return this.dynamoController.readDynamicProperty(this.dynamoHandle, name);\n")
            sb.append(memberIndent).append("}\n\n")
            sb.append(memberIndent).append("public void writeDynamicProperty(String name, Object value) {\n")
            sb.append(memberIndent).append("    this.dynamoController.writeDynamicProperty(this.dynamoHandle, name, value);\n")
            sb.append(memberIndent).append("}\n\n")
            sb.append(memberIndent).append("public Object invokeDynamicMethod(String name, Object... args) {\n")
            sb.append(memberIndent).append("    return this.dynamoController.invokeDynamicMethod(this.dynamoHandle, name, args);\n")
            sb.append(memberIndent).append("}\n")
        }

        for ((k, v) in cls.constants) {
            val safe = JavaIdentifierSanitizer.sanitizeIdentifier(k)
            val t = inferConstType(v)
            sb.append("\n").append(memberIndent).append("public static final ").append(JavaTypeMapper.mapVariableType(t)).append(" ")
                .append(safe).append(" = ").append(formatConstLiteral(v, t)).append(";\n")
        }

        val staticSigs = LinkedHashSet<String>()
        for (sf in cls.staticFields) {
            if (sf.visibility == DynamoVisibility.PRIVATE) continue
            emitClassStaticFieldAccessors(sb, sf, escapedLookup, runtimeFqn, memberIndent, staticSigs)
        }

        for (sm in cls.staticMethods) {
            if (sm.visibility == DynamoVisibility.PRIVATE) continue
            emitStaticFunctionOverloads(
                sb = sb,
                fn = sm.function,
                dispatchKind = DispatchKind.STATIC_METHOD,
                ownerLookupName = lookupName,
                runtimeFqn = runtimeFqn,
                indent = memberIndent,
                visibility = mapVisibilityPrefix(sm.visibility),
                exposedNameOverride = sm.name,
                emittedSigs = staticSigs
            )
        }

        for (nested in cls.nestedClasses) {
            if (!nested.isExported || nested.visibility == DynamoVisibility.PRIVATE) continue
            sb.append("\n")
            sb.append(emitBackedClass(module, nested, packageName = "", runtimeFqn = runtimeFqn, isNested = true, indent = memberIndent, lookupPrefix = lookupName))
        }

        sb.append(indent).append("}\n")
        return sb.toString()
    }

    private fun emitDefaultBackedConstructor(
        sb: StringBuilder,
        className: String,
        escapedLookup: String,
        runtimeFqn: String,
        hasSuperClass: Boolean,
        superHasZeroArg: Boolean,
        indent: String,
        emittedSigs: MutableSet<String>
    ) {
        if (emittedSigs.add("DynamoClassController")) {
            sb.append("\n").append(indent).append("public ").append(className)
                .append("(com.nexustools.jitdynamo.wrapper.DynamoClassController controller) {\n")
            if (hasSuperClass) {
                if (superHasZeroArg) {
                    sb.append(indent).append("    super(controller);\n")
                } else {
                    sb.append(indent).append("    super(controller, controller.createInstanceHandle(\"").append(escapedLookup).append("\"));\n")
                }
            }
            sb.append(indent).append("    this.dynamoController = controller;\n")
            sb.append(indent).append("    this.dynamoHandle = controller.createInstanceHandle(\"").append(escapedLookup).append("\", this);\n")
            sb.append(indent).append("    controller.invokeConstructor(this.dynamoHandle, \"").append(escapedLookup).append("\", new Object[0]);\n")
            sb.append(indent).append("}\n")
        }
        if (emittedSigs.add(runtimeFqn)) {
            sb.append("\n").append(indent).append("public ").append(className).append("(").append(runtimeFqn).append(" runtime) {\n")
            sb.append(indent).append("    this(runtime.getController());\n")
            sb.append(indent).append("}\n")
        }
        if (emittedSigs.add("")) {
            sb.append("\n").append(indent).append("public ").append(className).append("() {\n")
            sb.append(indent).append("    this(").append(runtimeFqn).append(".defaultController());\n")
            sb.append(indent).append("}\n")
        }
    }

    private fun emitBackedConstructor(
        sb: StringBuilder,
        className: String,
        escapedLookup: String,
        ctor: DynamoConstructorDecl,
        runtimeFqn: String,
        hasSuperClass: Boolean,
        superHasZeroArg: Boolean,
        indent: String,
        emittedSigs: MutableSet<String>
    ) {
        val fn = ctor.function
        val visPrefix = mapVisibilityPrefix(ctor.visibility)
        val erasedParamSig = fn.params.joinToString(",") { eraseType(paramDeclType(it)) }

        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, ctor.annotations + fn.annotations, indent)

        val ctrlSig = if (erasedParamSig.isEmpty()) "DynamoClassController" else "DynamoClassController,$erasedParamSig"
        if (emittedSigs.add(ctrlSig)) {
            val pList = if (fn.params.isEmpty()) {
                "com.nexustools.jitdynamo.wrapper.DynamoClassController controller"
            } else {
                "com.nexustools.jitdynamo.wrapper.DynamoClassController controller, ${formatParams(fn.params)}"
            }
            sb.append("\n").append(indent).append(visPrefix).append(className).append("(").append(pList).append(") {\n")
            if (hasSuperClass) {
                if (ctor.superArgCount > 0) {
                    val count = minOf(ctor.superArgCount, fn.params.size)
                    val superArgs = (0 until count).joinToString(", ") { idx ->
                        JavaIdentifierSanitizer.sanitizeIdentifier(fn.params[idx].name.ifEmpty { "p$idx" })
                    }
                    sb.append(indent).append("    super(controller, ").append(superArgs).append(");\n")
                } else if (superHasZeroArg) {
                    sb.append(indent).append("    super(controller);\n")
                } else {
                    sb.append(indent).append("    super(controller, controller.createInstanceHandle(\"").append(escapedLookup).append("\"));\n")
                }
            }
            sb.append(indent).append("    this.dynamoController = controller;\n")
            sb.append(indent).append("    this.dynamoHandle = controller.createInstanceHandle(\"").append(escapedLookup).append("\", this);\n")
            val argsExpr = formatArgsArray(fn.params)
            sb.append(indent).append("    controller.invokeConstructor(this.dynamoHandle, \"").append(escapedLookup).append("\", ")
                .append(argsExpr).append(");\n")
            sb.append(indent).append("}\n")
        }

        val rtSig = if (erasedParamSig.isEmpty()) runtimeFqn else "$runtimeFqn,$erasedParamSig"
        if (emittedSigs.add(rtSig)) {
            val pList = if (fn.params.isEmpty()) "$runtimeFqn runtime" else "$runtimeFqn runtime, ${formatParams(fn.params)}"
            sb.append("\n").append(indent).append(visPrefix).append(className).append("(").append(pList).append(") {\n")
            sb.append(indent).append("    this(").append(forwardArgsList("runtime.getController()", fn.params)).append(");\n")
            sb.append(indent).append("}\n")
        }

        if (!startsWithControllerOrRuntime(fn.params) && emittedSigs.add(erasedParamSig)) {
            sb.append("\n").append(indent).append(visPrefix).append(className).append("(").append(formatParams(fn.params)).append(") {\n")
            sb.append(indent).append("    this(").append(forwardArgsList("$runtimeFqn.defaultController()", fn.params)).append(");\n")
            sb.append(indent).append("}\n")
        }

        // Java forwarding overloads for trailing parameters that have default values
        val firstDefaultIdx = firstTrailingDefaultIndex(fn.params)
        if (firstDefaultIdx in 0 until fn.params.size) {
            for (argCount in fn.params.size - 1 downTo firstDefaultIdx) {
                val prefixParams = fn.params.subList(0, argCount)
                val fullCallArgs = buildDefaultedArgList(fn.params, argCount) ?: continue
                val subErased = prefixParams.joinToString(",") { eraseType(paramDeclType(it)) }

                val ctrlDefaultSig = if (subErased.isEmpty()) "DynamoClassController" else "DynamoClassController,$subErased"
                if (emittedSigs.add(ctrlDefaultSig)) {
                    val ctrlDecl = if (prefixParams.isEmpty()) {
                        "com.nexustools.jitdynamo.wrapper.DynamoClassController controller"
                    } else {
                        "com.nexustools.jitdynamo.wrapper.DynamoClassController controller, ${formatParams(prefixParams)}"
                    }
                    sb.append("\n").append(indent).append(visPrefix).append(className).append("(").append(ctrlDecl).append(") {\n")
                    sb.append(indent).append("    this(controller, ").append(fullCallArgs).append(");\n")
                    sb.append(indent).append("}\n")
                }

                if (!startsWithControllerOrRuntime(prefixParams) && emittedSigs.add(subErased)) {
                    sb.append("\n").append(indent).append(visPrefix).append(className).append("(").append(formatParams(prefixParams)).append(") {\n")
                    sb.append(indent).append("    this(").append(runtimeFqn).append(".defaultController(), ").append(fullCallArgs).append(");\n")
                    sb.append(indent).append("}\n")
                }
            }
        }
    }

    private fun emitClassStaticFieldAccessors(
        sb: StringBuilder,
        field: DynamoFieldDecl,
        escapedOwner: String,
        runtimeFqn: String,
        indent: String,
        emittedSigs: MutableSet<String>
    ) {
        val visPrefix = mapVisibilityPrefix(field.visibility)
        val propType = JavaTypeMapper.mapVariableType(field.type)
        val pascal = field.name.replaceFirstChar { it.uppercaseChar() }
        val getterName = JavaIdentifierSanitizer.sanitizeIdentifier("get$pascal")
        val setterName = JavaIdentifierSanitizer.sanitizeIdentifier("set$pascal")
        val escapedField = JavaIdentifierSanitizer.escapeStringLiteral(field.name)
        val isReadonly = DynamoModifier.READONLY in field.modifiers || DynamoModifier.FINAL in field.modifiers

        if (emittedSigs.add("$getterName(DynamoClassController)")) {
            emitDocComment(sb, field.docComment, indent)
            sb.append("\n").append(indent).append(visPrefix).append("static ").append(propType).append(" ").append(getterName)
                .append("(com.nexustools.jitdynamo.wrapper.DynamoClassController controller) {\n")
            val readExpr = JavaTypeMapper.coerceExpr(
                "controller.readStaticField(\"$escapedOwner\", \"$escapedField\")",
                DynamoType.Dynamic,
                field.type
            )
            sb.append(indent).append("    return ").append(readExpr).append(";\n")
            sb.append(indent).append("}\n")
        }
        if (emittedSigs.add("$getterName($runtimeFqn)")) {
            sb.append("\n").append(indent).append(visPrefix).append("static ").append(propType).append(" ").append(getterName)
                .append("(").append(runtimeFqn).append(" runtime) {\n")
            sb.append(indent).append("    return ").append(getterName).append("(runtime.getController());\n")
            sb.append(indent).append("}\n")
        }
        if (emittedSigs.add("$getterName()")) {
            sb.append("\n").append(indent).append(visPrefix).append("static ").append(propType).append(" ").append(getterName).append("() {\n")
            sb.append(indent).append("    return ").append(getterName).append("(").append(runtimeFqn).append(".defaultController());\n")
            sb.append(indent).append("}\n")
        }

        if (!isReadonly) {
            val erasedVal = eraseType(propType)
            if (emittedSigs.add("$setterName(DynamoClassController,$erasedVal)")) {
                sb.append("\n").append(indent).append(visPrefix).append("static void ").append(setterName)
                    .append("(com.nexustools.jitdynamo.wrapper.DynamoClassController controller, ").append(propType).append(" value) {\n")
                sb.append(indent).append("    controller.writeStaticField(\"$escapedOwner\", \"$escapedField\", ")
                    .append(JavaTypeMapper.coerceExpr("value", field.type, DynamoType.Dynamic)).append(");\n")
                sb.append(indent).append("}\n")
            }
            if (emittedSigs.add("$setterName($runtimeFqn,$erasedVal)")) {
                sb.append("\n").append(indent).append(visPrefix).append("static void ").append(setterName)
                    .append("(").append(runtimeFqn).append(" runtime, ").append(propType).append(" value) {\n")
                sb.append(indent).append("    ").append(setterName).append("(runtime.getController(), value);\n")
                sb.append(indent).append("}\n")
            }
            if (emittedSigs.add("$setterName($erasedVal)")) {
                sb.append("\n").append(indent).append(visPrefix).append("static void ").append(setterName)
                    .append("(").append(propType).append(" value) {\n")
                sb.append(indent).append("    ").append(setterName).append("(").append(runtimeFqn).append(".defaultController(), value);\n")
                sb.append(indent).append("}\n")
            }
        }
    }

    private fun emitBackedFieldAccessors(
        sb: StringBuilder,
        field: DynamoFieldDecl,
        indent: String
    ) {
        val propType = JavaTypeMapper.mapVariableType(field.type)
        val pascal = field.name.replaceFirstChar { it.uppercaseChar() }
        val getterName = JavaIdentifierSanitizer.sanitizeIdentifier("get$pascal")
        val setterName = JavaIdentifierSanitizer.sanitizeIdentifier("set$pascal")
        val escapedField = JavaIdentifierSanitizer.escapeStringLiteral(field.name)
        val visPrefix = mapVisibilityPrefix(field.visibility)
        val isReadonly = DynamoModifier.READONLY in field.modifiers || DynamoModifier.FINAL in field.modifiers

        val rawRead = if (field.getterFunctionId != null) {
            "this.dynamoController.invokeFunction(\"${JavaIdentifierSanitizer.escapeStringLiteral(field.getterFunctionId!!)}\", new Object[0], this.dynamoHandle)"
        } else {
            "this.dynamoHandle.readProperty(\"$escapedField\")"
        }
        val readExpr = JavaTypeMapper.coerceExpr(rawRead, DynamoType.Dynamic, field.type)
        emitDocComment(sb, field.docComment, indent)
        emitAnnotations(sb, field.annotations, indent)
        sb.append("\n").append(indent).append(visPrefix).append(propType).append(" ").append(getterName).append("() {\n")
        sb.append(indent).append("    return ").append(readExpr).append(";\n")
        sb.append(indent).append("}\n")

        if (!isReadonly) {
            sb.append("\n").append(indent).append(visPrefix).append("void ").append(setterName).append("(").append(propType).append(" value) {\n")
            val boxed = JavaTypeMapper.coerceExpr("value", field.type, DynamoType.Dynamic)
            if (field.setterFunctionId != null) {
                sb.append(indent).append("    this.dynamoController.invokeFunction(\"")
                    .append(JavaIdentifierSanitizer.escapeStringLiteral(field.setterFunctionId!!))
                    .append("\", new Object[] { ").append(boxed).append(" }, this.dynamoHandle);\n")
            } else {
                sb.append(indent).append("    this.dynamoHandle.writeProperty(\"").append(escapedField).append("\", ").append(boxed).append(");\n")
            }
            sb.append(indent).append("}\n")
        }
    }

    private fun emitBackedMethod(
        sb: StringBuilder,
        method: DynamoMethodDecl,
        indent: String,
        emittedSigs: MutableSet<String>
    ) {
        val fn = method.function
        val visPrefix = mapVisibilityPrefix(method.visibility)
        val isAbstract = DynamoModifier.ABSTRACT in method.modifiers
        val isFinal = DynamoModifier.FINAL in method.modifiers
        val isOverride = DynamoModifier.OVERRIDE in method.modifiers
        val mName = JavaIdentifierSanitizer.sanitizeIdentifier(method.name)
        val retType = mapCallableReturnType(fn)
        val escapedName = JavaIdentifierSanitizer.escapeStringLiteral(method.name)
        val sig = "$mName(${fn.params.joinToString(",") { eraseType(paramDeclType(it)) }})"
        emittedSigs.add(sig)

        emitDocComment(sb, fn.docComment, indent)
        emitAnnotations(sb, method.annotations + fn.annotations, indent)
        if (isOverride) {
            sb.append(indent).append("@Override\n")
        }
        sb.append(indent).append(visPrefix)
        if (isAbstract) sb.append("abstract ")
        if (isFinal && !isAbstract) sb.append("final ")
        sb.append(retType).append(" ").append(mName).append("(").append(formatParams(fn.params)).append(")")
        if (isAbstract) {
            sb.append(";\n")
            return
        }
        sb.append(" {\n")
        emitMethodInvocationBody(sb, fn, escapedName, "this.dynamoController", "this.dynamoHandle", "$indent    ")
        sb.append(indent).append("}\n")

        if (!isOverride) {
            val firstDefaultIdx = firstTrailingDefaultIndex(fn.params)
            if (firstDefaultIdx in 0 until fn.params.size) {
                for (argCount in fn.params.size - 1 downTo firstDefaultIdx) {
                    val prefixParams = fn.params.subList(0, argCount)
                    val fullCallArgs = buildDefaultedArgList(fn.params, argCount) ?: continue
                    val subSig = "$mName(${prefixParams.joinToString(",") { eraseType(paramDeclType(it)) }})"
                    if (!emittedSigs.add(subSig)) continue
                    sb.append("\n").append(indent).append(visPrefix)
                    if (isFinal) sb.append("final ")
                    sb.append(retType).append(" ").append(mName).append("(").append(formatParams(prefixParams)).append(") {\n")
                    if (fn.returnType == DynamoType.Void && !fn.isAsync) {
                        sb.append(indent).append("    ").append(mName).append("(").append(fullCallArgs).append(");\n")
                    } else {
                        sb.append(indent).append("    return ").append(mName).append("(").append(fullCallArgs).append(");\n")
                    }
                    sb.append(indent).append("}\n")
                }
            }
        }
    }

    private fun emitBackedModuleClass(
        module: DynamoModule,
        className: String,
        runtimeFqn: String,
        functions: List<DynamoFunctionDecl>,
        aliasFunctions: List<Pair<String, DynamoFunctionDecl>>,
        constants: Map<String, Any?>
    ): String {
        val sb = StringBuilder()
        val sPkg = JavaIdentifierSanitizer.sanitizePackageName(module.packageName)
        if (sPkg.isNotEmpty()) sb.append("package ").append(sPkg).append(";\n\n")

        sb.append("public final class ").append(className).append(" {\n")
        sb.append("    private ").append(className).append("() {}\n")
        for ((k, v) in constants) {
            val safe = JavaIdentifierSanitizer.sanitizeIdentifier(k)
            val t = inferConstType(v)
            sb.append("\n    public static final ").append(JavaTypeMapper.mapVariableType(t)).append(" ")
                .append(safe).append(" = ").append(formatConstLiteral(v, t)).append(";\n")
        }
        module.topLevelInit?.let { initFn ->
            val retType = mapCallableReturnType(initFn)
            sb.append("\n    public static ").append(retType)
                .append(" topLevelInit(com.nexustools.jitdynamo.wrapper.DynamoClassController controller) {\n")
            emitReturnCoerced(sb, "controller.getCompiledModule().executeTopLevelInit()", initFn.returnType, initFn.isAsync, "        ")
            sb.append("    }\n")

            sb.append("\n    public static ").append(retType)
                .append(" topLevelInit(").append(runtimeFqn).append(" runtime) {\n")
            if (initFn.returnType == DynamoType.Void && !initFn.isAsync) {
                sb.append("        topLevelInit(runtime.getController());\n")
            } else {
                sb.append("        return topLevelInit(runtime.getController());\n")
            }
            sb.append("    }\n")

            sb.append("\n    public static ").append(retType).append(" topLevelInit() {\n")
            if (initFn.returnType == DynamoType.Void && !initFn.isAsync) {
                sb.append("        topLevelInit(").append(runtimeFqn).append(".defaultController());\n")
            } else {
                sb.append("        return topLevelInit(").append(runtimeFqn).append(".defaultController());\n")
            }
            sb.append("    }\n")
        }

        val emittedSigs = LinkedHashSet<String>()
        for (fn in functions) {
            emitStaticFunctionOverloads(
                sb = sb,
                fn = fn,
                dispatchKind = DispatchKind.MODULE_FUNCTION,
                ownerLookupName = "",
                runtimeFqn = runtimeFqn,
                indent = "    ",
                visibility = mapVisibilityPrefix(fn.visibility),
                exposedNameOverride = null,
                emittedSigs = emittedSigs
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
                visibility = mapVisibilityPrefix(fn.visibility),
                exposedNameOverride = aliasName,
                emittedSigs = emittedSigs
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
        exposedNameOverride: String?,
        emittedSigs: MutableSet<String>
    ) {
        val rawName = exposedNameOverride ?: fn.name
        val fName = JavaIdentifierSanitizer.sanitizeIdentifier(rawName)
        val retType = mapCallableReturnType(fn)
        val erasedParamSig = fn.params.joinToString(",") { eraseType(paramDeclType(it)) }
        val escapedTarget = when (dispatchKind) {
            DispatchKind.MODULE_FUNCTION -> JavaIdentifierSanitizer.escapeStringLiteral(fn.id)
            DispatchKind.DIRECT_FUNCTION -> JavaIdentifierSanitizer.escapeStringLiteral(fn.id)
            DispatchKind.STATIC_METHOD -> JavaIdentifierSanitizer.escapeStringLiteral(fn.name)
        }
        val escapedOwner = JavaIdentifierSanitizer.escapeStringLiteral(ownerLookupName)

        // 1. Explicit controller overload
        val ctrlSig = if (erasedParamSig.isEmpty()) "$fName(DynamoClassController)" else "$fName(DynamoClassController,$erasedParamSig)"
        if (!startsWithControllerOrRuntime(fn.params) && emittedSigs.add(ctrlSig)) {
            val ctrlParams = if (fn.params.isEmpty()) {
                "com.nexustools.jitdynamo.wrapper.DynamoClassController controller"
            } else {
                "com.nexustools.jitdynamo.wrapper.DynamoClassController controller, ${formatParams(fn.params)}"
            }
            emitDocComment(sb, fn.docComment, indent)
            emitAnnotations(sb, fn.annotations, indent)
            sb.append("\n").append(indent).append(visibility).append("static ").append(retType).append(" ").append(fName)
                .append("(").append(ctrlParams).append(") {\n")
            val argsExpr = formatArgsArray(fn.params)
            val call = when (dispatchKind) {
                DispatchKind.MODULE_FUNCTION, DispatchKind.DIRECT_FUNCTION ->
                    "controller.invokeFunction(\"$escapedTarget\", $argsExpr, null)"
                DispatchKind.STATIC_METHOD ->
                    "controller.invokeStatic(\"$escapedOwner\", \"$escapedTarget\", $argsExpr)"
            }
            emitReturnCoerced(sb, call, fn.returnType, fn.isAsync, "$indent    ")
            sb.append(indent).append("}\n")

            // 2. Runtime overload
            val rtSig = if (erasedParamSig.isEmpty()) "$fName($runtimeFqn)" else "$fName($runtimeFqn,$erasedParamSig)"
            if (emittedSigs.add(rtSig)) {
                val rtParams = if (fn.params.isEmpty()) {
                    "$runtimeFqn runtime"
                } else {
                    "$runtimeFqn runtime, ${formatParams(fn.params)}"
                }
                sb.append("\n").append(indent).append(visibility).append("static ").append(retType).append(" ").append(fName)
                    .append("(").append(rtParams).append(") {\n")
                val fwd = forwardArgsList("runtime.getController()", fn.params)
                if (fn.returnType == DynamoType.Void && !fn.isAsync) {
                    sb.append(indent).append("    ").append(fName).append("(").append(fwd).append(");\n")
                } else {
                    sb.append(indent).append("    return ").append(fName).append("(").append(fwd).append(");\n")
                }
                sb.append(indent).append("}\n")
            }
        }

        // 3. Zero-controller overload
        val zeroSig = "$fName($erasedParamSig)"
        if (emittedSigs.add(zeroSig)) {
            sb.append("\n").append(indent).append(visibility).append("static ").append(retType).append(" ").append(fName)
                .append("(").append(formatParams(fn.params)).append(") {\n")
            if (startsWithControllerOrRuntime(fn.params)) {
                val argsExpr = formatArgsArray(fn.params)
                val call = when (dispatchKind) {
                    DispatchKind.MODULE_FUNCTION, DispatchKind.DIRECT_FUNCTION ->
                        "$runtimeFqn.defaultController().invokeFunction(\"$escapedTarget\", $argsExpr, null)"
                    DispatchKind.STATIC_METHOD ->
                        "$runtimeFqn.defaultController().invokeStatic(\"$escapedOwner\", \"$escapedTarget\", $argsExpr)"
                }
                emitReturnCoerced(sb, call, fn.returnType, fn.isAsync, "$indent    ")
            } else {
                val fwd = forwardArgsList("$runtimeFqn.defaultController()", fn.params)
                if (fn.returnType == DynamoType.Void && !fn.isAsync) {
                    sb.append(indent).append("    ").append(fName).append("(").append(fwd).append(");\n")
                } else {
                    sb.append(indent).append("    return ").append(fName).append("(").append(fwd).append(");\n")
                }
            }
            sb.append(indent).append("}\n")
        }

        // 4. Defaulted-param forwarding overloads
        val firstDefaultIdx = firstTrailingDefaultIndex(fn.params)
        if (firstDefaultIdx in 0 until fn.params.size) {
            for (argCount in fn.params.size - 1 downTo firstDefaultIdx) {
                val prefixParams = fn.params.subList(0, argCount)
                val fullCallArgs = buildDefaultedArgList(fn.params, argCount) ?: continue
                val subErased = prefixParams.joinToString(",") { eraseType(paramDeclType(it)) }

                val ctrlDefSig = if (subErased.isEmpty()) "$fName(DynamoClassController)" else "$fName(DynamoClassController,$subErased)"
                if (!startsWithControllerOrRuntime(prefixParams) && emittedSigs.add(ctrlDefSig)) {
                    val ctrlDecl = if (prefixParams.isEmpty()) {
                        "com.nexustools.jitdynamo.wrapper.DynamoClassController controller"
                    } else {
                        "com.nexustools.jitdynamo.wrapper.DynamoClassController controller, ${formatParams(prefixParams)}"
                    }
                    sb.append("\n").append(indent).append(visibility).append("static ").append(retType).append(" ").append(fName)
                        .append("(").append(ctrlDecl).append(") {\n")
                    if (fn.returnType == DynamoType.Void && !fn.isAsync) {
                        sb.append(indent).append("    ").append(fName).append("(controller, ").append(fullCallArgs).append(");\n")
                    } else {
                        sb.append(indent).append("    return ").append(fName).append("(controller, ").append(fullCallArgs).append(");\n")
                    }
                    sb.append(indent).append("}\n")
                }

                val zeroDefSig = "$fName($subErased)"
                if (emittedSigs.add(zeroDefSig)) {
                    sb.append("\n").append(indent).append(visibility).append("static ").append(retType).append(" ").append(fName)
                        .append("(").append(formatParams(prefixParams)).append(") {\n")
                    val fwdArgs = if (startsWithControllerOrRuntime(prefixParams)) fullCallArgs else "$runtimeFqn.defaultController(), $fullCallArgs"
                    if (fn.returnType == DynamoType.Void && !fn.isAsync) {
                        sb.append(indent).append("    ").append(fName).append("(").append(fwdArgs).append(");\n")
                    } else {
                        sb.append(indent).append("    return ").append(fName).append("(").append(fwdArgs).append(");\n")
                    }
                    sb.append(indent).append("}\n")
                }
            }
        }
    }

    private fun emitMethodInvocationBody(
        sb: StringBuilder,
        fn: DynamoFunctionDecl,
        escapedMethodName: String,
        controllerExpr: String,
        handleExpr: String,
        indent: String
    ) {
        val argsExpr = formatArgsArray(fn.params)
        val call = "$controllerExpr.invokeMethod($handleExpr, \"$escapedMethodName\", $argsExpr)"
        emitReturnCoerced(sb, call, fn.returnType, fn.isAsync, indent)
    }

    private fun formatArgsArray(params: List<DynamoParamDecl>): String {
        if (params.isEmpty()) return "new Object[0]"
        val boxed = params.mapIndexed { idx, p ->
            val pName = JavaIdentifierSanitizer.sanitizeIdentifier(p.name.ifEmpty { "p$idx" })
            if (p.isVariadic) pName else JavaTypeMapper.coerceExpr(pName, p.type, DynamoType.Dynamic)
        }
        return "new Object[] { ${boxed.joinToString(", ")} }"
    }

    private fun emitReturnCoerced(
        sb: StringBuilder,
        expr: String,
        returnType: DynamoType,
        isAsync: Boolean,
        indent: String
    ) {
        if (isAsync) {
            val boxedRet = if (returnType == DynamoType.Void) "Void" else JavaTypeMapper.mapType(returnType, boxed = true)
            sb.append(indent).append("Object __raw = ").append(expr).append(";\n")
            sb.append(indent).append("if (__raw instanceof java.util.concurrent.CompletableFuture<?>) {\n")
            sb.append(indent).append("    @SuppressWarnings(\"unchecked\")\n")
            sb.append(indent).append("    java.util.concurrent.CompletableFuture<").append(boxedRet).append("> __cf = (java.util.concurrent.CompletableFuture<").append(boxedRet).append(">) __raw;\n")
            sb.append(indent).append("    return __cf;\n")
            sb.append(indent).append("}\n")
            if (returnType == DynamoType.Void) {
                sb.append(indent).append("return java.util.concurrent.CompletableFuture.completedFuture((Void) null);\n")
            } else {
                val coerced = JavaTypeMapper.coerceExpr("__raw", DynamoType.Dynamic, returnType)
                sb.append(indent).append("return java.util.concurrent.CompletableFuture.completedFuture(").append(coerced).append(");\n")
            }
            return
        }
        if (returnType == DynamoType.Void) {
            sb.append(indent).append(expr).append(";\n")
        } else {
            val coerced = JavaTypeMapper.coerceExpr(expr, DynamoType.Dynamic, returnType)
            sb.append(indent).append("return ").append(coerced).append(";\n")
        }
    }

    private fun mapCallableReturnType(fn: DynamoFunctionDecl): String {
        if (fn.isAsync) {
            val boxed = if (fn.returnType == DynamoType.Void) "Void" else JavaTypeMapper.mapType(fn.returnType, boxed = true)
            return "java.util.concurrent.CompletableFuture<$boxed>"
        }
        return JavaTypeMapper.mapType(fn.returnType)
    }

    private fun paramDeclType(param: DynamoParamDecl): String {
        val pType = param.type
        val baseType = if (param.isVariadic && pType is DynamoType.ArrayOf) {
            JavaTypeMapper.mapVariableType(pType.elementType)
        } else {
            JavaTypeMapper.mapVariableType(pType)
        }
        return if (param.isVariadic) "$baseType[]" else baseType
    }

    private fun formatParams(params: List<DynamoParamDecl>): String = params.mapIndexed { idx, p ->
        val pName = JavaIdentifierSanitizer.sanitizeIdentifier(p.name.ifEmpty { "p$idx" })
        val pType = p.type
        if (p.isVariadic) {
            val elemType = if (pType is DynamoType.ArrayOf) {
                JavaTypeMapper.mapVariableType(pType.elementType)
            } else {
                JavaTypeMapper.mapVariableType(pType)
            }
            "$elemType... $pName"
        } else {
            "${JavaTypeMapper.mapVariableType(pType)} $pName"
        }
    }.joinToString(", ")

    private fun forwardArgsList(firstArg: String, params: List<DynamoParamDecl>): String {
        if (params.isEmpty()) return firstArg
        val names = params.mapIndexed { idx, p -> JavaIdentifierSanitizer.sanitizeIdentifier(p.name.ifEmpty { "p$idx" }) }
        return "$firstArg, ${names.joinToString(", ")}"
    }

    private fun firstTrailingDefaultIndex(params: List<DynamoParamDecl>): Int {
        if (params.isEmpty() || params.any { it.isVariadic }) return -1
        var idx = params.size
        while (idx > 0 && params[idx - 1].hasDefaultValue && formatParamDefaultLiteral(params[idx - 1]) != null) {
            idx--
        }
        return if (idx < params.size) idx else -1
    }

    private fun buildDefaultedArgList(params: List<DynamoParamDecl>, providedCount: Int): String? {
        val parts = ArrayList<String>(params.size)
        for (i in params.indices) {
            if (i < providedCount) {
                parts.add(JavaIdentifierSanitizer.sanitizeIdentifier(params[i].name.ifEmpty { "p$i" }))
            } else {
                val lit = formatParamDefaultLiteral(params[i]) ?: return null
                parts.add(lit)
            }
        }
        return parts.joinToString(", ")
    }

    private fun formatParamDefaultLiteral(param: DynamoParamDecl): String? {
        if (!param.hasDefaultValue) return null
        val v = param.defaultValue
        return when (param.type) {
            DynamoType.Bool -> ((v as? Boolean) ?: false).toString()
            DynamoType.I8 -> "(byte) ${((v as? Number)?.toInt() ?: 0)}"
            DynamoType.U8 -> "(${((v as? Number)?.toInt() ?: 0) and 0xFF})"
            DynamoType.I16 -> "(short) ${((v as? Number)?.toInt() ?: 0)}"
            DynamoType.I32 -> ((v as? Number)?.toInt() ?: 0).toString()
            DynamoType.I64 -> "${(v as? Number)?.toLong() ?: 0L}L"
            DynamoType.F32 -> "${(v as? Number)?.toFloat() ?: 0.0f}f"
            DynamoType.F64 -> formatDoubleLiteral((v as? Number)?.toDouble() ?: 0.0)
            DynamoType.Str -> if (v == null) "\"\"" else "\"${JavaIdentifierSanitizer.escapeStringLiteral(v.toString())}\""
            is DynamoType.Nullable -> if (v == null) "null" else formatAnyJavaLiteral(v)
            DynamoType.Dynamic -> formatAnyJavaLiteral(v)
            else -> null
        }
    }

    private fun formatAnyJavaLiteral(v: Any?): String = when (DynamoPlatformNumbers.numericKindOrNull(v)) {
        DynamoNumericKind.BYTE, DynamoNumericKind.SHORT, DynamoNumericKind.INT -> (v as Number).toInt().toString()
        DynamoNumericKind.LONG -> "${v as Long}L"
        DynamoNumericKind.FLOAT -> "${(v as Number).toFloat()}f"
        DynamoNumericKind.DOUBLE -> formatDoubleLiteral((v as Number).toDouble())
        null -> when (v) {
            null -> "null"
            is Boolean -> v.toString()
            is String -> "\"${JavaIdentifierSanitizer.escapeStringLiteral(v)}\""
            else -> "null"
        }
    }

    private fun formatDoubleLiteral(value: Double): String = when {
        value.isNaN() -> "Double.NaN"
        value == Double.POSITIVE_INFINITY -> "Double.POSITIVE_INFINITY"
        value == Double.NEGATIVE_INFINITY -> "Double.NEGATIVE_INFINITY"
        else -> DynamoPlatformNumbers.formatF64Canonical(value)
    }

    private fun eraseType(rawType: String): String {
        val sb = StringBuilder(rawType.length)
        var depth = 0
        for (ch in rawType) {
            when (ch) {
                '<' -> depth++
                '>' -> if (depth > 0) depth--
                else -> if (depth == 0) sb.append(ch)
            }
        }
        return sb.toString().replace(" ", "")
    }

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
            return JavaIdentifierSanitizer.sanitizeQualifiedTypeName(trimmed)
        }
        val base = JavaIdentifierSanitizer.sanitizeQualifiedTypeName(trimmed.substring(0, lt).trim())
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
                used.add(JavaIdentifierSanitizer.sanitizeTypeName(c.name))
            }
        }
        for (i in module.interfaces) {
            if (i.packageName.isEmpty() || i.packageName == rootPkg) {
                used.add(JavaIdentifierSanitizer.sanitizeTypeName(i.name))
            }
        }
        for (e in module.enums) {
            if (e.packageName.isEmpty() || e.packageName == rootPkg) {
                used.add(JavaIdentifierSanitizer.sanitizeTypeName(e.name))
            }
        }
        for (ns in module.namespaces) {
            used.add(JavaIdentifierSanitizer.sanitizeTypeName(ns.name))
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
        return JavaIdentifierSanitizer.sanitizeTypeName(cleaned)
    }

    private fun qualifiedType(packageName: String, simpleName: String): String {
        val sPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
        return if (sPkg.isEmpty()) simpleName else "$sPkg.$simpleName"
    }

    private fun resolveHooksFactoryExpr(factoryFqn: String?): String {
        val trimmed = factoryFqn?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return "new com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks()"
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
                    if (k.isBlank() || k == "value") argVal else "${JavaIdentifierSanitizer.sanitizeIdentifier(k)} = $argVal"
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
            "Deprecated", "kotlin.Deprecated", "java.lang.Deprecated" -> "java.lang.Deprecated"
            "SuppressWarnings", "java.lang.SuppressWarnings" -> "java.lang.SuppressWarnings"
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
            is String -> "\"${JavaIdentifierSanitizer.escapeStringLiteral(value)}\""
            else -> "\"${JavaIdentifierSanitizer.escapeStringLiteral(value.toString())}\""
        }
    }

    private fun mapVisibilityPrefix(visibility: DynamoVisibility): String = when (visibility) {
        DynamoVisibility.PUBLIC -> "public "
        DynamoVisibility.PROTECTED -> "protected "
        DynamoVisibility.PRIVATE -> "private "
        DynamoVisibility.INTERNAL -> ""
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
        DynamoType.I8 -> "(byte) ${(v as? Number)?.toInt() ?: 0}"
        DynamoType.U8 -> "(${((v as? Number)?.toInt() ?: 0) and 0xFF})"
        DynamoType.I16 -> "(short) ${(v as? Number)?.toInt() ?: 0}"
        DynamoType.I32 -> ((v as? Number)?.toInt() ?: 0).toString()
        DynamoType.I64 -> "${(v as? Number)?.toLong() ?: 0L}L"
        DynamoType.F32 -> "${(v as? Number)?.toFloat() ?: 0.0f}f"
        DynamoType.F64 -> formatDoubleLiteral((v as? Number)?.toDouble() ?: 0.0)
        DynamoType.Str -> "\"${JavaIdentifierSanitizer.escapeStringLiteral(v?.toString() ?: "")}\""
        else -> "null"
    }

    private fun fileKey(packageName: String, simpleTypeName: String): String {
        val sPkg = JavaIdentifierSanitizer.sanitizePackageName(packageName)
        return if (sPkg.isEmpty()) "$simpleTypeName.java" else "${sPkg.replace('.', '/')}/$simpleTypeName.java"
    }
}
