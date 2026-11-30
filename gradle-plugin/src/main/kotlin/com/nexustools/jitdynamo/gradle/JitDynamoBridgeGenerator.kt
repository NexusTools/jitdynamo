package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.aot.kotlin.KotlinIdentifierSanitizer
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode

/**
 * Generates zero-dependency GenericUI-compatible `Pair<String, Any>` companion bridge objects
 * (`<Stem>Bridge.kt`) exposing module constants, namespaces, module singletons, and runtimes
 * with `@JvmStatic` helpers.
 */
class JitDynamoBridgeGenerator {
    fun bridgeRelativePath(module: DynamoModule, occupiedNames: Set<String> = emptySet()): String {
        val stem = deriveStem(module.name)
        val bridgeName = disambiguateName("${stem}Bridge", occupiedNames)
        val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(module.packageName).replace("`", "")
        return if (sPkg.isEmpty()) "$bridgeName.kt" else "${sPkg.replace('.', '/')}/$bridgeName.kt"
    }

    fun generateBridge(
        module: DynamoModule,
        mode: DynamoWrapperMode,
        emittedKotlinFiles: Map<String, String>
    ): Pair<String, String>? {
        val pkg = module.packageName
        val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(pkg)
        val stem = deriveStem(module.name)
        val occupied = collectOccupiedNames(module)
        val bridgeName = disambiguateName("${stem}Bridge", occupied)
        val relPath = bridgeRelativePath(module, occupied)
        if (emittedKotlinFiles.containsKey(relPath)) {
            return null
        }

        val moduleObjectName = resolveEmittedTypeName(pkg, "${stem}Module", emittedKotlinFiles)
        val runtimeClassName = if (mode == DynamoWrapperMode.COMPILED_BACKED) {
            resolveEmittedTypeName(pkg, "${stem}Runtime", emittedKotlinFiles)
        } else {
            null
        }
        val exportedNamespaces = module.namespaces.filter { ns ->
            val nsType = KotlinIdentifierSanitizer.sanitizeTypeName(ns.name)
            fileKey(pkg, nsType) in emittedKotlinFiles
        }

        val sb = StringBuilder()
        if (sPkg.isNotEmpty()) {
            sb.append("package ").append(sPkg).append("\n\n")
        }
        sb.append("/**\n")
        sb.append(" * GenericUI-compatible `Pair<String, Any>` companion bridge for module `")
            .append(module.name).append("`.\n")
        sb.append(" */\n")
        sb.append("object ").append(bridgeName).append(" {\n")
        sb.append("    const val MODULE_NAME: String = \"")
            .append(KotlinIdentifierSanitizer.escapeStringLiteral(module.name.ifBlank { stem })).append("\"\n\n")

        sb.append("    @kotlin.jvm.JvmStatic\n")
        sb.append("    fun bridgeKey(): String = MODULE_NAME\n\n")

        if (runtimeClassName != null) {
            sb.append("    @kotlin.jvm.JvmStatic\n")
            sb.append("    fun toPair(): Pair<String, Any> = MODULE_NAME to moduleMap()\n\n")
            sb.append("    @kotlin.jvm.JvmStatic\n")
            sb.append("    fun toPair(runtime: ").append(runtimeClassName).append("): Pair<String, Any> =\n")
            sb.append("        MODULE_NAME to buildMap<String, Any> {\n")
            sb.append("            putAll(moduleMap())\n")
            sb.append("            put(\"runtime\", runtime)\n")
            sb.append("            put(\"controller\", runtime.controller)\n")
            sb.append("        }\n\n")
            sb.append("    @kotlin.jvm.JvmStatic\n")
            sb.append("    fun toPair(controller: com.nexustools.jitdynamo.wrapper.DynamoClassController): Pair<String, Any> =\n")
            sb.append("        toPair(").append(runtimeClassName).append("(controller))\n\n")
        } else {
            sb.append("    @kotlin.jvm.JvmStatic\n")
            sb.append("    fun toPair(): Pair<String, Any> = MODULE_NAME to moduleMap()\n\n")
        }

        sb.append("    @kotlin.jvm.JvmStatic\n")
        sb.append("    fun moduleMap(): Map<String, Any> = buildMap {\n")
        if (runtimeClassName != null) {
            sb.append("        put(\"runtime\", ").append(runtimeClassName).append(".shared)\n")
            sb.append("        put(\"controller\", ").append(runtimeClassName).append(".defaultController())\n")
        }
        if (moduleObjectName != null) {
            sb.append("        put(\"module\", ").append(moduleObjectName).append(")\n")
        }
        for (ns in exportedNamespaces) {
            val nsIdent = KotlinIdentifierSanitizer.sanitizeTypeName(ns.name)
            sb.append("        put(\"namespace:").append(KotlinIdentifierSanitizer.escapeStringLiteral(ns.name))
                .append("\", ").append(nsIdent).append(")\n")
        }
        for ((k, v) in module.constants) {
            if (v == null) continue
            val lit = formatLiteral(v) ?: continue
            sb.append("        put(\"").append(KotlinIdentifierSanitizer.escapeStringLiteral(k))
                .append("\", ").append(lit).append(")\n")
        }
        if (runtimeClassName == null && moduleObjectName == null && exportedNamespaces.isEmpty()) {
            sb.append("        put(\"name\", MODULE_NAME)\n")
        }
        sb.append("    }\n\n")

        sb.append("    @kotlin.jvm.JvmStatic\n")
        sb.append("    fun toPairs(): List<Pair<String, Any>> = buildList {\n")
        sb.append("        add(toPair())\n")
        sb.append("        for ((k, v) in moduleMap()) {\n")
        sb.append("            add(k to v)\n")
        sb.append("        }\n")
        sb.append("    }\n")

        if (module.functions.isNotEmpty() && runtimeClassName != null) {
            sb.append("\n    @kotlin.jvm.JvmStatic\n")
            sb.append("    fun functionPairs(): List<Pair<String, Any>> = listOf(\n")
            val exposedFns = module.functions.filter { it.isExported && it.visibility != DynamoVisibility.PRIVATE }
            exposedFns.forEachIndexed { idx, fn ->
                val comma = if (idx == exposedFns.lastIndex) "" else ","
                val fnName = KotlinIdentifierSanitizer.escapeStringLiteral(fn.name)
                val fnId = KotlinIdentifierSanitizer.escapeStringLiteral(fn.id)
                sb.append("        \"").append(fnName).append("\" to { args: Array<Any?> -> ")
                    .append(runtimeClassName).append(".defaultController().invokeFunction(\"")
                    .append(fnId).append("\", args, null) }").append(comma).append("\n")
            }
            sb.append("    )\n")
        }

        sb.append("}\n")
        return relPath to sb.toString()
    }

