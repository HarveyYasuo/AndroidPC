/*
 * AGB wire protocol (AGB1).
 *
 * One UNIX-domain stream socket carries fixed-size request/reply records.
 * Bulk data (SPIR-V, vertex data, readback pixels) travels through a shared
 * memory region whose file descriptor is passed once with SCM_RIGHTS.
 *
 * The header is deliberately freestanding: the guest ICD is built for glibc
 * (aarch64-linux-gnu) without a libc sysroot and must not include Bionic
 * headers. All integers are little-endian, matching every supported target.
 */
#ifndef AGB_PROTOCOL_H
#define AGB_PROTOCOL_H

#include <stdint.h>

#define AGB_PROTO_MAGIC 0x31424741u /* "AGB1" */
#define AGB_PROTO_VERSION 1u
#define AGB_SHM_SIZE (4u * 1024u * 1024u)
/* Readback area starts at the middle of the shared region. */
#define AGB_SHM_READBACK (2u * 1024u * 1024u)
/* Guest uploads must stay below this offset. */
#define AGB_SHM_UPLOAD_LIMIT AGB_SHM_READBACK

/* VkResult-compatible status codes. */
#define AGB_OK 0
#define AGB_ERR_PROTOCOL (-1000)
#define AGB_ERR_STATE (-1001)
#define AGB_ERR_RANGE (-1002)
/* Operation valid in principle but not implemented by this host yet: the guest
 * must surface VK_ERROR_FEATURE_NOT_PRESENT instead of pretending success. */
#define AGB_ERR_UNSUPPORTED (-1003)
#define AGB_ERR_NOMEM (-3)

enum agb_op {
    AGB_OP_HELLO = 0,
    AGB_OP_SHUTDOWN = 1,
    AGB_OP_PHYSICAL = 2,
    AGB_OP_CREATE_DEVICE = 3,
    AGB_OP_CREATE_BUFFER = 4,
    AGB_OP_BUFFER_REQ = 5,
    AGB_OP_CREATE_IMAGE = 6,
    AGB_OP_IMAGE_REQ = 7,
    AGB_OP_ALLOC_MEMORY = 8,
    AGB_OP_BIND_BUFFER = 9,
    AGB_OP_BIND_IMAGE = 10,
    AGB_OP_CREATE_SHADER = 11,
    AGB_OP_CREATE_RENDER_PASS = 12,
    AGB_OP_CREATE_VIEW = 13,
    AGB_OP_CREATE_FRAMEBUFFER = 14,
    AGB_OP_CREATE_PIPELINE = 15,
    AGB_OP_CREATE_CMDPOOL = 16,
    AGB_OP_ALLOC_CMD = 17,
    AGB_OP_CMD_BEGIN = 18,
    AGB_OP_CMD_BEGIN_RP = 19,
    AGB_OP_CMD_BIND_PIPELINE = 20,
    AGB_OP_CMD_BIND_VB = 21,
    AGB_OP_CMD_DRAW = 22,
    AGB_OP_CMD_END_RP = 23,
    AGB_OP_CMD_COPY_IMAGE_TO_BUFFER = 24,
    AGB_OP_CMD_END = 25,
    AGB_OP_CREATE_FENCE = 26,
    AGB_OP_QUEUE_SUBMIT = 27,
    AGB_OP_WAIT_FENCE = 28,
    AGB_OP_RESET_FENCE = 29,
    AGB_OP_WRITE_MEMORY = 30,
    AGB_OP_READ_MEMORY = 31,
    AGB_OP_DESTROY = 32,
    AGB_OP_QUEUE_WAIT_IDLE = 33,
    AGB_OP_DEVICE_WAIT_IDLE = 34,
    AGB_OP_FENCE_STATUS = 35,
    AGB_OP_CMD_IMAGE_BARRIER = 36,
    AGB_OP_CREATE_SAMPLER = 37,
    AGB_OP_CREATE_DSL = 38,
    AGB_OP_CREATE_DS_POOL = 39,
    AGB_OP_ALLOC_DS = 40,
    AGB_OP_UPDATE_DS = 41,
    AGB_OP_CMD_BIND_DS = 42,
    AGB_OP_CMD_PUSH_CONSTANTS = 43,
    AGB_OP_CMD_BIND_IB = 44,
    AGB_OP_CMD_DRAW_INDEXED = 45,
    AGB_OP_CMD_SET_VIEWPORT = 46,
    AGB_OP_CMD_SET_SCISSOR = 47,
    AGB_OP_CMD_SET_BLEND_CONSTANTS = 48,
    AGB_OP_CMD_SET_DEPTH_BIAS = 49,
    AGB_OP_CMD_SET_STENCIL = 50,
    AGB_OP_CMD_SET_LINE_WIDTH = 51,
    AGB_OP_CMD_SET_DEPTH_BOUNDS = 52,
    AGB_OP_CMD_COPY_BUFFER = 53,
    AGB_OP_CMD_COPY_BUFFER_TO_IMAGE = 54,
    AGB_OP_CMD_COPY_IMAGE = 55,
    AGB_OP_CREATE_SEMAPHORE = 56,
    AGB_OP_CREATE_PIPELINE_LAYOUT = 57,
    AGB_OP_CMD_MEMORY_BARRIER = 58,
    AGB_OP_CMD_RESET = 59,
    AGB_OP_CMDPOOL_RESET = 60,
    AGB_OP_SEMAPHORE_SIGNAL = 61,
    AGB_OP_PHYSICAL_FEATURES = 62,
    AGB_OP_PHYSICAL_LIMITS = 63,
    AGB_OP_FORMAT_PROPERTIES = 64,
    AGB_OP_IMAGE_FORMAT_PROPERTIES = 65,
    AGB_OP_ACV_REPORT = 66,
    AGB_OP_LAST
};

