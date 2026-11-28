/*
 * AGB Native Host (Bionic / NDK).
 *
 * Runs inside the Android app process, owns the real Vulkan device from
 * libvulkan.so (the OEM driver) and executes the commands received over the
 * AGB socket. It never renders on the CPU: every pixel comes from the GPU.
 */
#include <android/log.h>
#include <vulkan/vulkan.h>

#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "agb_host.h"
#include "agb_protocol.h"
#include "agb_bc.h"
#include "agb_caps.h"

#define TAG "AndroidPC-AGBHost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#ifndef SYS_memfd_create
#define SYS_memfd_create 279
#endif
#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

typedef struct agb_obj {
    uint32_t kind;
    void *ptr;
    void *map;
    uint64_t size;
    uint32_t flags; /* VkMemoryPropertyFlags for memory objects */
    uint32_t orig_format;   /* guest format (BC on virtual images) */
    uint32_t target_format; /* real host format */
    uint32_t mip_levels;
    uint64_t memory_id;     /* bound memory object for buffers/images */
    uint64_t memory_offset;
} agb_obj;

typedef struct agb_vk_state {
    VkInstance instance;
    VkPhysicalDevice physical;
    VkDevice device;
    VkQueue queue;
    uint32_t queue_family;
    VkPhysicalDeviceProperties props;
    VkPhysicalDeviceMemoryProperties memory;
    agb_physical_info info;
} agb_vk_state;

static agb_vk_state g_vk;
static int g_vk_ready = 0;
static agb_acv_report g_acv;

/* ------------------------------------------------------------ cost counters --
 *
 * Real measured cost per client session: wire bytes, shared-memory bytes,
 * per-operation calls, BC decode output and the staging memory it pins. The
 * numbers are logged when the guest disconnects, so no claim about cost is
 * made without evidence from a real run.
 */
typedef struct agb_stats {
    uint64_t requests;
    uint64_t ops[AGB_OP_LAST];
    uint64_t sock_in;
    uint64_t sock_out;
    uint64_t shm_in;
    uint64_t shm_out;
    uint64_t bc_blocks;
    uint64_t bc_src_bytes;
    uint64_t bc_dst_bytes;
    uint64_t bc_ns;
    uint64_t staging_live;
    uint64_t staging_peak;
    uint64_t staging_bytes;
} agb_stats;

static agb_stats g_stats;

static uint64_t mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t) ts.tv_sec * 1000000000ull + (uint64_t) ts.tv_nsec;
}

static void stats_reset(void) {
    memset(&g_stats, 0, sizeof(g_stats));
}

static void stats_log(void) {
    if (!g_stats.requests) return;
    LOGI("stats: req=%llu sock_in=%llu sock_out=%llu shm_in=%llu shm_out=%llu",
         (unsigned long long) g_stats.requests,
         (unsigned long long) g_stats.sock_in,
         (unsigned long long) g_stats.sock_out,
         (unsigned long long) g_stats.shm_in,
         (unsigned long long) g_stats.shm_out);
    LOGI("stats ops: image=%llu shader=%llu pipe=%llu draw=%llu submit=%llu "
         "waitfence=%llu qidle=%llu didle=%llu write=%llu read=%llu b2i=%llu",
         (unsigned long long) g_stats.ops[AGB_OP_CREATE_IMAGE],
         (unsigned long long) g_stats.ops[AGB_OP_CREATE_SHADER],
         (unsigned long long) g_stats.ops[AGB_OP_CREATE_PIPELINE],
         (unsigned long long) g_stats.ops[AGB_OP_CMD_DRAW],
         (unsigned long long) g_stats.ops[AGB_OP_QUEUE_SUBMIT],
         (unsigned long long) g_stats.ops[AGB_OP_WAIT_FENCE],
         (unsigned long long) g_stats.ops[AGB_OP_QUEUE_WAIT_IDLE],
         (unsigned long long) g_stats.ops[AGB_OP_DEVICE_WAIT_IDLE],
         (unsigned long long) g_stats.ops[AGB_OP_WRITE_MEMORY],
         (unsigned long long) g_stats.ops[AGB_OP_READ_MEMORY],
         (unsigned long long) g_stats.ops[AGB_OP_CMD_COPY_BUFFER_TO_IMAGE]);
    LOGI("stats bc: blocks=%llu src=%llu dst=%llu us=%llu staging_live=%llu "
         "staging_peak_bufs=%llu staging_bytes=%llu",
         (unsigned long long) g_stats.bc_blocks,
         (unsigned long long) g_stats.bc_src_bytes,
         (unsigned long long) g_stats.bc_dst_bytes,
         (unsigned long long) (g_stats.bc_ns / 1000ull),
         (unsigned long long) g_stats.staging_live,
         (unsigned long long) g_stats.staging_peak,
         (unsigned long long) g_stats.staging_bytes);
}

static agb_obj *g_objects = NULL;
static uint32_t g_object_count = 0;
static uint32_t g_object_capacity = 0;

static int g_listen_fd = -1;
/* Second listener in the abstract namespace: the guest runs under PRoot with
 * the shell UID, which SELinux keeps out of the app's private directory, but
 * abstract sockets need no filesystem path and work across both. */
static int g_abs_fd = -1;
static volatile int g_running = 0;
static pthread_t g_thread;
static int g_thread_started = 0;
static char g_socket_path[256];

static void agb_log_error(const char *where, VkResult rc) {
    LOGE("%s failed: VkResult %d", where, (int) rc);
}

/* ------------------------------------------------------------------ objects */

static void objects_reset(void) {
    free(g_objects);
    g_objects = NULL;
    g_object_count = 0;
    g_object_capacity = 0;
}

static uint64_t object_add(uint32_t kind, void *ptr) {
    if (g_object_count == g_object_capacity) {
        uint32_t next = g_object_capacity ? g_object_capacity * 2 : 64;
        agb_obj *grown = (agb_obj *) realloc(g_objects, next * sizeof(agb_obj));
        if (!grown) return 0;
        g_objects = grown;
        g_object_capacity = next;
    }
    g_object_count++;
    agb_obj *o = &g_objects[g_object_count - 1];
    memset(o, 0, sizeof(*o));
    o->kind = kind;
    o->ptr = ptr;
    return g_object_count; /* 1-based id, 0 means failure */
}

static agb_obj *object_get(uint64_t id, uint32_t kind) {
    if (id == 0 || id > g_object_count) return NULL;
    agb_obj *o = &g_objects[id - 1];
    if (o->kind != kind || !o->ptr) return NULL;
    return o;
}

static void object_remove(uint64_t id, uint32_t kind) {
    agb_obj *o = object_get(id, kind);
    if (!o) return;
    o->map = NULL;
    o->ptr = NULL;
    o->kind = 0;
    o->size = 0;
}

/* ------------------------------------------------------- BC upload staging --
 * Decoded BC pixels travel through a host-visible buffer that the GPU copies
 * from. It must outlive the submitted copy, so it is kept until the guest
 * reaches a queue/device idle point (which is where uploads end) or shutdown.
 */
typedef struct agb_pending_upload {
    VkBuffer buffer;
    VkDeviceMemory memory;
    uint64_t size;
    struct agb_pending_upload *next;
} agb_pending_upload;

static agb_pending_upload *g_pending_uploads = NULL;

