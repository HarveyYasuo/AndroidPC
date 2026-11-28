/*
 * BC texture virtualization implementation.
 *
 * The replacement format is chosen once, from what the driver can really
 * sample and receive through a transfer, with a wider fallback when the
 * one/two-channel form is unavailable. BC6H is decoded to RGBA16F so HDR
 * values survive; it is never rounded to an LDR format.
 */
#include <android/log.h>
#include <stdio.h>
#include <string.h>

#include "agb_bc.h"
#include "agb_protocol.h"

#define BCDEC_BC4BC5_PRECISE
#define BCDEC_IMPLEMENTATION
#include "bcdec.h"

#define TAG "AndroidPC-AGBHost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static agb_bc_plan g_plan[VK_FORMAT_BC7_SRGB_BLOCK + 1];
static uint32_t g_verified;
static int g_ready;

static uint32_t bit_for(VkFormat format) {
    switch (format) {
        case VK_FORMAT_BC1_RGB_UNORM_BLOCK:
        case VK_FORMAT_BC1_RGB_SRGB_BLOCK:
        case VK_FORMAT_BC1_RGBA_UNORM_BLOCK:
        case VK_FORMAT_BC1_RGBA_SRGB_BLOCK: return AGB_BC_BIT_BC1;
        case VK_FORMAT_BC2_UNORM_BLOCK:
        case VK_FORMAT_BC2_SRGB_BLOCK: return AGB_BC_BIT_BC2;
        case VK_FORMAT_BC3_UNORM_BLOCK:
        case VK_FORMAT_BC3_SRGB_BLOCK: return AGB_BC_BIT_BC3;
        case VK_FORMAT_BC4_UNORM_BLOCK:
        case VK_FORMAT_BC4_SNORM_BLOCK: return AGB_BC_BIT_BC4;
        case VK_FORMAT_BC5_UNORM_BLOCK:
        case VK_FORMAT_BC5_SNORM_BLOCK: return AGB_BC_BIT_BC5;
        case VK_FORMAT_BC6H_UFLOAT_BLOCK:
        case VK_FORMAT_BC6H_SFLOAT_BLOCK: return AGB_BC_BIT_BC6H;
        case VK_FORMAT_BC7_UNORM_BLOCK:
        case VK_FORMAT_BC7_SRGB_BLOCK: return AGB_BC_BIT_BC7;
        default: return 0;
    }
}

int agb_bc_is_bc(VkFormat format) {
    return bit_for(format) != 0;
}

static int supports(VkPhysicalDevice physical, VkFormat format) {
    VkFormatProperties props;
    VkFormatFeatureFlags need = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
                                VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
    memset(&props, 0, sizeof(props));
    vkGetPhysicalDeviceFormatProperties(physical, format, &props);
    return (props.optimalTilingFeatures & need) == need;
}

static void set_plan(VkFormat format, VkFormat target, uint32_t block_bytes,
                     uint32_t bpp, uint32_t kind, uint32_t is_signed) {
    agb_bc_plan *p = &g_plan[format];
    p->target = target;
    p->block_bytes = block_bytes;
    p->bpp = bpp;
    p->kind = kind;
    p->is_signed = is_signed;
}

/* Picks a replacement format for a compressed format. */

