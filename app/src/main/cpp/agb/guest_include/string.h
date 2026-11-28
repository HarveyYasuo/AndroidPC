/*
 * Freestanding <string.h> for the AGB glibc guest (see stdint.h).
 *
 * Only declarations: the definitions come from the guest's glibc at runtime.
 */
#ifndef AGB_GUEST_STRING_H
#define AGB_GUEST_STRING_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

void *memcpy(void *dst, const void *src, size_t len);
void *memmove(void *dst, const void *src, size_t len);
void *memset(void *dst, int value, size_t len);
int memcmp(const void *a, const void *b, size_t len);
size_t strlen(const char *s);
int strcmp(const char *a, const char *b);
int strncmp(const char *a, const char *b, size_t len);

#ifdef __cplusplus
}
#endif

#endif /* AGB_GUEST_STRING_H */