static int staging_create(VkDeviceSize size, VkBuffer *buffer, VkDeviceMemory *memory,
                          void **map) {
    VkBufferCreateInfo info;
    VkMemoryRequirements req;
    VkMemoryAllocateInfo alloc;
    uint32_t type;
    int found = -1;
    for (type = 0; type < g_vk.memory.memoryTypeCount; ++type) {
        VkMemoryPropertyFlags flags = g_vk.memory.memoryTypes[type].propertyFlags;
        if ((flags & (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                      VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) ==
            (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) {
            found = (int) type;
            break;
        }
    }
    if (found < 0) return AGB_ERR_UNSUPPORTED;
    memset(&info, 0, sizeof(info));
    info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    info.size = size;
    info.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
    info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (vkCreateBuffer(g_vk.device, &info, NULL, buffer) != VK_SUCCESS) return AGB_ERR_NOMEM;
    vkGetBufferMemoryRequirements(g_vk.device, *buffer, &req);
    if (!(req.memoryTypeBits & (1u << found))) {
        /* Prefer a host-visible type that the buffer accepts. */
        int alt = -1;
        for (type = 0; type < g_vk.memory.memoryTypeCount; ++type) {
            VkMemoryPropertyFlags flags = g_vk.memory.memoryTypes[type].propertyFlags;
            if ((req.memoryTypeBits & (1u << type)) &&
                (flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)) {
                alt = (int) type;
                if (flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) break;
            }
        }
        if (alt < 0) {
            vkDestroyBuffer(g_vk.device, *buffer, NULL);
            *buffer = VK_NULL_HANDLE;
            return AGB_ERR_UNSUPPORTED;
        }
        found = alt;
    }
    memset(&alloc, 0, sizeof(alloc));
    alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    alloc.allocationSize = req.size;
    alloc.memoryTypeIndex = (uint32_t) found;
    if (vkAllocateMemory(g_vk.device, &alloc, NULL, memory) != VK_SUCCESS) {
        vkDestroyBuffer(g_vk.device, *buffer, NULL);
        *buffer = VK_NULL_HANDLE;
        return AGB_ERR_NOMEM;
    }
    if (vkBindBufferMemory(g_vk.device, *buffer, *memory, 0) != VK_SUCCESS) {
        vkFreeMemory(g_vk.device, *memory, NULL);
        vkDestroyBuffer(g_vk.device, *buffer, NULL);
        *buffer = VK_NULL_HANDLE;
        *memory = VK_NULL_HANDLE;
        return AGB_ERR_STATE;
    }
    if (map && vkMapMemory(g_vk.device, *memory, 0, VK_WHOLE_SIZE, 0, map) != VK_SUCCESS) {
        *map = NULL;
    }
    return AGB_OK;
}

static void pending_upload_add(VkBuffer buffer, VkDeviceMemory memory, uint64_t size) {
    agb_pending_upload *entry = (agb_pending_upload *) malloc(sizeof(*entry));
    if (!entry) return;
    entry->buffer = buffer;
    entry->memory = memory;
    entry->size = size;
    entry->next = g_pending_uploads;
    g_pending_uploads = entry;
    g_stats.staging_live += 1;
    g_stats.staging_bytes += size;
    if (g_stats.staging_live > g_stats.staging_peak) {
        g_stats.staging_peak = g_stats.staging_live;
    }
}

static void pending_upload_release(void) {
    while (g_pending_uploads) {
        agb_pending_upload *entry = g_pending_uploads;
        g_pending_uploads = entry->next;
        vkDestroyBuffer(g_vk.device, entry->buffer, NULL);
        vkFreeMemory(g_vk.device, entry->memory, NULL);
        if (g_stats.staging_live) g_stats.staging_live -= 1;
        free(entry);
    }
}

/* --------------------------------------------------------------- Vulkan init */

static int fill_physical_info(void) {
    agb_physical_info *info = &g_vk.info;
    uint32_t i;
    memset(info, 0, sizeof(*info));
    snprintf(info->name, sizeof(info->name), "%s", g_vk.props.deviceName);
    info->api_version = g_vk.props.apiVersion;
    info->driver_version = g_vk.props.driverVersion;
    info->vendor_id = g_vk.props.vendorID;
    info->device_id = g_vk.props.deviceID;
    info->device_type = (uint32_t) g_vk.props.deviceType;
    info->max_image_dimension_2d = g_vk.props.limits.maxImageDimension2D;
    info->max_framebuffer_width = g_vk.props.limits.maxFramebufferWidth;
    info->max_framebuffer_height = g_vk.props.limits.maxFramebufferHeight;
    info->max_viewport_width = (uint32_t) g_vk.props.limits.maxViewportDimensions[0];
    info->max_viewport_height = (uint32_t) g_vk.props.limits.maxViewportDimensions[1];
    info->max_vertex_bindings = g_vk.props.limits.maxVertexInputBindings;
    info->max_vertex_attributes = g_vk.props.limits.maxVertexInputAttributes;
    info->max_vertex_input_stride = g_vk.props.limits.maxVertexInputBindingStride;
    info->max_push_constants_size = g_vk.props.limits.maxPushConstantsSize;
    info->max_uniform_buffer_range = g_vk.props.limits.maxUniformBufferRange;
    info->max_storage_buffer_range = g_vk.props.limits.maxStorageBufferRange;
    info->max_compute_workgroup_count[0] = g_vk.props.limits.maxComputeWorkGroupCount[0];
    info->max_compute_workgroup_count[1] = g_vk.props.limits.maxComputeWorkGroupCount[1];
    info->max_compute_workgroup_count[2] = g_vk.props.limits.maxComputeWorkGroupCount[2];
    info->max_compute_workgroup_size[0] = g_vk.props.limits.maxComputeWorkGroupSize[0];
    info->max_compute_workgroup_size[1] = g_vk.props.limits.maxComputeWorkGroupSize[1];
    info->max_compute_workgroup_size[2] = g_vk.props.limits.maxComputeWorkGroupSize[2];
    info->max_compute_workgroup_invocations = g_vk.props.limits.maxComputeWorkGroupInvocations;
    info->timestamp_period_bits = 0;

    uint32_t count = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(g_vk.physical, &count, NULL);
    if (count > 8) count = 8;
    info->queue_family_count = count;
    VkQueueFamilyProperties queues[8];
    memset(queues, 0, sizeof(queues));
    if (count) vkGetPhysicalDeviceQueueFamilyProperties(g_vk.physical, &count, queues);
    for (i = 0; i < count; ++i) {
        info->queues[i].flags = queues[i].queueFlags;
        info->queues[i].count = queues[i].queueCount;
    }

    info->memory_type_count = g_vk.memory.memoryTypeCount;
    info->memory_heap_count = g_vk.memory.memoryHeapCount;
    for (i = 0; i < g_vk.memory.memoryTypeCount && i < 16; ++i) {
        uint32_t heap = g_vk.memory.memoryTypes[i].heapIndex;
        info->memory_types[i].flags = g_vk.memory.memoryTypes[i].propertyFlags;
        info->memory_types[i].heap = heap;
        info->memory_types[i].heap_size =
                heap < g_vk.memory.memoryHeapCount ? g_vk.memory.memoryHeaps[heap].size : 0;
    }
    return 0;
}

/* The bridge exposes only what the host driver really supports, so the
   startup log records the extensions DXVK negotiates. One line, presence
   only: enough to pick the guest's advertised set without a probe tool. */
static int host_extension_present(const char *name) {
    uint32_t count = 0;
    VkExtensionProperties *available;
    int present = 0;
    if (vkEnumerateDeviceExtensionProperties(g_vk.physical, NULL, &count, NULL) != VK_SUCCESS ||
        count == 0) {
        return 0;
    }
    available = (VkExtensionProperties *) calloc(count, sizeof(*available));
    if (!available) return 0;
    if (vkEnumerateDeviceExtensionProperties(g_vk.physical, NULL, &count, available) == VK_SUCCESS) {
        for (uint32_t a = 0; a < count; ++a) {
            if (strcmp(available[a].extensionName, name) == 0) { present = 1; break; }
        }
    }
    free(available);
    return present;
}

static void host_log_extensions(void) {
    static const char *wanted[] = {
        "VK_KHR_shader_draw_parameters",
        "VK_KHR_timeline_semaphore",
        "VK_KHR_maintenance1",
        "VK_KHR_maintenance2",
        "VK_KHR_maintenance3",
        "VK_EXT_host_query_reset",
        "VK_EXT_transform_feedback",
        "VK_EXT_vertex_attribute_divisor",
        "VK_EXT_depth_clip_enable",
        "VK_EXT_custom_border_color",
        "VK_EXT_robustness2",
        "VK_EXT_memory_priority",
        "VK_EXT_shader_demote_to_helper_invocation",
        "VK_EXT_descriptor_indexing",
    };
    const uint32_t wanted_count = (uint32_t) (sizeof(wanted) / sizeof(wanted[0]));
    uint32_t count = 0;
    VkExtensionProperties *available = NULL;
    char line[512];
    size_t used = 0;

    if (vkEnumerateDeviceExtensionProperties(g_vk.physical, NULL, &count, NULL) != VK_SUCCESS ||
        count == 0) {
        LOGE("extension list unavailable");
        return;
    }
    available = (VkExtensionProperties *) calloc(count, sizeof(*available));
    if (!available) return;
    if (vkEnumerateDeviceExtensionProperties(g_vk.physical, NULL, &count, available) != VK_SUCCESS) {
        free(available);
        return;
    }
    line[0] = '\0';
    for (uint32_t w = 0; w < wanted_count; ++w) {
        int present = 0;
        for (uint32_t a = 0; a < count; ++a) {
            if (strcmp(available[a].extensionName, wanted[w]) == 0) { present = 1; break; }
        }
        if (used < sizeof(line) - 40) {
            used += (size_t) snprintf(line + used, sizeof(line) - used, "%s%s=%d",
                                      used ? " " : "", wanted[w] + 7, present);
        }
    }
    LOGI("device extensions (%u): %s", count, line);
    free(available);
}

static void host_log_dxvk_features(void) {
    VkPhysicalDeviceFeatures f;
    memset(&f, 0, sizeof(f));
    vkGetPhysicalDeviceFeatures(g_vk.physical, &f);
    LOGI("core features: geometry=%d tess=%d robust=%d ssboWOF=%d depthClamp=%d "
         "fillNonSolid=%d pipelineStats=%d sampleRate=%d aniso=%d clip=%d cull=%d bc=%d "
         "occPrecise=%d indepBlend=%d multiViewport=%d fullDrawIdx=%d logicOp=%d "
         "gatherExt=%d dualSrc=%d cubeArray=%d drawIndirect1st=%d shaderStorage16=%d",
         f.geometryShader, f.tessellationShader, f.robustBufferAccess,
         f.shaderStorageImageWriteWithoutFormat, f.depthClamp, f.fillModeNonSolid,
         f.pipelineStatisticsQuery, f.sampleRateShading, f.samplerAnisotropy,
         f.shaderClipDistance, f.shaderCullDistance, f.textureCompressionBC,
         f.occlusionQueryPrecise, f.independentBlend, f.multiViewport,
         f.fullDrawIndexUint32, f.logicOp, f.shaderImageGatherExtended, f.dualSrcBlend,
         f.imageCubeArray, f.drawIndirectFirstInstance, f.shaderStorageImageExtendedFormats);
    LOGI("dxvk extras: depthBiasClamp=%d fragStoresAtomics=%d multiDrawIndirect=%d "
         "shaderInt64=%d ssboReadWOF=%d variableMSAA=%d vertexStoresAtomics=%d "
         "shaderFloat64=%d",
         f.depthBiasClamp, f.fragmentStoresAndAtomics, f.multiDrawIndirect,
         f.shaderInt64, f.shaderStorageImageReadWithoutFormat, f.variableMultisampleRate,
         f.vertexPipelineStoresAndAtomics, f.shaderFloat64);
}

static int host_vk_init(void) {
    if (g_vk_ready) return 0;
    memset(&g_vk, 0, sizeof(g_vk));

    VkApplicationInfo app;
    memset(&app, 0, sizeof(app));
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "AndroidPC AGB host";
    app.applicationVersion = 1;
    app.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo create;
    memset(&create, 0, sizeof(create));
    create.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    create.pApplicationInfo = &app;

    VkResult rc = vkCreateInstance(&create, NULL, &g_vk.instance);
    if (rc != VK_SUCCESS) {
        agb_log_error("vkCreateInstance", rc);
        return -1;
    }

    uint32_t count = 0;
    rc = vkEnumeratePhysicalDevices(g_vk.instance, &count, NULL);
    if (rc != VK_SUCCESS || count == 0) {
        LOGE("no Vulkan devices (rc=%d count=%u)", (int) rc, count);
        vkDestroyInstance(g_vk.instance, NULL);
        g_vk.instance = VK_NULL_HANDLE;
        return -2;
    }
    if (count > 8) count = 8;
    VkPhysicalDevice devices[8];
    memset(devices, 0, sizeof(devices));
    vkEnumeratePhysicalDevices(g_vk.instance, &count, devices);

    for (uint32_t i = 0; i < count; ++i) {
        VkPhysicalDeviceProperties props;
        vkGetPhysicalDeviceProperties(devices[i], &props);
        if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) continue;
        uint32_t families = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(devices[i], &families, NULL);
        if (!families) continue;
        VkQueueFamilyProperties queue_props[16];
        if (families > 16) families = 16;
        vkGetPhysicalDeviceQueueFamilyProperties(devices[i], &families, queue_props);
        for (uint32_t f = 0; f < families; ++f) {
            if ((queue_props[f].queueFlags & VK_QUEUE_GRAPHICS_BIT) && queue_props[f].queueCount) {
                g_vk.physical = devices[i];
                g_vk.props = props;
                g_vk.queue_family = f;
                break;
            }
        }
        if (g_vk.physical) break;
    }
    if (!g_vk.physical) {
        LOGE("no hardware device with a graphics queue");
        vkDestroyInstance(g_vk.instance, NULL);
        g_vk.instance = VK_NULL_HANDLE;
        return -3;
    }

    float priority = 1.0f;
    VkDeviceQueueCreateInfo queue_create;
    memset(&queue_create, 0, sizeof(queue_create));
    queue_create.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    queue_create.queueFamilyIndex = g_vk.queue_family;
    queue_create.queueCount = 1;
    queue_create.pQueuePriorities = &priority;

    VkDeviceCreateInfo device_create;
    VkPhysicalDeviceFeatures enabled_features;
    VkPhysicalDeviceShaderDrawParametersFeatures shader_draw_parameters;
    void *device_pnext = NULL;
    memset(&device_create, 0, sizeof(device_create));
    device_create.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    device_create.queueCreateInfoCount = 1;
    device_create.pQueueCreateInfos = &queue_create;
    /* The guest reports these features to its apps (and DXVK derives its D3D
       feature level from them), so the host device must actually enable
       everything the driver advertises. */
    memset(&enabled_features, 0, sizeof(enabled_features));
    vkGetPhysicalDeviceFeatures(g_vk.physical, &enabled_features);
    device_create.pEnabledFeatures = &enabled_features;

    /* Vulkan 1.1 core feature structs used by shaders that DXVK passes
       through. Extension features stay out until the host enables the
       matching extension at device creation. */
    memset(&shader_draw_parameters, 0, sizeof(shader_draw_parameters));
    shader_draw_parameters.sType =
        VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_DRAW_PARAMETERS_FEATURES;
    {
        VkPhysicalDeviceFeatures2 query;
        PFN_vkGetPhysicalDeviceFeatures2 get_features2 =
            (PFN_vkGetPhysicalDeviceFeatures2) vkGetInstanceProcAddr(
                g_vk.instance, "vkGetPhysicalDeviceFeatures2");
        if (!get_features2) {
            get_features2 = (PFN_vkGetPhysicalDeviceFeatures2) vkGetInstanceProcAddr(
                g_vk.instance, "vkGetPhysicalDeviceFeatures2KHR");
        }
        memset(&query, 0, sizeof(query));
        query.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
        query.pNext = &shader_draw_parameters;
        if (get_features2) get_features2(g_vk.physical, &query);
    }
    if (shader_draw_parameters.shaderDrawParameters) {
        shader_draw_parameters.pNext = device_pnext;
        device_pnext = &shader_draw_parameters;
    }
    device_create.pNext = device_pnext;

    rc = vkCreateDevice(g_vk.physical, &device_create, NULL, &g_vk.device);
    if (rc != VK_SUCCESS) {
        agb_log_error("vkCreateDevice", rc);
        vkDestroyInstance(g_vk.instance, NULL);
        g_vk.instance = VK_NULL_HANDLE;
        return -4;
    }
    vkGetDeviceQueue(g_vk.device, g_vk.queue_family, 0, &g_vk.queue);
    vkGetPhysicalDeviceMemoryProperties(g_vk.physical, &g_vk.memory);
    fill_physical_info();

    /* ACV: BC is a virtual module built on real RGBA/float images. Its state
       is derived from the decoder self-test and the driver's format support,
       never from what the guest would like to see. */
    agb_bc_init(g_vk.physical);
    {
        VkPhysicalDeviceFeatures real;
        uint32_t ext_flags = 0;
        memset(&real, 0, sizeof(real));
        vkGetPhysicalDeviceFeatures(g_vk.physical, &real);
        if (host_extension_present("VK_KHR_shader_draw_parameters"))
            ext_flags |= AGB_XFEAT_SHADER_DRAW_PARAMETERS;
        if (host_extension_present("VK_EXT_host_query_reset"))
            ext_flags |= AGB_XFEAT_HOST_QUERY_RESET;
        if (host_extension_present("VK_EXT_transform_feedback"))
            ext_flags |= AGB_XFEAT_TRANSFORM_FEEDBACK;
        if (host_extension_present("VK_KHR_timeline_semaphore"))
            ext_flags |= AGB_XFEAT_TIMELINE_SEMAPHORE;
        agb_caps_build(&real, agb_bc_verified_mask(), ext_flags, &g_acv);
        agb_caps_log(&g_acv);
    }

    objects_reset();
    g_vk_ready = 1;
    LOGI("host ready: %s api=%u.%u.%u queueFamily=%u",
         g_vk.props.deviceName, VK_VERSION_MAJOR(g_vk.props.apiVersion),
         VK_VERSION_MINOR(g_vk.props.apiVersion), VK_VERSION_PATCH(g_vk.props.apiVersion),
         g_vk.queue_family);
    for (uint32_t i = 0; i < g_vk.memory.memoryTypeCount; ++i) {
        LOGI("memory type %u: flags=0x%08X heap=%u",
             i, g_vk.memory.memoryTypes[i].propertyFlags,
             g_vk.memory.memoryTypes[i].heapIndex);
    }
    host_log_extensions();
    host_log_dxvk_features();
    return 0;
}

static void host_vk_shutdown(void) {
    if (!g_vk_ready) return;
    if (g_vk.device) {
        vkDeviceWaitIdle(g_vk.device);
        pending_upload_release();
        vkDestroyDevice(g_vk.device, NULL);
        g_vk.device = VK_NULL_HANDLE;
    }
    if (g_vk.instance) {
        vkDestroyInstance(g_vk.instance, NULL);
        g_vk.instance = VK_NULL_HANDLE;
    }
    objects_reset();
    g_vk_ready = 0;
}

/* ------------------------------------------------------------------ transport */

static int send_all(int fd, const void *buf, size_t len) {
    const char *p = (const char *) buf;
    while (len) {
        ssize_t n = send(fd, p, len, 0);
        if (n <= 0) return -1;
        g_stats.sock_out += (uint64_t) n;
        p += n;
        len -= (size_t) n;
    }
    return 0;
}

static int recv_all(int fd, void *buf, size_t len) {
    char *p = (char *) buf;
    while (len) {
        ssize_t n = recv(fd, p, len, 0);
        if (n <= 0) return -1;
        g_stats.sock_in += (uint64_t) n;
        p += n;
        len -= (size_t) n;
    }
    return 0;
}

static int send_reply(int fd, agb_rep *rep, const void *payload) {
    if (send_all(fd, rep, sizeof(*rep)) != 0) return -1;
    if (rep->len && payload && send_all(fd, payload, rep->len) != 0) return -1;
    return 0;
}

static int send_hello(int fd, int shm_fd, uint32_t shm_size) {
    struct msghdr msg;
    struct iovec iov;
    struct cmsghdr *cm;
    char control[CMSG_SPACE(sizeof(int))];
    agb_rep rep;

    memset(&rep, 0, sizeof(rep));
    rep.status = AGB_OK;
    rep.a = AGB_PROTO_VERSION;
    rep.b = shm_size;

    memset(&iov, 0, sizeof(iov));
    iov.iov_base = &rep;
    iov.iov_len = sizeof(rep);
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof(control);
    memset(control, 0, sizeof(control));
    cm = CMSG_FIRSTHDR(&msg);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &shm_fd, sizeof(int));

    ssize_t sent = sendmsg(fd, &msg, 0);
    if (sent == (ssize_t) sizeof(rep)) return 0;
    if (sent <= 0) return -1;
    return send_all(fd, (const char *) &rep + sent, sizeof(rep) - (size_t) sent);
}

static int ensure_mapped(agb_obj *memory, uint64_t size) {
    if (!memory || memory->kind != AGB_OBJ_MEMORY) return AGB_ERR_STATE;
    if (memory->map) return AGB_OK;
    VkDeviceMemory mem = (VkDeviceMemory) memory->ptr;
    void *mapped = NULL;
    VkResult rc = vkMapMemory(g_vk.device, mem, 0, VK_WHOLE_SIZE, 0, &mapped);
    if (rc != VK_SUCCESS) return (int) rc;
    memory->map = mapped;
    memory->size = size;
    return AGB_OK;
}

/* ------------------------------------------------------------------- handlers */

