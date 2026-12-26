#include "dynamo_android_bridge.h"

#include <errno.h>
#include <jni.h>
#include <limits.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

typedef struct {
    JNIEnv* env;
    jobject hook_bridge;
    int64_t* frame_slots;
    int64_t stats_counter;
    int64_t handle_count_cell;
} DynamoJniExecCtx;

static size_t dynamo_query_page_size(void) {
    long page_size = sysconf(_SC_PAGESIZE);
    if (page_size <= 0) {
        return 0;
    }
    return (size_t)page_size;
}

static size_t dynamo_align_to_page(size_t size_bytes, size_t page_size) {
    if (size_bytes == 0 || page_size == 0) {
        return 0;
    }
    size_t rem = size_bytes % page_size;
    if (rem == 0) {
        return size_bytes;
    }
    if (size_bytes > SIZE_MAX - (page_size - rem)) {
        return 0;
    }
    return size_bytes + (page_size - rem);
}

static void dynamo_throw_runtime(JNIEnv* env, const char* class_name, const char* message) {
    jclass exc_cls = (*env)->FindClass(env, class_name);
    if (exc_cls != NULL) {
        (*env)->ThrowNew(env, exc_cls, message);
        (*env)->DeleteLocalRef(env, exc_cls);
    }
}

static void dynamo_mark_native_exception(int64_t* slots) {
    if (slots != NULL) {
        slots[DYNAMO_SLOT_CATCH_BLOCK] = -1;
        slots[DYNAMO_SLOT_EXC_FLAG] = 1;
    }
}

static int64_t dynamo_c_rem_f64(int64_t a_bits, int64_t b_bits) {
    double a = 0.0;
    double b = 0.0;
    double r = 0.0;
    int64_t out = 0;
    memcpy(&a, &a_bits, sizeof(double));
    memcpy(&b, &b_bits, sizeof(double));
    r = fmod(a, b);
    memcpy(&out, &r, sizeof(int64_t));
    return out;
}

static void dynamo_c_throw_div_zero(void* ctx_ptr) {
    dynamo_mark_native_exception((int64_t*)ctx_ptr);
}

static void dynamo_c_throw_stack_overflow(void* ctx_ptr) {
    dynamo_mark_native_exception((int64_t*)ctx_ptr);
}

static void dynamo_c_throw_mem_oob(
    void* ctx_ptr,
    int64_t byte_offset,
    int64_t byte_len,
    int32_t missing_or_closed
) {
    (void)byte_offset;
    (void)byte_len;
    (void)missing_or_closed;
    dynamo_mark_native_exception((int64_t*)ctx_ptr);
}

static int32_t dynamo_resolve_arena_offset(
    const int64_t* slots,
    int32_t idx_reg,
    int64_t imm_long,
    int32_t width,
    uint8_t** out_base,
    size_t* out_offset
) {
    if (slots == NULL) {
        return 0;
    }
    int64_t base_addr = slots[DYNAMO_SLOT_ARENA_BASE_PTR];
    int64_t byte_len = slots[DYNAMO_SLOT_ARENA_BYTE_LEN];
    if (base_addr == 0 || byte_len < 0) {
        return 0;
    }
    int64_t idx_val = (idx_reg >= 0) ? slots[DYNAMO_FRAME_HEADER_SLOTS + idx_reg] : 0;
    int64_t scale = (imm_long >> 32) & 0xFFFFLL;
    if (scale <= 0) {
        scale = 1;
    }
    int64_t disp = (int64_t)(int32_t)(imm_long & 0xFFFFFFFFLL);
    int64_t total_off = idx_val * scale + disp;
    if (total_off < 0 || total_off > byte_len - (int64_t)width) {
        return 0;
    }
    *out_base = (uint8_t*)(uintptr_t)base_addr;
    *out_offset = (size_t)total_off;
    return 1;
}

