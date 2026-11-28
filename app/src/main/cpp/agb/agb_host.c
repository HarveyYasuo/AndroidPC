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
#include <unistd.h>

#include "agb_host.h"
#include "agb_protocol.h"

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
    memset(&device_create, 0, sizeof(device_create));
    device_create.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    device_create.queueCreateInfoCount = 1;
    device_create.pQueueCreateInfos = &queue_create;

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
    return 0;
}

static void host_vk_shutdown(void) {
    if (!g_vk_ready) return;
    if (g_vk.device) {
        vkDeviceWaitIdle(g_vk.device);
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
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_BUFFER, buffer);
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
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
            info.imageType = VK_IMAGE_TYPE_2D;
            info.format = (VkFormat) req->c;
            info.extent.width = (uint32_t) req->a;
            info.extent.height = (uint32_t) req->b;
            info.extent.depth = 1;
            info.mipLevels = 1;
            info.arrayLayers = 1;
            info.samples = VK_SAMPLE_COUNT_1_BIT;
            info.tiling = (VkImageTiling) req->e;
            info.usage = (VkImageUsageFlags) req->d;
            info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
            info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
            VkImage image = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateImage(g_vk.device, &info, NULL, &image);
            LOGI("create-image %ux%u fmt=%d usage=0x%X tiling=%d rc=%d",
                 info.extent.width, info.extent.height, (int) info.format,
                 (unsigned) info.usage, (int) info.tiling, rep->status);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_IMAGE, image);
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
            return;
        }

        case AGB_OP_BIND_IMAGE: {
            agb_obj *image = object_get(req->a, AGB_OBJ_IMAGE);
            agb_obj *memory = object_get(req->b, AGB_OBJ_MEMORY);
            if (!image || !memory) { rep->status = AGB_ERR_STATE; return; }
            rep->status = (int32_t) vkBindImageMemory(g_vk.device, (VkImage) image->ptr,
                                                     (VkDeviceMemory) memory->ptr,
                                                     (VkDeviceSize) req->c);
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

            VkSubpassDependency dependency;
            memset(&dependency, 0, sizeof(dependency));
            dependency.srcSubpass = VK_SUBPASS_EXTERNAL;
            dependency.dstSubpass = 0;
            dependency.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            dependency.dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            dependency.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;

            VkRenderPassCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
            info.attachmentCount = 1;
            info.pAttachments = &attachment;
            info.subpassCount = 1;
            info.pSubpasses = &subpass;
            info.dependencyCount = 1;
            info.pDependencies = &dependency;
            VkRenderPass pass = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateRenderPass(g_vk.device, &info, NULL, &pass);
            LOGI("create-render-pass fmt=%d load=%d store=%d init=%d final=%d rc=%d",
                 (int) attachment.format, (int) attachment.loadOp, (int) attachment.storeOp,
                 (int) attachment.initialLayout, (int) attachment.finalLayout, rep->status);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_RENDER_PASS, pass);
            return;
        }

        case AGB_OP_CREATE_VIEW: {
            agb_obj *image = object_get(req->a, AGB_OBJ_IMAGE);
            if (!image) { rep->status = AGB_ERR_STATE; return; }
            VkImageViewCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
            info.image = (VkImage) image->ptr;
            info.viewType = VK_IMAGE_VIEW_TYPE_2D;
            info.format = (VkFormat) req->b;
            info.components.r = VK_COMPONENT_SWIZZLE_IDENTITY;
            info.components.g = VK_COMPONENT_SWIZZLE_IDENTITY;
            info.components.b = VK_COMPONENT_SWIZZLE_IDENTITY;
            info.components.a = VK_COMPONENT_SWIZZLE_IDENTITY;
            info.subresourceRange.aspectMask = (VkImageAspectFlags) req->c;
            info.subresourceRange.baseMipLevel = 0;
            info.subresourceRange.levelCount = 1;
            info.subresourceRange.baseArrayLayer = 0;
            info.subresourceRange.layerCount = 1;
            VkImageView view = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateImageView(g_vk.device, &info, NULL, &view);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_VIEW, view);
            return;
        }

        case AGB_OP_CREATE_FRAMEBUFFER: {
            agb_obj *pass = object_get(req->a, AGB_OBJ_RENDER_PASS);
            agb_obj *view = object_get(req->b, AGB_OBJ_VIEW);
            if (!pass || !view) { rep->status = AGB_ERR_STATE; return; }
            VkImageView attachments[1];
            attachments[0] = (VkImageView) view->ptr;
            VkFramebufferCreateInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
            info.renderPass = (VkRenderPass) pass->ptr;
            info.attachmentCount = 1;
            info.pAttachments = attachments;
            info.width = (uint32_t) req->c;
            info.height = (uint32_t) req->d;
            info.layers = 1;
            VkFramebuffer framebuffer = VK_NULL_HANDLE;
            rep->status = (int32_t) vkCreateFramebuffer(g_vk.device, &info, NULL, &framebuffer);
            LOGI("create-framebuffer pass=%llu view=%llu %ux%u rc=%d",
                 (unsigned long long) req->a, (unsigned long long) req->b,
                 info.width, info.height, rep->status);
            if (rep->status == VK_SUCCESS) rep->a = object_add(AGB_OBJ_FRAMEBUFFER, framebuffer);
            return;
        }

        case AGB_OP_CREATE_PIPELINE: {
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
            if (!cmd || !pass || !fb || req->len != sizeof(agb_begin_rp)) {
                rep->status = AGB_ERR_STATE;
                return;
            }
            const agb_begin_rp *begin = (const agb_begin_rp *) body;
            LOGI("begin-rp cmd=%llu pass=%llu fb=%llu %ux%u clear=%.2f,%.2f,%.2f",
                 (unsigned long long) req->a, (unsigned long long) req->b,
                 (unsigned long long) req->c, begin->width, begin->height,
                 (double) begin->clear[0], (double) begin->clear[1], (double) begin->clear[2]);
            VkClearValue clear;
            memset(&clear, 0, sizeof(clear));
            clear.color.float32[0] = begin->clear[0];
            clear.color.float32[1] = begin->clear[1];
            clear.color.float32[2] = begin->clear[2];
            clear.color.float32[3] = begin->clear[3];
            VkRenderPassBeginInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
            info.renderPass = (VkRenderPass) pass->ptr;
            info.framebuffer = (VkFramebuffer) fb->ptr;
            info.renderArea.offset.x = 0;
            info.renderArea.offset.y = 0;
            info.renderArea.extent.width = begin->width;
            info.renderArea.extent.height = begin->height;
            info.clearValueCount = 1;
            info.pClearValues = &clear;
            vkCmdBeginRenderPass((VkCommandBuffer) cmd->ptr, &info, VK_SUBPASS_CONTENTS_INLINE);

            VkViewport viewport;
            memset(&viewport, 0, sizeof(viewport));
            viewport.x = 0.0f;
            viewport.y = 0.0f;
            viewport.width = (float) begin->width;
            viewport.height = (float) begin->height;
            viewport.minDepth = 0.0f;
            viewport.maxDepth = 1.0f;
            vkCmdSetViewport((VkCommandBuffer) cmd->ptr, 0, 1, &viewport);
            VkRect2D scissor;
            memset(&scissor, 0, sizeof(scissor));
            scissor.extent.width = begin->width;
            scissor.extent.height = begin->height;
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
            barrier.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            barrier.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
            barrier.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
            barrier.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
            barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            barrier.image = (VkImage) image->ptr;
            barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            barrier.subresourceRange.levelCount = 1;
            barrier.subresourceRange.layerCount = 1;
            vkCmdPipelineBarrier((VkCommandBuffer) cmd->ptr,
                                 VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                                 VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                                 0, NULL, 0, NULL, 1, &barrier);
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
                default:
                    rep->status = AGB_ERR_STATE;
                    return;
            }
            object_remove(req->b, kind);
            return;
        }

        case AGB_OP_QUEUE_WAIT_IDLE:
            rep->status = (int32_t) vkQueueWaitIdle(g_vk.queue);
            return;

        case AGB_OP_DEVICE_WAIT_IDLE:
            rep->status = (int32_t) vkDeviceWaitIdle(g_vk.device);
            return;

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
    LOGI("guest connected");

    for (;;) {
        memset(&req, 0, sizeof(req));
        if (recv_all(fd, &req, sizeof(req)) != 0) break;
        if (req.op == AGB_OP_SHUTDOWN) break;
        handle_request(shm, fd, &req, &rep);
        const void *reply_payload = rep.len ? (const void *) ((uint8_t *) shm + AGB_SHM_READBACK) : NULL;
        if (send_reply(fd, &rep, reply_payload) != 0) break;
    }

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