static void handle_request(void *shm, uint32_t fd, agb_req *req, agb_rep *rep) {
    /* Single client at a time, so one static buffer is enough and it keeps the
     * 64 KiB payload off the stack. */
    static uint8_t payload[AGB_MAX_PAYLOAD];
    const uint8_t *body = payload;
    VkResult rc = VK_SUCCESS;

    memset(rep, 0, sizeof(*rep));
    if (req->op >= AGB_OP_LAST) {
        rep->status = AGB_ERR_PROTOCOL;
        return;
    }
    g_stats.requests += 1;
    g_stats.ops[req->op] += 1;
    memset(payload, 0, sizeof(payload));
    if (req->len) {
        if (req->len > AGB_MAX_PAYLOAD || recv_all(fd, payload, req->len) != 0) {
            rep->status = AGB_ERR_PROTOCOL;
            return;
        }
    }
    rep->status = AGB_OK;

    switch (req->op) {
        case AGB_OP_HELLO:
            rep->status = AGB_ERR_STATE;
            return;

        case AGB_OP_PHYSICAL: {
            if (!g_vk_ready || !shm) { rep->status = AGB_ERR_STATE; return; }
            memcpy((uint8_t *) shm + AGB_SHM_READBACK, &g_vk.info, sizeof(g_vk.info));
            rep->len = sizeof(g_vk.info);
            rep->a = sizeof(g_vk.info);
            return;
        }

        /* The real feature set of Android's Vulkan driver. The guest cannot
           guess it: DXVK derives its D3D feature level and every optional path
           from these flags, so a zeroed struct would cap it at 9_1. */
        case AGB_OP_PHYSICAL_FEATURES: {
            VkPhysicalDeviceFeatures features;
            if (!g_vk_ready || !shm) { rep->status = AGB_ERR_STATE; return; }
            memset(&features, 0, sizeof(features));
            vkGetPhysicalDeviceFeatures(g_vk.physical, &features);
            memcpy((uint8_t *) shm + AGB_SHM_READBACK, &features, sizeof(features));
            rep->len = sizeof(features);
            rep->a = sizeof(features);
            return;
        }

        /* Full VkPhysicalDeviceLimits of the host driver: descriptor limits,
           push constant size, image/sampler counts, alignment. DXVK sizes its
           internal resources from these; the guest cannot invent them. */
        case AGB_OP_PHYSICAL_LIMITS: {
            VkPhysicalDeviceProperties props;
            if (!g_vk_ready || !shm) { rep->status = AGB_ERR_STATE; return; }
            vkGetPhysicalDeviceProperties(g_vk.physical, &props);
            memcpy((uint8_t *) shm + AGB_SHM_READBACK, &props.limits, sizeof(props.limits));
            rep->len = sizeof(props.limits);
            rep->a = sizeof(props.limits);
            return;
        }

        /* Format capabilities come from the host driver too: DXVK decides
           which D3D formats it can emulate from these answers, so guessing
           would either hide real formats or advertise unusable ones.
           BC formats are virtual: they answer with the replacement format
           only for the operations the bridge implements (sampling and
           transfer), never as render targets or storage images. */
        case AGB_OP_FORMAT_PROPERTIES: {
            VkFormatProperties props;
            agb_bc_plan plan;
            VkFormat format = (VkFormat) req->a;
            if (!g_vk_ready || !shm) { rep->status = AGB_ERR_STATE; return; }
            memset(&props, 0, sizeof(props));
            if (agb_bc_plan_for(format, &plan)) {
                const VkFormatFeatureFlags keep =
                    VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
                    VK_FORMAT_FEATURE_TRANSFER_SRC_BIT |
                    VK_FORMAT_FEATURE_TRANSFER_DST_BIT |
                    VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
                vkGetPhysicalDeviceFormatProperties(g_vk.physical, plan.target, &props);
                props.bufferFeatures = 0;
                props.linearTilingFeatures &= keep;
                props.optimalTilingFeatures &= keep;
                rep->b = 1; /* virtual answer */
            } else {
                vkGetPhysicalDeviceFormatProperties(g_vk.physical, format, &props);
            }
            memcpy((uint8_t *) shm + AGB_SHM_READBACK, &props, sizeof(props));
            rep->len = sizeof(props);
            rep->a = sizeof(props);
            return;
        }

        case AGB_OP_IMAGE_FORMAT_PROPERTIES: {
            VkImageFormatProperties props;
            VkResult rc;
            VkFormat format = (VkFormat) req->a;
            VkImageUsageFlags usage = (VkImageUsageFlags) req->d;
            agb_bc_plan plan;
            if (!g_vk_ready || !shm) { rep->status = AGB_ERR_STATE; return; }
            memset(&props, 0, sizeof(props));
            if (agb_bc_plan_for(format, &plan)) {
                /* A BC texture is a sampled texture here. Attachments and
                   storage images would need the real compressed layout. */
                if (usage & (VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
                             VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT |
                             VK_IMAGE_USAGE_STORAGE_BIT |
                             VK_IMAGE_USAGE_TRANSIENT_ATTACHMENT_BIT |
                             VK_IMAGE_USAGE_INPUT_ATTACHMENT_BIT)) {
                    rep->status = VK_ERROR_FORMAT_NOT_SUPPORTED;
                    return;
                }
                format = plan.target;
            }
            rc = vkGetPhysicalDeviceImageFormatProperties(
                    g_vk.physical, format, (VkImageType) req->b,
                    (VkImageTiling) req->c, usage,
                    (VkImageCreateFlags) req->e, &props);
            rep->status = (int32_t) rc;
            if (rc != VK_SUCCESS) return;
            if (agb_bc_is_bc((VkFormat) req->a)) {
                props.sampleCounts = VK_SAMPLE_COUNT_1_BIT;
            }
            memcpy((uint8_t *) shm + AGB_SHM_READBACK, &props, sizeof(props));
            rep->len = sizeof(props);
            rep->a = sizeof(props);
            return;
        }

        case AGB_OP_ACV_REPORT: {
            if (!shm) { rep->status = AGB_ERR_STATE; return; }
            memcpy((uint8_t *) shm + AGB_SHM_READBACK, &g_acv, sizeof(g_acv));
            rep->len = sizeof(g_acv);
            rep->a = sizeof(g_acv);
            return;
        }

        case AGB_OP_CREATE_DEVICE:
            rep->a = g_vk_ready ? 1 : 0;
            rep->status = g_vk_ready ? AGB_OK : AGB_ERR_STATE;
            return;

        case AGB_OP_CREATE_BUFFER: {
            VkBufferCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
            info.size = (VkDeviceSize) req->a;
            info.usage = (VkBufferUsageFlags) req->b;
            info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
            VkBuffer buffer = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateBuffer(g_vk.device, &info, NULL, &buffer);
            if (rep->status == VK_SUCCESS) {
                rep->a = object_add(AGB_OBJ_BUFFER, buffer);
                if (rep->a && rep->a <= g_object_count) g_objects[rep->a - 1].size = info.size;
            }
            return;
        }

        case AGB_OP_BUFFER_REQ: {
            agb_obj *o = object_get(req->a, AGB_OBJ_BUFFER);
            if (!o) { rep->status = AGB_ERR_STATE; return; }
            VkMemoryRequirements requirements;
            vkGetBufferMemoryRequirements(g_vk.device, (VkBuffer) o->ptr, &requirements);
            rep->a = requirements.size;
            rep->b = requirements.alignment;
            rep->c = requirements.memoryTypeBits;
            return;
        }

        case AGB_OP_CREATE_IMAGE: {
            VkImageCreateInfo info;
            agb_bc_plan plan;
            VkFormat guest_format = (VkFormat) req->c;
            VkFormat target_format = guest_format;
            uint32_t mip_levels = (uint32_t) req->f;
            if (!mip_levels) mip_levels = 1;
            if (agb_bc_plan_for(guest_format, &plan)) target_format = plan.target;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
            info.imageType = VK_IMAGE_TYPE_2D;
            info.format = target_format;
            info.extent.width = (uint32_t) req->a;
            info.extent.height = (uint32_t) req->b;
            info.extent.depth = 1;
            info.mipLevels = mip_levels;
            info.arrayLayers = 1;
            info.samples = VK_SAMPLE_COUNT_1_BIT;
            info.tiling = (VkImageTiling) req->e;
            info.usage = (VkImageUsageFlags) req->d;
            info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
            info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
            VkImage image = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateImage(g_vk.device, &info, NULL, &image);
            LOGI("create-image %ux%u fmt=%d->%d mips=%u usage=0x%X tiling=%d rc=%d",
                 info.extent.width, info.extent.height, (int) guest_format,
                 (int) target_format, mip_levels, (unsigned) info.usage,
                 (int) info.tiling, rep->status);
            if (rep->status == VK_SUCCESS) {
                rep->a = object_add(AGB_OBJ_IMAGE, image);
                if (rep->a && rep->a <= g_object_count) {
                    agb_obj *o = &g_objects[rep->a - 1];
                    o->orig_format = (uint32_t) guest_format;
                    o->target_format = (uint32_t) target_format;
                    o->mip_levels = mip_levels;
                }
            }
            return;
        }

        case AGB_OP_IMAGE_REQ: {
            agb_obj *o = object_get(req->a, AGB_OBJ_IMAGE);
            if (!o) { rep->status = AGB_ERR_STATE; return; }
            VkMemoryRequirements requirements;
            vkGetImageMemoryRequirements(g_vk.device, (VkImage) o->ptr, &requirements);
            rep->a = requirements.size;
            rep->b = requirements.alignment;
            rep->c = requirements.memoryTypeBits;
            return;
        }

        case AGB_OP_ALLOC_MEMORY: {
            uint32_t type_index = (uint32_t) req->b;
            if (type_index >= g_vk.memory.memoryTypeCount) { rep->status = AGB_ERR_RANGE; return; }
            VkMemoryAllocateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
            info.allocationSize = (VkDeviceSize) req->a;
            info.memoryTypeIndex = type_index;
            VkDeviceMemory memory = VK_NULL_HANDLE;
            rep->status = (int32_t) vkAllocateMemory(g_vk.device, &info, NULL, &memory);
            if (rep->status == VK_SUCCESS) {
                rep->a = object_add(AGB_OBJ_MEMORY, memory);
                rep->b = (g_vk.memory.memoryTypes[type_index].propertyFlags &
                          VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) ? 1 : 0;
                rep->c = req->a;
                if (rep->a && rep->a <= g_object_count) {
                    g_objects[rep->a - 1].flags = g_vk.memory.memoryTypes[type_index].propertyFlags;
                }
            }
            return;
        }

        case AGB_OP_BIND_BUFFER: {
            agb_obj *buffer = object_get(req->a, AGB_OBJ_BUFFER);
            agb_obj *memory = object_get(req->b, AGB_OBJ_MEMORY);
            if (!buffer || !memory) { rep->status = AGB_ERR_STATE; return; }
            rep->status = (int32_t) vkBindBufferMemory(g_vk.device, (VkBuffer) buffer->ptr,
                                                      (VkDeviceMemory) memory->ptr,
                                                      (VkDeviceSize) req->c);
            if (rep->status == VK_SUCCESS) {
                buffer->memory_id = req->b;
                buffer->memory_offset = req->c;
            }
            return;
        }

        case AGB_OP_BIND_IMAGE: {
            agb_obj *image = object_get(req->a, AGB_OBJ_IMAGE);
            agb_obj *memory = object_get(req->b, AGB_OBJ_MEMORY);
            if (!image || !memory) { rep->status = AGB_ERR_STATE; return; }
            rep->status = (int32_t) vkBindImageMemory(g_vk.device, (VkImage) image->ptr,
                                                     (VkDeviceMemory) memory->ptr,
                                                     (VkDeviceSize) req->c);
            if (rep->status == VK_SUCCESS) {
                image->memory_id = req->b;
                image->memory_offset = req->c;
            }
            return;
        }

        case AGB_OP_CREATE_SHADER: {
            if (!shm) { rep->status = AGB_ERR_STATE; return; }
            uint64_t offset = req->a;
            uint64_t size = req->b;
            if (!size || (size & 3) || offset > AGB_SHM_SIZE || offset + size > AGB_SHM_SIZE) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            VkShaderModuleCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
            info.codeSize = (size_t) size;
            info.pCode = (const uint32_t *) ((const uint8_t *) shm + offset);
            VkShaderModule module = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateShaderModule(g_vk.device, &info, NULL, &module);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_SHADER, module);
            return;
        }

        case AGB_OP_CREATE_RENDER_PASS: {
            if (req->len == 0) {
                /* Legacy fixed-field form: one colour attachment, no dependency. */
                VkAttachmentDescription attachment;
                memset(&attachment, 0, sizeof(attachment));
                attachment.format = (VkFormat) req->a;
                attachment.samples = VK_SAMPLE_COUNT_1_BIT;
                attachment.loadOp = (VkAttachmentLoadOp) req->b;
                attachment.storeOp = (VkAttachmentStoreOp) req->c;
                attachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
                attachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
                attachment.initialLayout = (VkImageLayout) req->d;
                attachment.finalLayout = (VkImageLayout) req->e;
                VkAttachmentReference reference;
                memset(&reference, 0, sizeof(reference));
                reference.attachment = 0;
                reference.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                VkSubpassDescription subpass;
                memset(&subpass, 0, sizeof(subpass));
                subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
                subpass.colorAttachmentCount = 1;
                subpass.pColorAttachments = &reference;
                VkRenderPassCreateInfo info;
                memset(&info, 0, sizeof(info));
                info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
                info.attachmentCount = 1;
                info.pAttachments = &attachment;
                info.subpassCount = 1;
                info.pSubpasses = &subpass;
                VkRenderPass pass = VK_NULL_HANDLE;
                rep->status = (int32_t) vkCreateRenderPass(g_vk.device, &info, NULL, &pass);
                LOGI("create-render-pass (legacy) format=%d rc=%d", (int) req->a, rep->status);
                if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_RENDER_PASS, pass);
                return;
            }
            if (req->len != sizeof(agb_render_pass_blob)) { rep->status = AGB_ERR_RANGE; return; }
            const agb_render_pass_blob *b = (const agb_render_pass_blob *) body;
            if (b->attachment_count < 1 || b->attachment_count > AGB_MAX_ATTACHMENTS ||
                b->color_count < 1 || b->color_count > AGB_MAX_ATTACHMENTS ||
                b->dependency_count > AGB_MAX_ATTACHMENTS) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            VkAttachmentDescription attachments[AGB_MAX_ATTACHMENTS];
            memset(attachments, 0, sizeof(attachments));
            for (uint32_t i = 0; i < b->attachment_count; ++i) {
                attachments[i].format = (VkFormat) b->attachments[i].format;
                attachments[i].samples = (VkSampleCountFlagBits) b->attachments[i].samples;
                attachments[i].loadOp = (VkAttachmentLoadOp) b->attachments[i].load_op;
                attachments[i].storeOp = (VkAttachmentStoreOp) b->attachments[i].store_op;
                attachments[i].stencilLoadOp = (VkAttachmentLoadOp) b->attachments[i].stencil_load_op;
                attachments[i].stencilStoreOp = (VkAttachmentStoreOp) b->attachments[i].stencil_store_op;
                attachments[i].initialLayout = (VkImageLayout) b->attachments[i].initial_layout;
                attachments[i].finalLayout = (VkImageLayout) b->attachments[i].final_layout;
            }
            VkAttachmentReference colors[AGB_MAX_ATTACHMENTS];
            memset(colors, 0, sizeof(colors));
            for (uint32_t i = 0; i < b->color_count; ++i) {
                colors[i].attachment = (uint32_t) b->color_refs[i];
                colors[i].layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
            }
            VkAttachmentReference depth;
            memset(&depth, 0, sizeof(depth));
            depth.attachment = VK_ATTACHMENT_UNUSED;
            depth.layout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
            if (b->depth_ref >= 0) depth.attachment = (uint32_t) b->depth_ref;

            VkSubpassDescription subpass;
            memset(&subpass, 0, sizeof(subpass));
            subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
            subpass.colorAttachmentCount = b->color_count;
            subpass.pColorAttachments = colors;
            if (b->depth_ref >= 0) subpass.pDepthStencilAttachment = &depth;

            VkSubpassDependency dependencies[AGB_MAX_ATTACHMENTS];
            memset(dependencies, 0, sizeof(dependencies));
            for (uint32_t i = 0; i < b->dependency_count; ++i) {
                dependencies[i].srcSubpass = b->dependencies[i].src_subpass;
                dependencies[i].dstSubpass = b->dependencies[i].dst_subpass;
                dependencies[i].srcStageMask = b->dependencies[i].src_stage_mask;
                dependencies[i].dstStageMask = b->dependencies[i].dst_stage_mask;
                dependencies[i].srcAccessMask = b->dependencies[i].src_access_mask;
                dependencies[i].dstAccessMask = b->dependencies[i].dst_access_mask;
                dependencies[i].dependencyFlags = b->dependencies[i].dependency_flags;
            }

            VkRenderPassCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
            info.attachmentCount = b->attachment_count;
            info.pAttachments = attachments;
            info.subpassCount = 1;
            info.pSubpasses = &subpass;
            info.dependencyCount = b->dependency_count;
            info.pDependencies = b->dependency_count ? dependencies : NULL;
            VkRenderPass pass = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateRenderPass(g_vk.device, &info, NULL, &pass);
            LOGI("create-render-pass attachments=%u colors=%u depth=%d rc=%d",
                 b->attachment_count, b->color_count, b->depth_ref, rep->status);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_RENDER_PASS, pass);
            return;
        }

        case AGB_OP_CREATE_VIEW: {
            agb_obj *image = object_get(req->a, AGB_OBJ_IMAGE);
            if (!image) { rep->status = AGB_ERR_STATE; return; }
            VkImageViewCreateInfo info;
            agb_bc_plan plan;
            VkFormat view_format = (VkFormat) req->b;
            uint32_t base_mip = 0, level_count = 1, base_layer = 0, layer_count = 1;
            if (agb_bc_plan_for(view_format, &plan)) {
                if (!agb_bc_is_bc((VkFormat) image->orig_format)) {
                    rep->status = VK_ERROR_FORMAT_NOT_SUPPORTED;
                    return;
                }
                view_format = plan.target;
            } else if (agb_bc_is_bc((VkFormat) image->orig_format)) {
                /* A non-BC view of a virtual BC image is not a compatible
                   format on the host; only the replacement layout exists. */
                view_format = (VkFormat) image->target_format;
            }
            if (req->len == sizeof(agb_view_blob) && body) {
                const agb_view_blob *b = (const agb_view_blob *) body;
                base_mip = b->base_mip;
                level_count = b->level_count;
                base_layer = b->base_layer;
                layer_count = b->layer_count;
            } else if (req->len != 0) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            if (!level_count) level_count = 1;
            if (!layer_count) layer_count = 1;
            if (base_mip >= image->mip_levels ||
                level_count > image->mip_levels - base_mip) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
            info.image = (VkImage) image->ptr;
            info.viewType = VK_IMAGE_VIEW_TYPE_2D;
            info.format = view_format;
            info.components.r = VK_COMPONENT_SWIZZLE_IDENTITY;
            info.components.g = VK_COMPONENT_SWIZZLE_IDENTITY;
            info.components.b = VK_COMPONENT_SWIZZLE_IDENTITY;
            info.components.a = VK_COMPONENT_SWIZZLE_IDENTITY;
            info.subresourceRange.aspectMask = (VkImageAspectFlags) req->c;
            info.subresourceRange.baseMipLevel = base_mip;
            info.subresourceRange.levelCount = level_count;
            info.subresourceRange.baseArrayLayer = base_layer;
            info.subresourceRange.layerCount = layer_count;
            VkImageView view = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateImageView(g_vk.device, &info, NULL, &view);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_VIEW, view);
            return;
        }

        case AGB_OP_CREATE_FRAMEBUFFER: {
            agb_obj *pass = object_get(req->a, AGB_OBJ_RENDER_PASS);
            if (!pass) { rep->status = AGB_ERR_STATE; return; }
            uint64_t legacy_id = req->b;
            uint32_t count;
            const uint64_t *ids;
            if (req->len == 0) {
                /* Legacy single-attachment form (Bionic self-test). */
                count = 1;
                ids = &legacy_id;
            } else {
                count = (uint32_t) req->b;
                ids = (const uint64_t *) body;
                if (count < 1 || count > AGB_MAX_ATTACHMENTS ||
                    req->len != count * sizeof(uint64_t)) {
                    rep->status = AGB_ERR_RANGE;
                    return;
                }
            }
            VkImageView views[AGB_MAX_ATTACHMENTS];
            memset(views, 0, sizeof(views));
            for (uint32_t i = 0; i < count; ++i) {
                agb_obj *view = object_get(ids[i], AGB_OBJ_VIEW);
                if (!view) { rep->status = AGB_ERR_STATE; return; }
                views[i] = (VkImageView) view->ptr;
            }
            VkFramebufferCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
            info.renderPass = (VkRenderPass) pass->ptr;
            info.attachmentCount = count;
            info.pAttachments = views;
            info.width = (uint32_t) req->c;
            info.height = (uint32_t) req->d;
            info.layers = 1;
            VkFramebuffer framebuffer = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateFramebuffer(g_vk.device, &info, NULL, &framebuffer);
            LOGI("create-framebuffer pass=%llu views=%u %ux%u rc=%d",
                 (unsigned long long) req->a, count,
                 info.width, info.height, rep->status);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_FRAMEBUFFER, framebuffer);
            return;
        }

        case AGB_OP_CREATE_PIPELINE: {
            if (req->len == sizeof(agb_pipeline_blob)) {
                const agb_pipeline_blob *b = (const agb_pipeline_blob *) body;
                agb_obj *vs = object_get(b->vs, AGB_OBJ_SHADER);
                agb_obj *fs = object_get(b->fs, AGB_OBJ_SHADER);
                agb_obj *pass = object_get(b->render_pass, AGB_OBJ_RENDER_PASS);
                agb_obj *layout = b->layout ? object_get(b->layout, AGB_OBJ_PIPELINE_LAYOUT) : NULL;
                if (!vs || !fs || !pass || (b->layout && !layout)) {
                    rep->status = AGB_ERR_STATE;
                    return;
                }
                if (b->color_attachment_count > AGB_MAX_ATTACHMENTS ||
                    b->vertex_binding_count > AGB_MAX_VERTEX_BINDINGS ||
                    b->vertex_attribute_count > AGB_MAX_VERTEX_ATTRIBS ||
                    b->dynamic_state_count > AGB_MAX_DYNAMIC_STATES ||
                    b->viewport_count < 1 || b->viewport_count > 8 ||
                    b->scissor_count < 1 || b->scissor_count > 8) {
                    rep->status = AGB_ERR_RANGE;
                    return;
                }

                VkPipelineShaderStageCreateInfo stages[2];
                memset(stages, 0, sizeof(stages));
                stages[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
                stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
                stages[0].module = (VkShaderModule) vs->ptr;
                stages[0].pName = "main";
                stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
                stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
                stages[1].module = (VkShaderModule) fs->ptr;
                stages[1].pName = "main";

                VkVertexInputBindingDescription bindings[AGB_MAX_VERTEX_BINDINGS];
                memset(bindings, 0, sizeof(bindings));
                for (uint32_t i = 0; i < b->vertex_binding_count; ++i) {
                    bindings[i].binding = b->vertex_bindings[i].binding;
                    bindings[i].stride = b->vertex_bindings[i].stride;
                    bindings[i].inputRate = (VkVertexInputRate) b->vertex_bindings[i].input_rate;
                }
                VkVertexInputAttributeDescription attributes[AGB_MAX_VERTEX_ATTRIBS];
                memset(attributes, 0, sizeof(attributes));
                for (uint32_t i = 0; i < b->vertex_attribute_count; ++i) {
                    attributes[i].location = b->vertex_attributes[i].location;
                    attributes[i].binding = b->vertex_attributes[i].reserved;
                    attributes[i].format = (VkFormat) b->vertex_attributes[i].format;
                    attributes[i].offset = b->vertex_attributes[i].offset;
                }
                VkPipelineVertexInputStateCreateInfo vertex_input;
                memset(&vertex_input, 0, sizeof(vertex_input));
                vertex_input.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
                vertex_input.vertexBindingDescriptionCount = b->vertex_binding_count;
                vertex_input.pVertexBindingDescriptions = bindings;
                vertex_input.vertexAttributeDescriptionCount = b->vertex_attribute_count;
                vertex_input.pVertexAttributeDescriptions = attributes;

                VkPipelineInputAssemblyStateCreateInfo input_assembly;
                memset(&input_assembly, 0, sizeof(input_assembly));
                input_assembly.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
                input_assembly.topology = (VkPrimitiveTopology) b->topology;
                input_assembly.primitiveRestartEnable =
                    b->primitive_restart ? VK_TRUE : VK_FALSE;

                VkViewport viewport;
                memset(&viewport, 0, sizeof(viewport));
                viewport.width = 1.0f;
                viewport.height = 1.0f;
                viewport.maxDepth = 1.0f;
                VkRect2D scissor;
                memset(&scissor, 0, sizeof(scissor));
                scissor.extent.width = 1;
                scissor.extent.height = 1;
                VkPipelineViewportStateCreateInfo viewport_state;
                memset(&viewport_state, 0, sizeof(viewport_state));
                viewport_state.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
                viewport_state.viewportCount = b->viewport_count;
                viewport_state.pViewports = &viewport;
                viewport_state.scissorCount = b->scissor_count;
                viewport_state.pScissors = &scissor;

                VkPipelineRasterizationStateCreateInfo raster;
                memset(&raster, 0, sizeof(raster));
                raster.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
                raster.depthClampEnable = b->depth_clamp_enable ? VK_TRUE : VK_FALSE;
                raster.rasterizerDiscardEnable = b->rasterizer_discard ? VK_TRUE : VK_FALSE;
                raster.polygonMode = (VkPolygonMode) b->polygon_mode;
                raster.cullMode = (VkCullModeFlags) b->cull_mode;
                raster.frontFace = (VkFrontFace) b->front_face;
                raster.depthBiasEnable = b->depth_bias_enable ? VK_TRUE : VK_FALSE;
                memcpy(&raster.depthBiasConstantFactor, &b->depth_bias_constant_bits, 4);
                memcpy(&raster.depthBiasSlopeFactor, &b->depth_bias_slope_bits, 4);
                memcpy(&raster.depthBiasClamp, &b->depth_bias_clamp_bits, 4);
                memcpy(&raster.lineWidth, &b->line_width_bits, 4);

                VkPipelineMultisampleStateCreateInfo multisample;
                memset(&multisample, 0, sizeof(multisample));
                multisample.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
                multisample.rasterizationSamples =
                    b->rasterization_samples ? (VkSampleCountFlagBits) b->rasterization_samples
                                             : VK_SAMPLE_COUNT_1_BIT;
                multisample.sampleShadingEnable = b->sample_shading_enable ? VK_TRUE : VK_FALSE;
                memcpy(&multisample.minSampleShading, &b->min_sample_shading_bits, 4);
                multisample.alphaToCoverageEnable = b->alpha_to_coverage_enable ? VK_TRUE : VK_FALSE;
                multisample.alphaToOneEnable = b->alpha_to_one_enable ? VK_TRUE : VK_FALSE;

                VkPipelineDepthStencilStateCreateInfo depth_stencil;
                memset(&depth_stencil, 0, sizeof(depth_stencil));
                depth_stencil.sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO;
                depth_stencil.depthTestEnable = b->depth_test_enable ? VK_TRUE : VK_FALSE;
                depth_stencil.depthWriteEnable = b->depth_write_enable ? VK_TRUE : VK_FALSE;
                depth_stencil.depthCompareOp = (VkCompareOp) b->depth_compare_op;
                depth_stencil.depthBoundsTestEnable = b->depth_bounds_test_enable ? VK_TRUE : VK_FALSE;
                depth_stencil.stencilTestEnable = b->stencil_test_enable ? VK_TRUE : VK_FALSE;
                memcpy(&depth_stencil.minDepthBounds, &b->depth_bounds_min_bits, 4);
                memcpy(&depth_stencil.maxDepthBounds, &b->depth_bounds_max_bits, 4);
                depth_stencil.front.failOp = (VkStencilOp) b->stencil_front.fail_op;
                depth_stencil.front.passOp = (VkStencilOp) b->stencil_front.pass_op;
                depth_stencil.front.depthFailOp = (VkStencilOp) b->stencil_front.depth_fail_op;
                depth_stencil.front.compareOp = (VkCompareOp) b->stencil_front.compare_op;
                depth_stencil.front.compareMask = b->stencil_front.compare_mask;
                depth_stencil.front.writeMask = b->stencil_front.write_mask;
                depth_stencil.front.reference = b->stencil_front.reference;
                depth_stencil.back.failOp = (VkStencilOp) b->stencil_back.fail_op;
                depth_stencil.back.passOp = (VkStencilOp) b->stencil_back.pass_op;
                depth_stencil.back.depthFailOp = (VkStencilOp) b->stencil_back.depth_fail_op;
                depth_stencil.back.compareOp = (VkCompareOp) b->stencil_back.compare_op;
                depth_stencil.back.compareMask = b->stencil_back.compare_mask;
                depth_stencil.back.writeMask = b->stencil_back.write_mask;
                depth_stencil.back.reference = b->stencil_back.reference;

                VkPipelineColorBlendAttachmentState blend_attachments[AGB_MAX_ATTACHMENTS];
                memset(blend_attachments, 0, sizeof(blend_attachments));
                for (uint32_t i = 0; i < b->color_attachment_count; ++i) {
                    const agb_blend_attachment_blob *src = &b->blends[i];
                    blend_attachments[i].blendEnable = src->blend_enable ? VK_TRUE : VK_FALSE;
                    blend_attachments[i].srcColorBlendFactor = (VkBlendFactor) src->src_color;
                    blend_attachments[i].dstColorBlendFactor = (VkBlendFactor) src->dst_color;
                    blend_attachments[i].colorBlendOp = (VkBlendOp) src->color_op;
                    blend_attachments[i].srcAlphaBlendFactor = (VkBlendFactor) src->src_alpha;
                    blend_attachments[i].dstAlphaBlendFactor = (VkBlendFactor) src->dst_alpha;
                    blend_attachments[i].alphaBlendOp = (VkBlendOp) src->alpha_op;
                    blend_attachments[i].colorWriteMask = (VkColorComponentFlags) src->write_mask;
                }
                VkPipelineColorBlendStateCreateInfo blend;
                memset(&blend, 0, sizeof(blend));
                blend.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
                blend.logicOpEnable = b->logic_op_enable ? VK_TRUE : VK_FALSE;
                blend.logicOp = (VkLogicOp) b->logic_op;
                blend.attachmentCount = b->color_attachment_count;
                blend.pAttachments = blend_attachments;
                memcpy(blend.blendConstants, b->blend_constant_bits, sizeof(blend.blendConstants));

                VkDynamicState dynamics[AGB_MAX_DYNAMIC_STATES];
                memset(dynamics, 0, sizeof(dynamics));
                for (uint32_t i = 0; i < b->dynamic_state_count; ++i) {
                    dynamics[i] = (VkDynamicState) b->dynamic_states[i];
                }
                VkPipelineDynamicStateCreateInfo dynamic;
                memset(&dynamic, 0, sizeof(dynamic));
                dynamic.sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
                dynamic.dynamicStateCount = b->dynamic_state_count;
                dynamic.pDynamicStates = dynamics;

                VkGraphicsPipelineCreateInfo info;
                memset(&info, 0, sizeof(info));
                info.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
                info.stageCount = 2;
                info.pStages = stages;
                info.pVertexInputState = &vertex_input;
                info.pInputAssemblyState = &input_assembly;
                info.pViewportState = &viewport_state;
                info.pRasterizationState = &raster;
                info.pMultisampleState = &multisample;
                info.pDepthStencilState = &depth_stencil;
                info.pColorBlendState = &blend;
                info.pDynamicState = &dynamic;
                info.layout = (VkPipelineLayout) layout->ptr;
                info.renderPass = (VkRenderPass) pass->ptr;
                info.subpass = b->subpass;

                VkPipeline pipeline = VK_NULL_HANDLE;
                VkResult prc = vkCreateGraphicsPipelines(g_vk.device, VK_NULL_HANDLE, 1,
                                                         &info, NULL, &pipeline);
                LOGI("create-pipeline(blob) rc=%d bindings=%u attrs=%u topo=%u cull=%u "
                     "depth=%d blend=%u dyn=%u rt=%u",
                     (int) prc, b->vertex_binding_count, b->vertex_attribute_count,
                     b->topology, b->cull_mode, b->depth_test_enable,
                     blend_attachments[0].blendEnable, b->dynamic_state_count,
                     b->color_attachment_count);
                rep->status = (int32_t) prc;
                if (prc == VK_SUCCESS) rep->a = object_add(AGB_OBJ_PIPELINE, pipeline);
                return;
            }
            agb_obj *vs = object_get(req->a, AGB_OBJ_SHADER);
            agb_obj *fs = object_get(req->b, AGB_OBJ_SHADER);
            agb_obj *pass = object_get(req->c, AGB_OBJ_RENDER_PASS);
            if (!vs || !fs || !pass) { rep->status = AGB_ERR_STATE; return; }
            if (req->len % sizeof(agb_vertex_attr) || req->len / sizeof(agb_vertex_attr) > 16) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            const agb_vertex_attr *attrs = (const agb_vertex_attr *) body;
            uint32_t attr_count = req->len / (uint32_t) sizeof(agb_vertex_attr);

            VkPipelineShaderStageCreateInfo stages[2];
            memset(stages, 0, sizeof(stages));
            stages[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
            stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
            stages[0].module = (VkShaderModule) vs->ptr;
            stages[0].pName = "main";
            stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
            stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
            stages[1].module = (VkShaderModule) fs->ptr;
            stages[1].pName = "main";

            VkVertexInputBindingDescription binding;
            memset(&binding, 0, sizeof(binding));
            binding.binding = 0;
            binding.stride = (uint32_t) req->d;
            binding.inputRate = VK_VERTEX_INPUT_RATE_VERTEX;

            VkVertexInputAttributeDescription attributes[16];
            memset(attributes, 0, sizeof(attributes));
            for (uint32_t i = 0; i < attr_count; ++i) {
                attributes[i].location = attrs[i].location;
                attributes[i].binding = 0;
                attributes[i].format = (VkFormat) attrs[i].format;
                attributes[i].offset = attrs[i].offset;
            }

            VkPipelineVertexInputStateCreateInfo vertex_input;
            memset(&vertex_input, 0, sizeof(vertex_input));
            vertex_input.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
            vertex_input.vertexBindingDescriptionCount = 1;
            vertex_input.pVertexBindingDescriptions = &binding;
            vertex_input.vertexAttributeDescriptionCount = attr_count;
            vertex_input.pVertexAttributeDescriptions = attributes;

            VkPipelineInputAssemblyStateCreateInfo input_assembly;
            memset(&input_assembly, 0, sizeof(input_assembly));
            input_assembly.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
            input_assembly.topology = (VkPrimitiveTopology) (req->e ? req->e : VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);

            VkViewport viewport;
            memset(&viewport, 0, sizeof(viewport));
            viewport.width = 1.0f;
            viewport.height = 1.0f;
            viewport.maxDepth = 1.0f;
            VkRect2D scissor;
            memset(&scissor, 0, sizeof(scissor));
            scissor.extent.width = 1;
            scissor.extent.height = 1;

            VkPipelineViewportStateCreateInfo viewport_state;
            memset(&viewport_state, 0, sizeof(viewport_state));
            viewport_state.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
            viewport_state.viewportCount = 1;
            viewport_state.pViewports = &viewport;
            viewport_state.scissorCount = 1;
            viewport_state.pScissors = &scissor;

            VkPipelineRasterizationStateCreateInfo raster;
            memset(&raster, 0, sizeof(raster));
            raster.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
            raster.polygonMode = VK_POLYGON_MODE_FILL;
            raster.cullMode = (VkCullModeFlags) req->f;
            raster.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
            raster.lineWidth = 1.0f;

            VkPipelineMultisampleStateCreateInfo multisample;
            memset(&multisample, 0, sizeof(multisample));
            multisample.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
            multisample.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;

            VkPipelineColorBlendAttachmentState blend_attachment;
            memset(&blend_attachment, 0, sizeof(blend_attachment));
            blend_attachment.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                                              VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;

            VkPipelineColorBlendStateCreateInfo blend;
            memset(&blend, 0, sizeof(blend));
            blend.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
            blend.attachmentCount = 1;
            blend.pAttachments = &blend_attachment;

            VkDynamicState dynamics[2] = { VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR };
            VkPipelineDynamicStateCreateInfo dynamic;
            memset(&dynamic, 0, sizeof(dynamic));
            dynamic.sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
            dynamic.dynamicStateCount = 2;
            dynamic.pDynamicStates = dynamics;

            VkPipelineLayoutCreateInfo layout_info;
            memset(&layout_info, 0, sizeof(layout_info));
            layout_info.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
            VkPipelineLayout layout = VK_NULL_HANDLE;
            rc = vkCreatePipelineLayout(g_vk.device, &layout_info, NULL, &layout);
            if (rc != VK_SUCCESS) { rep->status = (int32_t) rc; return; }

            VkGraphicsPipelineCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
            info.stageCount = 2;
            info.pStages = stages;
            info.pVertexInputState = &vertex_input;
            info.pInputAssemblyState = &input_assembly;
            info.pViewportState = &viewport_state;
            info.pRasterizationState = &raster;
            info.pMultisampleState = &multisample;
            info.pColorBlendState = &blend;
            info.pDynamicState = &dynamic;
            info.layout = layout;
            info.renderPass = (VkRenderPass) pass->ptr;
            info.subpass = 0;

            VkPipeline pipeline = VK_NULL_HANDLE;
            rc = vkCreateGraphicsPipelines(g_vk.device, VK_NULL_HANDLE, 1, &info, NULL, &pipeline);
            LOGI("create-pipeline rc=%d attrs=%u stride=%u topo=%u cull=%u",
                 (int) rc, attr_count, (unsigned) req->d, (unsigned) input_assembly.topology,
                 (unsigned) raster.cullMode);
            vkDestroyPipelineLayout(g_vk.device, layout, NULL);
            rep->status = (int32_t) rc;
            if (rc == VK_SUCCESS) rep->a = object_add(AGB_OBJ_PIPELINE, pipeline);
            return;
        }

        case AGB_OP_CREATE_CMDPOOL: {
            VkCommandPoolCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
            info.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
            info.queueFamilyIndex = g_vk.queue_family;
            VkCommandPool pool = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateCommandPool(g_vk.device, &info, NULL, &pool);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_CMDPOOL, pool);
            return;
        }

        case AGB_OP_ALLOC_CMD: {
            agb_obj *pool = object_get(req->a, AGB_OBJ_CMDPOOL);
            if (!pool) { rep->status = AGB_ERR_STATE; return; }
            VkCommandBufferAllocateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
            info.commandPool = (VkCommandPool) pool->ptr;
            info.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
            info.commandBufferCount = 1;
            VkCommandBuffer cmd = VK_NULL_HANDLE;
            rep->status = (int32_t) vkAllocateCommandBuffers(g_vk.device, &info, &cmd);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_CMD, cmd);
            return;
        }

        case AGB_OP_CMD_BEGIN: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd) { rep->status = AGB_ERR_STATE; return; }
            VkCommandBufferBeginInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
            info.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
            rep->status = (int32_t) vkBeginCommandBuffer((VkCommandBuffer) cmd->ptr, &info);
            return;
        }

        case AGB_OP_CMD_BEGIN_RP: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *pass = object_get(req->b, AGB_OBJ_RENDER_PASS);
            agb_obj *fb = object_get(req->c, AGB_OBJ_FRAMEBUFFER);
            if (!cmd || !pass || !fb ||
                (req->len != sizeof(agb_begin_rp) && req->len != sizeof(agb_begin_rp2))) {
                rep->status = AGB_ERR_STATE;
                return;
            }
            uint32_t width, height, clear_count = 1;
            VkClearValue clears[AGB_MAX_ATTACHMENTS];
            memset(clears, 0, sizeof(clears));
            if (req->len == sizeof(agb_begin_rp2)) {
                const agb_begin_rp2 *begin = (const agb_begin_rp2 *) body;
                width = begin->width;
                height = begin->height;
                clear_count = begin->clear_count;
                if (clear_count < 1 || clear_count > AGB_MAX_ATTACHMENTS) {
                    rep->status = AGB_ERR_RANGE;
                    return;
                }
                for (uint32_t i = 0; i < clear_count; ++i) {
                    clears[i].color.float32[0] = begin->clear[i][0];
                    clears[i].color.float32[1] = begin->clear[i][1];
                    clears[i].color.float32[2] = begin->clear[i][2];
                    clears[i].color.float32[3] = begin->clear[i][3];
                }
            } else {
                const agb_begin_rp *begin = (const agb_begin_rp *) body;
                width = begin->width;
                height = begin->height;
                clears[0].color.float32[0] = begin->clear[0];
                clears[0].color.float32[1] = begin->clear[1];
                clears[0].color.float32[2] = begin->clear[2];
                clears[0].color.float32[3] = begin->clear[3];
            }
            LOGI("begin-rp cmd=%llu pass=%llu fb=%llu %ux%u clears=%u clear0=%.2f,%.2f,%.2f",
                 (unsigned long long) req->a, (unsigned long long) req->b,
                 (unsigned long long) req->c, width, height, clear_count,
                 (double) clears[0].color.float32[0], (double) clears[0].color.float32[1],
                 (double) clears[0].color.float32[2]);
            VkRenderPassBeginInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
            info.renderPass = (VkRenderPass) pass->ptr;
            info.framebuffer = (VkFramebuffer) fb->ptr;
            info.renderArea.offset.x = 0;
            info.renderArea.offset.y = 0;
            info.renderArea.extent.width = width;
            info.renderArea.extent.height = height;
            info.clearValueCount = clear_count;
            info.pClearValues = clears;
            vkCmdBeginRenderPass((VkCommandBuffer) cmd->ptr, &info, VK_SUBPASS_CONTENTS_INLINE);

            VkViewport viewport;
            memset(&viewport, 0, sizeof(viewport));
            viewport.x = 0.0f;
            viewport.y = 0.0f;
            viewport.width = (float) width;
            viewport.height = (float) height;
            viewport.minDepth = 0.0f;
            viewport.maxDepth = 1.0f;
            vkCmdSetViewport((VkCommandBuffer) cmd->ptr, 0, 1, &viewport);
            VkRect2D scissor;
            memset(&scissor, 0, sizeof(scissor));
            scissor.extent.width = width;
            scissor.extent.height = height;
            vkCmdSetScissor((VkCommandBuffer) cmd->ptr, 0, 1, &scissor);
            return;
        }

        case AGB_OP_CMD_BIND_PIPELINE: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *pipeline = object_get(req->b, AGB_OBJ_PIPELINE);
            if (!cmd || !pipeline) { rep->status = AGB_ERR_STATE; return; }
            /* The pipeline layout is empty and not observable by the guest. */
            vkCmdBindPipeline((VkCommandBuffer) cmd->ptr, VK_PIPELINE_BIND_POINT_GRAPHICS,
                              (VkPipeline) pipeline->ptr);
            return;
        }

        case AGB_OP_CMD_BIND_VB: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *buffer = object_get(req->b, AGB_OBJ_BUFFER);
            if (!cmd || !buffer) { rep->status = AGB_ERR_STATE; return; }
            VkBuffer buffers[1] = { (VkBuffer) buffer->ptr };
            VkDeviceSize offsets[1] = { (VkDeviceSize) req->c };
            vkCmdBindVertexBuffers((VkCommandBuffer) cmd->ptr, 0, 1, buffers, offsets);
            return;
        }

        case AGB_OP_CMD_DRAW: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd) { rep->status = AGB_ERR_STATE; return; }
            vkCmdDraw((VkCommandBuffer) cmd->ptr, (uint32_t) req->b, 1, (uint32_t) req->c, 0);
            LOGI("cmd-draw cmd=%llu count=%u first=%u",
                 (unsigned long long) req->a, (unsigned) req->b, (unsigned) req->c);
            return;
        }

        case AGB_OP_CMD_END_RP: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd) { rep->status = AGB_ERR_STATE; return; }
            vkCmdEndRenderPass((VkCommandBuffer) cmd->ptr);
            return;
        }

        /* Make colour-attachment writes from a render pass visible to the
           transfer stage. Some drivers (Mali included) need this explicit
           dependency; without it the follow-up copy reads stale zeros. */
        case AGB_OP_CMD_IMAGE_BARRIER: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *image = object_get(req->b, AGB_OBJ_IMAGE);
            if (!cmd || !image) { rep->status = AGB_ERR_STATE; return; }
            VkImageMemoryBarrier barrier;
            memset(&barrier, 0, sizeof(barrier));
            barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
            barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            barrier.image = (VkImage) image->ptr;
            if (req->len == sizeof(agb_image_barrier_blob)) {
                const agb_image_barrier_blob *b = (const agb_image_barrier_blob *) body;
                barrier.oldLayout = (VkImageLayout) b->old_layout;
                barrier.newLayout = (VkImageLayout) b->new_layout;
                barrier.srcAccessMask = b->src_access_mask;
                barrier.dstAccessMask = b->dst_access_mask;
                barrier.subresourceRange.aspectMask = b->aspect_mask ? b->aspect_mask
                                                                    : VK_IMAGE_ASPECT_COLOR_BIT;
                barrier.subresourceRange.baseMipLevel = b->base_mip;
                barrier.subresourceRange.levelCount = b->mip_count ? b->mip_count : 1;
                barrier.subresourceRange.baseArrayLayer = b->base_layer;
                barrier.subresourceRange.layerCount = b->layer_count ? b->layer_count : 1;
                vkCmdPipelineBarrier((VkCommandBuffer) cmd->ptr,
                                     (VkPipelineStageFlags) b->src_stage_mask,
                                     (VkPipelineStageFlags) b->dst_stage_mask,
                                     (VkDependencyFlags) b->dependency_flags,
                                     0, NULL, 0, NULL, 1, &barrier);
                LOGI("image-barrier image=%llu %d->%d", (unsigned long long) req->b,
                     (int) barrier.oldLayout, (int) barrier.newLayout);
                return;
            }
            /* Legacy form: the colour-attachment -> transfer dependency the
               Mali driver needs before vkCmdCopyImageToBuffer. */
            if (req->len != 0) { rep->status = AGB_ERR_RANGE; return; }
            barrier.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            barrier.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
            barrier.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
            barrier.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
            barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            barrier.subresourceRange.levelCount = 1;
            barrier.subresourceRange.layerCount = 1;
            vkCmdPipelineBarrier((VkCommandBuffer) cmd->ptr,
                                 VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                                 VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                                 0, NULL, 0, NULL, 1, &barrier);
            return;
        }

        case AGB_OP_CMD_MEMORY_BARRIER: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd) { rep->status = AGB_ERR_STATE; return; }
            VkMemoryBarrier barrier;
            memset(&barrier, 0, sizeof(barrier));
            barrier.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
            barrier.srcAccessMask = (VkAccessFlags) req->d;
            barrier.dstAccessMask = (VkAccessFlags) req->e;
            vkCmdPipelineBarrier((VkCommandBuffer) cmd->ptr,
                                 (VkPipelineStageFlags) req->b,
                                 (VkPipelineStageFlags) req->c,
                                 (VkDependencyFlags) req->f,
                                 1, &barrier, 0, NULL, 0, NULL);
            return;
        }

        case AGB_OP_CMD_COPY_IMAGE_TO_BUFFER: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *image = object_get(req->b, AGB_OBJ_IMAGE);
            agb_obj *buffer = object_get(req->c, AGB_OBJ_BUFFER);
            if (!cmd || !image || !buffer) { rep->status = AGB_ERR_STATE; return; }
            VkBufferImageCopy region;
            memset(&region, 0, sizeof(region));
            region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            region.imageSubresource.layerCount = 1;
            region.imageExtent.width = (uint32_t) req->d;
            region.imageExtent.height = (uint32_t) req->e;
            region.imageExtent.depth = 1;
            vkCmdCopyImageToBuffer((VkCommandBuffer) cmd->ptr, (VkImage) image->ptr,
                                   VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, (VkBuffer) buffer->ptr,
                                   1, &region);
            LOGI("copy-image-to-buffer cmd=%llu image=%llu buffer=%llu %ux%u",
                 (unsigned long long) req->a, (unsigned long long) req->b,
                 (unsigned long long) req->c, region.imageExtent.width, region.imageExtent.height);
            return;
        }

        case AGB_OP_CMD_END: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd) { rep->status = AGB_ERR_STATE; return; }
            rep->status = (int32_t) vkEndCommandBuffer((VkCommandBuffer) cmd->ptr);
            return;
        }

        case AGB_OP_CREATE_FENCE: {
            VkFenceCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
            VkFence fence = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateFence(g_vk.device, &info, NULL, &fence);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_FENCE, fence);
            return;
        }

        case AGB_OP_QUEUE_SUBMIT: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            VkFence fence = VK_NULL_HANDLE;
            if (!cmd) { rep->status = AGB_ERR_STATE; return; }
            if (req->b) {
                agb_obj *f = object_get(req->b, AGB_OBJ_FENCE);
                if (!f) { rep->status = AGB_ERR_STATE; return; }
                fence = (VkFence) f->ptr;
            }
            VkCommandBuffer command = (VkCommandBuffer) cmd->ptr;
            VkSubmitInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
            info.commandBufferCount = 1;
            info.pCommandBuffers = &command;
            rep->status = (int32_t) vkQueueSubmit(g_vk.queue, 1, &info, fence);
            LOGI("queue-submit cmd=%llu fence=%llu rc=%d",
                 (unsigned long long) req->a, (unsigned long long) req->b, rep->status);
            return;
        }

        case AGB_OP_WAIT_FENCE: {
            agb_obj *fence = object_get(req->a, AGB_OBJ_FENCE);
            if (!fence) { rep->status = AGB_ERR_STATE; return; }
            uint64_t timeout = req->b;
            if (timeout > 10000000000ull) timeout = 10000000000ull;
            VkFence handle = (VkFence) fence->ptr;
            rep->status = (int32_t) vkWaitForFences(g_vk.device, 1, &handle, VK_TRUE, timeout);
            return;
        }

        case AGB_OP_RESET_FENCE: {
            agb_obj *fence = object_get(req->a, AGB_OBJ_FENCE);
            if (!fence) { rep->status = AGB_ERR_STATE; return; }
            VkFence handle = (VkFence) fence->ptr;
            rep->status = (int32_t) vkResetFences(g_vk.device, 1, &handle);
            return;
        }

        case AGB_OP_FENCE_STATUS: {
            agb_obj *fence = object_get(req->a, AGB_OBJ_FENCE);
            if (!fence) { rep->status = AGB_ERR_STATE; return; }
            rep->status = (int32_t) vkGetFenceStatus(g_vk.device, (VkFence) fence->ptr);
            return;
        }

        case AGB_OP_WRITE_MEMORY: {
            agb_obj *memory = object_get(req->a, AGB_OBJ_MEMORY);
            if (!memory || !shm) { rep->status = AGB_ERR_STATE; return; }
            uint64_t offset = req->b;
            uint64_t shm_offset = req->c;
            uint64_t size = req->d;
            if (shm_offset > AGB_SHM_SIZE || size > AGB_SHM_SIZE - shm_offset) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            g_stats.shm_in += size;
            rep->status = ensure_mapped(memory, offset + size);
            if (rep->status != AGB_OK) return;
            memcpy((uint8_t *) memory->map + offset, (const uint8_t *) shm + shm_offset, size);
            if (!(memory->flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) {
                VkMappedMemoryRange range;
                memset(&range, 0, sizeof(range));
                range.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
                range.memory = (VkDeviceMemory) memory->ptr;
                range.offset = 0;
                range.size = VK_WHOLE_SIZE;
                vkFlushMappedMemoryRanges(g_vk.device, 1, &range);
            }
            return;
        }

        case AGB_OP_READ_MEMORY: {
            agb_obj *memory = object_get(req->a, AGB_OBJ_MEMORY);
            if (!memory || !shm) { rep->status = AGB_ERR_STATE; return; }
            uint64_t offset = req->b;
            uint64_t shm_offset = req->c;
            uint64_t size = req->d;
            if (shm_offset > AGB_SHM_SIZE || size > AGB_SHM_SIZE - shm_offset) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            g_stats.shm_out += size;
            rep->status = ensure_mapped(memory, offset + size);
            if (rep->status != AGB_OK) return;
            if (!(memory->flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) {
                VkMappedMemoryRange range;
                memset(&range, 0, sizeof(range));
                range.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
                range.memory = (VkDeviceMemory) memory->ptr;
                range.offset = 0;
                range.size = VK_WHOLE_SIZE;
                rep->status = (int32_t) vkInvalidateMappedMemoryRanges(g_vk.device, 1, &range);
                if (rep->status != VK_SUCCESS) return;
            }
            memcpy((uint8_t *) shm + shm_offset, (const uint8_t *) memory->map + offset, size);
            return;
        }

        case AGB_OP_CREATE_PIPELINE_LAYOUT: {
            if (req->len != sizeof(agb_pipeline_layout_blob)) { rep->status = AGB_ERR_RANGE; return; }
            const agb_pipeline_layout_blob *b = (const agb_pipeline_layout_blob *) body;
            if (b->set_layout_count > AGB_MAX_DESCRIPTOR_BINDINGS ||
                b->push_range_count > AGB_MAX_PUSH_RANGES) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            VkDescriptorSetLayout set_layouts[AGB_MAX_DESCRIPTOR_BINDINGS];
            memset(set_layouts, 0, sizeof(set_layouts));
            for (uint32_t i = 0; i < b->set_layout_count; ++i) {
                agb_obj *dsl = object_get(b->set_layouts[i], AGB_OBJ_DSL);
                if (!dsl) { rep->status = AGB_ERR_STATE; return; }
                set_layouts[i] = (VkDescriptorSetLayout) dsl->ptr;
            }
            VkPushConstantRange ranges[AGB_MAX_PUSH_RANGES];
            memset(ranges, 0, sizeof(ranges));
            for (uint32_t i = 0; i < b->push_range_count; ++i) {
                ranges[i].stageFlags = b->push_ranges[i].stage_flags;
                ranges[i].offset = b->push_ranges[i].offset;
                ranges[i].size = b->push_ranges[i].size;
            }
            VkPipelineLayoutCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
            info.setLayoutCount = b->set_layout_count;
            info.pSetLayouts = b->set_layout_count ? set_layouts : NULL;
            info.pushConstantRangeCount = b->push_range_count;
            info.pPushConstantRanges = b->push_range_count ? ranges : NULL;
            VkPipelineLayout layout = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreatePipelineLayout(g_vk.device, &info, NULL, &layout);
            LOGI("create-pipeline-layout sets=%u push=%u rc=%d",
                 b->set_layout_count, b->push_range_count, rep->status);
            if (rep->status == VK_SUCCESS) {
                rep->a = object_add(AGB_OBJ_PIPELINE_LAYOUT, layout);
            }
            return;
        }

        case AGB_OP_CREATE_DSL: {
            uint32_t count = req->len / (uint32_t) sizeof(agb_binding_blob);
            if (count > AGB_MAX_DESCRIPTOR_BINDINGS ||
                req->len != count * (uint32_t) sizeof(agb_binding_blob)) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            const agb_binding_blob *src = (const agb_binding_blob *) body;
            VkDescriptorSetLayoutBinding bindings[AGB_MAX_DESCRIPTOR_BINDINGS];
            memset(bindings, 0, sizeof(bindings));
            for (uint32_t i = 0; i < count; ++i) {
                bindings[i].binding = src[i].binding;
                bindings[i].descriptorType = (VkDescriptorType) src[i].descriptor_type;
                bindings[i].descriptorCount = src[i].descriptor_count;
                bindings[i].stageFlags = src[i].stage_flags;
                bindings[i].pImmutableSamplers = NULL;
            }
            VkDescriptorSetLayoutCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
            info.bindingCount = count;
            info.pBindings = count ? bindings : NULL;
            VkDescriptorSetLayout layout = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateDescriptorSetLayout(g_vk.device, &info, NULL, &layout);
            LOGI("create-dsl bindings=%u rc=%d", count, rep->status);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_DSL, layout);
            return;
        }

        case AGB_OP_CREATE_DS_POOL: {
            uint32_t count = req->len / (uint32_t) sizeof(agb_pool_size_blob);
            if (count > AGB_MAX_POOL_SIZES ||
                req->len != count * (uint32_t) sizeof(agb_pool_size_blob)) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            const agb_pool_size_blob *src = (const agb_pool_size_blob *) body;
            VkDescriptorPoolSize sizes[AGB_MAX_POOL_SIZES];
            memset(sizes, 0, sizeof(sizes));
            for (uint32_t i = 0; i < count; ++i) {
                sizes[i].type = (VkDescriptorType) src[i].descriptor_type;
                sizes[i].descriptorCount = src[i].descriptor_count;
            }
            VkDescriptorPoolCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
            info.flags = VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT;
            info.maxSets = (uint32_t) req->a;
            info.poolSizeCount = count;
            info.pPoolSizes = count ? sizes : NULL;
            VkDescriptorPool pool = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateDescriptorPool(g_vk.device, &info, NULL, &pool);
            LOGI("create-ds-pool max_sets=%u types=%u rc=%d",
                 info.maxSets, count, rep->status);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_DS_POOL, pool);
            return;
        }

        case AGB_OP_ALLOC_DS: {
            agb_obj *pool = object_get(req->a, AGB_OBJ_DS_POOL);
            agb_obj *dsl = object_get(req->b, AGB_OBJ_DSL);
            if (!pool || !dsl) { rep->status = AGB_ERR_STATE; return; }
            VkDescriptorSetAllocateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
            info.descriptorPool = (VkDescriptorPool) pool->ptr;
            info.descriptorSetCount = 1;
            VkDescriptorSetLayout layouts[1] = { (VkDescriptorSetLayout) dsl->ptr };
            info.pSetLayouts = layouts;
            VkDescriptorSet set = VK_NULL_HANDLE;
            rep->status = (int32_t) vkAllocateDescriptorSets(g_vk.device, &info, &set);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_DS, set);
            return;
        }

        case AGB_OP_UPDATE_DS: {
            uint32_t count = req->len / (uint32_t) sizeof(agb_descriptor_write_blob);
            if (count < 1 || count > AGB_MAX_DESCRIPTOR_WRITES ||
                req->len != count * (uint32_t) sizeof(agb_descriptor_write_blob)) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            const agb_descriptor_write_blob *w = (const agb_descriptor_write_blob *) body;
            VkWriteDescriptorSet writes[AGB_MAX_DESCRIPTOR_WRITES];
            VkDescriptorBufferInfo buffers[AGB_MAX_DESCRIPTOR_WRITES];
            VkDescriptorImageInfo images[AGB_MAX_DESCRIPTOR_WRITES];
            memset(writes, 0, sizeof(writes));
            memset(buffers, 0, sizeof(buffers));
            memset(images, 0, sizeof(images));
            for (uint32_t i = 0; i < count; ++i) {
                agb_obj *set = object_get(w[i].set, AGB_OBJ_DS);
                if (!set) { rep->status = AGB_ERR_STATE; return; }
                writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
                writes[i].dstSet = (VkDescriptorSet) set->ptr;
                writes[i].dstBinding = w[i].binding;
                writes[i].dstArrayElement = w[i].array_element;
                writes[i].descriptorCount = 1;
                writes[i].descriptorType = (VkDescriptorType) w[i].descriptor_type;
                switch (w[i].descriptor_type) {
                    case VK_DESCRIPTOR_TYPE_SAMPLER:
                    case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
                    case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
                    case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE: {
                        if (w[i].sampler) {
                            agb_obj *sampler = object_get(w[i].sampler, AGB_OBJ_SAMPLER);
                            if (!sampler) { rep->status = AGB_ERR_STATE; return; }
                            images[i].sampler = (VkSampler) sampler->ptr;
                        }
                        if (w[i].image_view) {
                            agb_obj *view = object_get(w[i].image_view, AGB_OBJ_VIEW);
                            if (!view) { rep->status = AGB_ERR_STATE; return; }
                            images[i].imageView = (VkImageView) view->ptr;
                        }
                        images[i].imageLayout = (VkImageLayout) w[i].image_layout;
                        writes[i].pImageInfo = &images[i];
                        break;
                    }
                    default: {
                        agb_obj *buffer = object_get(w[i].buffer, AGB_OBJ_BUFFER);
                        if (!buffer) { rep->status = AGB_ERR_STATE; return; }
                        buffers[i].buffer = (VkBuffer) buffer->ptr;
                        buffers[i].offset = w[i].offset;
                        buffers[i].range = w[i].range;
                        writes[i].pBufferInfo = &buffers[i];
                        break;
                    }
                }
            }
            vkUpdateDescriptorSets(g_vk.device, count, writes, 0, NULL);
            LOGI("update-ds writes=%u type0=%u", count, w[0].descriptor_type);
            return;
        }

        case AGB_OP_CREATE_SAMPLER: {
            if (req->len != sizeof(agb_sampler_blob)) { rep->status = AGB_ERR_RANGE; return; }
            const agb_sampler_blob *b = (const agb_sampler_blob *) body;
            VkSamplerCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
            info.magFilter = (VkFilter) b->mag_filter;
            info.minFilter = (VkFilter) b->min_filter;
            info.mipmapMode = (VkSamplerMipmapMode) b->mipmap_mode;
            info.addressModeU = (VkSamplerAddressMode) b->address_u;
            info.addressModeV = (VkSamplerAddressMode) b->address_v;
            info.addressModeW = (VkSamplerAddressMode) b->address_w;
            info.anisotropyEnable = b->anisotropy_enable ? VK_TRUE : VK_FALSE;
            memcpy(&info.maxAnisotropy, &b->max_anisotropy_bits, 4);
            info.compareEnable = b->compare_enable ? VK_TRUE : VK_FALSE;
            info.compareOp = (VkCompareOp) b->compare_op;
            memcpy(&info.minLod, &b->min_lod_bits, 4);
            memcpy(&info.maxLod, &b->max_lod_bits, 4);
            memcpy(&info.mipLodBias, &b->mip_lod_bias_bits, 4);
            info.borderColor = (VkBorderColor) b->border_color;
            info.unnormalizedCoordinates =
                b->unnormalized_coordinates ? VK_TRUE : VK_FALSE;
            VkSampler sampler = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateSampler(g_vk.device, &info, NULL, &sampler);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_SAMPLER, sampler);
            return;
        }

        case AGB_OP_CREATE_SEMAPHORE: {
            VkSemaphoreCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
            VkSemaphore semaphore = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateSemaphore(g_vk.device, &info, NULL, &semaphore);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_SEMAPHORE, semaphore);
            return;
        }

        case AGB_OP_CMD_BIND_DS: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *layout = object_get(req->b, AGB_OBJ_PIPELINE_LAYOUT);
            if (!cmd || !layout) { rep->status = AGB_ERR_STATE; return; }
            uint32_t count = (uint32_t) req->d;
            if (count < 1 || count > AGB_MAX_DESCRIPTOR_BINDINGS ||
                req->len != count * sizeof(uint64_t)) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            const uint64_t *ids = (const uint64_t *) body;
            VkDescriptorSet sets[AGB_MAX_DESCRIPTOR_BINDINGS];
            memset(sets, 0, sizeof(sets));
            for (uint32_t i = 0; i < count; ++i) {
                agb_obj *set = object_get(ids[i], AGB_OBJ_DS);
                if (!set) { rep->status = AGB_ERR_STATE; return; }
                sets[i] = (VkDescriptorSet) set->ptr;
            }
            vkCmdBindDescriptorSets((VkCommandBuffer) cmd->ptr,
                                    (VkPipelineBindPoint) req->e,
                                    (VkPipelineLayout) layout->ptr,
                                    (uint32_t) req->c, count, sets, 0, NULL);
            return;
        }

        case AGB_OP_CMD_PUSH_CONSTANTS: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *layout = object_get(req->b, AGB_OBJ_PIPELINE_LAYOUT);
            if (!cmd || !layout) { rep->status = AGB_ERR_STATE; return; }
            if (req->len != (uint32_t) req->e || req->len > AGB_MAX_PAYLOAD) {
                rep->status = AGB_ERR_RANGE;
                return;
            }
            vkCmdPushConstants((VkCommandBuffer) cmd->ptr,
                               (VkPipelineLayout) layout->ptr,
                               (VkShaderStageFlags) req->c, (uint32_t) req->d,
                               req->len, req->len ? body : NULL);
            return;
        }

        case AGB_OP_CMD_BIND_IB: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *buffer = object_get(req->b, AGB_OBJ_BUFFER);
            if (!cmd || !buffer) { rep->status = AGB_ERR_STATE; return; }
            vkCmdBindIndexBuffer((VkCommandBuffer) cmd->ptr, (VkBuffer) buffer->ptr,
                                 (VkDeviceSize) req->c, (VkIndexType) req->d);
            return;
        }

        case AGB_OP_CMD_DRAW_INDEXED: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd) { rep->status = AGB_ERR_STATE; return; }
            vkCmdDrawIndexed((VkCommandBuffer) cmd->ptr, (uint32_t) req->b,
                             (uint32_t) req->c, (uint32_t) req->d,
                             (int32_t) req->e, (uint32_t) req->f);
            return;
        }

        case AGB_OP_CMD_SET_VIEWPORT: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd || req->len != sizeof(agb_viewport_blob)) { rep->status = AGB_ERR_RANGE; return; }
            const agb_viewport_blob *b = (const agb_viewport_blob *) body;
            VkViewport viewport;
            viewport.x = b->x;
            viewport.y = b->y;
            viewport.width = b->width;
            viewport.height = b->height;
            viewport.minDepth = b->min_depth;
            viewport.maxDepth = b->max_depth;
            vkCmdSetViewport((VkCommandBuffer) cmd->ptr, (uint32_t) req->b, 1, &viewport);
            return;
        }

        case AGB_OP_CMD_SET_SCISSOR: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd || req->len != sizeof(agb_scissor_blob)) { rep->status = AGB_ERR_RANGE; return; }
            const agb_scissor_blob *b = (const agb_scissor_blob *) body;
            VkRect2D scissor;
            scissor.offset.x = b->x;
            scissor.offset.y = b->y;
            scissor.extent.width = b->width;
            scissor.extent.height = b->height;
            vkCmdSetScissor((VkCommandBuffer) cmd->ptr, (uint32_t) req->b, 1, &scissor);
            return;
        }

        case AGB_OP_CMD_SET_BLEND_CONSTANTS: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd || req->len != 4 * sizeof(float)) { rep->status = AGB_ERR_RANGE; return; }
            vkCmdSetBlendConstants((VkCommandBuffer) cmd->ptr, (const float *) body);
            return;
        }

        case AGB_OP_CMD_SET_DEPTH_BIAS: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd || req->len != 3 * sizeof(float)) { rep->status = AGB_ERR_RANGE; return; }
            const float *f = (const float *) body;
            vkCmdSetDepthBias((VkCommandBuffer) cmd->ptr, f[0], f[1], f[2]);
            return;
        }

        case AGB_OP_CMD_SET_STENCIL: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd) { rep->status = AGB_ERR_STATE; return; }
            switch (req->b) {
                case 0: vkCmdSetStencilCompareMask((VkCommandBuffer) cmd->ptr,
                                                   (VkStencilFaceFlags) req->c, (uint32_t) req->d); break;
                case 1: vkCmdSetStencilWriteMask((VkCommandBuffer) cmd->ptr,
                                                 (VkStencilFaceFlags) req->c, (uint32_t) req->d); break;
                case 2: vkCmdSetStencilReference((VkCommandBuffer) cmd->ptr,
                                                 (VkStencilFaceFlags) req->c, (uint32_t) req->d); break;
                default: rep->status = AGB_ERR_RANGE; return;
            }
            return;
        }

        case AGB_OP_CMD_SET_LINE_WIDTH: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd || req->len != sizeof(float)) { rep->status = AGB_ERR_RANGE; return; }
            float width;
            memcpy(&width, body, sizeof(width));
            vkCmdSetLineWidth((VkCommandBuffer) cmd->ptr, width);
            return;
        }

        case AGB_OP_CMD_SET_DEPTH_BOUNDS: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd || req->len != 2 * sizeof(float)) { rep->status = AGB_ERR_RANGE; return; }
            const float *f = (const float *) body;
            vkCmdSetDepthBounds((VkCommandBuffer) cmd->ptr, f[0], f[1]);
            return;
        }

        case AGB_OP_CMD_COPY_BUFFER: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *src = object_get(req->b, AGB_OBJ_BUFFER);
            agb_obj *dst = object_get(req->c, AGB_OBJ_BUFFER);
            if (!cmd || !src || !dst) { rep->status = AGB_ERR_STATE; return; }
            VkBufferCopy region;
            region.srcOffset = req->d;
            region.dstOffset = req->e;
            region.size = req->f;
            vkCmdCopyBuffer((VkCommandBuffer) cmd->ptr, (VkBuffer) src->ptr,
                            (VkBuffer) dst->ptr, 1, &region);
            return;
        }

        case AGB_OP_CMD_COPY_BUFFER_TO_IMAGE: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *buffer = object_get(req->b, AGB_OBJ_BUFFER);
            agb_obj *image = object_get(req->c, AGB_OBJ_IMAGE);
            if (!cmd || !buffer || !image) { rep->status = AGB_ERR_STATE; return; }
            if (req->len != sizeof(agb_image_copy_blob)) { rep->status = AGB_ERR_RANGE; return; }
            const agb_image_copy_blob *b = (const agb_image_copy_blob *) body;

            /* A BC image is stored decoded, so the guest's compressed blocks
               are expanded here, into a host-visible buffer the GPU copies
               from. This is the only place the compressed layout exists. */
            if (agb_bc_is_bc((VkFormat) image->orig_format)) {
                agb_bc_plan plan;
                agb_obj *memory;
                VkDeviceSize src_bytes, dst_bytes;
                VkBuffer staging = VK_NULL_HANDLE;
                VkDeviceMemory staging_memory = VK_NULL_HANDLE;
                void *staging_map = NULL;
                const uint8_t *src;
                VkBufferImageCopy region;
                if (!agb_bc_plan_for((VkFormat) image->orig_format, &plan)) {
                    rep->status = AGB_ERR_UNSUPPORTED;
                    return;
                }
                if (b->aspect_mask != VK_IMAGE_ASPECT_COLOR_BIT ||
                    !b->width || !b->height ||
                    (b->width & 3u) || (b->height & 3u) ||
                    (b->offset_x & 3u) || (b->offset_y & 3u) ||
                    b->mip_level >= image->mip_levels || b->layer_count != 1) {
                    rep->status = AGB_ERR_RANGE;
                    return;
                }
                if (!buffer->memory_id) { rep->status = AGB_ERR_STATE; return; }
                memory = object_get(buffer->memory_id, AGB_OBJ_MEMORY);
                if (!memory) { rep->status = AGB_ERR_STATE; return; }
                src_bytes = (VkDeviceSize) (b->width / 4u) * (b->height / 4u) * plan.block_bytes;
                if (req->d > buffer->size || src_bytes > buffer->size - req->d) {
                    rep->status = AGB_ERR_RANGE;
                    return;
                }
                if (ensure_mapped(memory, buffer->memory_offset + req->d + src_bytes) != AGB_OK) {
                    /* Staging buffers are host-visible in every real client;
                       a device-local source cannot be decoded synchronously. */
                    LOGE("bc upload: source buffer memory is not host-visible");
                    rep->status = AGB_ERR_UNSUPPORTED;
                    return;
                }
                dst_bytes = (VkDeviceSize) b->width * b->height * plan.bpp;
                if (staging_create(dst_bytes, &staging, &staging_memory, &staging_map) != AGB_OK) {
                    rep->status = AGB_ERR_NOMEM;
                    return;
                }
                src = (const uint8_t *) memory->map + buffer->memory_offset + req->d;
                {
                    uint64_t bc_start = mono_ns();
                    if (agb_bc_decode_image(&plan, (VkFormat) image->orig_format, src,
                                            b->width, b->height, staging_map,
                                            b->width * plan.bpp) != 0) {
                        vkDestroyBuffer(g_vk.device, staging, NULL);
                        vkFreeMemory(g_vk.device, staging_memory, NULL);
                        rep->status = AGB_ERR_RANGE;
                        return;
                    }
                    g_stats.bc_ns += mono_ns() - bc_start;
                }
                g_stats.bc_blocks += (uint64_t) (b->width / 4u) * (b->height / 4u);
                g_stats.bc_src_bytes += src_bytes;
                g_stats.bc_dst_bytes += dst_bytes;
                memset(&region, 0, sizeof(region));
                region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
                region.imageSubresource.mipLevel = b->mip_level;
                region.imageSubresource.baseArrayLayer = b->base_layer;
                region.imageSubresource.layerCount = 1;
                region.imageOffset.x = (int32_t) b->offset_x;
                region.imageOffset.y = (int32_t) b->offset_y;
                region.imageExtent.width = b->width;
                region.imageExtent.height = b->height;
                region.imageExtent.depth = 1;
                vkCmdCopyBufferToImage((VkCommandBuffer) cmd->ptr, staging,
                                       (VkImage) image->ptr,
                                       (VkImageLayout) b->image_layout, 1, &region);
                pending_upload_add(staging, staging_memory, dst_bytes);
                LOGI("bc-decode fmt=%d->%d mip=%u %ux%u src=%llu bytes",
                     (int) image->orig_format, (int) image->target_format,
                     b->mip_level, b->width, b->height,
                     (unsigned long long) src_bytes);
                return;
            }

            VkBufferImageCopy region;
            memset(&region, 0, sizeof(region));
            region.bufferOffset = req->d;
            region.bufferRowLength = 0;
            region.bufferImageHeight = 0;
            region.imageSubresource.aspectMask = (VkImageAspectFlags) b->aspect_mask;
            region.imageSubresource.mipLevel = b->mip_level;
            region.imageSubresource.baseArrayLayer = b->base_layer;
            region.imageSubresource.layerCount = b->layer_count;
            region.imageOffset.x = (int32_t) b->offset_x;
            region.imageOffset.y = (int32_t) b->offset_y;
            region.imageOffset.z = (int32_t) b->offset_z;
            region.imageExtent.width = b->width;
            region.imageExtent.height = b->height;
            region.imageExtent.depth = b->depth ? b->depth : 1;
            VkImageLayout layout = (VkImageLayout) b->image_layout;
            vkCmdCopyBufferToImage((VkCommandBuffer) cmd->ptr, (VkBuffer) buffer->ptr,
                                   (VkImage) image->ptr, layout, 1, &region);
            LOGI("copy-buffer-to-image buffer=%llu image=%llu %ux%u layout=%d",
                 (unsigned long long) req->b, (unsigned long long) req->c,
                 b->width, b->height, (int) layout);
            return;
        }

        case AGB_OP_CMD_COPY_IMAGE: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            agb_obj *src = object_get(req->b, AGB_OBJ_IMAGE);
            agb_obj *dst = object_get(req->c, AGB_OBJ_IMAGE);
            if (!cmd || !src || !dst) { rep->status = AGB_ERR_STATE; return; }
            if (req->len != sizeof(agb_image_copy_blob)) { rep->status = AGB_ERR_RANGE; return; }
            const agb_image_copy_blob *b = (const agb_image_copy_blob *) body;
            VkImageCopy region;
            memset(&region, 0, sizeof(region));
            region.srcSubresource.aspectMask = (VkImageAspectFlags) b->aspect_mask;
            region.srcSubresource.mipLevel = b->mip_level;
            region.srcSubresource.baseArrayLayer = b->base_layer;
            region.srcSubresource.layerCount = b->layer_count;
            region.dstSubresource = region.srcSubresource;
            region.srcOffset.x = (int32_t) b->offset_x;
            region.srcOffset.y = (int32_t) b->offset_y;
            region.srcOffset.z = (int32_t) b->offset_z;
            region.dstOffset.x = (int32_t) b->dst_offset_x;
            region.dstOffset.y = (int32_t) b->dst_offset_y;
            region.dstOffset.z = (int32_t) b->dst_offset_z;
            region.extent.width = b->width;
            region.extent.height = b->height;
            region.extent.depth = b->depth ? b->depth : 1;
            vkCmdCopyImage((VkCommandBuffer) cmd->ptr, (VkImage) src->ptr,
                           (VkImageLayout) req->d, (VkImage) dst->ptr,
                           (VkImageLayout) req->e, 1, &region);
            return;
        }

        case AGB_OP_DESTROY: {
            uint32_t kind = (uint32_t) req->a;
            agb_obj *o = object_get(req->b, kind);
            if (!o) { rep->status = AGB_ERR_STATE; return; }
            switch (kind) {
                case AGB_OBJ_BUFFER:
                    vkDestroyBuffer(g_vk.device, (VkBuffer) o->ptr, NULL);
                    break;
                case AGB_OBJ_IMAGE:
                    vkDestroyImage(g_vk.device, (VkImage) o->ptr, NULL);
                    break;
                case AGB_OBJ_MEMORY:
                    if (o->map) vkUnmapMemory(g_vk.device, (VkDeviceMemory) o->ptr);
                    vkFreeMemory(g_vk.device, (VkDeviceMemory) o->ptr, NULL);
                    break;
                case AGB_OBJ_SHADER:
                    vkDestroyShaderModule(g_vk.device, (VkShaderModule) o->ptr, NULL);
                    break;
                case AGB_OBJ_RENDER_PASS:
                    vkDestroyRenderPass(g_vk.device, (VkRenderPass) o->ptr, NULL);
                    break;
                case AGB_OBJ_VIEW:
                    vkDestroyImageView(g_vk.device, (VkImageView) o->ptr, NULL);
                    break;
                case AGB_OBJ_FRAMEBUFFER:
                    vkDestroyFramebuffer(g_vk.device, (VkFramebuffer) o->ptr, NULL);
                    break;
                case AGB_OBJ_PIPELINE:
                    vkDestroyPipeline(g_vk.device, (VkPipeline) o->ptr, NULL);
                    break;
                case AGB_OBJ_CMDPOOL:
                    vkDestroyCommandPool(g_vk.device, (VkCommandPool) o->ptr, NULL);
                    break;
                case AGB_OBJ_CMD:
                    /* Freed with its pool; nothing to do individually. */
                    break;
                case AGB_OBJ_FENCE:
                    vkDestroyFence(g_vk.device, (VkFence) o->ptr, NULL);
                    break;
                case AGB_OBJ_DSL:
                    vkDestroyDescriptorSetLayout(g_vk.device,
                                                 (VkDescriptorSetLayout) o->ptr, NULL);
                    break;
                case AGB_OBJ_DS_POOL:
                    vkDestroyDescriptorPool(g_vk.device, (VkDescriptorPool) o->ptr, NULL);
                    break;
                case AGB_OBJ_DS:
                    /* Freed with its pool (FREE_DESCRIPTOR_SET is enabled, but
                       the guest may still reference the handle). */
                    break;
                case AGB_OBJ_SAMPLER:
                    vkDestroySampler(g_vk.device, (VkSampler) o->ptr, NULL);
                    break;
                case AGB_OBJ_SEMAPHORE:
                    vkDestroySemaphore(g_vk.device, (VkSemaphore) o->ptr, NULL);
                    break;
                case AGB_OBJ_PIPELINE_LAYOUT:
                    vkDestroyPipelineLayout(g_vk.device, (VkPipelineLayout) o->ptr, NULL);
                    break;
                default:
                    rep->status = AGB_ERR_STATE;
                    return;
            }
            object_remove(req->b, kind);
            return;
        }

        case AGB_OP_QUEUE_WAIT_IDLE:
            rep->status = (int32_t) vkQueueWaitIdle(g_vk.queue);
            if (rep->status == VK_SUCCESS) pending_upload_release();
            return;

        case AGB_OP_DEVICE_WAIT_IDLE:
            rep->status = (int32_t) vkDeviceWaitIdle(g_vk.device);
            if (rep->status == VK_SUCCESS) pending_upload_release();
            return;

        case AGB_OP_CMD_RESET: {
            agb_obj *cmd = object_get(req->a, AGB_OBJ_CMD);
            if (!cmd) { rep->status = AGB_ERR_STATE; return; }
            rep->status = (int32_t) vkResetCommandBuffer((VkCommandBuffer) cmd->ptr,
                                                         (VkCommandBufferResetFlags) req->b);
            return;
        }

        case AGB_OP_CMDPOOL_RESET: {
            agb_obj *pool = object_get(req->a, AGB_OBJ_CMDPOOL);
            if (!pool) { rep->status = AGB_ERR_STATE; return; }
            rep->status = (int32_t) vkResetCommandPool(g_vk.device, (VkCommandPool) pool->ptr,
                                                       (VkCommandPoolResetFlags) req->b);
            return;
        }

        /* WSI readback: an empty submit that signals the semaphore the guest
           handed to vkAcquireNextImageKHR (and, when present, its fence). The
           queue order makes the signal follow every previously submitted
           frame exactly like a real acquire. */
        case AGB_OP_SEMAPHORE_SIGNAL: {
            VkSemaphore semaphore = VK_NULL_HANDLE;
            VkFence fence = VK_NULL_HANDLE;
            VkSubmitInfo info;
            if (req->a) {
                agb_obj *s = object_get(req->a, AGB_OBJ_SEMAPHORE);
                if (!s) { rep->status = AGB_ERR_STATE; return; }
                semaphore = (VkSemaphore) s->ptr;
            }
            if (req->b) {
                agb_obj *f = object_get(req->b, AGB_OBJ_FENCE);
                if (!f) { rep->status = AGB_ERR_STATE; return; }
                fence = (VkFence) f->ptr;
            }
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
            if (semaphore) {
                info.signalSemaphoreCount = 1;
                info.pSignalSemaphores = &semaphore;
            }
            rep->status = (int32_t) vkQueueSubmit(g_vk.queue, 1, &info, fence);
            LOGI("semaphore-signal sem=%llu fence=%llu rc=%d",
                 (unsigned long long) req->a, (unsigned long long) req->b, rep->status);
            return;
        }

        default:
            rep->status = AGB_ERR_PROTOCOL;
            return;
    }
}