static int64_t dynamo_c_mem_load(
    void* ctx_ptr,
    int32_t mem_kind,
    int32_t base_reg,
    int32_t idx_reg,
    int64_t imm_long
) {
    int64_t* slots = (int64_t*)ctx_ptr;
    if (base_reg >= 0) {
        dynamo_mark_native_exception(slots);
        return 0;
    }
    int32_t width = (mem_kind == DYNAMO_MEM_KIND_U8) ? 1 : (mem_kind == DYNAMO_MEM_KIND_I32 ? 4 : 8);
    uint8_t* base = NULL;
    size_t offset = 0;
    if (!dynamo_resolve_arena_offset(slots, idx_reg, imm_long, width, &base, &offset)) {
        dynamo_mark_native_exception(slots);
        return 0;
    }
    if (mem_kind == DYNAMO_MEM_KIND_F64 || mem_kind == DYNAMO_MEM_KIND_I64) {
        int64_t v = 0;
        memcpy(&v, base + offset, sizeof(int64_t));
        return v;
    }
    if (mem_kind == DYNAMO_MEM_KIND_I32) {
        int32_t v = 0;
        memcpy(&v, base + offset, sizeof(int32_t));
        return (int64_t)v;
    }
    if (mem_kind == DYNAMO_MEM_KIND_U8) {
        return (int64_t)(uint64_t)base[offset];
    }
    dynamo_mark_native_exception(slots);
    return 0;
}

static void dynamo_c_mem_store(
    void* ctx_ptr,
    int32_t mem_kind,
    int32_t base_reg,
    int32_t idx_reg,
    int32_t val_reg,
    int64_t imm_long
) {
    int64_t* slots = (int64_t*)ctx_ptr;
    if (base_reg >= 0 || val_reg < 0) {
        dynamo_mark_native_exception(slots);
        return;
    }
    int32_t width = (mem_kind == DYNAMO_MEM_KIND_U8) ? 1 : (mem_kind == DYNAMO_MEM_KIND_I32 ? 4 : 8);
    uint8_t* base = NULL;
    size_t offset = 0;
    if (!dynamo_resolve_arena_offset(slots, idx_reg, imm_long, width, &base, &offset)) {
        dynamo_mark_native_exception(slots);
        return;
    }
    int64_t raw_val = slots[DYNAMO_FRAME_HEADER_SLOTS + val_reg];
    if (mem_kind == DYNAMO_MEM_KIND_F64 || mem_kind == DYNAMO_MEM_KIND_I64) {
        memcpy(base + offset, &raw_val, sizeof(int64_t));
        return;
    }
    if (mem_kind == DYNAMO_MEM_KIND_I32) {
        int32_t v = (int32_t)raw_val;
        memcpy(base + offset, &v, sizeof(int32_t));
        return;
    }
    if (mem_kind == DYNAMO_MEM_KIND_U8) {
        base[offset] = (uint8_t)(raw_val & 0xFF);
        return;
    }
    dynamo_mark_native_exception(slots);
}

static void dynamo_c_mem_copy(
    void* ctx_ptr,
    int32_t dst_base_reg,
    int32_t src_base_reg,
    int32_t dst_off_reg,
    int32_t src_off_reg,
    int32_t len_reg
) {
    int64_t* slots = (int64_t*)ctx_ptr;
    if (slots == NULL || dst_base_reg >= 0 || src_base_reg >= 0 || dst_off_reg < 0 || src_off_reg < 0 || len_reg < 0) {
        dynamo_mark_native_exception(slots);
        return;
    }
    int64_t base_addr = slots[DYNAMO_SLOT_ARENA_BASE_PTR];
    int64_t byte_len = slots[DYNAMO_SLOT_ARENA_BYTE_LEN];
    int64_t dst_off = slots[DYNAMO_FRAME_HEADER_SLOTS + dst_off_reg];
    int64_t src_off = slots[DYNAMO_FRAME_HEADER_SLOTS + src_off_reg];
    int64_t len = slots[DYNAMO_FRAME_HEADER_SLOTS + len_reg];
    if (base_addr == 0 || len < 0 || dst_off < 0 || src_off < 0 ||
        dst_off > byte_len - len || src_off > byte_len - len) {
        dynamo_mark_native_exception(slots);
        return;
    }
    if (len > 0 && dst_off != src_off) {
        uint8_t* base = (uint8_t*)(uintptr_t)base_addr;
        memmove(base + (size_t)dst_off, base + (size_t)src_off, (size_t)len);
    }
}