    private fun resolveEmittedTypeName(
        packageName: String,
        preferred: String,
        emittedKotlinFiles: Map<String, String>
    ): String? {
        if (fileKey(packageName, preferred) in emittedKotlinFiles) return preferred
        val alt = "${preferred}Facade"
        if (fileKey(packageName, alt) in emittedKotlinFiles) return alt
        return null
    }

    private fun collectOccupiedNames(module: DynamoModule): Set<String> {
        val used = LinkedHashSet<String>()
        val rootPkg = module.packageName
        module.classes.filter { it.packageName.isEmpty() || it.packageName == rootPkg }
            .forEach { used.add(KotlinIdentifierSanitizer.sanitizeTypeName(it.name)) }
        module.interfaces.filter { it.packageName.isEmpty() || it.packageName == rootPkg }
            .forEach { used.add(KotlinIdentifierSanitizer.sanitizeTypeName(it.name)) }
        module.enums.filter { it.packageName.isEmpty() || it.packageName == rootPkg }
            .forEach { used.add(KotlinIdentifierSanitizer.sanitizeTypeName(it.name)) }
        module.namespaces.forEach { used.add(KotlinIdentifierSanitizer.sanitizeTypeName(it.name)) }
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

    private fun formatLiteral(value: Any?): String? = when (value) {
        is Boolean -> value.toString()
        is Int, is Byte, is Short -> (value as Number).toInt().toString()
        is Long -> "${value}L"
        is Float -> "${value}f"
        is Double -> value.toString()
        is String -> "\"${KotlinIdentifierSanitizer.escapeStringLiteral(value)}\""
        else -> null
    }

    private fun fileKey(packageName: String, simpleTypeName: String): String {
        val sPkg = KotlinIdentifierSanitizer.sanitizePackageName(packageName).replace("`", "")
        return if (sPkg.isEmpty()) "$simpleTypeName.kt" else "${sPkg.replace('.', '/')}/$simpleTypeName.kt"
    }
}