/*
 * Only the app's own UID may drive the bridge. Guests launched by the app
 * itself (ProcessBuilder / run-as) share that UID, so this rejects unrelated
 * apps and shell sessions without needing filesystem permissions on the
 * abstract socket.
 */
static int agb_peer_authorized(int fd) {
    struct ucred cred;
    socklen_t len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) != 0) {
        LOGE("SO_PEERCRED failed: %d", errno);
        return 0;
    }
    if (cred.uid != getuid()) {
        LOGE("rejected guest uid=%u (expected %u)", (unsigned) cred.uid,
             (unsigned) getuid());
        return 0;
    }
    return 1;
}

static void serve_client(int fd) {
    agb_req req;
    agb_rep rep;
    int shm_fd = -1;
    void *shm = NULL;

    if (host_vk_init() != 0) {
        LOGE("Vulkan host unavailable, closing client");
        close(fd);
        return;
    }

    shm_fd = (int) syscall(SYS_memfd_create, "agb-shm", MFD_CLOEXEC);
    if (shm_fd < 0 || ftruncate(shm_fd, (off_t) AGB_SHM_SIZE) != 0) {
        LOGE("memfd_create/ftruncate failed: %d", errno);
        if (shm_fd >= 0) close(shm_fd);
        close(fd);
        return;
    }
    shm = mmap(NULL, AGB_SHM_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, shm_fd, 0);
    if (shm == MAP_FAILED) {
        LOGE("mmap shared region failed: %d", errno);
        shm = NULL;
        close(shm_fd);
        close(fd);
        return;
    }

    if (recv_all(fd, &req, sizeof(req)) != 0 || req.op != AGB_OP_HELLO ||
        req.a != AGB_PROTO_MAGIC || req.b != AGB_PROTO_VERSION) {
        LOGE("bad hello");
        munmap(shm, AGB_SHM_SIZE);
        close(shm_fd);
        close(fd);
        return;
    }
    if (send_hello(fd, shm_fd, AGB_SHM_SIZE) != 0) {
        munmap(shm, AGB_SHM_SIZE);
        close(shm_fd);
        close(fd);
        return;
    }
    stats_reset();
    LOGI("guest connected");

    for (;;) {
        memset(&req, 0, sizeof(req));
        if (recv_all(fd, &req, sizeof(req)) != 0) break;
        if (req.op == AGB_OP_SHUTDOWN) break;
        handle_request(shm, fd, &req, &rep);
        const void *reply_payload = rep.len ? (const void *) ((uint8_t *) shm + AGB_SHM_READBACK) : NULL;
        if (send_reply(fd, &rep, reply_payload) != 0) break;
    }

    stats_log();
    LOGI("guest disconnected");
    munmap(shm, AGB_SHM_SIZE);
    close(shm_fd);
    close(fd);
    /* Keep the global device: the next client reuses it. Objects are reset
     * below so a crashed guest cannot pin driver resources forever. */
    if (g_vk_ready) {
        vkDeviceWaitIdle(g_vk.device);
    }
}

