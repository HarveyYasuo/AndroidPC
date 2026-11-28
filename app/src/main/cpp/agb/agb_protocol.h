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
    AGB_OP_LAST
};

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
        default: return "?";
    }
}

#endif /* AGB_PROTOCOL_H */
