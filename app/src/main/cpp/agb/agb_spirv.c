#include <string.h>

#include "agb_spirv.h"

extern void *calloc(size_t count, size_t size);
extern void free(void *ptr);

#define SPV_MAGIC 0x07230203u

#define SPV_OP_NAME 5u
#define SPV_OP_ENTRY_POINT 15u
#define SPV_OP_CAPABILITY 17u
#define SPV_OP_TYPE_STRUCT 30u
#define SPV_OP_TYPE_POINTER 32u
#define SPV_OP_VARIABLE 59u
#define SPV_OP_DECORATE 71u
#define SPV_OP_MEMBER_DECORATE 72u

#define SPV_DECORATION_BUILTIN 11u
#define SPV_BUILTIN_CLIP_DISTANCE 7u
#define SPV_BUILTIN_CULL_DISTANCE 8u
#define SPV_CAPABILITY_CLIP_DISTANCE 32u
#define SPV_CAPABILITY_CULL_DISTANCE 33u

/* Metadata instructions whose operands are not runtime uses of a variable. */
static int is_metadata_op(uint32_t opcode) {
    switch (opcode) {
        case SPV_OP_NAME:
        case SPV_OP_ENTRY_POINT:
        case SPV_OP_DECORATE:
        case SPV_OP_MEMBER_DECORATE:
        case SPV_OP_VARIABLE:
        case 6u:  /* OpMemberName */
        case 7u:  /* OpString */
        case 8u:  /* OpLine */
        case 2u:  /* OpSourceExtension */
        case 3u:  /* OpSource */
        case 4u:  /* OpSourceContinued */
            return 1;
        default:
            return 0;
    }
}