/* --------------------------------------------------- ACV capability model --
 * A capability is either performed natively by the driver, reproduced by a
 * verified bridge operation, still experimental, or impossible. The guest
 * may advertise the first two; it never enables a virtual capability on the
 * physical device, because the driver does not have it.
 */
#define AGB_ACV_VERSION 1u
#define AGB_ACV_MAX_CAPS 40

enum agb_cap_state {
    AGB_CAP_UNSUPPORTED = 0,
    AGB_CAP_NATIVE = 1,
    AGB_CAP_EMULATED_VERIFIED = 2,
    AGB_CAP_EXPERIMENTAL = 3
};

enum agb_cap_id {
    /* BC formats, one entry per format family. */
    AGB_CAP_BC1 = 1,
    AGB_CAP_BC2 = 2,
    AGB_CAP_BC3 = 3,
    AGB_CAP_BC4 = 4,
    AGB_CAP_BC5 = 5,
    AGB_CAP_BC6H = 6,
    AGB_CAP_BC7 = 7,
    AGB_CAP_TEXTURE_COMPRESSION_BC = 8,

    /* Core features DXVK requires from 9_1 on. */
    AGB_CAP_DEPTH_CLAMP = 20,
    AGB_CAP_DEPTH_BIAS_CLAMP = 21,
    AGB_CAP_FILL_MODE_NON_SOLID = 22,
    AGB_CAP_SHADER_CLIP_DISTANCE = 23,
    AGB_CAP_SHADER_CULL_DISTANCE = 24,
    AGB_CAP_PIPELINE_STATISTICS_QUERY = 25,
    AGB_CAP_SAMPLER_ANISOTROPY = 26,

    /* 9_2 / 9_3. */
    AGB_CAP_OCCLUSION_QUERY_PRECISE = 30,
    AGB_CAP_INDEPENDENT_BLEND = 31,
    AGB_CAP_MULTI_VIEWPORT = 32,

    /* 10_0 / 10_1 / 11_x. */
    AGB_CAP_FULL_DRAW_INDEX_UINT32 = 40,
    AGB_CAP_LOGIC_OP = 41,
    AGB_CAP_SHADER_IMAGE_GATHER_EXTENDED = 42,
    AGB_CAP_VARIABLE_MULTISAMPLE_RATE = 43,
    AGB_CAP_DUAL_SRC_BLEND = 44,
    AGB_CAP_IMAGE_CUBE_ARRAY = 45,
    AGB_CAP_DRAW_INDIRECT_FIRST_INSTANCE = 46,
    AGB_CAP_FRAGMENT_STORES_AND_ATOMICS = 47,
    AGB_CAP_MULTI_DRAW_INDIRECT = 48,
    AGB_CAP_SHADER_FLOAT64 = 49,
    AGB_CAP_SHADER_INT64 = 50,
    AGB_CAP_SHADER_STORAGE_IMAGE_READ_WITHOUT_FORMAT = 51,
    AGB_CAP_VERTEX_PIPELINE_STORES_AND_ATOMICS = 52,
    AGB_CAP_GEOMETRY_SHADER = 53,
    AGB_CAP_TESSELLATION_SHADER = 54,
    AGB_CAP_SHADER_DRAW_PARAMETERS = 55,
    AGB_CAP_HOST_QUERY_RESET = 56,
    AGB_CAP_TRANSFORM_FEEDBACK = 57
};

