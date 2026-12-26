#include "dynamo_android_bridge.h"

#include <math.h>
#if defined(__i386__)
#include <cpuid.h>
#endif

static double dynamo_x86_exp(double x) { return exp(x); }
static double dynamo_x86_expm1(double x) { return expm1(x); }
static double dynamo_x86_log(double x) { return log(x); }
static double dynamo_x86_log1p(double x) { return log1p(x); }
static double dynamo_x86_pow(double b, double e) { return pow(b, e); }
static double dynamo_x86_sin(double x) { return sin(x); }
static double dynamo_x86_cos(double x) { return cos(x); }
static double dynamo_x86_tanh(double x) { return tanh(x); }
static double dynamo_x86_sinh(double x) { return sinh(x); }
static double dynamo_x86_cosh(double x) { return cosh(x); }
static double dynamo_x86_atan2(double y, double x) { return atan2(y, x); }
static double dynamo_x86_erf(double x) { return erf(x); }
static double dynamo_x86_hypot(double x, double y) { return hypot(x, y); }
static double dynamo_x86_fma(double a, double b, double c) { return fma(a, b, c); }
static double dynamo_x86_fmod(double a, double b) { return fmod(a, b); }

int64_t dynamo_x86_div_i64(int64_t a, int64_t b) {
    return (b == 0) ? 0 : (a / b);
}

int64_t dynamo_x86_rem_i64(int64_t a, int64_t b) {
    return (b == 0) ? 0 : (a % b);
}

const char* dynamo_arch_abi_name(void) {
    return "x86";
}

int64_t dynamo_arch_hwcap_flags(void) {
#if defined(__i386__)
    unsigned int eax = 0, ebx = 0, ecx = 0, edx = 0;
    if (__get_cpuid(1, &eax, &ebx, &ecx, &edx)) {
        return ((int64_t)ecx << 32) | (int64_t)edx;
    }
#endif
    return 0;
}

void dynamo_arch_clear_icache(void* start, size_t size_bytes) {
    (void)start;
    (void)size_bytes;
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
}

void dynamo_arch_populate_libm_table(int64_t* call_table) {
    call_table[DYNAMO_LIBM_EXP] = (int64_t)(uintptr_t)&dynamo_x86_exp;
    call_table[DYNAMO_LIBM_EXPM1] = (int64_t)(uintptr_t)&dynamo_x86_expm1;
    call_table[DYNAMO_LIBM_LOG] = (int64_t)(uintptr_t)&dynamo_x86_log;
    call_table[DYNAMO_LIBM_LOG1P] = (int64_t)(uintptr_t)&dynamo_x86_log1p;
    call_table[DYNAMO_LIBM_POW] = (int64_t)(uintptr_t)&dynamo_x86_pow;
    call_table[DYNAMO_LIBM_SIN] = (int64_t)(uintptr_t)&dynamo_x86_sin;
    call_table[DYNAMO_LIBM_COS] = (int64_t)(uintptr_t)&dynamo_x86_cos;
    call_table[DYNAMO_LIBM_TANH] = (int64_t)(uintptr_t)&dynamo_x86_tanh;
    call_table[DYNAMO_LIBM_SINH] = (int64_t)(uintptr_t)&dynamo_x86_sinh;
    call_table[DYNAMO_LIBM_COSH] = (int64_t)(uintptr_t)&dynamo_x86_cosh;
    call_table[DYNAMO_LIBM_ATAN2] = (int64_t)(uintptr_t)&dynamo_x86_atan2;
    call_table[DYNAMO_LIBM_ERF] = (int64_t)(uintptr_t)&dynamo_x86_erf;
    call_table[DYNAMO_LIBM_HYPOT] = (int64_t)(uintptr_t)&dynamo_x86_hypot;
    call_table[DYNAMO_LIBM_FMA] = (int64_t)(uintptr_t)&dynamo_x86_fma;
    call_table[DYNAMO_LIBM_FMOD] = (int64_t)(uintptr_t)&dynamo_x86_fmod;
}

int64_t dynamo_arch_invoke_jit(void* entry_fn, int64_t* frame_slots) {
#if defined(__i386__)
    void* args_ptr = (void*)(uintptr_t)frame_slots[DYNAMO_SLOT_TEMP_0];
    uint32_t eax_io = (uint32_t)(uintptr_t)frame_slots;
    uint32_t ecx_io = (uint32_t)(uintptr_t)args_ptr;
    uint32_t edx_io = (uint32_t)(uintptr_t)entry_fn;
    __asm__ __volatile__(
        "pushl %%esi\n\t"
        "movl %%esp, %%esi\n\t"
        "andl $-16, %%esp\n\t"
        "subl $4, %%esp\n\t"
        "pushl %%esi\n\t"
        "pushl %%ecx\n\t"
        "pushl %%eax\n\t"
        "movl %%eax, %%esi\n\t"
        "calll *%%edx\n\t"
        "addl $8, %%esp\n\t"
        "popl %%esp\n\t"
        "popl %%esi\n\t"
        : "+a"(eax_io), "+c"(ecx_io), "+d"(edx_io)
        :
        : "xmm0", "xmm1", "xmm2", "xmm3", "xmm4", "xmm5", "xmm6", "xmm7",
          "memory", "cc"
    );
    return ((int64_t)(uint64_t)eax_io) | (((int64_t)(uint64_t)edx_io) << 32);
#else
    (void)entry_fn;
    (void)frame_slots;
    return 0;
#endif
}