int agb_spirv_scan(const void *code, size_t size, agb_spirv_usage *out) {
    const uint32_t *words = (const uint32_t *) code;
    size_t count, i;
    uint32_t bound, j;
    uint8_t *var_clip = NULL, *var_cull = NULL;
    uint8_t *id_clip = NULL, *id_cull = NULL;
    uint64_t *member_clip = NULL, *member_cull = NULL;
    uint32_t *pointee = NULL;
    uint8_t *var_seen = NULL;
    int result = -1;

    if (!out) return -1;
    memset(out, 0, sizeof(*out));
    if (!code || size < 5u * 4u || (size & 3u)) return -1;
    count = size / 4u;
    if (words[0] != SPV_MAGIC) return -1;
    bound = words[3];
    if (bound == 0 || bound > (1u << 20)) return -1;

    out->version = words[1];

    /* One slot per SPIR-V id. Bound is attacker-controlled but capped above;
       a shader larger than 4 MiB is rejected by the ICD anyway. */
    id_clip = (uint8_t *) calloc(bound, 1);
    id_cull = (uint8_t *) calloc(bound, 1);
    var_clip = (uint8_t *) calloc(bound, 1);
    var_cull = (uint8_t *) calloc(bound, 1);
    member_clip = (uint64_t *) calloc(bound, sizeof(uint64_t));
    member_cull = (uint64_t *) calloc(bound, sizeof(uint64_t));
    pointee = (uint32_t *) calloc(bound, sizeof(uint32_t));
    var_seen = (uint8_t *) calloc(bound, 1);
    if (!id_clip || !id_cull || !var_clip || !var_cull ||
        !member_clip || !member_cull || !pointee || !var_seen) {
        goto done;
    }

    /* Pass 1: header-level declarations, decorations and pointer types. */
    i = 5;
    while (i < count) {
        uint32_t inst = words[i];
        uint32_t opcode = inst & 0xFFFFu;
        uint32_t wc = inst >> 16;
        if (wc == 0 || i + wc > count) goto done;

        if (opcode == SPV_OP_CAPABILITY && wc >= 2) {
            uint32_t cap = words[i + 1];
            if (cap == SPV_CAPABILITY_CLIP_DISTANCE) out->declared_caps |= AGB_SPV_CLIP;
            if (cap == SPV_CAPABILITY_CULL_DISTANCE) out->declared_caps |= AGB_SPV_CULL;
        } else if (opcode == SPV_OP_DECORATE && wc >= 4 &&
                   words[i + 2] == SPV_DECORATION_BUILTIN) {
            uint32_t id = words[i + 1];
            uint32_t builtin = words[i + 3];
            if (id < bound) {
                if (builtin == SPV_BUILTIN_CLIP_DISTANCE) {
                    id_clip[id] = 1;
                    out->declared_builtin |= AGB_SPV_CLIP;
                } else if (builtin == SPV_BUILTIN_CULL_DISTANCE) {
                    id_cull[id] = 1;
                    out->declared_builtin |= AGB_SPV_CULL;
                }
            }
        } else if (opcode == SPV_OP_MEMBER_DECORATE && wc >= 5 &&
                   words[i + 3] == SPV_DECORATION_BUILTIN) {
            uint32_t id = words[i + 1];
            uint32_t member = words[i + 2];
            uint32_t builtin = words[i + 4];
            if (id < bound && member < 64) {
                if (builtin == SPV_BUILTIN_CLIP_DISTANCE) {
                    member_clip[id] |= 1ull << member;
                    out->declared_builtin |= AGB_SPV_CLIP;
                } else if (builtin == SPV_BUILTIN_CULL_DISTANCE) {
                    member_cull[id] |= 1ull << member;
                    out->declared_builtin |= AGB_SPV_CULL;
                }
            }
        } else if (opcode == SPV_OP_TYPE_POINTER && wc >= 4) {
            uint32_t id = words[i + 1];
            if (id < bound) pointee[id] = words[i + 3];
        }

        i += wc;
    }

    /* Pass 2: variables whose pointee struct (or id itself) carries a builtin. */
    i = 5;
    while (i < count) {
        uint32_t inst = words[i];
        uint32_t opcode = inst & 0xFFFFu;
        uint32_t wc = inst >> 16;
        if (wc == 0 || i + wc > count) goto done;
        if (opcode == SPV_OP_VARIABLE && wc >= 3) {
            uint32_t id = words[i + 2];
            uint32_t ptr_type = words[i + 1];
            if (id < bound) {
                var_seen[id] = 1;
                if (id_clip[id] || (ptr_type < bound && pointee[ptr_type] < bound &&
                                    member_clip[pointee[ptr_type]])) {
                    var_clip[id] = 1;
                }
                if (id_cull[id] || (ptr_type < bound && pointee[ptr_type] < bound &&
                                    member_cull[pointee[ptr_type]])) {
                    var_cull[id] = 1;
                }
            }
        }
        i += wc;
    }

    /* Pass 3: actual operand references. OpEntryPoint and names are metadata. */
    i = 5;
    while (i < count) {
        uint32_t inst = words[i];
        uint32_t opcode = inst & 0xFFFFu;
        uint32_t wc = inst >> 16;
        if (wc == 0 || i + wc > count) goto done;
        if (!is_metadata_op(opcode)) {
            for (j = 1; j < wc; ++j) {
                uint32_t operand = words[i + j];
                if (operand < bound && var_seen[operand]) {
                    if (var_clip[operand]) out->used |= AGB_SPV_CLIP;
                    if (var_cull[operand]) out->used |= AGB_SPV_CULL;
                }
            }
        }
        i += wc;
    }

    /* No clip/cull rewrite exists yet; keep the honest answer. */
    out->transformable = 0;
    result = 0;

done:
    free(id_clip);
    free(id_cull);
    free(var_clip);
    free(var_cull);
    free(member_clip);
    free(member_cull);
    free(pointee);
    free(var_seen);
    if (result != 0) memset(out, 0, sizeof(*out));
    return result;
}

const char *agb_spirv_bits_name(uint32_t bits) {
    bits &= AGB_SPV_CLIP | AGB_SPV_CULL;
    if (bits == (AGB_SPV_CLIP | AGB_SPV_CULL)) return "clip+cull";
    if (bits == AGB_SPV_CLIP) return "clip";
    if (bits == AGB_SPV_CULL) return "cull";
    return "none";
}