/* Virtual feature bits the guest may OR into VkPhysicalDeviceFeatures. */
#define AGB_VFEAT_TEXTURE_COMPRESSION_BC 0x00000001u

/* Native extension feature bits (needed when the guest fills a Features2
 * pNext chain: DXVK always chains shaderDrawParameters). */
#define AGB_XFEAT_SHADER_DRAW_PARAMETERS 0x00000001u
#define AGB_XFEAT_HOST_QUERY_RESET       0x00000002u
#define AGB_XFEAT_TRANSFORM_FEEDBACK     0x00000004u
#define AGB_XFEAT_TIMELINE_SEMAPHORE     0x00000008u

/* BC format bits used by the capability report. */
#define AGB_BC_BIT_BC1  0x01u
#define AGB_BC_BIT_BC2  0x02u
#define AGB_BC_BIT_BC3  0x04u
#define AGB_BC_BIT_BC4  0x08u
#define AGB_BC_BIT_BC5  0x10u
#define AGB_BC_BIT_BC6H 0x20u
#define AGB_BC_BIT_BC7  0x40u
#define AGB_BC_BIT_ALL  0x7Fu

typedef struct agb_acv_cap {
    uint32_t id;
    uint32_t state;  /* enum agb_cap_state */
    uint32_t scope;  /* bitmask of operations covered by the virtual path */
    uint32_t detail; /* format mask / reserved */
} agb_acv_cap;

/* One record, returned through the shared-memory readback area. */
typedef struct agb_acv_report {
    uint32_t version;
    uint32_t cap_count;
    uint32_t virtual_features;
    uint32_t bc_format_mask;
    uint32_t native_ext_flags;
    uint32_t reserved0[3];
    agb_acv_cap caps[AGB_ACV_MAX_CAPS];
} agb_acv_report;

/* Image view subresource range, sent as a payload when it is not the legacy
 * single-mip single-layer default. */
typedef struct agb_view_blob {
    uint32_t base_mip;
    uint32_t level_count;
    uint32_t base_layer;
    uint32_t layer_count;
    uint32_t view_type;
    uint32_t reserved;
} agb_view_blob;

/* Object kinds for AGB_OP_DESTROY. */
enum agb_object_kind {
    AGB_OBJ_DEVICE = 1,
    AGB_OBJ_BUFFER = 2,
    AGB_OBJ_IMAGE = 3,
    AGB_OBJ_MEMORY = 4,
    AGB_OBJ_SHADER = 5,
    AGB_OBJ_RENDER_PASS = 6,
    AGB_OBJ_VIEW = 7,
    AGB_OBJ_FRAMEBUFFER = 8,
    AGB_OBJ_PIPELINE = 9,
    AGB_OBJ_CMDPOOL = 10,
    AGB_OBJ_CMD = 11,
    AGB_OBJ_FENCE = 12,
    AGB_OBJ_DSL = 13,
    AGB_OBJ_DS_POOL = 14,
    AGB_OBJ_DS = 15,
    AGB_OBJ_SAMPLER = 16,
    AGB_OBJ_SEMAPHORE = 17,
    AGB_OBJ_PIPELINE_LAYOUT = 18,
    AGB_OBJ_LAST
};

typedef struct agb_req {
    uint32_t op;
    uint32_t len; /* optional payload length, max AGB_MAX_PAYLOAD */
    uint64_t a;
    uint64_t b;
    uint64_t c;
    uint64_t d;
    uint64_t e;
    uint64_t f;
} agb_req;

typedef struct agb_rep {
    int32_t status;
    uint32_t len;
    uint64_t a;
    uint64_t b;
    uint64_t c;
    uint64_t d;
    uint64_t e;
    uint64_t f;
} agb_rep;

/* Inline request/reply payload. Large enough for pipeline state blobs,
 * descriptor writes and shader modules that DXVK sends in one call. */
