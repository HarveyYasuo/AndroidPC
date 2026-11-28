#include "agb_triangle.h"
#include "agb_shaders.h"

#include <stdint.h>

extern int open(const char *path, int flags, ...);
extern int close(int fd);
extern long write(int fd, const void *buf, unsigned long len);

/* Vulkan constants needed by the demo, kept freestanding on purpose. */
#define AGB_FORMAT_R8G8B8A8_UNORM 37u
#define AGB_FORMAT_R32G32_SFLOAT 103u
#define AGB_FORMAT_R32G32B32_SFLOAT 106u
#define AGB_BUFFER_USAGE_TRANSFER_DST 0x00000002u
#define AGB_BUFFER_USAGE_VERTEX_BUFFER 0x00000080u
#define AGB_IMAGE_USAGE_TRANSFER_SRC 0x00000001u
#define AGB_IMAGE_USAGE_COLOR_ATTACHMENT 0x00000010u
#define AGB_IMAGE_TILING_OPTIMAL 0u
#define AGB_IMAGE_LAYOUT_UNDEFINED 0u
#define AGB_IMAGE_LAYOUT_TRANSFER_SRC 6u
#define AGB_ATTACHMENT_LOAD_CLEAR 1u
#define AGB_ATTACHMENT_STORE 0u
#define AGB_IMAGE_ASPECT_COLOR 1u
#define AGB_TOPOLOGY_TRIANGLE_LIST 3u
#define AGB_CULL_NONE 0u
#define AGB_MEMORY_DEVICE_LOCAL 1u
#define AGB_MEMORY_HOST_VISIBLE 2u
#define AGB_MEMORY_HOST_COHERENT 4u

#define AGB_O_WRONLY 1
#define AGB_O_CREAT 64
#define AGB_O_TRUNC 512

#define AGB_VS_OFFSET 0u
#define AGB_FS_OFFSET 2048u
#define AGB_VERTEX_OFFSET 4096u
#define AGB_VERTEX_STRIDE 20u
#define AGB_VERTEX_COUNT 3u

typedef struct agb_vertex {
    float x;
    float y;
    float r;
    float g;
    float b;
} agb_vertex;

typedef struct agb_pixel_stats {
    unsigned non_background;
    unsigned distinct_colors;
    unsigned center;
    int center_set;
} agb_pixel_stats;

static unsigned long append_text(char *dst, unsigned long cap, unsigned long pos, const char *text) {
    while (text && *text && pos + 1 < cap) {
        dst[pos++] = *text++;
    }
    if (cap) dst[pos < cap ? pos : cap - 1] = 0;
    return pos;
}

static unsigned long append_u32(char *dst, unsigned long cap, unsigned long pos, uint32_t value) {
    char tmp[12];
    int n = 0;
    if (value == 0) {
        tmp[n++] = '0';
    } else {
        while (value && n < (int) sizeof(tmp)) {
            tmp[n++] = (char) ('0' + (value % 10));
            value /= 10;
        }
    }
    while (n > 0 && pos + 1 < cap) dst[pos++] = tmp[--n];
    if (cap) dst[pos < cap ? pos : cap - 1] = 0;
    return pos;
}

static unsigned long append_hex(char *dst, unsigned long cap, unsigned long pos, uint32_t value) {
    static const char digits[] = "0123456789ABCDEF";
    int shift;
    pos = append_text(dst, cap, pos, "0x");
    for (shift = 28; shift >= 0; shift -= 4) {
        if (pos + 1 < cap) dst[pos++] = digits[(value >> shift) & 0xF];
    }
    if (cap) dst[pos < cap ? pos : cap - 1] = 0;
    return pos;
}

