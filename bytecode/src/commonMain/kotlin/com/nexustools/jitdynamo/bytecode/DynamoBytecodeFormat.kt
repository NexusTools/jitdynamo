package com.nexustools.jitdynamo.bytecode

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoExportKind
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoVisibility

internal object DynamoBytecodeFormat {
    const val MAGIC_0: Int = 0x44 // 'D'
    const val MAGIC_1: Int = 0x59 // 'Y'
    const val MAGIC_2: Int = 0x4E // 'N'
    const val MAGIC_3: Int = 0x42 // 'B'

    const val VERSION_MAJOR: Int = 1
    const val VERSION_MINOR: Int = 0

    const val FLAG_HAS_DEBUG_INFO: Int = 1 shl 0
    const val FLAG_SINGLE_FUNCTION: Int = 1 shl 1

    const val SECTION_STRINGS: Int = 0x01
    const val SECTION_SYMBOLS: Int = 0x02
    const val SECTION_TYPES: Int = 0x03
    const val SECTION_BYTE_BLOBS: Int = 0x04
    const val SECTION_REGEXES: Int = 0x05
    const val SECTION_FORMAT_TEMPLATES: Int = 0x06
    const val SECTION_PRECOMPILED_ARTIFACTS: Int = 0x07
    const val SECTION_MODULE_HEADER: Int = 0x08
    const val SECTION_DECLARATIONS: Int = 0x09
    const val SECTION_FUNCTIONS: Int = 0x0A
    const val SECTION_DEBUG_INFO: Int = 0x0B

    const val TYPE_VOID: Int = 0
    const val TYPE_BOOL: Int = 1
    const val TYPE_I8: Int = 2
    const val TYPE_U8: Int = 3
    const val TYPE_I16: Int = 4
    const val TYPE_I32: Int = 5
    const val TYPE_I64: Int = 6
    const val TYPE_F32: Int = 7
    const val TYPE_F64: Int = 8
    const val TYPE_STR: Int = 9
    const val TYPE_DYNAMIC: Int = 10
    const val TYPE_REF: Int = 11
    const val TYPE_GENERIC_REF: Int = 12
    const val TYPE_UNION: Int = 13
    const val TYPE_ARRAY_OF: Int = 14
    const val TYPE_MAP_OF: Int = 15
    const val TYPE_TUPLE: Int = 16
    const val TYPE_NULLABLE: Int = 17
    const val TYPE_BY_REF: Int = 18
    const val TYPE_TYPE_VAR: Int = 19
    const val TYPE_FUNCTION_TYPE: Int = 20

    const val ANY_NULL: Int = 0
    const val ANY_BOOLEAN: Int = 1
    const val ANY_BYTE: Int = 2
    const val ANY_SHORT: Int = 3
    const val ANY_INT: Int = 4
    const val ANY_LONG: Int = 5
    const val ANY_FLOAT: Int = 6
    const val ANY_DOUBLE: Int = 7
    const val ANY_STRING: Int = 8
    const val ANY_BYTES: Int = 9
    const val ANY_ANNOTATION: Int = 10
    const val ANY_LIST: Int = 11
    const val ANY_MAP: Int = 12
    const val ANY_CHAR: Int = 13
    const val ANY_UNIT: Int = 14
    const val ANY_FALLBACK_STRING: Int = 15

    fun predicateToWire(p: DynamoCmpPredicate): Int = when (p) {
        DynamoCmpPredicate.EQ -> 0
        DynamoCmpPredicate.NE -> 1
        DynamoCmpPredicate.LT -> 2
        DynamoCmpPredicate.LE -> 3
        DynamoCmpPredicate.GT -> 4
        DynamoCmpPredicate.GE -> 5
    }

    fun predicateFromWire(code: Int): DynamoCmpPredicate = when (code) {
        0 -> DynamoCmpPredicate.EQ
        1 -> DynamoCmpPredicate.NE
        2 -> DynamoCmpPredicate.LT
        3 -> DynamoCmpPredicate.LE
        4 -> DynamoCmpPredicate.GT
        5 -> DynamoCmpPredicate.GE
        else -> throw DynamoBytecodeException("Invalid DynamoCmpPredicate wire code: $code")
    }

    fun visibilityToWire(v: DynamoVisibility): Int = when (v) {
        DynamoVisibility.PUBLIC -> 0
        DynamoVisibility.PROTECTED -> 1
        DynamoVisibility.PRIVATE -> 2
        DynamoVisibility.INTERNAL -> 3
    }

    fun visibilityFromWire(code: Int): DynamoVisibility = when (code) {
        0 -> DynamoVisibility.PUBLIC
        1 -> DynamoVisibility.PROTECTED
        2 -> DynamoVisibility.PRIVATE
        3 -> DynamoVisibility.INTERNAL
        else -> throw DynamoBytecodeException("Invalid DynamoVisibility wire code: $code")
    }

    fun modifierMaskToWire(modifiers: Set<DynamoModifier>): Int {
        var mask = 0
        for (mod in modifiers) {
            mask = mask or when (mod) {
                DynamoModifier.ABSTRACT -> 1 shl 0
                DynamoModifier.FINAL -> 1 shl 1
                DynamoModifier.STATIC -> 1 shl 2
                DynamoModifier.READONLY -> 1 shl 3
                DynamoModifier.OPEN -> 1 shl 4
                DynamoModifier.OVERRIDE -> 1 shl 5
                DynamoModifier.INTERFACE -> 1 shl 6
                DynamoModifier.ENUM -> 1 shl 7
                DynamoModifier.SEALED -> 1 shl 8
                DynamoModifier.ASYNC -> 1 shl 9
                DynamoModifier.GENERATOR -> 1 shl 10
                DynamoModifier.EXTERN -> 1 shl 11
            }
        }
        return mask
    }