#define AGB_MAX_PAYLOAD 65536u

/* Fixed array bounds used by the wire blobs. */
#define AGB_MAX_ATTACHMENTS 4
#define AGB_MAX_VERTEX_BINDINGS 8
#define AGB_MAX_VERTEX_ATTRIBS 16
#define AGB_MAX_DYNAMIC_STATES 16
#define AGB_MAX_DESCRIPTOR_BINDINGS 16
#define AGB_MAX_PUSH_RANGES 8
#define AGB_MAX_DESCRIPTOR_WRITES 32
#define AGB_MAX_POOL_SIZES 8

typedef struct agb_vertex_attr {
    uint32_t location;
    uint32_t format; /* VkFormat */
    uint32_t offset;
    uint32_t reserved;
} agb_vertex_attr;

typedef struct agb_begin_rp {
    float clear[4];
    uint32_t width;
    uint32_t height;
} agb_begin_rp;

/* Multi-attachment form: one colour clear value per attachment. */
typedef struct agb_begin_rp2 {
    uint32_t clear_count;
    uint32_t width;
    uint32_t height;
    uint32_t reserved;
    float clear[AGB_MAX_ATTACHMENTS][4];
} agb_begin_rp2;

typedef struct agb_queue_family_info {
    uint32_t flags;
    uint32_t count;
} agb_queue_family_info;

typedef struct agb_memory_type_info {
    uint32_t flags;
    uint32_t heap;
    uint64_t heap_size;
} agb_memory_type_info;

/*
 * Physical device description as seen by the guest. The guest ICD forwards
 * these values verbatim so enumeration reports the real Mali device.
 */
typedef struct agb_physical_info {
    char name[256];
    uint32_t api_version;
    uint32_t driver_version;
    uint32_t vendor_id;
    uint32_t device_id;
    uint32_t device_type;
    uint32_t queue_family_count;
    agb_queue_family_info queues[8];
    uint32_t memory_type_count;
    uint32_t memory_heap_count;
    agb_memory_type_info memory_types[16];
    uint32_t max_image_dimension_2d;
    uint32_t max_framebuffer_width;
    uint32_t max_framebuffer_height;
    uint32_t max_viewport_width;
    uint32_t max_viewport_height;
    uint32_t max_vertex_bindings;
    uint32_t max_vertex_attributes;
    uint32_t max_vertex_input_stride;
    uint32_t max_push_constants_size;
    uint32_t max_uniform_buffer_range;
    uint32_t max_storage_buffer_range;
    uint32_t max_compute_workgroup_count[3];
    uint32_t max_compute_workgroup_size[3];
    uint32_t max_compute_workgroup_invocations;
    uint32_t max_sampler_anisotropy_float_bits; /* unused, reserved */
    uint32_t timestamp_period_bits;
    uint32_t reserved[8];
} agb_physical_info;

/* ---------------------------------------------------------------- blobs ----
 * Fixed-layout structures exchanged in one request payload. They carry the
 * subset of the Vulkan state the bridge actually forwards: enough for a
 * render pass with up to four colour attachments, a full graphics pipeline
 * state and descriptor writes with buffers, textures and samplers.
 */

typedef struct agb_attachment_blob {
    uint32_t format;
    uint32_t samples;
    uint32_t load_op;
    uint32_t store_op;
    uint32_t stencil_load_op;
    uint32_t stencil_store_op;
    uint32_t initial_layout;
    uint32_t final_layout;
} agb_attachment_blob;

typedef struct agb_dependency_blob {
    uint32_t src_subpass; /* 0xFFFFFFFF = VK_SUBPASS_EXTERNAL */
    uint32_t dst_subpass;
    uint32_t src_stage_mask;
    uint32_t dst_stage_mask;
    uint32_t src_access_mask;
    uint32_t dst_access_mask;
    uint32_t dependency_flags;
    uint32_t reserved;
} agb_dependency_blob;

typedef struct agb_render_pass_blob {
    uint32_t attachment_count;
    uint32_t color_count; /* colour references of subpass 0 */
    int32_t depth_ref;    /* -1 when the subpass has no depth attachment */
    uint32_t dependency_count;
    agb_attachment_blob attachments[AGB_MAX_ATTACHMENTS];
    int32_t color_refs[AGB_MAX_ATTACHMENTS];
    agb_dependency_blob dependencies[AGB_MAX_ATTACHMENTS];
    uint32_t reserved[4];
} agb_render_pass_blob;