int agb_bc_init(VkPhysicalDevice physical) {
    VkFormat rgba8 = VK_FORMAT_R8G8B8A8_UNORM;
    VkFormat rgba8_srgb = VK_FORMAT_R8G8B8A8_SRGB;
    VkFormat rgba8_snorm = VK_FORMAT_R8G8B8A8_SNORM;
    VkFormat rgba16f = VK_FORMAT_R16G16B16A16_SFLOAT;

    memset(g_plan, 0, sizeof(g_plan));
    g_verified = 0;
    g_ready = 0;
    if (!physical) return -1;

    if (supports(physical, rgba8)) {
        set_plan(VK_FORMAT_BC1_RGB_UNORM_BLOCK, rgba8, 8, 4, AGB_BC_KIND_RGBA8, 0);
        set_plan(VK_FORMAT_BC1_RGBA_UNORM_BLOCK, rgba8, 8, 4, AGB_BC_KIND_RGBA8, 0);
        set_plan(VK_FORMAT_BC2_UNORM_BLOCK, rgba8, 16, 4, AGB_BC_KIND_RGBA8, 0);
        set_plan(VK_FORMAT_BC3_UNORM_BLOCK, rgba8, 16, 4, AGB_BC_KIND_RGBA8, 0);
        set_plan(VK_FORMAT_BC7_UNORM_BLOCK, rgba8, 16, 4, AGB_BC_KIND_RGBA8, 0);
    }
    if (supports(physical, rgba8_srgb)) {
        set_plan(VK_FORMAT_BC1_RGB_SRGB_BLOCK, rgba8_srgb, 8, 4, AGB_BC_KIND_RGBA8, 0);
        set_plan(VK_FORMAT_BC1_RGBA_SRGB_BLOCK, rgba8_srgb, 8, 4, AGB_BC_KIND_RGBA8, 0);
        set_plan(VK_FORMAT_BC2_SRGB_BLOCK, rgba8_srgb, 16, 4, AGB_BC_KIND_RGBA8, 0);
        set_plan(VK_FORMAT_BC3_SRGB_BLOCK, rgba8_srgb, 16, 4, AGB_BC_KIND_RGBA8, 0);
        set_plan(VK_FORMAT_BC7_SRGB_BLOCK, rgba8_srgb, 16, 4, AGB_BC_KIND_RGBA8, 0);
    }
    if (supports(physical, VK_FORMAT_R8_UNORM)) {
        set_plan(VK_FORMAT_BC4_UNORM_BLOCK, VK_FORMAT_R8_UNORM, 8, 1, AGB_BC_KIND_R8, 0);
    } else if (supports(physical, rgba8)) {
        set_plan(VK_FORMAT_BC4_UNORM_BLOCK, rgba8, 8, 4, AGB_BC_KIND_R8_TO_RGBA8, 0);
    }
    if (supports(physical, VK_FORMAT_R8G8_UNORM)) {
        set_plan(VK_FORMAT_BC5_UNORM_BLOCK, VK_FORMAT_R8G8_UNORM, 16, 2, AGB_BC_KIND_R8G8, 0);
    } else if (supports(physical, rgba8)) {
        set_plan(VK_FORMAT_BC5_UNORM_BLOCK, rgba8, 16, 4, AGB_BC_KIND_RG8_TO_RGBA8, 0);
    }
    if (supports(physical, VK_FORMAT_R8_SNORM)) {
        set_plan(VK_FORMAT_BC4_SNORM_BLOCK, VK_FORMAT_R8_SNORM, 8, 1, AGB_BC_KIND_R8, 1);
    } else if (supports(physical, rgba8_snorm)) {
        set_plan(VK_FORMAT_BC4_SNORM_BLOCK, rgba8_snorm, 8, 4, AGB_BC_KIND_R8_TO_RGBA8, 1);
    }
    if (supports(physical, VK_FORMAT_R8G8_SNORM)) {
        set_plan(VK_FORMAT_BC5_SNORM_BLOCK, VK_FORMAT_R8G8_SNORM, 16, 2, AGB_BC_KIND_R8G8, 1);
    } else if (supports(physical, rgba8_snorm)) {
        set_plan(VK_FORMAT_BC5_SNORM_BLOCK, rgba8_snorm, 16, 4, AGB_BC_KIND_RG8_TO_RGBA8, 1);
    }
    if (supports(physical, rgba16f)) {
        set_plan(VK_FORMAT_BC6H_UFLOAT_BLOCK, rgba16f, 16, 8, AGB_BC_KIND_RGBA16F, 0);
        set_plan(VK_FORMAT_BC6H_SFLOAT_BLOCK, rgba16f, 16, 8, AGB_BC_KIND_RGBA16F, 1);
    }

    g_ready = 1;
    {
        uint32_t plan_mask = 0;
        char why[160];
        if (g_plan[VK_FORMAT_BC1_RGBA_UNORM_BLOCK].target) plan_mask |= AGB_BC_BIT_BC1;
        if (g_plan[VK_FORMAT_BC2_UNORM_BLOCK].target) plan_mask |= AGB_BC_BIT_BC2;
        if (g_plan[VK_FORMAT_BC3_UNORM_BLOCK].target) plan_mask |= AGB_BC_BIT_BC3;
        if (g_plan[VK_FORMAT_BC4_UNORM_BLOCK].target) plan_mask |= AGB_BC_BIT_BC4;
        if (g_plan[VK_FORMAT_BC5_UNORM_BLOCK].target) plan_mask |= AGB_BC_BIT_BC5;
        if (g_plan[VK_FORMAT_BC6H_UFLOAT_BLOCK].target) plan_mask |= AGB_BC_BIT_BC6H;
        if (g_plan[VK_FORMAT_BC7_UNORM_BLOCK].target) plan_mask |= AGB_BC_BIT_BC7;
        if (agb_bc_selftest(why, sizeof(why)) == 0) {
            /* Only the formats with a real replacement plan are verified; the
               global textureCompressionBC feature still needs all seven. */
            g_verified = plan_mask;
        } else {
            LOGI("bc self-test failed: %s", why);
            g_verified = 0;
        }
    }
    LOGI("bc plans: bc1=%d bc2=%d bc3=%d bc4=%d bc5=%d bc6h=%d bc7=%d verified=0x%X",
         g_plan[VK_FORMAT_BC1_RGBA_UNORM_BLOCK].target != 0,
         g_plan[VK_FORMAT_BC2_UNORM_BLOCK].target != 0,
         g_plan[VK_FORMAT_BC3_UNORM_BLOCK].target != 0,
         g_plan[VK_FORMAT_BC4_UNORM_BLOCK].target != 0,
         g_plan[VK_FORMAT_BC5_UNORM_BLOCK].target != 0,
         g_plan[VK_FORMAT_BC6H_UFLOAT_BLOCK].target != 0,
         g_plan[VK_FORMAT_BC7_UNORM_BLOCK].target != 0, g_verified);
    return 0;
}

