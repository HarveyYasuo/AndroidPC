/* Host-side checks for the AGB SPIR-V scanner.
 *
 * Build (Windows, winlibs mingw):
 *   gcc -I app/src/main/cpp/agb scripts/qa/agb_spirv_test.c \
 *       app/src/main/cpp/agb/agb_spirv.c -o agb_spirv_test.exe
 */
#include <stdio.h>
#include <string.h>

#include "agb_spirv.h"

static const uint32_t clip_used[] = {
    0x07230203u, 0x00010000u, 0u, 5u, 0u,
    0x00020011u, 32u,
    0x00040047u, 1u, 11u, 7u,
    0x00040020u, 2u, 3u, 3u,
    0x00030016u, 3u, 32u,
    0x0004003Bu, 2u, 1u, 3u,
    0x0004002Bu, 3u, 4u, 0x3F800000u,
    0x0003003Eu, 1u, 4u,
};

static const uint32_t clip_declared_only[] = {
    0x07230203u, 0x00010000u, 0u, 5u, 0u,
    0x00020011u, 32u,
    0x00040047u, 1u, 11u, 7u,
    0x00040020u, 2u, 3u, 3u,
    0x00030016u, 3u, 32u,
    0x0004003Bu, 2u, 1u, 3u,
};

static const uint32_t plain[] = {
    0x07230203u, 0x00010000u, 0u, 2u, 0u,
    0x00030016u, 1u, 32u,
};

static int check(const char *name, const uint32_t *code, size_t size,
                 uint32_t declared, uint32_t used) {
    agb_spirv_usage u;
    int rc = agb_spirv_scan(code, size, &u);
    if (rc != 0) {
        printf("FAIL %s: scan rc=%d\n", name, rc);
        return 1;
    }
    if (u.declared_builtin != declared || u.used != used) {
        printf("FAIL %s: declared=0x%x used=0x%x (expected 0x%x / 0x%x)\n",
               name, u.declared_builtin, u.used, declared, used);
        return 1;
    }
    printf("ok %s: declared=%s used=%s transformable=%s\n", name,
           agb_spirv_bits_name(u.declared_builtin),
           agb_spirv_bits_name(u.used),
           agb_spirv_bits_name(u.transformable));
    return 0;
}

int main(void) {
    int failures = 0;
    agb_spirv_usage u;

    failures += check("clip used", clip_used, sizeof(clip_used),
                      AGB_SPV_CLIP, AGB_SPV_CLIP);
    failures += check("clip declared only", clip_declared_only,
                      sizeof(clip_declared_only), AGB_SPV_CLIP, 0);
    failures += check("no clip", plain, sizeof(plain), 0, 0);

    if (agb_spirv_scan(plain, 8, &u) != -1) {
        printf("FAIL truncated header accepted\n");
        failures++;
    } else {
        printf("ok truncated header rejected\n");
    }
    {
        uint32_t bad[7];
        memcpy(bad, plain, sizeof(bad));
        bad[0] = 0x12345678u;
        if (agb_spirv_scan(bad, sizeof(bad), &u) != -1) {
            printf("FAIL bad magic accepted\n");
            failures++;
        } else {
            printf("ok bad magic rejected\n");
        }
    }

    printf("result=%s failures=%d\n", failures ? "FAIL" : "ok", failures);
    return failures ? 1 : 0;
}
