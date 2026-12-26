package com.nexustools.jitdynamo.native

/**
 * Shared binary frame layout offsets and native trampoline dispatch table indices
 * contracted between [NativeIrCompiler], [NativeExecutionContext], and [NativeRuntimeTrampoline].
 */
object NativeFrameLayout {
    // 64-bit slot indices in the pinned native execution frame (framePtr passed in R12 / X19).
    const val SLOT_CONTEXT_REF = 0
    const val SLOT_CALL_TABLE = 1
    const val SLOT_EXC_FLAG = 2
    const val SLOT_CATCH_BLOCK = 3
    const val SLOT_CUR_BLOCK = 4
    const val SLOT_RECEIVER_HANDLE = 5
    const val SLOT_RETURN_KIND = 6
    const val SLOT_RESERVED = 7
    const val SLOT_DIRECT_CALL_TABLE = 8
    const val SLOT_FN_META = 9
    const val SLOT_STATS_PTR = 10
    const val SLOT_CUR_PC = 11
    const val SLOT_HANDLE_WATERMARK = 12
    const val SLOT_HANDLE_LIMIT = 13
    const val SLOT_HANDLE_COUNT_PTR = 14
    const val SLOT_CALL_DEPTH = 15
    const val SLOT_ARENA_BASE_PTR = 16
    const val SLOT_ARENA_BYTE_LEN = 17
    const val SLOT_ARENA_HANDLE = 18
    const val SLOT_TEMP_0 = 19
    const val SLOT_LOOP_FUEL = 20

    const val HEADER_SLOT_COUNT = 21
    const val FRAME_HEADER_BYTES = HEADER_SLOT_COUNT * 8
    const val MAX_NATIVE_CALL_DEPTH = 512

    // Return value kind markers written to SLOT_RETURN_KIND before epilogue return.
    const val RETURN_VOID = 0L
    const val RETURN_BOOL = 1L
    const val RETURN_I32 = 2L
    const val RETURN_I64 = 3L
    const val RETURN_F64 = 4L
    const val RETURN_OBJ_HANDLE = 5L
    const val RETURN_I8 = 6L
    const val RETURN_U8 = 7L
    const val RETURN_I16 = 8L
    const val RETURN_F32 = 9L

    // Trampoline index-op kinds.
    const val INDEX_OP_GET = 0
    const val INDEX_OP_SET = 1
    const val INDEX_OP_DELETE = 2

    // Trampoline field-op kinds.
    const val FIELD_OP_GET = 0
    const val FIELD_OP_SET = 1
    const val FIELD_OP_DELETE = 2

    // Trampoline closure/cell kinds.
    const val CLOSURE_OP_MAKE = 0
    const val CELL_OP_ALLOC = 1
    const val CELL_OP_LOAD = 2
    const val CELL_OP_STORE = 3

    // Trampoline env-op kinds.
    const val ENV_OP_LOAD = 0
    const val ENV_OP_STORE = 1
    const val ENV_OP_DEFINE = 2

    // Trampoline box/unbox primitive kinds (typePool indices are encoded as TYPE_POOL_BASE + index).
    const val BOX_KIND_NONE = -1
    const val BOX_KIND_BOOL = 0
    const val BOX_KIND_I32 = 1
    const val BOX_KIND_I64 = 2
    const val BOX_KIND_F64 = 3
    const val BOX_KIND_I8 = 4
    const val BOX_KIND_U8 = 5
    const val BOX_KIND_I16 = 6
    const val BOX_KIND_F32 = 7
    const val BOX_KIND_TYPE_POOL_BASE = 100

    // Direct-call table entry layout: 2 x 8-byte slots per in-module function (fnPtr, metaPtr).
    const val DIRECT_CALL_ENTRY_STRIDE_SLOTS = 2
    const val DIRECT_CALL_ENTRY_STRIDE_BYTES = DIRECT_CALL_ENTRY_STRIDE_SLOTS * 8