int agb_bc_plan_for(VkFormat format, agb_bc_plan *plan) {
    if (!g_ready || !plan || (uint32_t) format > VK_FORMAT_BC7_SRGB_BLOCK) return 0;
    if (!g_plan[format].target || !g_plan[format].kind) return 0;
    *plan = g_plan[format];
    return 1;
}

uint32_t agb_bc_verified_mask(void) {
    return g_verified;
}

static void decode_block(const agb_bc_plan *plan, VkFormat format,
                         const void *block, uint8_t *dst, int pitch) {
    switch (plan->kind) {
        case AGB_BC_KIND_RGBA8:
            if (format == VK_FORMAT_BC1_RGB_UNORM_BLOCK ||
                format == VK_FORMAT_BC1_RGB_SRGB_BLOCK ||
                format == VK_FORMAT_BC1_RGBA_UNORM_BLOCK ||
                format == VK_FORMAT_BC1_RGBA_SRGB_BLOCK) {
                bcdec_bc1(block, dst, pitch);
            } else if (format == VK_FORMAT_BC2_UNORM_BLOCK ||
                       format == VK_FORMAT_BC2_SRGB_BLOCK) {
                bcdec_bc2(block, dst, pitch);
            } else if (format == VK_FORMAT_BC3_UNORM_BLOCK ||
                       format == VK_FORMAT_BC3_SRGB_BLOCK) {
                bcdec_bc3(block, dst, pitch);
            } else {
                bcdec_bc7(block, dst, pitch);
            }
            break;
        case AGB_BC_KIND_R8:
            bcdec_bc4(block, dst, pitch, (int) plan->is_signed);
            break;
        case AGB_BC_KIND_R8G8:
            bcdec_bc5(block, dst, pitch, (int) plan->is_signed);
            break;
        case AGB_BC_KIND_R8_TO_RGBA8: {
            uint8_t tmp[4][4];
            int y, x;
            bcdec_bc4(block, tmp, 4, (int) plan->is_signed);
            for (y = 0; y < 4; ++y) {
                uint8_t *out = dst + (size_t) y * (size_t) pitch;
                for (x = 0; x < 4; ++x) {
                    uint8_t v = tmp[y][x];
                    out[x * 4 + 0] = v;
                    out[x * 4 + 1] = v;
                    out[x * 4 + 2] = v;
                    out[x * 4 + 3] = plan->is_signed ? 127u : 255u;
                }
            }
            break;
        }
        case AGB_BC_KIND_RG8_TO_RGBA8: {
            uint8_t tmp[4][8];
            int y, x;
            bcdec_bc5(block, tmp, 8, (int) plan->is_signed);
            for (y = 0; y < 4; ++y) {
                uint8_t *out = dst + (size_t) y * (size_t) pitch;
                for (x = 0; x < 4; ++x) {
                    out[x * 4 + 0] = tmp[y][x * 2 + 0];
                    out[x * 4 + 1] = tmp[y][x * 2 + 1];
                    out[x * 4 + 2] = 0;
                    out[x * 4 + 3] = plan->is_signed ? 127u : 255u;
                }
            }
            break;
        }
        case AGB_BC_KIND_RGBA16F: {
            uint16_t tmp[4][12]; /* RGB halfs, 4 pixels */
            int y, x;
            bcdec_bc6h_half(block, tmp, 12, (int) plan->is_signed);
            for (y = 0; y < 4; ++y) {
                uint16_t *out = (uint16_t *) (dst + (size_t) y * (size_t) pitch);
                for (x = 0; x < 4; ++x) {
                    out[x * 4 + 0] = tmp[y][x * 3 + 0];
                    out[x * 4 + 1] = tmp[y][x * 3 + 1];
                    out[x * 4 + 2] = tmp[y][x * 3 + 2];
                    out[x * 4 + 3] = 0x3C00u; /* 1.0 */
                }
            }
            break;
        }
        default:
            break;
    }
}

