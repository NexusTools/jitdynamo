#include "dynamo_android_bridge.h"

#include <math.h>
#if defined(__x86_64__)
#include <cpuid.h>
#endif

static double dynamo_x86_64_exp(double x) { return exp(x); }
static double dynamo_x86_64_expm1(double x) { return expm1(x); }
static double dynamo_x86_64_log(double x) { return log(x); }
static double dynamo_x86_64_log1p(double x) { return log1p(x); }
static double dynamo_x86_64_pow(double b, double e) { return pow(b, e); }
static double dynamo_x86_64_sin(double x) { return sin(x); }
static double dynamo_x86_64_cos(double x) { return cos(x); }
static double dynamo_x86_64_tanh(double x) { return tanh(x); }
static double dynamo_x86_64_sinh(double x) { return sinh(x); }
static double dynamo_x86_64_cosh(double x) { return cosh(x); }
static double dynamo_x86_64_atan2(double y, double x) { return atan2(y, x); }
static double dynamo_x86_64_erf(double x) { return erf(x); }
static double dynamo_x86_64_hypot(double x, double y) { return hypot(x, y); }
static double dynamo_x86_64_fma(double a, double b, double c) { return fma(a, b, c); }
static double dynamo_x86_64_fmod(double a, double b) { return fmod(a, b); }

const char* dynamo_arch_abi_name(void) {
    return "x86_64";
}

int64_t dynamo_arch_hwcap_flags(void) {
#if defined(__x86_64__)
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
    call_table[DYNAMO_LIBM_EXP] = (int64_t)(uintptr_t)&dynamo_x86_64_exp;
    call_table[DYNAMO_LIBM_EXPM1] = (int64_t)(uintptr_t)&dynamo_x86_64_expm1;
    call_table[DYNAMO_LIBM_LOG] = (int64_t)(uintptr_t)&dynamo_x86_64_log;
    call_table[DYNAMO_LIBM_LOG1P] = (int64_t)(uintptr_t)&dynamo_x86_64_log1p;
    call_table[DYNAMO_LIBM_POW] = (int64_t)(uintptr_t)&dynamo_x86_64_pow;
    call_table[DYNAMO_LIBM_SIN] = (int64_t)(uintptr_t)&dynamo_x86_64_sin;
    call_table[DYNAMO_LIBM_COS] = (int64_t)(uintptr_t)&dynamo_x86_64_cos;
    call_table[DYNAMO_LIBM_TANH] = (int64_t)(uintptr_t)&dynamo_x86_64_tanh;
    call_table[DYNAMO_LIBM_SINH] = (int64_t)(uintptr_t)&dynamo_x86_64_sinh;
    call_table[DYNAMO_LIBM_COSH] = (int64_t)(uintptr_t)&dynamo_x86_64_cosh;
    call_table[DYNAMO_LIBM_ATAN2] = (int64_t)(uintptr_t)&dynamo_x86_64_atan2;
    call_table[DYNAMO_LIBM_ERF] = (int64_t)(uintptr_t)&dynamo_x86_64_erf;
    call_table[DYNAMO_LIBM_HYPOT] = (int64_t)(uintptr_t)&dynamo_x86_64_hypot;
    call_table[DYNAMO_LIBM_FMA] = (int64_t)(uintptr_t)&dynamo_x86_64_fma;
    call_table[DYNAMO_LIBM_FMOD] = (int64_t)(uintptr_t)&dynamo_x86_64_fmod;
}

int64_t dynamo_arch_invoke_jit(void* entry_fn, int64_t* frame_slots) {
#if defined(__x86_64__)
    void* args_ptr = (void*)(uintptr_t)frame_slots[DYNAMO_SLOT_TEMP_0];
    int64_t rax_out = 0;
    int64_t rdi_io = (int64_t)(uintptr_t)frame_slots;
    int64_t rsi_io = (int64_t)(uintptr_t)args_ptr;
    register int64_t r11_io __asm__("r11") = (int64_t)(uintptr_t)entry_fn;
    __asm__ __volatile__(
        "pushq %%r12\n\t"
        "movq %%rsp, %%r12\n\t"
        "andq $-16, %%rsp\n\t"
        "pushq %%r12\n\t"
        "subq $8, %%rsp\n\t"
        "movq %%rdi, %%r12\n\t"
        "callq *%%r11\n\t"
        "addq $8, %%rsp\n\t"
        "popq %%rsp\n\t"
        "popq %%r12\n\t"
        : "=a"(rax_out), "+D"(rdi_io), "+S"(rsi_io), "+r"(r11_io)
        :
        : "rcx", "rdx", "r8", "r9", "r10",
          "xmm0", "xmm1", "xmm2", "xmm3", "xmm4", "xmm5", "xmm6", "xmm7",
          "xmm8", "xmm9", "xmm10", "xmm11", "xmm12", "xmm13", "xmm14", "xmm15",
          "memory", "cc"
    );
    return rax_out;
#else
    (void)entry_fn;
    (void)frame_slots;
    return 0;
#endif
}
