package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Compiled WebAssembly binary artifact and host binding metadata produced by [WasmIrCompiler].
 * Portable across all KMP targets so `.wasm` emission can be inspected and tested on JVM/Native
 * as well as instantiated on JS and WasmJS runtimes.
 */
class WasmModuleArtifact(
    val module: DynamoModule,
    val wasmBytes: ByteArray,
    val functions: List<CompiledFunctionMeta>,
    val stringPool: List<String>,
    val symbolPool: List<String>,
    val byteBlobPool: List<ByteArray>,
    val typePool: List<DynamoType>,
    val icDescriptors: List<IcDescriptor>,
    val usesLinearMemory: Boolean,
    val usesExcGlobals: Boolean,
    val requiredImports: List<WasmImportDescriptor>,
    val usesFuelGlobal: Boolean = false,
    val usesCooperativeSyscalls: Boolean = false
) {
    enum class WasmRegKind {
        I32,
        I64,
        F32,
        F64,
        REF;

        fun toValueType(): WasmBinaryWriter.ValueType = when (this) {
            I32, REF -> WasmBinaryWriter.ValueType.I32
            I64 -> WasmBinaryWriter.ValueType.I64
            F32 -> WasmBinaryWriter.ValueType.F32
            F64 -> WasmBinaryWriter.ValueType.F64
        }
    }

    data class CompiledFunctionMeta(
        val id: String,
        val name: String,
        val exportName: String,
        val funcIndex: Int,
        val declaration: DynamoFunctionDecl,
        val paramKinds: List<WasmRegKind>,
        val returnKind: WasmRegKind?,
        val usesExceptionState: Boolean,
        val usesLinearMemory: Boolean,
        val usesThis: Boolean,
        val usesCaptures: Boolean,
        val hasSuspendedSyscalls: Boolean = false
    )

    data class IcDescriptor(
        val functionId: String,
        val slotName: String
    )

    data class WasmImportDescriptor(
        val module: String,
        val name: String,
        val funcType: WasmBinaryWriter.FuncType?,
        val isMemory: Boolean = false
    )

    private val functionsByIdMap: Map<String, CompiledFunctionMeta> = buildMap {
        for (fn in functions) {
            put(fn.id, fn)
        }
    }

    private val functionsByNameMap: Map<String, CompiledFunctionMeta> = buildMap {
        for (fn in functions) {
            if (fn.name !in this) {
                put(fn.name, fn)
            }
        }
    }

    fun findFunction(idOrName: String): CompiledFunctionMeta? =
        functionsByIdMap[idOrName] ?: functionsByNameMap[idOrName]
}
