/*
 * BC texture virtualization, host side.
 *
 * The driver exposes no BC format, so a BC image is created as an ordinary
 * RGBA/RG/RGBA16F image of the same pixel count and the guest's BC blocks are
 * decoded into it at upload time. Sampling needs no shader change: a Vulkan
 * sampled image carries no format, so the shader reads the replacement format.
 *
 * Decoding uses the vendored bcdec (Unlicense) which covers BC1-BC7 with no
 * allocation and no C++ requirement, matching this C-only module.
 */
#ifndef AGB_BC_H
#define AGB_BC_H

#include <stddef.h>
#include <stdint.h>
#include <vulkan/vulkan.h>

typedef enum agb_bc_kind {
    AGB_BC_KIND_NONE = 0,
    AGB_BC_KIND_RGBA8,        /* 4 bytes/px, RGBA source */
    AGB_BC_KIND_R8,           /* 1 byte/px  */
    AGB_BC_KIND_R8G8,         /* 2 bytes/px */
    AGB_BC_KIND_R8_TO_RGBA8,  /* 1 byte/px expanded to RGBA8 */
    AGB_BC_KIND_RG8_TO_RGBA8, /* 2 bytes/px expanded to RGBA8 */
    AGB_BC_KIND_RGBA16F       /* 8 bytes/px, BC6H HDR */
} agb_bc_kind;

typedef struct agb_bc_plan {
    VkFormat target;
    uint32_t block_bytes;
    uint32_t bpp;
    uint32_t kind;
    uint32_t is_signed;
} agb_bc_plan;

/* Fills the replacement-format table and runs the decoder self-test.
 * Returns 0 when at least one format is usable. */
int agb_bc_init(VkPhysicalDevice physical);

/* 1 and the plan when `format` is a BC format this host can reproduce. */
int agb_bc_plan_for(VkFormat format, agb_bc_plan *plan);

/* Bitmask of formats whose decoder passed the self-test (AGB_BC_BIT_*). */
uint32_t agb_bc_verified_mask(void);

/* 1 when the format is any BC format (implemented or not). */
int agb_bc_is_bc(VkFormat format);

/* Decodes a tightly packed block grid into tightly packed target pixels.
 * width/height are texels and must be multiples of 4. */
int agb_bc_decode_image(const agb_bc_plan *plan, VkFormat format,
                        const void *src, uint32_t width, uint32_t height,
                        void *dst, uint32_t dst_pitch);

/* Fills `why` with the first failure, empty on success. */
int agb_bc_selftest(char *why, size_t cap);

#endif /* AGB_BC_H */