static void dynamo_c_mem_fill(
    void* ctx_ptr,
    int32_t base_reg,
    int32_t off_reg,
    int32_t len_reg,
    int32_t encoded_fill
) {
    int64_t* slots = (int64_t*)ctx_ptr;
    if (slots == NULL || base_reg >= 0 || off_reg < 0 || len_reg < 0) {
        dynamo_mark_native_exception(slots);
        return;
    }
    int64_t base_addr = slots[DYNAMO_SLOT_ARENA_BASE_PTR];
    int64_t byte_len = slots[DYNAMO_SLOT_ARENA_BYTE_LEN];
    int64_t off = slots[DYNAMO_FRAME_HEADER_SLOTS + off_reg];
    int64_t len = slots[DYNAMO_FRAME_HEADER_SLOTS + len_reg];
    if (base_addr == 0 || len < 0 || off < 0 || off > byte_len - len) {
        dynamo_mark_native_exception(slots);
        return;
    }
    int fill_byte = (encoded_fill >= 0)
        ? (int)(slots[DYNAMO_FRAME_HEADER_SLOTS + encoded_fill] & 0xFF)
        : (int)((-(encoded_fill + 1)) & 0xFF);
    if (len > 0) {
        uint8_t* base = (uint8_t*)(uintptr_t)base_addr;
        memset(base + (size_t)off, fill_byte, (size_t)len);
    }
}

static int64_t dynamo_c_mem_len(
    void* ctx_ptr,
    int32_t base_reg,
    int64_t imm_long
) {
    int64_t* slots = (int64_t*)ctx_ptr;
    if (slots == NULL || base_reg >= 0 || slots[DYNAMO_SLOT_ARENA_BASE_PTR] == 0) {
        dynamo_mark_native_exception(slots);
        return 0;
    }
    int64_t raw_bytes = slots[DYNAMO_SLOT_ARENA_BYTE_LEN];
    int64_t scale = (imm_long >> 32) & 0xFFFFLL;
    return (scale > 1) ? (raw_bytes / scale) : raw_bytes;
}

static int64_t dynamo_c_host_syscall(
    void* ctx_ptr,
    int32_t symbol_index,
    int32_t arg_count,
    int64_t* args_ptr
) {
    int64_t* slots = (int64_t*)ctx_ptr;
    if (slots == NULL) {
        return -1;
    }
    DynamoJniExecCtx* exec_ctx = (DynamoJniExecCtx*)(uintptr_t)slots[DYNAMO_SLOT_CONTEXT_REF];
    if (exec_ctx == NULL || exec_ctx->env == NULL || exec_ctx->hook_bridge == NULL) {
        dynamo_mark_native_exception(slots);
        return -1;
    }
    JNIEnv* env = exec_ctx->env;
    if ((*env)->ExceptionCheck(env)) {
        dynamo_mark_native_exception(slots);
        return -1;
    }
    if (arg_count < 0) {
        arg_count = 0;
    }
    jlongArray jargs = (*env)->NewLongArray(env, (jsize)arg_count);
    if (jargs == NULL) {
        dynamo_mark_native_exception(slots);
        return -1;
    }
    if (arg_count > 0 && args_ptr != NULL) {
        (*env)->SetLongArrayRegion(env, jargs, 0, (jsize)arg_count, (const jlong*)args_ptr);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->DeleteLocalRef(env, jargs);
            dynamo_mark_native_exception(slots);
            return -1;
        }
    }
    jclass bridge_cls = (*env)->GetObjectClass(env, exec_ctx->hook_bridge);
    if (bridge_cls == NULL) {
        (*env)->DeleteLocalRef(env, jargs);
        dynamo_mark_native_exception(slots);
        return -1;
    }
    jmethodID mid = (*env)->GetMethodID(env, bridge_cls, "onHostSyscall", "(I[J)J");
    (*env)->DeleteLocalRef(env, bridge_cls);
    if (mid == NULL) {
        (*env)->DeleteLocalRef(env, jargs);
        dynamo_mark_native_exception(slots);
        return -1;
    }
    jlong result = (*env)->CallLongMethod(env, exec_ctx->hook_bridge, mid, (jint)symbol_index, jargs);
    (*env)->DeleteLocalRef(env, jargs);
    if ((*env)->ExceptionCheck(env)) {
        dynamo_mark_native_exception(slots);
        return -1;
    }
    return (int64_t)result;
}

