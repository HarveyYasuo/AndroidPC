/*
 * Minimal SPIR-V capability/operation scan for the AGB bridge.
 *
 * The bridge must never drop an active shader operation because the physical
 * driver lacks a feature. This scanner answers three different questions:
 *
 *   declared : the module has OpCapability ClipDistance/CullDistance or a
 *              BuiltIn decoration, but may never touch the value.
 *   used     : an instruction really references the built-in variable
 *              (AccessChain/Load/Store/...), not just OpEntryPoint.
 *   transformable : the bridge knows how to rewrite the operation while
 *              preserving its meaning. Clip/cull distance is not yet in that
 *              set, so it is reported as "not reproducible" instead of being
 *              removed.
 *
 * It is deliberately a scanner, not a full validator: malformed instruction
 * lengths and headers are rejected, but name/decoration semantics are the
 * caller's responsibility. No instruction is modified here.
 */
#ifndef AGB_SPIRV_H
#define AGB_SPIRV_H

#include <stddef.h>
#include <stdint.h>

#define AGB_SPV_CLIP 0x1u
#define AGB_SPV_CULL 0x2u

typedef struct agb_spirv_usage {
    uint32_t version;        /* SPIR-V version word as stored (0x00010000 = 1.0) */
    uint32_t declared_caps;  /* OpCapability ClipDistance/CullDistance */
    uint32_t declared_builtin; /* BuiltIn decoration present (variable or member) */
    uint32_t used;           /* instruction operands reference the built-in */
    uint32_t transformable;  /* subset of `used` the bridge can rewrite */
} agb_spirv_usage;

/* Returns 0 on a well-formed module, -1 on a malformed header/instruction
 * stream. `out` is fully initialised on success. */
int agb_spirv_scan(const void *code, size_t size, agb_spirv_usage *out);

/* Human-readable name for the AGB_SPV_* bits, e.g. "clip" or "clip+cull". */
const char *agb_spirv_bits_name(uint32_t bits);

#endif /* AGB_SPIRV_H */
