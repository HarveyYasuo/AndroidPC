/*
 * ACV registry implementation.
 *
 * The table below is the bridge's honest answer to "what can this device do
 * for a D3D client". It is derived from the real VkPhysicalDeviceFeatures of
 * the driver plus the state of each virtual module, never from what the guest
 * would like to see.
 */
#include <android/log.h>
#include <stdio.h>
#include <string.h>

#include "agb_caps.h"

#define TAG "AndroidPC-AGBHost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

typedef struct cap_spec {
    uint32_t id;
    const char *name;
    uint32_t scope;
} cap_spec;

static const cap_spec k_caps[] = {
    { AGB_CAP_BC1, "textureCompressionBC1", AGB_ACV_SCOPE_BC },
    { AGB_CAP_BC2, "textureCompressionBC2", AGB_ACV_SCOPE_BC },
    { AGB_CAP_BC3, "textureCompressionBC3", AGB_ACV_SCOPE_BC },
    { AGB_CAP_BC4, "textureCompressionBC4", AGB_ACV_SCOPE_BC },
    { AGB_CAP_BC5, "textureCompressionBC5", AGB_ACV_SCOPE_BC },
    { AGB_CAP_BC6H, "textureCompressionBC6H", AGB_ACV_SCOPE_BC },
    { AGB_CAP_BC7, "textureCompressionBC7", AGB_ACV_SCOPE_BC },
    { AGB_CAP_TEXTURE_COMPRESSION_BC, "textureCompressionBC", AGB_ACV_SCOPE_BC },
    { AGB_CAP_DEPTH_CLAMP, "depthClamp", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_DEPTH_BIAS_CLAMP, "depthBiasClamp", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_FILL_MODE_NON_SOLID, "fillModeNonSolid", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_SHADER_CLIP_DISTANCE, "shaderClipDistance", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_SHADER_CULL_DISTANCE, "shaderCullDistance", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_PIPELINE_STATISTICS_QUERY, "pipelineStatisticsQuery", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_SAMPLER_ANISOTROPY, "samplerAnisotropy", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_OCCLUSION_QUERY_PRECISE, "occlusionQueryPrecise", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_INDEPENDENT_BLEND, "independentBlend", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_MULTI_VIEWPORT, "multiViewport", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_FULL_DRAW_INDEX_UINT32, "fullDrawIndexUint32", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_LOGIC_OP, "logicOp", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_SHADER_IMAGE_GATHER_EXTENDED, "shaderImageGatherExtended", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_VARIABLE_MULTISAMPLE_RATE, "variableMultisampleRate", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_DUAL_SRC_BLEND, "dualSrcBlend", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_IMAGE_CUBE_ARRAY, "imageCubeArray", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_DRAW_INDIRECT_FIRST_INSTANCE, "drawIndirectFirstInstance", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_FRAGMENT_STORES_AND_ATOMICS, "fragmentStoresAndAtomics", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_MULTI_DRAW_INDIRECT, "multiDrawIndirect", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_SHADER_FLOAT64, "shaderFloat64", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_SHADER_INT64, "shaderInt64", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_SHADER_STORAGE_IMAGE_READ_WITHOUT_FORMAT, "shaderStorageImageReadWithoutFormat", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_VERTEX_PIPELINE_STORES_AND_ATOMICS, "vertexPipelineStoresAndAtomics", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_GEOMETRY_SHADER, "geometryShader", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_TESSELLATION_SHADER, "tessellationShader", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_SHADER_DRAW_PARAMETERS, "shaderDrawParameters", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_HOST_QUERY_RESET, "hostQueryReset", AGB_ACV_SCOPE_SAMPLED },
    { AGB_CAP_TRANSFORM_FEEDBACK, "transformFeedback", AGB_ACV_SCOPE_SAMPLED },
};

static uint32_t native_state(int present) {
    return present ? AGB_CAP_NATIVE : AGB_CAP_UNSUPPORTED;
}