static int64_t dynamo_c_host_syscall_arena(
    void* ctx_ptr,
    int32_t symbol_index,
    int32_t packed_req,
    int32_t packed_resp,
    int32_t cap_id,
    int32_t op_id
) {
    int64_t* slots = (int64_t*)ctx_ptr;
    if (slots == NULL) {
        return -1;
    }
    DynamoJniExecCtx* exec_ctx = (DynamoJniExecCtx*)(uintptr_t)slots[DYNAMO_SLOT_CONTEXT_REF];
    if (exec_ctx == NULL || exec_ctx->env == NULL || exec_ctx->hook_bridge == NULL) {
        dynamo_mark_native_exception(slots);
        return -1;
    }
    JNIEnv* env = exec_ctx->env;
    if ((*env)->ExceptionCheck(env)) {
        dynamo_mark_native_exception(slots);
        return -1;
    }
    int32_t req_off_slot = (int32_t)((uint32_t)packed_req >> 16);
    int32_t req_len_slot = packed_req & 0xFFFF;
    int32_t resp_off_slot = (int32_t)((uint32_t)packed_resp >> 16);
    int32_t resp_cap_slot = packed_resp & 0xFFFF;
    jint req_off = (jint)slots[DYNAMO_FRAME_HEADER_SLOTS + req_off_slot];
    jint req_len = (jint)slots[DYNAMO_FRAME_HEADER_SLOTS + req_len_slot];
    jint resp_off = (jint)slots[DYNAMO_FRAME_HEADER_SLOTS + resp_off_slot];
    jint resp_cap = (jint)slots[DYNAMO_FRAME_HEADER_SLOTS + resp_cap_slot];

    jclass bridge_cls = (*env)->GetObjectClass(env, exec_ctx->hook_bridge);
    if (bridge_cls == NULL) {
        dynamo_mark_native_exception(slots);
        return -1;
    }
    jmethodID mid = (*env)->GetMethodID(env, bridge_cls, "onHostSyscallArena", "(IIIIIII)I");
    (*env)->DeleteLocalRef(env, bridge_cls);
    if (mid == NULL) {
        dynamo_mark_native_exception(slots);
        return -1;
    }
    jint result = (*env)->CallIntMethod(
        env,
        exec_ctx->hook_bridge,
        mid,
        (jint)symbol_index,
        (jint)cap_id,
        (jint)op_id,
        req_off,
        req_len,
        resp_off,
        resp_cap
    );
    if ((*env)->ExceptionCheck(env)) {
        dynamo_mark_native_exception(slots);
        return -1;
    }
    return (int64_t)result;
}

static void dynamo_c_loop_fuel_exhausted(void* ctx_ptr) {
    int64_t* slots = (int64_t*)ctx_ptr;
    if (slots == NULL) {
        return;
    }
    DynamoJniExecCtx* exec_ctx = (DynamoJniExecCtx*)(uintptr_t)slots[DYNAMO_SLOT_CONTEXT_REF];
    if (exec_ctx == NULL || exec_ctx->env == NULL || exec_ctx->hook_bridge == NULL) {
        dynamo_mark_native_exception(slots);
        return;
    }
    JNIEnv* env = exec_ctx->env;
    if ((*env)->ExceptionCheck(env)) {
        dynamo_mark_native_exception(slots);
        return;
    }
    jclass bridge_cls = (*env)->GetObjectClass(env, exec_ctx->hook_bridge);
    if (bridge_cls == NULL) {
        dynamo_mark_native_exception(slots);
        return;
    }
    jmethodID mid = (*env)->GetMethodID(env, bridge_cls, "onLoopFuelExhausted", "()V");
    (*env)->DeleteLocalRef(env, bridge_cls);
    if (mid == NULL) {
        dynamo_mark_native_exception(slots);
        return;
    }
    (*env)->CallVoidMethod(env, exec_ctx->hook_bridge, mid);
    if ((*env)->ExceptionCheck(env)) {
        dynamo_mark_native_exception(slots);
    }
}

static int64_t dynamo_c_unsupported_trampoline(void* ctx_ptr) {
    dynamo_mark_native_exception((int64_t*)ctx_ptr);
    return 0;
}

