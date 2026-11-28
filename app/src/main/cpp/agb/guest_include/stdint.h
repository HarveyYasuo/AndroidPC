/*
 * Freestanding <stdint.h> for the AGB glibc guest.
 *
 * The guest artifacts are cross-compiled against glibc but must not need a
 * glibc sysroot (no libc6-dev on the build host). These headers only declare
 * the fixed-width integer types the guest needs; the definitions match
 * aarch64 lp64 exactly.
 */
#ifndef AGB_GUEST_STDINT_H
#define AGB_GUEST_STDINT_H

typedef signed char int8_t;
typedef unsigned char uint8_t;
typedef short int16_t;
typedef unsigned short uint16_t;
typedef int int32_t;
typedef unsigned int uint32_t;
typedef long int64_t;
typedef unsigned long uint64_t;

typedef long intptr_t;
typedef unsigned long uintptr_t;
typedef long intmax_t;
typedef unsigned long uintmax_t;

#define INT8_MIN (-128)
#define INT8_MAX 127
#define UINT8_MAX 255u
#define INT16_MIN (-32768)
#define INT16_MAX 32767
#define UINT16_MAX 65535u
#define INT32_MIN (-2147483647 - 1)
#define INT32_MAX 2147483647
#define UINT32_MAX 4294967295u
#define INT64_MIN (-9223372036854775807L - 1)
#define INT64_MAX 9223372036854775807L
#define UINT64_MAX 18446744073709551615UL

#define INT32_C(v) v
#define UINT32_C(v) v##U
#define INT64_C(v) v##L
#define UINT64_C(v) v##UL

#endif /* AGB_GUEST_STDINT_H */