typedef struct agb_vertex_binding_blob {
    uint32_t binding;
    uint32_t stride;
    uint32_t input_rate;
    uint32_t reserved;
} agb_vertex_binding_blob;

typedef struct agb_blend_attachment_blob {
    uint32_t blend_enable;
    uint32_t src_color;
    uint32_t dst_color;
    uint32_t color_op;
    uint32_t src_alpha;
    uint32_t dst_alpha;
    uint32_t alpha_op;
    uint32_t write_mask;
} agb_blend_attachment_blob;

typedef struct agb_stencil_op_blob {
    uint32_t fail_op;
    uint32_t pass_op;
    uint32_t depth_fail_op;
    uint32_t compare_op;
    uint32_t compare_mask;
    uint32_t write_mask;
    uint32_t reference;
    uint32_t reserved;
} agb_stencil_op_blob;

typedef struct agb_pipeline_blob {
    uint64_t layout;
    uint64_t render_pass;
    uint64_t vs;
    uint64_t fs;
    uint32_t subpass;

    /* input assembly */
    uint32_t topology;
    uint32_t primitive_restart;

    /* rasterization */
    uint32_t cull_mode;
    uint32_t front_face;
    uint32_t polygon_mode;
    uint32_t depth_clamp_enable;
    uint32_t rasterizer_discard;
    uint32_t depth_bias_enable;
    uint32_t depth_bias_constant_bits;
    uint32_t depth_bias_slope_bits;
    uint32_t depth_bias_clamp_bits;
    uint32_t line_width_bits;

    /* multisample */
    uint32_t rasterization_samples;
    uint32_t sample_shading_enable;
    uint32_t min_sample_shading_bits;
    uint32_t alpha_to_coverage_enable;
    uint32_t alpha_to_one_enable;

    /* depth/stencil */
    uint32_t depth_test_enable;
    uint32_t depth_write_enable;
    uint32_t depth_compare_op;
    uint32_t depth_bounds_test_enable;
    uint32_t stencil_test_enable;
    uint32_t depth_bounds_min_bits;
    uint32_t depth_bounds_max_bits;
    agb_stencil_op_blob stencil_front;
    agb_stencil_op_blob stencil_back;

    /* colour blend */
    uint32_t color_attachment_count;
    uint32_t logic_op_enable;
    uint32_t logic_op;
    uint32_t blend_constant_bits[4];
    agb_blend_attachment_blob blends[AGB_MAX_ATTACHMENTS];

    /* viewport/scissor counts and dynamic state */
    uint32_t viewport_count;
    uint32_t scissor_count;
    uint32_t dynamic_state_count;
    uint32_t dynamic_states[AGB_MAX_DYNAMIC_STATES];

    /* vertex input */
    uint32_t vertex_binding_count;
    uint32_t vertex_attribute_count;
    agb_vertex_binding_blob vertex_bindings[AGB_MAX_VERTEX_BINDINGS];
    agb_vertex_attr vertex_attributes[AGB_MAX_VERTEX_ATTRIBS];
} agb_pipeline_blob;

typedef struct agb_binding_blob {
    uint32_t binding;
    uint32_t descriptor_type;
    uint32_t descriptor_count;
    uint32_t stage_flags;
    uint32_t immutable_sampler; /* host sampler id, 0 = none */
    uint32_t reserved;
} agb_binding_blob;

typedef struct agb_push_range_blob {
    uint32_t stage_flags;
    uint32_t offset;
    uint32_t size;
    uint32_t reserved;
} agb_push_range_blob;

typedef struct agb_pipeline_layout_blob {
    uint32_t set_layout_count;
    uint32_t push_range_count;
    uint64_t set_layouts[AGB_MAX_DESCRIPTOR_BINDINGS];
    agb_push_range_blob push_ranges[AGB_MAX_PUSH_RANGES];
} agb_pipeline_layout_blob;

typedef struct agb_pool_size_blob {
    uint32_t descriptor_type;
    uint32_t descriptor_count;
} agb_pool_size_blob;

typedef struct agb_descriptor_write_blob {
    uint64_t set;
    uint32_t binding;
    uint32_t array_element;
    uint32_t descriptor_type;
    uint32_t image_layout;
    uint64_t buffer;   /* host buffer id (null for image descriptors) */
    uint64_t image_view; /* host view id */
    uint64_t sampler;  /* host sampler id */
    uint64_t offset;
    uint64_t range;
} agb_descriptor_write_blob;