static void dynamo_populate_call_table(int64_t* call_table) {
    for (int i = 0; i < DYNAMO_CALL_TABLE_SIZE; ++i) {
        call_table[i] = (int64_t)(uintptr_t)&dynamo_c_unsupported_trampoline;
    }
    dynamo_arch_populate_libm_table(call_table);
    call_table[DYNAMO_FN_REM_F64] = (int64_t)(uintptr_t)&dynamo_c_rem_f64;
    call_table[DYNAMO_FN_THROW_DIV_ZERO] = (int64_t)(uintptr_t)&dynamo_c_throw_div_zero;
    call_table[DYNAMO_FN_THROW_STACK_OVERFLOW] = (int64_t)(uintptr_t)&dynamo_c_throw_stack_overflow;
    call_table[DYNAMO_FN_MEM_LOAD] = (int64_t)(uintptr_t)&dynamo_c_mem_load;
    call_table[DYNAMO_FN_MEM_STORE] = (int64_t)(uintptr_t)&dynamo_c_mem_store;
    call_table[DYNAMO_FN_MEM_COPY] = (int64_t)(uintptr_t)&dynamo_c_mem_copy;
    call_table[DYNAMO_FN_MEM_FILL] = (int64_t)(uintptr_t)&dynamo_c_mem_fill;
    call_table[DYNAMO_FN_MEM_LEN] = (int64_t)(uintptr_t)&dynamo_c_mem_len;
    call_table[DYNAMO_FN_THROW_MEM_OOB] = (int64_t)(uintptr_t)&dynamo_c_throw_mem_oob;
    call_table[DYNAMO_FN_HOST_SYSCALL] = (int64_t)(uintptr_t)&dynamo_c_host_syscall;
    call_table[DYNAMO_FN_HOST_SYSCALL_ARENA] = (int64_t)(uintptr_t)&dynamo_c_host_syscall_arena;
    call_table[DYNAMO_FN_LOOP_FUEL_EXHAUSTED] = (int64_t)(uintptr_t)&dynamo_c_loop_fuel_exhausted;
}

JNIEXPORT jstring JNICALL
Java_com_nexustools_jitdynamo_android_AndroidNativeJitBridge_nativeAbiName(
    JNIEnv* env,
    jclass clazz
) {
    (void)clazz;
    return (*env)->NewStringUTF(env, dynamo_arch_abi_name());
}

JNIEXPORT jint JNICALL
Java_com_nexustools_jitdynamo_android_AndroidNativeJitBridge_nativePageSize(
    JNIEnv* env,
    jclass clazz
) {
    (void)env;
    (void)clazz;
    size_t page_size = dynamo_query_page_size();
    return (page_size == 0) ? -1 : (jint)page_size;
}

JNIEXPORT jint JNICALL
Java_com_nexustools_jitdynamo_android_AndroidNativeJitBridge_nativeProbeWxCapability(
    JNIEnv* env,
    jclass clazz
) {
    (void)env;
    (void)clazz;
    size_t page_size = dynamo_query_page_size();
    if (page_size == 0) {
        return -(errno != 0 ? errno : 1);
    }
    void* mem = mmap(NULL, page_size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem == MAP_FAILED) {
        return -(errno != 0 ? errno : 1);
    }
    memset(mem, 0, sizeof(uint32_t));
    if (mprotect(mem, page_size, PROT_READ | PROT_EXEC) != 0) {
        int err = errno;
        munmap(mem, page_size);
        return -(err != 0 ? err : 1);
    }
    dynamo_arch_clear_icache(mem, page_size);
    munmap(mem, page_size);
    return 0;
}