static int report_fail(char *report, unsigned long cap, const char *step, int status) {
    unsigned long pos = 0;
    if (!report || !cap) return status;
    report[0] = 0;
    pos = append_text(report, cap, pos, "AGB|fail=");
    pos = append_text(report, cap, pos, step);
    pos = append_text(report, cap, pos, "|status=");
    pos = append_text(report, cap, pos, status < 0 ? "err" : "vk");
    pos = append_text(report, cap, pos, status < 0 ? "" : "");
    if (status < 0) {
        pos = append_u32(report, cap, pos, (uint32_t) (-status));
    } else {
        pos = append_u32(report, cap, pos, (uint32_t) status);
    }
    return status ? status : -1;
}

static float agb_sin(float x) {
    float x2 = x * x;
    return x * (1.0f - x2 / 6.0f + (x2 * x2) / 120.0f - (x2 * x2 * x2) / 5040.0f);
}

static float agb_cos(float x) {
    float x2 = x * x;
    return 1.0f - x2 / 2.0f + (x2 * x2) / 24.0f - (x2 * x2 * x2) / 720.0f;
}

static int pick_memory_type(const agb_physical_info *info, uint32_t bits,
                            uint32_t required, uint32_t preferred) {
    int i;
    uint32_t mask = bits;
    for (i = 0; i < (int) info->memory_type_count; ++i) {
        if (!(mask & (1u << i))) continue;
        if ((info->memory_types[i].flags & required) != required) continue;
        if ((info->memory_types[i].flags & preferred) == preferred) return i;
    }
    for (i = 0; i < (int) info->memory_type_count; ++i) {
        if (!(mask & (1u << i))) continue;
        if ((info->memory_types[i].flags & required) == required) return i;
    }
    return -1;
}

static unsigned long build_vertices(agb_vertex *vertices) {
    const float angle = 0.35f;
    const float c = agb_cos(angle);
    const float s = agb_sin(angle);
    const float base[3][2] = {
        { -0.62f, -0.48f },
        { 0.62f, -0.48f },
        { 0.0f, 0.68f },
    };
    const float colors[3][3] = {
        { 0.95f, 0.15f, 0.12f },
        { 0.15f, 0.85f, 0.25f },
        { 0.20f, 0.35f, 0.98f },
    };
    int i;
    for (i = 0; i < 3; ++i) {
        vertices[i].x = base[i][0] * c - base[i][1] * s;
        vertices[i].y = base[i][0] * s + base[i][1] * c;
        vertices[i].r = colors[i][0];
        vertices[i].g = colors[i][1];
        vertices[i].b = colors[i][2];
    }
    return sizeof(agb_vertex) * 3u;
}

static int write_ppm(const char *path, const uint8_t *rgba, unsigned width, unsigned height) {
    char header[64];
    unsigned long pos = 0;
    unsigned x, y;
    int fd;
    if (!path) return 0;
    pos = append_text(header, sizeof(header), pos, "P6\n");
    pos = append_u32(header, sizeof(header), pos, width);
    pos = append_text(header, sizeof(header), pos, " ");
    pos = append_u32(header, sizeof(header), pos, height);
    pos = append_text(header, sizeof(header), pos, "\n255\n");
    fd = open(path, AGB_O_WRONLY | AGB_O_CREAT | AGB_O_TRUNC, 0644);
    if (fd < 0) return -1;
    write(fd, header, pos);
    for (y = 0; y < height; ++y) {
        for (x = 0; x < width; ++x) {
            const uint8_t *p = rgba + ((unsigned long) y * width + x) * 4u;
            uint8_t rgb[3];
            rgb[0] = p[0];
            rgb[1] = p[1];
            rgb[2] = p[2];
            write(fd, rgb, 3);
        }
    }
    close(fd);
    return 0;
}

