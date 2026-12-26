package com.nexustools.jitdynamo.plugin.compiler.ccpp

/**
 * Curated deterministic virtual header map for sandboxed C/C++ plugin compilation.
 *
 * Intentionally excludes host OS and libc headers such as `<cstdio>`, `<fstream>`, and `<thread>`.
 */
object SandboxedCppHeaders {
    private const val CSTDINTH = """
#pragma once
typedef signed char int8_t;
typedef unsigned char uint8_t;
typedef short int16_t;
typedef unsigned short uint16_t;
typedef int int32_t;
typedef unsigned int uint32_t;
typedef long long int64_t;
typedef unsigned long long uint64_t;
typedef long long intptr_t;
typedef unsigned long long uintptr_t;
"""

    private const val CSTDDEFH = """
#pragma once
typedef unsigned long long size_t;
typedef long long ptrdiff_t;
#define NULL 0
"""

    private const val CMATHH = """
#pragma once
double fabs(double x);
double sqrt(double x);
double sin(double x);
double cos(double x);
double tan(double x);
double floor(double x);
double ceil(double x);
double pow(double x, double y);
double fmod(double x, double y);
"""

    private const val CSTRINGH = """
#pragma once
#include <cstddef>
void* memcpy(void* dst, const void* src, size_t n);
void* memmove(void* dst, const void* src, size_t n);
void* memset(void* dst, int value, size_t n);
int memcmp(const void* a, const void* b, size_t n);
size_t strlen(const char* s);
int strcmp(const char* a, const char* b);
"""

    private const val ALGORITHMH = """
#pragma once
template <typename T>
inline T min(T a, T b) { return a < b ? a : b; }
template <typename T>
inline T max(T a, T b) { return a > b ? a : b; }
template <typename T>
inline T clamp(T value, T lo, T hi) {
    return value < lo ? lo : (value > hi ? hi : value);
}
"""

    private const val ARRAYH = """
#pragma once
#include <cstddef>
template <typename T, size_t N>
struct array {
    T data[N];
    size_t size() const { return N; }
};
"""

    private const val SPAN_VIEWH = """
#pragma once
#include <cstddef>
template <typename T>
struct span_view {
    const T* ptr;
    size_t len;
    size_t size() const { return len; }
    const T* data() const { return ptr; }
};
"""

    private const val HOST_SDK_HPP = """
#pragma once
#include <cstdint>
#include <cstddef>

namespace host {
    namespace log {
        int64_t info(int64_t msg_ptr, int64_t msg_len);
        int64_t warn(int64_t msg_ptr, int64_t msg_len);
        int64_t error(int64_t msg_ptr, int64_t msg_len);
    }
    namespace arena {
        int64_t alloc(int64_t size, int64_t align);
        int64_t read_i64(int64_t offset);
        void write_i64(int64_t offset, int64_t value);
    }
    namespace io {
        int64_t call(int64_t cap_id, int64_t op_id, int64_t req_off, int64_t req_len, int64_t resp_off, int64_t resp_cap);
    }
}
"""

    private val headers: Map<String, String> = mapOf(
        "cstdint" to CSTDINTH,
        "stdint.h" to CSTDINTH,
        "cstddef" to CSTDDEFH,
        "stddef.h" to CSTDDEFH,
        "cmath" to CMATHH,
        "math.h" to CMATHH,
        "cstring" to CSTRINGH,
        "string.h" to CSTRINGH,
        "algorithm" to ALGORITHMH,
        "array" to ARRAYH,
        "span_view" to SPAN_VIEWH,
        "host_sdk.hpp" to HOST_SDK_HPP
    )

    val blockedHeaders: Set<String> = setOf(
        "cstdio", "stdio.h",
        "fstream", "iostream", "sstream",
        "thread", "mutex", "condition_variable", "future",
        "filesystem", "unistd.h", "windows.h", "sys/socket.h", "netdb.h"
    )

    val supportedHeaderNames: Set<String>
        get() = headers.keys

    fun contains(headerName: String): Boolean = headers.containsKey(headerName)

    fun isBlocked(headerName: String): Boolean = headerName in blockedHeaders

    fun resolve(headerName: String, isSystemInclude: Boolean = true): String? {
        if (isBlocked(headerName)) {
            return null
        }
        return headers[headerName]
    }
}