/* Single-region copies and dynamic state payloads. */
typedef struct agb_buffer_copy_blob {
    uint64_t src_offset;
    uint64_t dst_offset;
    uint64_t size;
} agb_buffer_copy_blob;

typedef struct agb_image_copy_blob {
    uint32_t aspect_mask;
    uint32_t mip_level;
    uint32_t base_layer;
    uint32_t layer_count;
    uint32_t width;
    uint32_t height;
    uint32_t depth;
    uint32_t offset_x;
    uint32_t offset_y;
    uint32_t offset_z;
    uint32_t image_layout;
    uint32_t dst_offset_x;
    uint32_t dst_offset_y;
    uint32_t dst_offset_z;
} agb_image_copy_blob;

typedef struct agb_viewport_blob {
    float x;
    float y;
    float width;
    float height;
    float min_depth;
    float max_depth;
} agb_viewport_blob;

typedef struct agb_scissor_blob {
    int32_t x;
    int32_t y;
    uint32_t width;
    uint32_t height;
} agb_scissor_blob;

typedef struct agb_image_barrier_blob {
    uint32_t old_layout;
    uint32_t new_layout;
    uint32_t aspect_mask;
    uint32_t base_mip;
    uint32_t mip_count;
    uint32_t base_layer;
    uint32_t layer_count;
    uint32_t src_stage_mask;
    uint32_t dst_stage_mask;
    uint32_t src_access_mask;
    uint32_t dst_access_mask;
    uint32_t dependency_flags;
} agb_image_barrier_blob;

typedef struct agb_sampler_blob {
    uint32_t mag_filter;
    uint32_t min_filter;
    uint32_t mipmap_mode;
    uint32_t address_u;
    uint32_t address_v;
    uint32_t address_w;
    uint32_t anisotropy_enable;
    uint32_t max_anisotropy_bits;
    uint32_t compare_enable;
    uint32_t compare_op;
    uint32_t min_lod_bits;
    uint32_t max_lod_bits;
    uint32_t mip_lod_bias_bits;
    uint32_t border_color;
    uint32_t unnormalized_coordinates;
    uint32_t reserved;
} agb_sampler_blob;