JNIEXPORT jlong JNICALL
Java_com_nexustools_jitdynamo_android_AndroidNativeJitBridge_nativeAllocAndSealCode(
    JNIEnv* env,
    jclass clazz,
    jbyteArray code
) {
    (void)clazz;
    if (code == NULL) {
        dynamo_throw_runtime(env, "java/lang/IllegalArgumentException", "JIT machine code array is null");
        return 0;
    }
    jsize len = (*env)->GetArrayLength(env, code);
    if (len <= 0) {
        dynamo_throw_runtime(env, "java/lang/IllegalArgumentException", "JIT machine code array must be non-empty");
        return 0;
    }
    size_t page_size = dynamo_query_page_size();
    size_t aligned_len = dynamo_align_to_page((size_t)len, page_size);
    if (aligned_len == 0) {
        dynamo_throw_runtime(env, "java/lang/IllegalStateException", "Failed to query OS page size for W^X allocation");
        return 0;
    }
    void* mem = mmap(NULL, aligned_len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem == MAP_FAILED) {
        char msg[192];
        snprintf(msg, sizeof(msg), "mmap(PROT_READ|PROT_WRITE) failed (%zu bytes): %s", aligned_len, strerror(errno));
        dynamo_throw_runtime(env, "java/lang/RuntimeException", msg);
        return 0;
    }
    (*env)->GetByteArrayRegion(env, code, 0, len, (jbyte*)mem);
    if ((*env)->ExceptionCheck(env)) {
        munmap(mem, aligned_len);
        return 0;
    }
    if (mprotect(mem, aligned_len, PROT_READ | PROT_EXEC) != 0) {
        int err = errno;
        char msg[192];
        snprintf(msg, sizeof(msg), "mprotect(PROT_READ|PROT_EXEC) failed (%zu bytes): %s", aligned_len, strerror(err));
        munmap(mem, aligned_len);
        dynamo_throw_runtime(env, "java/lang/SecurityException", msg);
        return 0;
    }
    dynamo_arch_clear_icache(mem, (size_t)len);
    return (jlong)(uintptr_t)mem;
}

JNIEXPORT void JNICALL
Java_com_nexustools_jitdynamo_android_AndroidNativeJitBridge_nativeFreeCode(
    JNIEnv* env,
    jclass clazz,
    jlong handlePtr,
    jint byteLength
) {
    (void)env;
    (void)clazz;
    if (handlePtr == 0 || byteLength <= 0) {
        return;
    }
    size_t page_size = dynamo_query_page_size();
    size_t aligned_len = dynamo_align_to_page((size_t)byteLength, page_size);
    if (aligned_len > 0) {
        munmap((void*)(uintptr_t)handlePtr, aligned_len);
    }
}

JNIEXPORT jlong JNICALL
Java_com_nexustools_jitdynamo_android_AndroidNativeJitBridge_nativeDirectBufferAddress(
    JNIEnv* env,
    jclass clazz,
    jobject directBuffer
) {
    (void)clazz;
    if (directBuffer == NULL) {
        return 0;
    }
    void* addr = (*env)->GetDirectBufferAddress(env, directBuffer);
    return (addr != NULL) ? (jlong)(uintptr_t)addr : 0;
}