static void analyze_pixels(const uint8_t *rgba, unsigned width, unsigned height,
                           agb_pixel_stats *stats) {
    static const uint8_t clear[3] = { 13, 15, 26 };
    uint8_t seen[4096];
    unsigned x, y;
    unsigned long i;
    for (i = 0; i < sizeof(seen); ++i) seen[i] = 0;
    stats->non_background = 0;
    stats->distinct_colors = 0;
    stats->center = 0;
    stats->center_set = 0;
    for (y = 0; y < height; ++y) {
        for (x = 0; x < width; ++x) {
            const uint8_t *p = rgba + ((unsigned long) y * width + x) * 4u;
            int diff = (int) p[0] - clear[0];
            int key;
            if (diff < 0) diff = -diff;
            if ((int) p[1] - clear[1] > diff) diff = (int) p[1] - clear[1];
            if ((int) clear[1] - p[1] > diff) diff = (int) clear[1] - p[1];
            if ((int) p[2] - clear[2] > diff) diff = (int) p[2] - clear[2];
            if ((int) clear[2] - p[2] > diff) diff = (int) clear[2] - p[2];
            if (diff > 12) stats->non_background++;
            key = ((p[0] >> 4) << 8) | ((p[1] >> 4) << 4) | (p[2] >> 4);
            if (!seen[key]) {
                seen[key] = 1;
                stats->distinct_colors++;
            }
        }
    }
    if (width && height) {
        const uint8_t *p = rgba + ((unsigned long) (height / 2) * width + (width / 2)) * 4u;
        stats->center = ((uint32_t) p[0] << 24) | ((uint32_t) p[1] << 16) |
                        ((uint32_t) p[2] << 8) | p[3];
        stats->center_set = 1;
    }
}