static uint32_t bc_state(uint32_t bc_mask, uint32_t bit) {
    return (bc_mask & bit) ? AGB_CAP_EMULATED_VERIFIED : AGB_CAP_UNSUPPORTED;
}

static uint32_t native_feature_state(const VkPhysicalDeviceFeatures *f, uint32_t id) {
    switch (id) {
        case AGB_CAP_DEPTH_CLAMP: return native_state(f->depthClamp);
        case AGB_CAP_DEPTH_BIAS_CLAMP: return native_state(f->depthBiasClamp);
        case AGB_CAP_FILL_MODE_NON_SOLID: return native_state(f->fillModeNonSolid);
        case AGB_CAP_SHADER_CLIP_DISTANCE: return native_state(f->shaderClipDistance);
        case AGB_CAP_SHADER_CULL_DISTANCE: return native_state(f->shaderCullDistance);
        case AGB_CAP_PIPELINE_STATISTICS_QUERY: return native_state(f->pipelineStatisticsQuery);
        case AGB_CAP_SAMPLER_ANISOTROPY: return native_state(f->samplerAnisotropy);
        case AGB_CAP_OCCLUSION_QUERY_PRECISE: return native_state(f->occlusionQueryPrecise);
        case AGB_CAP_INDEPENDENT_BLEND: return native_state(f->independentBlend);
        case AGB_CAP_MULTI_VIEWPORT: return native_state(f->multiViewport);
        case AGB_CAP_FULL_DRAW_INDEX_UINT32: return native_state(f->fullDrawIndexUint32);
        case AGB_CAP_LOGIC_OP: return native_state(f->logicOp);
        case AGB_CAP_SHADER_IMAGE_GATHER_EXTENDED: return native_state(f->shaderImageGatherExtended);
        case AGB_CAP_VARIABLE_MULTISAMPLE_RATE: return native_state(f->variableMultisampleRate);
        case AGB_CAP_DUAL_SRC_BLEND: return native_state(f->dualSrcBlend);
        case AGB_CAP_IMAGE_CUBE_ARRAY: return native_state(f->imageCubeArray);
        case AGB_CAP_DRAW_INDIRECT_FIRST_INSTANCE: return native_state(f->drawIndirectFirstInstance);
        case AGB_CAP_FRAGMENT_STORES_AND_ATOMICS: return native_state(f->fragmentStoresAndAtomics);
        case AGB_CAP_MULTI_DRAW_INDIRECT: return native_state(f->multiDrawIndirect);
        case AGB_CAP_SHADER_FLOAT64: return native_state(f->shaderFloat64);
        case AGB_CAP_SHADER_INT64: return native_state(f->shaderInt64);
        case AGB_CAP_SHADER_STORAGE_IMAGE_READ_WITHOUT_FORMAT:
            return native_state(f->shaderStorageImageReadWithoutFormat);
        case AGB_CAP_VERTEX_PIPELINE_STORES_AND_ATOMICS:
            return native_state(f->vertexPipelineStoresAndAtomics);
        case AGB_CAP_GEOMETRY_SHADER: return native_state(f->geometryShader);
        case AGB_CAP_TESSELLATION_SHADER: return native_state(f->tessellationShader);
        default: return AGB_CAP_UNSUPPORTED;
    }
}