    fun modifierMaskFromWire(mask: Int): Set<DynamoModifier> {
        if ((mask and 0xFFFFF000.toInt()) != 0) {
            throw DynamoBytecodeException("Invalid DynamoModifier wire mask: 0x${mask.toString(16)}")
        }
        if (mask == 0) return emptySet()
        val out = LinkedHashSet<DynamoModifier>()
        if ((mask and (1 shl 0)) != 0) out.add(DynamoModifier.ABSTRACT)
        if ((mask and (1 shl 1)) != 0) out.add(DynamoModifier.FINAL)
        if ((mask and (1 shl 2)) != 0) out.add(DynamoModifier.STATIC)
        if ((mask and (1 shl 3)) != 0) out.add(DynamoModifier.READONLY)
        if ((mask and (1 shl 4)) != 0) out.add(DynamoModifier.OPEN)
        if ((mask and (1 shl 5)) != 0) out.add(DynamoModifier.OVERRIDE)
        if ((mask and (1 shl 6)) != 0) out.add(DynamoModifier.INTERFACE)
        if ((mask and (1 shl 7)) != 0) out.add(DynamoModifier.ENUM)
        if ((mask and (1 shl 8)) != 0) out.add(DynamoModifier.SEALED)
        if ((mask and (1 shl 9)) != 0) out.add(DynamoModifier.ASYNC)
        if ((mask and (1 shl 10)) != 0) out.add(DynamoModifier.GENERATOR)
        if ((mask and (1 shl 11)) != 0) out.add(DynamoModifier.EXTERN)
        return out
    }

    fun exportKindToWire(kind: DynamoExportKind): Int = when (kind) {
        DynamoExportKind.CLASS -> 0
        DynamoExportKind.INTERFACE -> 1
        DynamoExportKind.ENUM -> 2
        DynamoExportKind.FUNCTION -> 3
        DynamoExportKind.CONSTANT -> 4
        DynamoExportKind.NAMESPACE -> 5
        DynamoExportKind.VALUE -> 6
    }

    fun exportKindFromWire(code: Int): DynamoExportKind = when (code) {
        0 -> DynamoExportKind.CLASS
        1 -> DynamoExportKind.INTERFACE
        2 -> DynamoExportKind.ENUM
        3 -> DynamoExportKind.FUNCTION
        4 -> DynamoExportKind.CONSTANT
        5 -> DynamoExportKind.NAMESPACE
        6 -> DynamoExportKind.VALUE
        else -> throw DynamoBytecodeException("Invalid DynamoExportKind wire code: $code")
    }

    fun regexDialectToWire(dialect: DynamoRegexDialect): Int = when (dialect) {
        DynamoRegexDialect.ECMASCRIPT -> 0
        DynamoRegexDialect.PCRE -> 1
    }

    fun regexDialectFromWire(code: Int): DynamoRegexDialect = when (code) {
        0 -> DynamoRegexDialect.ECMASCRIPT
        1 -> DynamoRegexDialect.PCRE
        else -> throw DynamoBytecodeException("Invalid DynamoRegexDialect wire code: $code")
    }

    fun formatTemplateKindToWire(kind: DynamoFormatTemplateKind): Int = when (kind) {
        DynamoFormatTemplateKind.SPRINTF -> 0
        DynamoFormatTemplateKind.PACK -> 1
        DynamoFormatTemplateKind.DATE -> 2
    }

    fun formatTemplateKindFromWire(code: Int): DynamoFormatTemplateKind = when (code) {
        0 -> DynamoFormatTemplateKind.SPRINTF
        1 -> DynamoFormatTemplateKind.PACK
        2 -> DynamoFormatTemplateKind.DATE
        else -> throw DynamoBytecodeException("Invalid DynamoFormatTemplateKind wire code: $code")
    }

    fun effectsToWire(e: DynamoFunctionEffects): Int {
        var mask = 0
        if (e.isPure) mask = mask or (1 shl 0)
        if (e.isReadOnly) mask = mask or (1 shl 1)
        if (e.isNoThrow) mask = mask or (1 shl 2)
        if (e.isNoAlloc) mask = mask or (1 shl 3)
        if (e.isLeaf) mask = mask or (1 shl 4)
        if (e.isTailRecursive) mask = mask or (1 shl 5)
        if (e.isInlineCandidate) mask = mask or (1 shl 6)
        if (e.isNeverInline) mask = mask or (1 shl 7)
        if (e.mayMutateGlobals) mask = mask or (1 shl 8)
        if (e.mayEscapeArgs) mask = mask or (1 shl 9)
        return mask
    }

    fun effectsFromWire(mask: Int): DynamoFunctionEffects {
        if ((mask and 0xFFFFFC00.toInt()) != 0) {
            throw DynamoBytecodeException("Invalid DynamoFunctionEffects wire mask: 0x${mask.toString(16)}")
        }
        return DynamoFunctionEffects(
            isPure = (mask and (1 shl 0)) != 0,
            isReadOnly = (mask and (1 shl 1)) != 0,
            isNoThrow = (mask and (1 shl 2)) != 0,
            isNoAlloc = (mask and (1 shl 3)) != 0,
            isLeaf = (mask and (1 shl 4)) != 0,
            isTailRecursive = (mask and (1 shl 5)) != 0,
            isInlineCandidate = (mask and (1 shl 6)) != 0,
            isNeverInline = (mask and (1 shl 7)) != 0,
            mayMutateGlobals = (mask and (1 shl 8)) != 0,
            mayEscapeArgs = (mask and (1 shl 9)) != 0
        )
    }
}