int agb_render_triangle(agb_client *client, unsigned width, unsigned height,
                        const char *ppm_path, char *report, unsigned long report_cap) {
    agb_rep rep;
    agb_physical_info info;
    agb_vertex vertices[3];
    agb_vertex_attr attrs[2];
    agb_begin_rp begin;
    uint32_t vs_bytes = (uint32_t) AGB_VERTEX_SPIRV_BYTES;
    uint32_t fs_bytes = (uint32_t) AGB_FRAGMENT_SPIRV_BYTES;
    uint32_t vertex_bytes;
    uint32_t image_offset;
    unsigned long pos = 0;
    const char *step = "init";
    uint64_t device, vs, fs, vertex_buffer, vertex_memory = 0, image, image_memory = 0;
    uint64_t view, pass, framebuffer, pipeline, pool, cmd, fence, readback, readback_memory = 0;
    uint64_t buffer_size, buffer_bits;
    uint32_t readback_size = width * height * 4u;
    agb_pixel_stats stats;
    int rc;

    if (!client || !client->shm || !report || report_cap < 64) return -1;
    if (width < 8 || height < 8 || width > 2048 || height > 2048) return -2;
    report[0] = 0;

    step = "physical";
    rc = agb_call(client, AGB_OP_PHYSICAL, 0, 0, 0, 0, 0, 0, 0, 0, &rep,
                  &info, sizeof(info));
    if (rc != 0 || rep.len != sizeof(info)) return report_fail(report, report_cap, step, rc);

    step = "device";
    rc = agb_call(client, AGB_OP_CREATE_DEVICE, 0, 0, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    device = rep.a;

    /* SPIR-V: guest-authored modules, copied into the shared region. */
    step = "upload-spirv";
    if (AGB_VS_OFFSET + vs_bytes > AGB_SHM_UPLOAD_LIMIT ||
        AGB_FS_OFFSET + fs_bytes > AGB_SHM_UPLOAD_LIMIT) {
        return report_fail(report, report_cap, step, AGB_ERR_RANGE);
    }
    {
        uint8_t *shm = (uint8_t *) client->shm;
        unsigned long i;
        for (i = 0; i < vs_bytes; ++i) {
            shm[AGB_VS_OFFSET + i] = ((const uint8_t *) agb_vertex_spirv)[i];
        }
        for (i = 0; i < fs_bytes; ++i) {
            shm[AGB_FS_OFFSET + i] = ((const uint8_t *) agb_fragment_spirv)[i];
        }
    }

    step = "shader-vs";
    rc = agb_call(client, AGB_OP_CREATE_SHADER, AGB_VS_OFFSET, vs_bytes, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    vs = rep.a;

    step = "shader-fs";
    rc = agb_call(client, AGB_OP_CREATE_SHADER, AGB_FS_OFFSET, fs_bytes, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    fs = rep.a;

    /* Guest-computed geometry. */
    step = "vertices";
    vertex_bytes = (uint32_t) build_vertices(vertices);
    if (AGB_VERTEX_OFFSET + vertex_bytes > AGB_SHM_UPLOAD_LIMIT) {
        return report_fail(report, report_cap, step, AGB_ERR_RANGE);
    }
    {
        uint8_t *shm = (uint8_t *) client->shm + AGB_VERTEX_OFFSET;
        const uint8_t *src = (const uint8_t *) vertices;
        unsigned long i;
        for (i = 0; i < vertex_bytes; ++i) shm[i] = src[i];
    }

    step = "buffer";
    rc = agb_call(client, AGB_OP_CREATE_BUFFER, vertex_bytes, AGB_BUFFER_USAGE_VERTEX_BUFFER,
                  0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    vertex_buffer = rep.a;

    step = "buffer-req";
    rc = agb_call(client, AGB_OP_BUFFER_REQ, vertex_buffer, 0, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    buffer_size = rep.a;
    buffer_bits = rep.c;

    step = "buffer-memory";
    {
        int type = pick_memory_type(&info, (uint32_t) buffer_bits,
                                    AGB_MEMORY_HOST_VISIBLE,
                                    AGB_MEMORY_HOST_VISIBLE | AGB_MEMORY_HOST_COHERENT);
        if (type < 0) return report_fail(report, report_cap, step, AGB_ERR_STATE);
        rc = agb_call(client, AGB_OP_ALLOC_MEMORY, buffer_size, (uint64_t) type, 0, 0, 0, 0, 0, 0,
                      &rep, 0, 0);
        if (rc != 0) return report_fail(report, report_cap, step, rc);
        vertex_memory = rep.a;
    }

    step = "buffer-bind";
    rc = agb_call(client, AGB_OP_BIND_BUFFER, vertex_buffer, vertex_memory, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "buffer-write";
    rc = agb_call(client, AGB_OP_WRITE_MEMORY, vertex_memory, 0, AGB_VERTEX_OFFSET, vertex_bytes,
                  0, 0, NULL, 0, &rep, NULL, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "image";
    rc = agb_call(client, AGB_OP_CREATE_IMAGE, width, height, AGB_FORMAT_R8G8B8A8_UNORM,
                  AGB_IMAGE_USAGE_COLOR_ATTACHMENT | AGB_IMAGE_USAGE_TRANSFER_SRC,
                  AGB_IMAGE_TILING_OPTIMAL, 0, NULL, 0, &rep, NULL, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    image = rep.a;

    step = "image-req";
    rc = agb_call(client, AGB_OP_IMAGE_REQ, image, 0, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    buffer_size = rep.a;
    buffer_bits = rep.c;

    step = "image-memory";
    {
        int type = pick_memory_type(&info, (uint32_t) buffer_bits,
                                    AGB_MEMORY_DEVICE_LOCAL, AGB_MEMORY_DEVICE_LOCAL);
        if (type < 0) type = pick_memory_type(&info, (uint32_t) buffer_bits, 0, 0);
        if (type < 0) return report_fail(report, report_cap, step, AGB_ERR_STATE);
        rc = agb_call(client, AGB_OP_ALLOC_MEMORY, buffer_size, (uint64_t) type, 0, 0, 0, 0, 0, 0,
                      &rep, 0, 0);
        if (rc != 0) return report_fail(report, report_cap, step, rc);
        image_memory = rep.a;
    }

    step = "image-bind";
    rc = agb_call(client, AGB_OP_BIND_IMAGE, image, image_memory, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "view";
    rc = agb_call(client, AGB_OP_CREATE_VIEW, image, AGB_FORMAT_R8G8B8A8_UNORM, AGB_IMAGE_ASPECT_COLOR,
                  0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    view = rep.a;

    step = "render-pass";
    rc = agb_call(client, AGB_OP_CREATE_RENDER_PASS, AGB_FORMAT_R8G8B8A8_UNORM,
                  AGB_ATTACHMENT_LOAD_CLEAR, AGB_ATTACHMENT_STORE,
                  AGB_IMAGE_LAYOUT_UNDEFINED, AGB_IMAGE_LAYOUT_TRANSFER_SRC, 0,
                  NULL, 0, &rep, NULL, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    pass = rep.a;

    step = "framebuffer";
    rc = agb_call(client, AGB_OP_CREATE_FRAMEBUFFER, pass, view, width, height, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    framebuffer = rep.a;

    step = "pipeline";
    attrs[0].location = 0;
    attrs[0].format = AGB_FORMAT_R32G32_SFLOAT;
    attrs[0].offset = 0;
    attrs[0].reserved = 0;
    attrs[1].location = 1;
    attrs[1].format = AGB_FORMAT_R32G32B32_SFLOAT;
    attrs[1].offset = 8;
    attrs[1].reserved = 0;
    rc = agb_call(client, AGB_OP_CREATE_PIPELINE, vs, fs, pass, AGB_VERTEX_STRIDE,
                  AGB_TOPOLOGY_TRIANGLE_LIST, AGB_CULL_NONE,
                  attrs, sizeof(attrs), &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    pipeline = rep.a;

    step = "cmdpool";
    rc = agb_call(client, AGB_OP_CREATE_CMDPOOL, 0, 0, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    pool = rep.a;

    step = "cmd";
    rc = agb_call(client, AGB_OP_ALLOC_CMD, pool, 0, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    cmd = rep.a;

    step = "cmd-begin";
    rc = agb_call(client, AGB_OP_CMD_BEGIN, cmd, 0, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "cmd-begin-rp";
    begin.clear[0] = 0.05f;
    begin.clear[1] = 0.06f;
    begin.clear[2] = 0.10f;
    begin.clear[3] = 1.0f;
    begin.width = width;
    begin.height = height;
    rc = agb_call(client, AGB_OP_CMD_BEGIN_RP, cmd, pass, framebuffer, 0, 0, 0,
                  &begin, sizeof(begin), &rep, NULL, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "cmd-bind-pipeline";
    rc = agb_call(client, AGB_OP_CMD_BIND_PIPELINE, cmd, pipeline, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "cmd-bind-vb";
    rc = agb_call(client, AGB_OP_CMD_BIND_VB, cmd, vertex_buffer, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "cmd-draw";
    rc = agb_call(client, AGB_OP_CMD_DRAW, cmd, AGB_VERTEX_COUNT, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "cmd-end-rp";
    rc = agb_call(client, AGB_OP_CMD_END_RP, cmd, 0, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "cmd-barrier";
    rc = agb_call(client, AGB_OP_CMD_IMAGE_BARRIER, cmd, image, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    /* Readback buffer (host visible) and copy inside the same command buffer. */
    step = "readback-buffer";
    rc = agb_call(client, AGB_OP_CREATE_BUFFER, readback_size, AGB_BUFFER_USAGE_TRANSFER_DST,
                  0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    readback = rep.a;
    rc = agb_call(client, AGB_OP_BUFFER_REQ, readback, 0, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    buffer_size = rep.a;
    buffer_bits = rep.c;
    {
        int type = pick_memory_type(&info, (uint32_t) buffer_bits, AGB_MEMORY_HOST_VISIBLE,
                                    AGB_MEMORY_HOST_VISIBLE | AGB_MEMORY_HOST_COHERENT);
        if (type < 0) return report_fail(report, report_cap, step, AGB_ERR_STATE);
        rc = agb_call(client, AGB_OP_ALLOC_MEMORY, buffer_size, (uint64_t) type, 0, 0, 0, 0, 0, 0,
                      &rep, 0, 0);
        if (rc != 0) return report_fail(report, report_cap, step, rc);
        readback_memory = rep.a;
    }
    rc = agb_call(client, AGB_OP_BIND_BUFFER, readback, readback_memory, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "cmd-copy";
    rc = agb_call(client, AGB_OP_CMD_COPY_IMAGE_TO_BUFFER, cmd, image, readback, width, height,
                  0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "cmd-end";
    rc = agb_call(client, AGB_OP_CMD_END, cmd, 0, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "fence";
    rc = agb_call(client, AGB_OP_CREATE_FENCE, 0, 0, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);
    fence = rep.a;

    step = "submit";
    rc = agb_call(client, AGB_OP_QUEUE_SUBMIT, cmd, fence, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "wait";
    rc = agb_call(client, AGB_OP_WAIT_FENCE, fence, 2000000000ull, 0, 0, 0, 0, 0, 0, &rep, 0, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "read-memory";
    rc = agb_call(client, AGB_OP_READ_MEMORY, readback_memory, 0, AGB_SHM_READBACK, readback_size,
                  0, 0, NULL, 0, &rep, NULL, 0);
    if (rc != 0) return report_fail(report, report_cap, step, rc);

    step = "analyze";
    analyze_pixels((const uint8_t *) client->shm + AGB_SHM_READBACK, width, height, &stats);
    if (stats.non_background < 100) {
        return report_fail(report, report_cap, "no-pixels", -4);
    }

    step = "ppm";
    if (write_ppm(ppm_path, (const uint8_t *) client->shm + AGB_SHM_READBACK, width, height) != 0) {
        return report_fail(report, report_cap, step, -5);
    }

    /* Report. */
    pos = append_text(report, report_cap, pos, "AGB|device=");
    pos = append_text(report, report_cap, pos, info.name);
    pos = append_text(report, report_cap, pos, "|vendor=");
    pos = append_hex(report, report_cap, pos, info.vendor_id);
    pos = append_text(report, report_cap, pos, "|deviceId=");
    pos = append_hex(report, report_cap, pos, info.device_id);
    pos = append_text(report, report_cap, pos, "|api=");
    pos = append_u32(report, report_cap, pos, info.api_version >> 22);
    pos = append_text(report, report_cap, pos, ".");
    pos = append_u32(report, report_cap, pos, (info.api_version >> 12) & 0x3FF);
    pos = append_text(report, report_cap, pos, "|frame=");
    pos = append_u32(report, report_cap, pos, width);
    pos = append_text(report, report_cap, pos, "x");
    pos = append_u32(report, report_cap, pos, height);
    pos = append_text(report, report_cap, pos, "|center=");
    pos = append_hex(report, report_cap, pos, stats.center);
    pos = append_text(report, report_cap, pos, "|nonbg=");
    pos = append_u32(report, report_cap, pos, stats.non_background);
    pos = append_text(report, report_cap, pos, "|colors=");
    pos = append_u32(report, report_cap, pos, stats.distinct_colors);
    pos = append_text(report, report_cap, pos, "|ppm=");
    pos = append_text(report, report_cap, pos, ppm_path ? ppm_path : "-");
    pos = append_text(report, report_cap, pos, "|result=ok");

    /* Best-effort cleanup; the demo may exit right after this. */
    if (fence) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_FENCE, fence, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (pool) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_CMDPOOL, pool, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (pipeline) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_PIPELINE, pipeline, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (framebuffer) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_FRAMEBUFFER, framebuffer, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (pass) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_RENDER_PASS, pass, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (view) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_VIEW, view, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (readback) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_BUFFER, readback, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (readback_memory) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_MEMORY, readback_memory, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (image) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_IMAGE, image, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (image_memory) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_MEMORY, image_memory, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (vertex_buffer) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_BUFFER, vertex_buffer, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (vertex_memory) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_MEMORY, vertex_memory, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (vs) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_SHADER, vs, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    if (fs) agb_call(client, AGB_OP_DESTROY, AGB_OBJ_SHADER, fs, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    (void) device;
    (void) image_offset;
    return 0;
}
