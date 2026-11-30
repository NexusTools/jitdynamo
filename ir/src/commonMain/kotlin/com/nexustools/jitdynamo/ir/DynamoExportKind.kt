package com.nexustools.jitdynamo.ir

/**
 * Classification of an exported declaration emitted from a [DynamoModule] or [DynamoNamespaceDecl].
 */
enum class DynamoExportKind {
    CLASS,
    INTERFACE,
    ENUM,
    FUNCTION,
    CONSTANT,
    NAMESPACE,
    VALUE
}