static void *accept_thread(void *arg) {
    (void) arg;
    while (g_running) {
        int fd;
        if (g_abs_fd >= 0) {
            struct pollfd fds[2];
            int ready;
            fds[0].fd = g_listen_fd;
            fds[0].events = POLLIN;
            fds[0].revents = 0;
            fds[1].fd = g_abs_fd;
            fds[1].events = POLLIN;
            fds[1].revents = 0;
            ready = poll(fds, 2, 500);
            if (ready <= 0) continue;
            if (fds[0].revents & POLLIN) fd = accept(g_listen_fd, NULL, NULL);
            else if (fds[1].revents & POLLIN) fd = accept(g_abs_fd, NULL, NULL);
            else continue;
        } else {
            fd = accept(g_listen_fd, NULL, NULL);
        }
        if (fd < 0) {
            if (!g_running) break;
            usleep(20000);
            continue;
        }
        if (!agb_peer_authorized(fd)) {
            close(fd);
            continue;
        }
        serve_client(fd);
    }
    return NULL;
}

int agb_host_start(const char *socket_path) {
    struct sockaddr_un addr;
    struct sockaddr_un abs_addr;
    const char *abs_name = "androidpc.agb";
    if (!socket_path) return AGB_ERR_STATE;
    if (g_running) return AGB_OK;
    if (strlen(socket_path) + 1 > sizeof(addr.sun_path)) return AGB_ERR_RANGE;

    snprintf(g_socket_path, sizeof(g_socket_path), "%s", socket_path);
    unlink(g_socket_path);

    g_listen_fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (g_listen_fd < 0) {
        LOGE("socket failed: %d", errno);
        return AGB_ERR_STATE;
    }
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", socket_path);
    if (bind(g_listen_fd, (struct sockaddr *) &addr, sizeof(addr)) != 0) {
        LOGE("bind(%s) failed: %d", socket_path, errno);
        close(g_listen_fd);
        g_listen_fd = -1;
        return AGB_ERR_STATE;
    }
    if (listen(g_listen_fd, 4) != 0) {
        LOGE("listen failed: %d", errno);
        close(g_listen_fd);
        g_listen_fd = -1;
        return AGB_ERR_STATE;
    }
    chmod(g_socket_path, 0777);

    /* Abstract listener for guests that cannot reach the app's data dir. */
    g_abs_fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (g_abs_fd >= 0) {
        memset(&abs_addr, 0, sizeof(abs_addr));
        abs_addr.sun_family = AF_UNIX;
        abs_addr.sun_path[0] = '\0';
        memcpy(abs_addr.sun_path + 1, abs_name, strlen(abs_name));
        if (bind(g_abs_fd, (struct sockaddr *) &abs_addr,
                 (socklen_t) (sizeof(abs_addr.sun_family) + 1 + strlen(abs_name))) == 0 &&
            listen(g_abs_fd, 4) == 0) {
            LOGI("listening on @%s", abs_name);
        } else {
            LOGE("abstract bind(@%s) failed: %d", abs_name, errno);
            close(g_abs_fd);
            g_abs_fd = -1;
        }
    }

    g_running = 1;
    if (pthread_create(&g_thread, NULL, accept_thread, NULL) != 0) {
        g_running = 0;
        close(g_listen_fd);
        g_listen_fd = -1;
        return AGB_ERR_STATE;
    }
    g_thread_started = 1;
    LOGI("listening on %s", socket_path);
    return AGB_OK;
}

void agb_host_stop(void) {
    if (!g_running) return;
    g_running = 0;
    if (g_listen_fd >= 0) {
        shutdown(g_listen_fd, SHUT_RDWR);
        close(g_listen_fd);
        g_listen_fd = -1;
    }
    if (g_thread_started) {
        pthread_join(g_thread, NULL);
        g_thread_started = 0;
    }
    if (g_abs_fd >= 0) {
        shutdown(g_abs_fd, SHUT_RDWR);
        close(g_abs_fd);
        g_abs_fd = -1;
    }
    unlink(g_socket_path);
    host_vk_shutdown();
    LOGI("host stopped");
}

int agb_host_running(void) {
    return g_running ? 1 : 0;
}

int agb_host_physical_info(agb_physical_info *out) {
    if (!out) return AGB_ERR_STATE;
    if (!g_vk_ready && host_vk_init() != 0) return AGB_ERR_STATE;
    *out = g_vk.info;
    return AGB_OK;
}
