#include "dynamo_android_bridge.h"

#include <math.h>
#if defined(__aarch64__)
#include <sys/auxv.h>
#endif

static double dynamo_arm64_exp(double x) { return exp(x); }
static double dynamo_arm64_expm1(double x) { return expm1(x); }
static double dynamo_arm64_log(double x) { return log(x); }
static double dynamo_arm64_log1p(double x) { return log1p(x); }
static double dynamo_arm64_pow(double b, double e) { return pow(b, e); }
static double dynamo_arm64_sin(double x) { return sin(x); }
static double dynamo_arm64_cos(double x) { return cos(x); }
static double dynamo_arm64_tanh(double x) { return tanh(x); }
static double dynamo_arm64_sinh(double x) { return sinh(x); }
static double dynamo_arm64_cosh(double x) { return cosh(x); }
static double dynamo_arm64_atan2(double y, double x) { return atan2(y, x); }
static double dynamo_arm64_erf(double x) { return erf(x); }
static double dynamo_arm64_hypot(double x, double y) { return hypot(x, y); }
static double dynamo_arm64_fma(double a, double b, double c) { return fma(a, b, c); }
static double dynamo_arm64_fmod(double a, double b) { return fmod(a, b); }

const char* dynamo_arch_abi_name(void) {
    return "arm64-v8a";
}

int64_t dynamo_arch_hwcap_flags(void) {
#if defined(__aarch64__)
    return (int64_t)getauxval(AT_HWCAP);
#else
    return 0;
#endif
}

void dynamo_arch_clear_icache(void* start, size_t size_bytes) {
    if (start == NULL || size_bytes == 0) {
        return;
    }
    char* begin = (char*)start;
    __builtin___clear_cache(begin, begin + size_bytes);
}

void dynamo_arch_populate_libm_table(int64_t* call_table) {
    call_table[DYNAMO_LIBM_EXP] = (int64_t)(uintptr_t)&dynamo_arm64_exp;
    call_table[DYNAMO_LIBM_EXPM1] = (int64_t)(uintptr_t)&dynamo_arm64_expm1;
    call_table[DYNAMO_LIBM_LOG] = (int64_t)(uintptr_t)&dynamo_arm64_log;
    call_table[DYNAMO_LIBM_LOG1P] = (int64_t)(uintptr_t)&dynamo_arm64_log1p;
    call_table[DYNAMO_LIBM_POW] = (int64_t)(uintptr_t)&dynamo_arm64_pow;
    call_table[DYNAMO_LIBM_SIN] = (int64_t)(uintptr_t)&dynamo_arm64_sin;
    call_table[DYNAMO_LIBM_COS] = (int64_t)(uintptr_t)&dynamo_arm64_cos;
    call_table[DYNAMO_LIBM_TANH] = (int64_t)(uintptr_t)&dynamo_arm64_tanh;
    call_table[DYNAMO_LIBM_SINH] = (int64_t)(uintptr_t)&dynamo_arm64_sinh;
    call_table[DYNAMO_LIBM_COSH] = (int64_t)(uintptr_t)&dynamo_arm64_cosh;
    call_table[DYNAMO_LIBM_ATAN2] = (int64_t)(uintptr_t)&dynamo_arm64_atan2;
    call_table[DYNAMO_LIBM_ERF] = (int64_t)(uintptr_t)&dynamo_arm64_erf;
    call_table[DYNAMO_LIBM_HYPOT] = (int64_t)(uintptr_t)&dynamo_arm64_hypot;
    call_table[DYNAMO_LIBM_FMA] = (int64_t)(uintptr_t)&dynamo_arm64_fma;
    call_table[DYNAMO_LIBM_FMOD] = (int64_t)(uintptr_t)&dynamo_arm64_fmod;
}

int64_t dynamo_arch_invoke_jit(void* entry_fn, int64_t* frame_slots) {
#if defined(__aarch64__)
    void* args_ptr = (void*)(uintptr_t)frame_slots[DYNAMO_SLOT_TEMP_0];
    register int64_t x0_io __asm__("x0") = (int64_t)(uintptr_t)frame_slots;
    register int64_t x1_io __asm__("x1") = (int64_t)(uintptr_t)args_ptr;
    register int64_t x9_io __asm__("x9") = (int64_t)(uintptr_t)entry_fn;
    __asm__ __volatile__(
        "stp x19, x30, [sp, #-16]!\n\t"
        "mov x19, x0\n\t"
        "blr x9\n\t"
        "ldp x19, x30, [sp], #16\n\t"
        : "+r"(x0_io), "+r"(x1_io), "+r"(x9_io)
        :
        : "x2", "x3", "x4", "x5", "x6", "x7", "x8",
          "x10", "x11", "x12", "x13", "x14", "x15", "x16", "x17", "x18",
          "v0", "v1", "v2", "v3", "v4", "v5", "v6", "v7",
          "v16", "v17", "v18", "v19", "v20", "v21", "v22", "v23",
          "v24", "v25", "v26", "v27", "v28", "v29", "v30", "v31",
          "memory", "cc"
    );
    return x0_io;
#else
    (void)entry_fn;
    (void)frame_slots;
    return 0;
#endif
}