    // Indices into DynamoNativeCallTable (each entry is an 8-byte C function pointer).
    const val FN_DYN_BINARY = 0
    const val FN_DYN_COMPARE = 1
    const val FN_DYN_UNARY = 2
    const val FN_GET_PROP_IC = 3
    const val FN_SET_PROP_IC = 4
    const val FN_CALL_DIRECT = 5
    const val FN_CALL_METHOD_IC = 6
    const val FN_CALL_DYNAMIC = 7
    const val FN_CONSTRUCT = 8
    const val FN_NEW_INSTANCE = 9
    const val FN_INDEX_OP = 10
    const val FN_STATIC_OP = 11
    const val FN_CLOSURE_OR_CELL = 12
    const val FN_ENV_OP = 13
    const val FN_CONST_STR = 14
    const val FN_CONST_NULL = 15
    const val FN_THROW = 16
    const val FN_READ_CATCH = 17
    const val FN_BOX = 18
    const val FN_UNBOX = 19
    const val FN_IS_TRUTHY = 20
    const val FN_INSTANCE_OF = 21
    const val FN_CAST = 22
    const val FN_NEW_OBJECT = 23
    const val FN_NEW_ARRAY = 24
    const val FN_FIELD_OP = 25
    const val FN_CALL_VIRTUAL = 26
    const val FN_AWAIT = 27
    const val FN_REM_F64 = 28
    const val FN_THROW_DIV_ZERO = 29
    const val FN_CONST_BYTES = 30
    const val FN_LOAD_PRECOMPILED_REGEX = 31
    const val FN_LOAD_FORMAT_TEMPLATE = 32
    const val FN_LOAD_PRECOMPILED_OBJECT = 33
    const val FN_STR_CONCAT_N = 34
    const val FN_GUARD_TYPE = 35
    const val FN_RESET_BACKEDGE_HANDLES = 36
    const val FN_FINALLY_BRANCH = 37
    const val FN_FINALLY_RETURN = 38
    const val FN_UNWIND_FRAME = 39
    const val FN_BOX_RAW = 40
    const val FN_UNBOX_RAW = 41
    const val FN_CLEANUP_DIRECT_RETURN = 42
    const val FN_THROW_STACK_OVERFLOW = 43

    // Direct C-ABI libm entries (take Double in XMM0/D0..XMM2/D2, return Double in XMM0/D0).
    const val FN_LIBM_EXP = 44
    const val FN_LIBM_EXPM1 = 45
    const val FN_LIBM_LOG = 46
    const val FN_LIBM_LOG1P = 47
    const val FN_LIBM_POW = 48
    const val FN_LIBM_SIN = 49
    const val FN_LIBM_COS = 50
    const val FN_LIBM_TANH = 51
    const val FN_LIBM_SINH = 52
    const val FN_LIBM_COSH = 53
    const val FN_LIBM_ATAN2 = 54
    const val FN_LIBM_ERF = 55
    const val FN_LIBM_HYPOT = 56
    const val FN_LIBM_FMA = 57
    const val FN_LIBM_FMOD = 58

    // Linear arena / typed buffer memory trampolines (slow path & bulk copy/fill).
    const val FN_MEM_LOAD = 59
    const val FN_MEM_STORE = 60
    const val FN_MEM_COPY = 61
    const val FN_MEM_FILL = 62
    const val FN_MEM_LEN = 63
    const val FN_THROW_MEM_OOB = 64

    // Host capability syscall & loop-fuel trampolines.
    const val FN_HOST_SYSCALL = 65
    const val FN_HOST_SYSCALL_ARENA = 66
    const val FN_LOOP_FUEL_EXHAUSTED = 67
    const val FN_MEM_GROW = 68
    const val FN_CALL_INDIRECT_TABLE = 69

    const val CALL_TABLE_ENTRY_COUNT = 70

    // Memory element kinds for FN_MEM_LOAD / FN_MEM_STORE.
    const val MEM_KIND_F64 = 0
    const val MEM_KIND_I32 = 1
    const val MEM_KIND_I64 = 2
    const val MEM_KIND_U8 = 3
    const val MEM_KIND_I8 = 4
    const val MEM_KIND_I16 = 5
    const val MEM_KIND_U16 = 6
    const val MEM_KIND_F32 = 7

    fun registerSlotOffsetBytes(frameSlot: Int): Int = FRAME_HEADER_BYTES + frameSlot * 8

    fun argStagingSlotOffsetBytes(frameRegSlotCount: Int, argIndex: Int): Int =
        FRAME_HEADER_BYTES + (frameRegSlotCount + argIndex) * 8
}