int agb_bc_decode_image(const agb_bc_plan *plan, VkFormat format,
                        const void *src, uint32_t width, uint32_t height,
                        void *dst, uint32_t dst_pitch) {
    uint32_t blocks_x, blocks_y, bx, by;
    const uint8_t *in = (const uint8_t *) src;
    uint8_t *out = (uint8_t *) dst;
    if (!plan || !plan->kind || !src || !dst) return -1;
    if ((width & 3u) || (height & 3u) || !width || !height) return -1;
    blocks_x = width / 4u;
    blocks_y = height / 4u;
    for (by = 0; by < blocks_y; ++by) {
        for (bx = 0; bx < blocks_x; ++bx) {
            const void *block = in + ((size_t) by * blocks_x + bx) * plan->block_bytes;
            uint8_t *pixel = out + (size_t) (by * 4) * dst_pitch + (size_t) (bx * 4) * plan->bpp;
            decode_block(plan, format, block, pixel, (int) dst_pitch);
        }
    }
    return 0;
}

/* ------------------------------------------------------------- self-test -- */

static int expect_px(const uint8_t *px, int r, int g, int b, int a, int tol) {
    int dr = (int) px[0] - r, dg = (int) px[1] - g, db = (int) px[2] - b, da = (int) px[3] - a;
    return (dr <= tol && dr >= -tol && dg <= tol && dg >= -tol &&
            db <= tol && db >= -tol && da <= tol && da >= -tol);
}