/* Error strings for logs. */
static inline const char *agb_op_name(uint32_t op) {
    switch (op) {
        case AGB_OP_HELLO: return "HELLO";
        case AGB_OP_SHUTDOWN: return "SHUTDOWN";
        case AGB_OP_PHYSICAL: return "PHYSICAL";
        case AGB_OP_CREATE_DEVICE: return "CREATE_DEVICE";
        case AGB_OP_CREATE_BUFFER: return "CREATE_BUFFER";
        case AGB_OP_BUFFER_REQ: return "BUFFER_REQ";
        case AGB_OP_CREATE_IMAGE: return "CREATE_IMAGE";
        case AGB_OP_IMAGE_REQ: return "IMAGE_REQ";
        case AGB_OP_ALLOC_MEMORY: return "ALLOC_MEMORY";
        case AGB_OP_BIND_BUFFER: return "BIND_BUFFER";
        case AGB_OP_BIND_IMAGE: return "BIND_IMAGE";
        case AGB_OP_CREATE_SHADER: return "CREATE_SHADER";
        case AGB_OP_CREATE_RENDER_PASS: return "CREATE_RENDER_PASS";
        case AGB_OP_CREATE_VIEW: return "CREATE_VIEW";
        case AGB_OP_CREATE_FRAMEBUFFER: return "CREATE_FRAMEBUFFER";
        case AGB_OP_CREATE_PIPELINE: return "CREATE_PIPELINE";
        case AGB_OP_CREATE_CMDPOOL: return "CREATE_CMDPOOL";
        case AGB_OP_ALLOC_CMD: return "ALLOC_CMD";
        case AGB_OP_CMD_BEGIN: return "CMD_BEGIN";
        case AGB_OP_CMD_BEGIN_RP: return "CMD_BEGIN_RP";
        case AGB_OP_CMD_BIND_PIPELINE: return "CMD_BIND_PIPELINE";
        case AGB_OP_CMD_BIND_VB: return "CMD_BIND_VB";
        case AGB_OP_CMD_DRAW: return "CMD_DRAW";
        case AGB_OP_CMD_END_RP: return "CMD_END_RP";
        case AGB_OP_CMD_COPY_IMAGE_TO_BUFFER: return "CMD_COPY";
        case AGB_OP_CMD_END: return "CMD_END";
        case AGB_OP_CREATE_FENCE: return "CREATE_FENCE";
        case AGB_OP_QUEUE_SUBMIT: return "QUEUE_SUBMIT";
        case AGB_OP_WAIT_FENCE: return "WAIT_FENCE";
        case AGB_OP_RESET_FENCE: return "RESET_FENCE";
        case AGB_OP_WRITE_MEMORY: return "WRITE_MEMORY";
        case AGB_OP_READ_MEMORY: return "READ_MEMORY";
        case AGB_OP_DESTROY: return "DESTROY";
        case AGB_OP_QUEUE_WAIT_IDLE: return "QUEUE_WAIT_IDLE";
        case AGB_OP_DEVICE_WAIT_IDLE: return "DEVICE_WAIT_IDLE";
        case AGB_OP_FENCE_STATUS: return "FENCE_STATUS";
        case AGB_OP_CMD_IMAGE_BARRIER: return "CMD_IMAGE_BARRIER";
        case AGB_OP_CREATE_SAMPLER: return "CREATE_SAMPLER";
        case AGB_OP_CREATE_DSL: return "CREATE_DSL";
        case AGB_OP_CREATE_DS_POOL: return "CREATE_DS_POOL";
        case AGB_OP_ALLOC_DS: return "ALLOC_DS";
        case AGB_OP_UPDATE_DS: return "UPDATE_DS";
        case AGB_OP_CMD_BIND_DS: return "CMD_BIND_DS";
        case AGB_OP_CMD_PUSH_CONSTANTS: return "CMD_PUSH_CONSTANTS";
        case AGB_OP_CMD_BIND_IB: return "CMD_BIND_IB";
        case AGB_OP_CMD_DRAW_INDEXED: return "CMD_DRAW_INDEXED";
        case AGB_OP_CMD_SET_VIEWPORT: return "CMD_SET_VIEWPORT";
        case AGB_OP_CMD_SET_SCISSOR: return "CMD_SET_SCISSOR";
        case AGB_OP_CMD_SET_BLEND_CONSTANTS: return "CMD_SET_BLEND_CONSTANTS";
        case AGB_OP_CMD_SET_DEPTH_BIAS: return "CMD_SET_DEPTH_BIAS";
        case AGB_OP_CMD_SET_STENCIL: return "CMD_SET_STENCIL";
        case AGB_OP_CMD_SET_LINE_WIDTH: return "CMD_SET_LINE_WIDTH";
        case AGB_OP_CMD_SET_DEPTH_BOUNDS: return "CMD_SET_DEPTH_BOUNDS";
        case AGB_OP_CMD_COPY_BUFFER: return "CMD_COPY_BUFFER";
        case AGB_OP_CMD_COPY_BUFFER_TO_IMAGE: return "CMD_COPY_BUFFER_TO_IMAGE";
        case AGB_OP_CMD_COPY_IMAGE: return "CMD_COPY_IMAGE";
        case AGB_OP_CREATE_SEMAPHORE: return "CREATE_SEMAPHORE";
        case AGB_OP_CREATE_PIPELINE_LAYOUT: return "CREATE_PIPELINE_LAYOUT";
        case AGB_OP_CMD_MEMORY_BARRIER: return "CMD_MEMORY_BARRIER";
        case AGB_OP_CMD_RESET: return "CMD_RESET";
        case AGB_OP_CMDPOOL_RESET: return "CMDPOOL_RESET";
        case AGB_OP_SEMAPHORE_SIGNAL: return "SEMAPHORE_SIGNAL";
        case AGB_OP_PHYSICAL_FEATURES: return "PHYSICAL_FEATURES";
        case AGB_OP_PHYSICAL_LIMITS: return "PHYSICAL_LIMITS";
        case AGB_OP_FORMAT_PROPERTIES: return "FORMAT_PROPERTIES";
        case AGB_OP_IMAGE_FORMAT_PROPERTIES: return "IMAGE_FORMAT_PROPERTIES";
        case AGB_OP_ACV_REPORT: return "ACV_REPORT";
        default: return "?";
    }
}

#endif /* AGB_PROTOCOL_H */
