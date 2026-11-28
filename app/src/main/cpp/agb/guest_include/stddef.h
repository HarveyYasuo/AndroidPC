/*
 * Freestanding <stddef.h> for the AGB glibc guest (see stdint.h).
 */
#ifndef AGB_GUEST_STDDEF_H
#define AGB_GUEST_STDDEF_H

typedef unsigned long size_t;
typedef long ptrdiff_t;
typedef long ssize_t;

#ifndef NULL
#define NULL ((void *) 0)
#endif

#define offsetof(type, member) __builtin_offsetof(type, member)

#endif /* AGB_GUEST_STDDEF_H */