JNIEXPORT jlongArray JNICALL
Java_com_nexustools_jitdynamo_android_AndroidNativeJitBridge_nativeExecuteKernel(
    JNIEnv* env,
    jclass clazz,
    jlong entryPtr,
    jlong directCallTablePtr,
    jlong fnMetaPtr,
    jlong arenaPtr,
    jint arenaBytes,
    jint argKindFlags,
    jlongArray paramValues,
    jobject hookBridge,
    jint maxFrameSlots,
    jlong loopFuel,
    jint maxCallDepth
) {
    (void)clazz;
    (void)argKindFlags;
    (void)maxCallDepth;
    if (entryPtr == 0) {
        dynamo_throw_runtime(env, "java/lang/IllegalArgumentException", "JIT entryPtr must be non-zero");
        return NULL;
    }

    jsize param_count = (paramValues != NULL) ? (*env)->GetArrayLength(env, paramValues) : 0;
    int64_t stack_args[16];
    int64_t* args_buf = stack_args;
    int args_heap = 0;
    if (param_count > 16) {
        args_buf = (int64_t*)calloc((size_t)param_count, sizeof(int64_t));
        if (args_buf == NULL) {
            dynamo_throw_runtime(env, "java/lang/OutOfMemoryError", "Failed to allocate native argument buffer");
            return NULL;
        }
        args_heap = 1;
    } else {
        memset(stack_args, 0, sizeof(stack_args));
    }

    if (param_count > 0) {
        (*env)->GetLongArrayRegion(env, paramValues, 0, param_count, (jlong*)args_buf);
        if ((*env)->ExceptionCheck(env)) {
            if (args_heap) free(args_buf);
            return NULL;
        }
    }

    jint total_slots = (maxFrameSlots >= DYNAMO_FRAME_HEADER_SLOTS) ? maxFrameSlots : DYNAMO_FRAME_HEADER_SLOTS;
    int64_t stack_slots[128];
    int64_t* frame_slots = stack_slots;
    int slots_heap = 0;
    if (total_slots > 128) {
        frame_slots = (int64_t*)calloc((size_t)total_slots, sizeof(int64_t));
        if (frame_slots == NULL) {
            if (args_heap) free(args_buf);
            dynamo_throw_runtime(env, "java/lang/OutOfMemoryError", "Failed to allocate native frame slots");
            return NULL;
        }
        slots_heap = 1;
    } else {
        memset(stack_slots, 0, (size_t)total_slots * sizeof(int64_t));
    }

    int64_t call_table[DYNAMO_CALL_TABLE_SIZE];
    dynamo_populate_call_table(call_table);

    DynamoJniExecCtx exec_ctx;
    exec_ctx.env = env;
    exec_ctx.hook_bridge = hookBridge;
    exec_ctx.frame_slots = frame_slots;
    exec_ctx.stats_counter = 0;
    exec_ctx.handle_count_cell = 1;

    frame_slots[DYNAMO_SLOT_CONTEXT_REF] = (int64_t)(uintptr_t)&exec_ctx;
    frame_slots[DYNAMO_SLOT_CALL_TABLE] = (int64_t)(uintptr_t)call_table;
    frame_slots[DYNAMO_SLOT_EXC_FLAG] = 0;
    frame_slots[DYNAMO_SLOT_CATCH_BLOCK] = -1;
    frame_slots[DYNAMO_SLOT_CUR_BLOCK] = 0;
    frame_slots[DYNAMO_SLOT_RECEIVER_HANDLE] = 0;
    frame_slots[DYNAMO_SLOT_RETURN_KIND] = DYNAMO_RETURN_VOID;
    frame_slots[DYNAMO_SLOT_RESERVED] = (int64_t)(uintptr_t)args_buf;
    frame_slots[DYNAMO_SLOT_DIRECT_CALL_TABLE] = directCallTablePtr;
    frame_slots[DYNAMO_SLOT_FN_META] = fnMetaPtr;
    frame_slots[DYNAMO_SLOT_STATS_PTR] = (int64_t)(uintptr_t)&exec_ctx.stats_counter;
    frame_slots[DYNAMO_SLOT_CUR_PC] = 0;
    frame_slots[DYNAMO_SLOT_HANDLE_WATERMARK] = 1;
    frame_slots[DYNAMO_SLOT_HANDLE_LIMIT] = 17;
    frame_slots[DYNAMO_SLOT_HANDLE_COUNT_PTR] = (int64_t)(uintptr_t)&exec_ctx.handle_count_cell;
    frame_slots[DYNAMO_SLOT_CALL_DEPTH] = 0;
    frame_slots[DYNAMO_SLOT_ARENA_BASE_PTR] = arenaPtr;
    frame_slots[DYNAMO_SLOT_ARENA_BYTE_LEN] = (int64_t)arenaBytes;
    frame_slots[DYNAMO_SLOT_ARENA_HANDLE] = -1;
    frame_slots[DYNAMO_SLOT_TEMP_0] = (int64_t)(uintptr_t)args_buf;
    frame_slots[DYNAMO_SLOT_LOOP_FUEL] = (int64_t)loopFuel;

    int64_t raw_ret = dynamo_arch_invoke_jit((void*)(uintptr_t)entryPtr, frame_slots);
    int64_t exc_flag = frame_slots[DYNAMO_SLOT_EXC_FLAG];
    int64_t ret_kind = frame_slots[DYNAMO_SLOT_RETURN_KIND];
    int64_t stats_delta = exec_ctx.stats_counter;

    if (slots_heap) free(frame_slots);
    if (args_heap) free(args_buf);

    if ((*env)->ExceptionCheck(env)) {
        return NULL;
    }

    jlong out_buf[3];
    out_buf[0] = (exc_flag != 0) ? (jlong)-1 : (jlong)ret_kind;
    out_buf[1] = (jlong)raw_ret;
    out_buf[2] = (jlong)stats_delta;

    jlongArray out_array = (*env)->NewLongArray(env, 3);
    if (out_array == NULL) {
        return NULL;
    }
    (*env)->SetLongArrayRegion(env, out_array, 0, 3, out_buf);
    return out_array;
}
