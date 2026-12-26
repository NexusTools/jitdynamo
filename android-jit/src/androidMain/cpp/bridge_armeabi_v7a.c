#include "dynamo_android_bridge.h"

#include <math.h>
#include <unistd.h>
#if defined(__arm__)
#include <asm/hwcap.h>
#include <sys/auxv.h>
#endif

static double dynamo_arm32_exp(double x) { return exp(x); }
static double dynamo_arm32_expm1(double x) { return expm1(x); }
static double dynamo_arm32_log(double x) { return log(x); }
static double dynamo_arm32_log1p(double x) { return log1p(x); }
static double dynamo_arm32_pow(double b, double e) { return pow(b, e); }
static double dynamo_arm32_sin(double x) { return sin(x); }
static double dynamo_arm32_cos(double x) { return cos(x); }
static double dynamo_arm32_tanh(double x) { return tanh(x); }
static double dynamo_arm32_sinh(double x) { return sinh(x); }
static double dynamo_arm32_cosh(double x) { return cosh(x); }
static double dynamo_arm32_atan2(double y, double x) { return atan2(y, x); }
static double dynamo_arm32_erf(double x) { return erf(x); }
static double dynamo_arm32_hypot(double x, double y) { return hypot(x, y); }
static double dynamo_arm32_fma(double a, double b, double c) { return fma(a, b, c); }
static double dynamo_arm32_fmod(double a, double b) { return fmod(a, b); }

/* Keep softfp/eabi division helpers linked cleanly when referenced by ARMv7 JIT units without IDIVA. */
int32_t dynamo_arm32_idiv_helper(int32_t a, int32_t b) {
    return (b == 0) ? 0 : (a / b);
}

int32_t dynamo_arm32_irem_helper(int32_t a, int32_t b) {
    return (b == 0) ? 0 : (a % b);
}

const char* dynamo_arch_abi_name(void) {
    return "armeabi-v7a";
}

int64_t dynamo_arch_hwcap_flags(void) {
#if defined(__arm__) && defined(HWCAP_IDIVA)
    return (int64_t)(getauxval(AT_HWCAP) & HWCAP_IDIVA);
#elif defined(__arm__)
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
    char* end = begin + size_bytes;
#if defined(__arm__) && defined(__ANDROID__)
    cacheflush((long)(uintptr_t)begin, (long)(uintptr_t)end, 0);
#endif
    __builtin___clear_cache(begin, end);
}

void dynamo_arch_populate_libm_table(int64_t* call_table) {
    call_table[DYNAMO_LIBM_EXP] = (int64_t)(uintptr_t)&dynamo_arm32_exp;
    call_table[DYNAMO_LIBM_EXPM1] = (int64_t)(uintptr_t)&dynamo_arm32_expm1;
    call_table[DYNAMO_LIBM_LOG] = (int64_t)(uintptr_t)&dynamo_arm32_log;
    call_table[DYNAMO_LIBM_LOG1P] = (int64_t)(uintptr_t)&dynamo_arm32_log1p;
    call_table[DYNAMO_LIBM_POW] = (int64_t)(uintptr_t)&dynamo_arm32_pow;
    call_table[DYNAMO_LIBM_SIN] = (int64_t)(uintptr_t)&dynamo_arm32_sin;
    call_table[DYNAMO_LIBM_COS] = (int64_t)(uintptr_t)&dynamo_arm32_cos;
    call_table[DYNAMO_LIBM_TANH] = (int64_t)(uintptr_t)&dynamo_arm32_tanh;
    call_table[DYNAMO_LIBM_SINH] = (int64_t)(uintptr_t)&dynamo_arm32_sinh;
    call_table[DYNAMO_LIBM_COSH] = (int64_t)(uintptr_t)&dynamo_arm32_cosh;
    call_table[DYNAMO_LIBM_ATAN2] = (int64_t)(uintptr_t)&dynamo_arm32_atan2;
    call_table[DYNAMO_LIBM_ERF] = (int64_t)(uintptr_t)&dynamo_arm32_erf;
    call_table[DYNAMO_LIBM_HYPOT] = (int64_t)(uintptr_t)&dynamo_arm32_hypot;
    call_table[DYNAMO_LIBM_FMA] = (int64_t)(uintptr_t)&dynamo_arm32_fma;
    call_table[DYNAMO_LIBM_FMOD] = (int64_t)(uintptr_t)&dynamo_arm32_fmod;
}

int64_t dynamo_arch_invoke_jit(void* entry_fn, int64_t* frame_slots) {
#if defined(__arm__)
    void* args_ptr = (void*)(uintptr_t)frame_slots[DYNAMO_SLOT_TEMP_0];
    register uint32_t r0_io __asm__("r0") = (uint32_t)(uintptr_t)frame_slots;
    register uint32_t r1_io __asm__("r1") = (uint32_t)(uintptr_t)args_ptr;
    register uint32_t r12_io __asm__("r12") = (uint32_t)(uintptr_t)entry_fn;
    __asm__ __volatile__(
        "push {r10, lr}\n\t"
        "mov r10, r0\n\t"
        "blx r12\n\t"
        "pop {r10, lr}\n\t"
        : "+r"(r0_io), "+r"(r1_io), "+r"(r12_io)
        :
        : "r2", "r3",
          "d0", "d1", "d2", "d3", "d4", "d5", "d6", "d7",
          "memory", "cc"
    );
    return ((int64_t)(uint64_t)r0_io) | (((int64_t)(uint64_t)r1_io) << 32);
#else
    (void)entry_fn;
    (void)frame_slots;
    return 0;
#endif
}