int agb_bc_selftest(char *why, size_t cap) {
    uint8_t out[16 * 4];
    uint8_t block[16];
    agb_bc_plan plan;
    if (why && cap) why[0] = '\0';
    memset(block, 0, sizeof(block));

    /* BC1: 565 red endpoint, blue endpoint, all indices 0 -> red. */
    if (agb_bc_plan_for(VK_FORMAT_BC1_RGBA_UNORM_BLOCK, &plan)) {
        uint8_t bc1[8] = { 0x00, 0xF8, 0x1F, 0x00, 0x00, 0x00, 0x00, 0x00 };
        memset(out, 0, sizeof(out));
        decode_block(&plan, VK_FORMAT_BC1_RGBA_UNORM_BLOCK, bc1, out, 16);
        if (!expect_px(out, 255, 0, 0, 255, 1)) {
            if (why && cap) snprintf(why, cap, "bc1 got %u,%u,%u,%u", out[0], out[1], out[2], out[3]);
            return -1;
        }
    }

    /* BC2: explicit 4-bit alpha all 0xF, same red colour block. */
    if (agb_bc_plan_for(VK_FORMAT_BC2_UNORM_BLOCK, &plan)) {
        uint8_t bc2[16];
        memset(bc2, 0, sizeof(bc2));
        memset(bc2, 0xFF, 8); /* explicit 4-bit alpha, all opaque */
        bc2[8] = 0x00; bc2[9] = 0xF8; bc2[10] = 0x1F; bc2[11] = 0x00;
        memset(out, 0, sizeof(out));
        decode_block(&plan, VK_FORMAT_BC2_UNORM_BLOCK, bc2, out, 16);
        if (!expect_px(out, 255, 0, 0, 255, 1)) {
            if (why && cap) snprintf(why, cap, "bc2 got %u,%u,%u,%u", out[0], out[1], out[2], out[3]);
            return -1;
        }
    }

    /* BC3: smooth alpha a0=255, a1=0, all indices 0 -> 255. */
    if (agb_bc_plan_for(VK_FORMAT_BC3_UNORM_BLOCK, &plan)) {
        uint8_t bc3[16];
        memset(bc3, 0, sizeof(bc3));
        bc3[0] = 0xFF; bc3[1] = 0x00;
        bc3[8] = 0x00; bc3[9] = 0xF8; bc3[10] = 0x1F; bc3[11] = 0x00;
        memset(out, 0, sizeof(out));
        decode_block(&plan, VK_FORMAT_BC3_UNORM_BLOCK, bc3, out, 16);
        if (!expect_px(out, 255, 0, 0, 255, 1)) {
            if (why && cap) snprintf(why, cap, "bc3 got %u,%u,%u,%u", out[0], out[1], out[2], out[3]);
            return -1;
        }
    }

    /* BC4: a0=255, a1=0, index 0 -> 255. */
    if (agb_bc_plan_for(VK_FORMAT_BC4_UNORM_BLOCK, &plan)) {
        uint8_t bc4[8] = { 0xFF, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00 };
        memset(out, 0, sizeof(out));
        decode_block(&plan, VK_FORMAT_BC4_UNORM_BLOCK, bc4, out, (int) plan.bpp);
        if (out[0] != 255) {
            if (why && cap) snprintf(why, cap, "bc4 got %u", out[0]);
            return -1;
        }
    }

    /* BC5: both channels 255. */
    if (agb_bc_plan_for(VK_FORMAT_BC5_UNORM_BLOCK, &plan)) {
        uint8_t bc5[16];
        memset(bc5, 0, sizeof(bc5));
        bc5[0] = 0xFF; bc5[1] = 0x00;
        bc5[8] = 0xFF; bc5[9] = 0x00;
        memset(out, 0, sizeof(out));
        decode_block(&plan, VK_FORMAT_BC5_UNORM_BLOCK, bc5, out, (int) plan.bpp);
        if (out[0] != 255 || out[1] != 255) {
            if (why && cap) snprintf(why, cap, "bc5 got %u,%u", out[0], out[1]);
            return -1;
        }
    }

    /* BC6H: an all-zero block is a legal mode-0 block with zero endpoints,
       so every channel must decode to +0.0, not NaN/Inf. */
    if (agb_bc_plan_for(VK_FORMAT_BC6H_UFLOAT_BLOCK, &plan)) {
        uint16_t half[16 * 4];
        memset(half, 0xAA, sizeof(half));
        memset(block, 0, sizeof(block));
        decode_block(&plan, VK_FORMAT_BC6H_UFLOAT_BLOCK, block, (uint8_t *) half, 32);
        for (int i = 0; i < 16; ++i) {
            for (int c = 0; c < 3; ++c) {
                uint16_t v = half[i * 4 + c];
                if ((v & 0x7C00u) == 0x7C00u) {
                    if (why && cap) snprintf(why, cap, "bc6h not finite at %d,%d: 0x%04X", i, c, v);
                    return -1;
                }
            }
            if (half[i * 4 + 3] != 0x3C00u) {
                if (why && cap) snprintf(why, cap, "bc6h alpha lost at %d", i);
                return -1;
            }
        }
    }

    /* BC7: an all-0xFF block selects mode 0 with maximum endpoints and all
       indices 1, which decodes to opaque white. */
    if (agb_bc_plan_for(VK_FORMAT_BC7_UNORM_BLOCK, &plan)) {
        memset(block, 0xFF, sizeof(block));
        memset(out, 0, sizeof(out));
        decode_block(&plan, VK_FORMAT_BC7_UNORM_BLOCK, block, out, 16);
        if (!expect_px(out, 255, 255, 255, 255, 2)) {
            if (why && cap) snprintf(why, cap, "bc7 got %u,%u,%u,%u", out[0], out[1], out[2], out[3]);
            return -1;
        }
    }

    return 0;
}