void agb_caps_build(const VkPhysicalDeviceFeatures *native, uint32_t bc_mask,
                    uint32_t ext_flags, agb_acv_report *out) {
    uint32_t i;
    if (!out) return;
    memset(out, 0, sizeof(*out));
    out->version = AGB_ACV_VERSION;
    out->bc_format_mask = bc_mask;
    out->native_ext_flags = ext_flags;
    out->virtual_features = (bc_mask == AGB_BC_BIT_ALL)
        ? AGB_VFEAT_TEXTURE_COMPRESSION_BC : 0u;

    for (i = 0; i < (uint32_t) (sizeof(k_caps) / sizeof(k_caps[0])) &&
                out->cap_count < AGB_ACV_MAX_CAPS; ++i) {
        agb_acv_cap *c = &out->caps[out->cap_count++];
        c->id = k_caps[i].id;
        c->scope = 0;
        c->detail = 0;
        switch (k_caps[i].id) {
            case AGB_CAP_BC1: c->state = bc_state(bc_mask, AGB_BC_BIT_BC1); c->detail = AGB_BC_BIT_BC1; break;
            case AGB_CAP_BC2: c->state = bc_state(bc_mask, AGB_BC_BIT_BC2); c->detail = AGB_BC_BIT_BC2; break;
            case AGB_CAP_BC3: c->state = bc_state(bc_mask, AGB_BC_BIT_BC3); c->detail = AGB_BC_BIT_BC3; break;
            case AGB_CAP_BC4: c->state = bc_state(bc_mask, AGB_BC_BIT_BC4); c->detail = AGB_BC_BIT_BC4; break;
            case AGB_CAP_BC5: c->state = bc_state(bc_mask, AGB_BC_BIT_BC5); c->detail = AGB_BC_BIT_BC5; break;
            case AGB_CAP_BC6H: c->state = bc_state(bc_mask, AGB_BC_BIT_BC6H); c->detail = AGB_BC_BIT_BC6H; break;
            case AGB_CAP_BC7: c->state = bc_state(bc_mask, AGB_BC_BIT_BC7); c->detail = AGB_BC_BIT_BC7; break;
            case AGB_CAP_TEXTURE_COMPRESSION_BC:
                c->state = (bc_mask == AGB_BC_BIT_ALL) ? AGB_CAP_EMULATED_VERIFIED
                                                       : AGB_CAP_UNSUPPORTED;
                c->detail = bc_mask;
                break;
            case AGB_CAP_SHADER_DRAW_PARAMETERS:
                c->state = native_state((ext_flags & AGB_XFEAT_SHADER_DRAW_PARAMETERS) != 0);
                break;
            case AGB_CAP_HOST_QUERY_RESET:
                c->state = native_state((ext_flags & AGB_XFEAT_HOST_QUERY_RESET) != 0);
                break;
            case AGB_CAP_TRANSFORM_FEEDBACK:
                c->state = native_state((ext_flags & AGB_XFEAT_TRANSFORM_FEEDBACK) != 0);
                break;
            default:
                c->state = native ? native_feature_state(native, k_caps[i].id)
                                  : AGB_CAP_UNSUPPORTED;
                break;
        }
        if (c->state != AGB_CAP_UNSUPPORTED && c->state != AGB_CAP_NATIVE) {
            c->scope = k_caps[i].scope;
        }
    }
}

static const char *state_name(uint32_t state) {
    switch (state) {
        case AGB_CAP_NATIVE: return "native";
        case AGB_CAP_EMULATED_VERIFIED: return "emulated";
        case AGB_CAP_EXPERIMENTAL: return "experimental";
        default: return "unsupported";
    }
}

void agb_caps_log(const agb_acv_report *report) {
    char line[1024];
    size_t used = 0;
    uint32_t i;
    int bc_count = 0;
    if (!report) return;
    line[0] = '\0';
    for (i = 0; i < report->cap_count; ++i) {
        const agb_acv_cap *c = &report->caps[i];
        if (c->id >= AGB_CAP_BC1 && c->id <= AGB_CAP_BC7) {
            if (c->state == AGB_CAP_EMULATED_VERIFIED) bc_count++;
            continue;
        }
        if (c->id == AGB_CAP_TEXTURE_COMPRESSION_BC) continue;
        if (c->state == AGB_CAP_UNSUPPORTED) continue;
        if (used < sizeof(line) - 32) {
            used += (size_t) snprintf(line + used, sizeof(line) - used, "%s%s=%s",
                                      used ? " " : "", k_caps[i].name, state_name(c->state));
        }
    }
    LOGI("acv: bc_formats=%d/7 virtual_features=0x%X native_ext=0x%X",
         bc_count, report->virtual_features, report->native_ext_flags);
    if (used) LOGI("acv: %s", line);
}
