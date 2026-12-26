package com.nexustools.jitdynamo.ir

/**
 * Top-level language-agnostic compilation unit produced by JS, TS, PHP, or custom frontends.
 */
data class DynamoModule(
    val name: String,
    val packageName: String = "",
    val sourceFile: String = "<unknown>",
    val classes: List<DynamoClassDecl> = emptyList(),
    val interfaces: List<DynamoInterfaceDecl> = emptyList(),
    val enums: List<DynamoEnumDecl> = emptyList(),
    val functions: List<DynamoFunctionDecl> = emptyList(),
    val topLevelInit: DynamoFunctionDecl? = null,
    val constants: Map<String, Any?> = emptyMap(),
    val exports: List<String> = emptyList(),
    val metadata: Map<String, String> = emptyMap(),
    val namespaces: List<DynamoNamespaceDecl> = emptyList(),
    val exportDecls: List<DynamoExportDecl> = emptyList(),
    val reExports: List<DynamoReExportDecl> = emptyList(),
    val sourceLanguage: String? = null,
    val moduleFormat: String? = null,
    val reflectionMetadata: DynamoReflectionMetadata? = null,
    val defaultHooksFactoryFqn: String? = null,
    val compiledRegexPool: List<DynamoRegexDescriptor> = emptyList(),
    val formatTemplatePool: List<DynamoFormatTemplateDescriptor> = emptyList(),
    val byteBlobs: List<ByteArray> = emptyList(),
    val precompiledArtifactPool: List<DynamoPrecompiledArtifactDescriptor> = emptyList(),
    val functionTables: List<DynamoFunctionTableDecl> = emptyList()
) {
    fun allFunctions(): List<DynamoFunctionDecl> = buildList {
        topLevelInit?.collectWithNested(this)
        for (fn in functions) fn.collectWithNested(this)
        for (cls in classes) addAll(cls.allFunctions())
        for (en in enums) addAll(en.allFunctions())
        for (ns in namespaces) addAll(ns.allFunctions())
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DynamoModule) return false
        if (name != other.name ||
            packageName != other.packageName ||
            sourceFile != other.sourceFile ||
            classes != other.classes ||
            interfaces != other.interfaces ||
            enums != other.enums ||
            functions != other.functions ||
            topLevelInit != other.topLevelInit ||
            constants != other.constants ||
            exports != other.exports ||
            metadata != other.metadata ||
            namespaces != other.namespaces ||
            exportDecls != other.exportDecls ||
            reExports != other.reExports ||
            sourceLanguage != other.sourceLanguage ||
            moduleFormat != other.moduleFormat ||
            reflectionMetadata != other.reflectionMetadata ||
            defaultHooksFactoryFqn != other.defaultHooksFactoryFqn ||
            compiledRegexPool != other.compiledRegexPool ||
            formatTemplatePool != other.formatTemplatePool ||
            byteBlobs.size != other.byteBlobs.size ||
            precompiledArtifactPool != other.precompiledArtifactPool ||
            functionTables != other.functionTables
        ) {
            return false
        }
        for (i in byteBlobs.indices) {
            if (!byteBlobs[i].contentEquals(other.byteBlobs[i])) return false
        }
        return true
    }

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + packageName.hashCode()
        result = 31 * result + sourceFile.hashCode()
        result = 31 * result + classes.hashCode()
        result = 31 * result + interfaces.hashCode()
        result = 31 * result + enums.hashCode()
        result = 31 * result + functions.hashCode()
        result = 31 * result + (topLevelInit?.hashCode() ?: 0)
        result = 31 * result + constants.hashCode()
        result = 31 * result + exports.hashCode()
        result = 31 * result + metadata.hashCode()
        result = 31 * result + namespaces.hashCode()
        result = 31 * result + exportDecls.hashCode()
        result = 31 * result + reExports.hashCode()
        result = 31 * result + (sourceLanguage?.hashCode() ?: 0)
        result = 31 * result + (moduleFormat?.hashCode() ?: 0)
        result = 31 * result + (reflectionMetadata?.hashCode() ?: 0)
        result = 31 * result + (defaultHooksFactoryFqn?.hashCode() ?: 0)
        result = 31 * result + compiledRegexPool.hashCode()
        result = 31 * result + formatTemplatePool.hashCode()
        var blobHash = 1
        for (blob in byteBlobs) {
            blobHash = 31 * blobHash + blob.contentHashCode()
        }
        result = 31 * result + blobHash
        result = 31 * result + precompiledArtifactPool.hashCode()
        result = 31 * result + functionTables.hashCode()
        return result
    }
}
