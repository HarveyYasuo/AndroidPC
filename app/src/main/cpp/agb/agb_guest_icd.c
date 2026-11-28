/*
 * AGB guest ICD: a minimal Vulkan driver that forwards a documented subset to
 * the Bionic host over the AGB socket.
 *
 * It is built for aarch64-linux-gnu (glibc) as a shared object with no libc
 * dependency of its own: the Vulkan loader resolves malloc/memcpy/getenv from
 * the guest process at load time. No rendering happens here; every GPU command
 * is executed by the host with Android's own libvulkan.so.
 *
 * Implemented subset (enough for classic render passes and a triangle):
 *   instance/device, buffers, images, memory, shader modules,
 *   render passes, image views, framebuffers, graphics pipelines without
 *   descriptors, command pools/buffers, draws, image->buffer copies, fences.
 *
 * Anything outside the subset resolves to a no-op stub from the dispatch table
 * (see agb_unimplemented_entrypoint); the subset above is what actually works.
 */
#include <vulkan/vulkan_core.h>

#include <stddef.h>
#include <stdint.h>
#include <string.h>

#include "agb_client.h"

extern void *malloc(size_t size);
extern void free(void *ptr);
extern char *getenv(const char *name);
extern long write(int fd, const void *buf, unsigned long len);

#define AGB_ICD_MAGIC 0x41474249u /* "AGBI" */
#define AGB_ICD_SHADER_OFFSET (64u * 1024u)
#define AGB_ICD_SHADER_LIMIT (1024u * 1024u)

typedef struct agb_icd_instance {
    uint32_t magic;
    agb_client client;
    agb_physical_info info;
    int connected;
} agb_icd_instance;

static agb_icd_instance *g_instance;
static VkPhysicalDevice g_physical;

static void icd_log(const char *text) {
    if (g_instance && g_instance->client.log) agb_log(&g_instance->client, text);
}

/* --------------------------------------------------------------- guest types */

typedef struct agb_icd_object {
    /* The Linux loader keeps its own bookkeeping in the first 8 bytes of the
       dispatchable handles it is given (command buffers), so state starts
       after that slot. */
    uint64_t reserved;
    uint32_t kind;
    uint64_t host_id;
    void *map;
    uint64_t size;
    int mapped;
} agb_icd_object;

typedef struct agb_icd_image {
    agb_icd_object base;
    uint32_t width;
    uint32_t height;
    VkFormat format;
} agb_icd_image;

typedef struct agb_icd_framebuffer {
    agb_icd_object base;
    uint32_t width;
    uint32_t height;
} agb_icd_framebuffer;

typedef struct agb_icd_device {
    uint64_t reserved; /* loader bookkeeping slot, see agb_icd_object */
    uint32_t magic;
    agb_icd_instance *instance;
    uint64_t host_id;
    VkQueue queue; /* opaque token handed to the application */
} agb_icd_device;

typedef struct agb_icd_pipeline_layout {
    uint32_t magic;
    uint64_t host_id;
} agb_icd_pipeline_layout;

typedef struct agb_icd_queue {
    uint64_t reserved; /* loader bookkeeping slot, see agb_icd_object */
    uint32_t magic;
    agb_icd_device *device;
} agb_icd_queue;

/* Single device/queue per process: static, so the handle memory the loader
   keeps its own bookkeeping in can never collide with ICD state. */
static agb_icd_device g_device;
static agb_icd_queue g_queue;
static VkDevice g_device_token;
static int g_device_live;

static agb_icd_device *agb_device(VkDevice device) {
    if (!g_device_live || device != g_device_token) return NULL;
    return &g_device;
}

/* -------------------------------------------------------------- host helpers */

static int agb_upload(agb_client *client, uint64_t memory, uint64_t offset,
                      const void *data, uint64_t size) {
    const uint8_t *src = (const uint8_t *) data;
    uint64_t done = 0;
    while (done < size) {
        uint64_t chunk = size - done;
        uint64_t capacity = AGB_SHM_SIZE - AGB_SHM_READBACK;
        if (chunk > capacity) chunk = capacity;
        memcpy((uint8_t *) client->shm + AGB_SHM_READBACK, src + done, (size_t) chunk);
        int rc = agb_call(client, AGB_OP_WRITE_MEMORY, memory, offset + done,
                          AGB_SHM_READBACK, chunk, 0, 0, NULL, 0, NULL, NULL, 0);
        if (rc != 0) return rc;
        done += chunk;
    }
    return 0;
}

static int agb_download(agb_client *client, uint64_t memory, uint64_t offset,
                        void *data, uint64_t size) {
    uint8_t *dst = (uint8_t *) data;
    uint64_t done = 0;
    while (done < size) {
        uint64_t chunk = size - done;
        uint64_t capacity = AGB_SHM_SIZE - AGB_SHM_READBACK;
        if (chunk > capacity) chunk = capacity;
        int rc = agb_call(client, AGB_OP_READ_MEMORY, memory, offset + done,
                          AGB_SHM_READBACK, chunk, 0, 0, NULL, 0, NULL, NULL, 0);
        if (rc != 0) return rc;
        memcpy(dst + done, (uint8_t *) client->shm + AGB_SHM_READBACK, (size_t) chunk);
        done += chunk;
    }
    return 0;
}

/* ----------------------------------------------------------- instance/device */

VKAPI_ATTR VkResult VKAPI_CALL vkEnumerateInstanceVersion(uint32_t *pApiVersion) {
    if (pApiVersion) *pApiVersion = VK_API_VERSION_1_1;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkEnumerateInstanceExtensionProperties(
        const char *pLayerName, uint32_t *pPropertyCount, VkExtensionProperties *pProperties) {
    (void) pLayerName;
    (void) pProperties;
    if (pPropertyCount) *pPropertyCount = 0;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkEnumerateInstanceLayerProperties(
        uint32_t *pPropertyCount, VkLayerProperties *pProperties) {
    (void) pProperties;
    if (pPropertyCount) *pPropertyCount = 0;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateInstance(
        const VkInstanceCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator,
        VkInstance *pInstance) {
    const char *path;
    agb_icd_instance *instance;
    agb_rep reply;
    int rc;
    (void) pCreateInfo;
    (void) pAllocator;

    if (!pInstance) return VK_ERROR_INITIALIZATION_FAILED;
    *pInstance = VK_NULL_HANDLE;
    if (g_instance) return VK_ERROR_INITIALIZATION_FAILED;

    instance = (agb_icd_instance *) malloc(sizeof(*instance));
    if (!instance) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(instance, 0, sizeof(*instance));
    instance->magic = AGB_ICD_MAGIC;
    instance->client.fd = -1;
    instance->client.shm_fd = -1;
    instance->client.log = 1;

    path = getenv("AGB_SOCKET");
    if (!path || !*path) path = "/agb/host.sock";
    rc = agb_client_connect(&instance->client, path);
    if (rc != AGB_OK) {
        instance->client.log = 1;
        agb_log(&instance->client, "cannot reach the AGB host");
        free(instance);
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    instance->client.log = 1; /* agb_client_connect() zeroes the client */
    rc = agb_call(&instance->client, AGB_OP_PHYSICAL, 0, 0, 0, 0, 0, 0, NULL,
                  0, &reply, &instance->info, sizeof(instance->info));
    if (rc != 0) {
        agb_client_close(&instance->client);
        free(instance);
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    instance->connected = 1;
    g_instance = instance;
    g_physical = (VkPhysicalDevice) instance;
    icd_log("instance connected to the AGB host");
    *pInstance = (VkInstance) instance;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyInstance(VkInstance instance,
                                             const VkAllocationCallbacks *pAllocator) {
    agb_icd_instance *i = (agb_icd_instance *) instance;
    (void) pAllocator;
    if (!i || i->magic != AGB_ICD_MAGIC) return;
    if (i->connected) {
        agb_call(&i->client, AGB_OP_SHUTDOWN, 0, 0, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
        agb_client_close(&i->client);
    }
    if (g_instance == i) {
        g_instance = NULL;
        g_physical = VK_NULL_HANDLE;
    }
    i->magic = 0;
    free(i);
}

VKAPI_ATTR VkResult VKAPI_CALL vkEnumeratePhysicalDevices(
        VkInstance instance, uint32_t *pPhysicalDeviceCount, VkPhysicalDevice *pPhysicalDevices) {
    agb_icd_instance *i = (agb_icd_instance *) instance;
    if (!i || i->magic != AGB_ICD_MAGIC) return VK_ERROR_INITIALIZATION_FAILED;
    if (!pPhysicalDeviceCount) return VK_ERROR_INITIALIZATION_FAILED;
    if (!pPhysicalDevices) {
        *pPhysicalDeviceCount = 1;
        return VK_SUCCESS;
    }
    if (*pPhysicalDeviceCount < 1) {
        *pPhysicalDeviceCount = 1;
        return VK_INCOMPLETE;
    }
    pPhysicalDevices[0] = g_physical;
    *pPhysicalDeviceCount = 1;
    return VK_SUCCESS;
}

static agb_icd_instance *agb_instance_of(VkPhysicalDevice device) {
    agb_icd_instance *i = (agb_icd_instance *) device;
    return (i && i->magic == AGB_ICD_MAGIC) ? i : NULL;
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceProperties(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceProperties *pProperties) {
    agb_icd_instance *i = agb_instance_of(physicalDevice);
    const agb_physical_info *info;
    if (!pProperties || !i) return;
    info = &i->info;
    memset(pProperties, 0, sizeof(*pProperties));
    pProperties->apiVersion = VK_API_VERSION_1_1;
    pProperties->driverVersion = info->driver_version;
    pProperties->vendorID = info->vendor_id;
    pProperties->deviceID = info->device_id;
    pProperties->deviceType = (VkPhysicalDeviceType) info->device_type;
    memcpy(pProperties->deviceName, info->name, sizeof(pProperties->deviceName) - 1);
    pProperties->limits.maxImageDimension2D = info->max_image_dimension_2d;
    pProperties->limits.maxFramebufferWidth = info->max_framebuffer_width;
    pProperties->limits.maxFramebufferHeight = info->max_framebuffer_height;
    pProperties->limits.maxViewportDimensions[0] = info->max_viewport_width;
    pProperties->limits.maxViewportDimensions[1] = info->max_viewport_height;
    pProperties->limits.maxVertexInputBindings = info->max_vertex_bindings;
    pProperties->limits.maxVertexInputAttributes = info->max_vertex_attributes;
    pProperties->limits.maxVertexInputBindingStride = info->max_vertex_input_stride;
    pProperties->limits.maxPushConstantsSize = info->max_push_constants_size;
    pProperties->limits.maxUniformBufferRange = info->max_uniform_buffer_range;
    pProperties->limits.maxStorageBufferRange = info->max_storage_buffer_range;
    memcpy(pProperties->limits.maxComputeWorkGroupCount, info->max_compute_workgroup_count,
           sizeof(info->max_compute_workgroup_count));
    memcpy(pProperties->limits.maxComputeWorkGroupSize, info->max_compute_workgroup_size,
           sizeof(info->max_compute_workgroup_size));
    pProperties->limits.maxComputeWorkGroupInvocations = info->max_compute_workgroup_invocations;
    pProperties->limits.maxMemoryAllocationCount = 4096;
    pProperties->limits.maxSamplerAllocationCount = 4000;
    pProperties->limits.bufferImageGranularity = 1;
    pProperties->limits.maxBoundDescriptorSets = 4;
    pProperties->limits.maxPerStageDescriptorSamplers = 16;
    pProperties->limits.maxPerStageDescriptorUniformBuffers = 12;
    pProperties->limits.maxPerStageDescriptorStorageBuffers = 4;
    pProperties->limits.maxPerStageDescriptorSampledImages = 16;
    pProperties->limits.maxPerStageDescriptorStorageImages = 4;
    pProperties->limits.maxDescriptorSetSamplers = 16;
    pProperties->limits.maxDescriptorSetUniformBuffers = 12;
    pProperties->limits.maxDescriptorSetStorageBuffers = 4;
    pProperties->limits.maxDescriptorSetSampledImages = 16;
    pProperties->limits.maxDescriptorSetStorageImages = 4;
    pProperties->limits.maxVertexInputAttributeOffset = 2047;
    pProperties->limits.maxVertexInputBindingStride = info->max_vertex_input_stride;
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceFeatures(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceFeatures *pFeatures) {
    (void) physicalDevice;
    if (pFeatures) memset(pFeatures, 0, sizeof(*pFeatures));
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceFormatProperties(
        VkPhysicalDevice physicalDevice, VkFormat format, VkFormatProperties *pFormatProperties) {
    (void) physicalDevice;
    if (!pFormatProperties) return;
    memset(pFormatProperties, 0, sizeof(*pFormatProperties));
    if (format == VK_FORMAT_R8G8B8A8_UNORM) {
        pFormatProperties->optimalTilingFeatures =
                VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
                VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT |
                VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT |
                VK_FORMAT_FEATURE_TRANSFER_SRC_BIT |
                VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
        pFormatProperties->linearTilingFeatures = pFormatProperties->optimalTilingFeatures;
        pFormatProperties->bufferFeatures = VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT;
    }
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetPhysicalDeviceImageFormatProperties(
        VkPhysicalDevice physicalDevice, VkFormat format, VkImageType type, VkImageTiling tiling,
        VkImageUsageFlags usage, VkImageCreateFlags flags, VkImageFormatProperties *pProperties) {
    (void) physicalDevice;
    (void) tiling;
    (void) usage;
    (void) flags;
    if (!pProperties) return VK_ERROR_INITIALIZATION_FAILED;
    memset(pProperties, 0, sizeof(*pProperties));
    if (format != VK_FORMAT_R8G8B8A8_UNORM || type != VK_IMAGE_TYPE_2D) {
        return VK_ERROR_FORMAT_NOT_SUPPORTED;
    }
    pProperties->maxExtent.width = 16384;
    pProperties->maxExtent.height = 16384;
    pProperties->maxExtent.depth = 1;
    pProperties->maxMipLevels = 1;
    pProperties->maxArrayLayers = 1;
    pProperties->sampleCounts = VK_SAMPLE_COUNT_1_BIT;
    pProperties->maxResourceSize = 1024ull * 1024ull * 1024ull;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceQueueFamilyProperties(
        VkPhysicalDevice physicalDevice, uint32_t *pQueueFamilyPropertyCount,
        VkQueueFamilyProperties *pQueueFamilyProperties) {
    agb_icd_instance *i = agb_instance_of(physicalDevice);
    if (!i || !pQueueFamilyPropertyCount) return;
    if (!pQueueFamilyProperties) {
        *pQueueFamilyPropertyCount = i->info.queue_family_count;
        return;
    }
    {
        uint32_t n = *pQueueFamilyPropertyCount;
        if (n > i->info.queue_family_count) n = i->info.queue_family_count;
        memset(pQueueFamilyProperties, 0, n * sizeof(VkQueueFamilyProperties));
        for (uint32_t q = 0; q < n; ++q) {
            pQueueFamilyProperties[q].queueFlags = i->info.queues[q].flags;
            pQueueFamilyProperties[q].queueCount = i->info.queues[q].count;
            pQueueFamilyProperties[q].timestampValidBits = 0;
            pQueueFamilyProperties[q].minImageTransferGranularity.width = 1;
            pQueueFamilyProperties[q].minImageTransferGranularity.height = 1;
            pQueueFamilyProperties[q].minImageTransferGranularity.depth = 1;
        }
        *pQueueFamilyPropertyCount = n;
    }
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceMemoryProperties(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceMemoryProperties *pMemoryProperties) {
    agb_icd_instance *i = agb_instance_of(physicalDevice);
    if (!i || !pMemoryProperties) return;
    memset(pMemoryProperties, 0, sizeof(*pMemoryProperties));
    pMemoryProperties->memoryTypeCount = i->info.memory_type_count;
    pMemoryProperties->memoryHeapCount = i->info.memory_heap_count;
    for (uint32_t t = 0; t < i->info.memory_type_count && t < VK_MAX_MEMORY_TYPES; ++t) {
        pMemoryProperties->memoryTypes[t].propertyFlags = i->info.memory_types[t].flags;
        pMemoryProperties->memoryTypes[t].heapIndex = i->info.memory_types[t].heap;
    }
    for (uint32_t h = 0; h < i->info.memory_heap_count && h < VK_MAX_MEMORY_HEAPS; ++h) {
        pMemoryProperties->memoryHeaps[h].size = i->info.memory_types[h].heap_size;
        pMemoryProperties->memoryHeaps[h].flags = VK_MEMORY_HEAP_DEVICE_LOCAL_BIT;
    }
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceFeatures2(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceFeatures2 *pFeatures) {
    (void) physicalDevice;
    if (pFeatures) {
        memset(&pFeatures->features, 0, sizeof(pFeatures->features));
        pFeatures->pNext = NULL;
    }
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceProperties2(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceProperties2 *pProperties) {
    if (pProperties) {
        vkGetPhysicalDeviceProperties(physicalDevice, &pProperties->properties);
    }
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceFormatProperties2(
        VkPhysicalDevice physicalDevice, VkFormat format, VkFormatProperties2 *pProperties) {
    if (pProperties) vkGetPhysicalDeviceFormatProperties(physicalDevice, format, &pProperties->formatProperties);
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetPhysicalDeviceImageFormatProperties2(
        VkPhysicalDevice physicalDevice, const VkPhysicalDeviceImageFormatInfo2 *pImageFormatInfo,
        VkImageFormatProperties2 *pImageFormatProperties) {
    if (!pImageFormatInfo || !pImageFormatProperties) return VK_ERROR_INITIALIZATION_FAILED;
    return vkGetPhysicalDeviceImageFormatProperties(
            physicalDevice, pImageFormatInfo->format, pImageFormatInfo->type,
            pImageFormatInfo->tiling, pImageFormatInfo->usage, pImageFormatInfo->flags,
            &pImageFormatProperties->imageFormatProperties);
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceQueueFamilyProperties2(
        VkPhysicalDevice physicalDevice, uint32_t *pQueueFamilyPropertyCount,
        VkQueueFamilyProperties2 *pQueueFamilyProperties) {
    if (!pQueueFamilyProperties) {
        vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, pQueueFamilyPropertyCount, NULL);
        return;
    }
    {
        uint32_t n = *pQueueFamilyPropertyCount;
        VkQueueFamilyProperties *plain = (VkQueueFamilyProperties *) malloc(n * sizeof(*plain));
        if (!plain) return;
        vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, &n, plain);
        for (uint32_t q = 0; q < n; ++q) pQueueFamilyProperties[q].queueFamilyProperties = plain[q];
        *pQueueFamilyPropertyCount = n;
        free(plain);
    }
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceMemoryProperties2(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceMemoryProperties2 *pMemoryProperties) {
    if (pMemoryProperties) {
        vkGetPhysicalDeviceMemoryProperties(physicalDevice, &pMemoryProperties->memoryProperties);
    }
}

VKAPI_ATTR VkResult VKAPI_CALL vkEnumerateDeviceExtensionProperties(
        VkPhysicalDevice physicalDevice, const char *pLayerName, uint32_t *pPropertyCount,
        VkExtensionProperties *pProperties) {
    (void) physicalDevice;
    (void) pLayerName;
    (void) pProperties;
    if (pPropertyCount) *pPropertyCount = 0;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkEnumerateDeviceLayerProperties(
        VkPhysicalDevice physicalDevice, uint32_t *pPropertyCount, VkLayerProperties *pProperties) {
    (void) physicalDevice;
    (void) pProperties;
    if (pPropertyCount) *pPropertyCount = 0;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateDevice(
        VkPhysicalDevice physicalDevice, const VkDeviceCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkDevice *pDevice) {
    agb_icd_instance *i = agb_instance_of(physicalDevice);
    agb_icd_device *device;
    agb_icd_queue *queue;
    agb_rep rep;
    uint32_t family = 0;
    int rc;
    (void) pAllocator;

    if (!i || !pCreateInfo || !pDevice) return VK_ERROR_INITIALIZATION_FAILED;
    *pDevice = VK_NULL_HANDLE;
    /* One device per process, in static storage: the loader stores its own
       bookkeeping next to the handles it is given, so the handle memory must
       not be something the ICD also frees or reuses. */
    if (g_device_live) return VK_ERROR_INITIALIZATION_FAILED;
    device = &g_device;
    queue = &g_queue;
    memset(device, 0, sizeof(*device) + sizeof(agb_icd_queue));
    device->magic = AGB_ICD_MAGIC;
    device->instance = i;
    if (pCreateInfo->queueCreateInfoCount) family = pCreateInfo->pQueueCreateInfos[0].queueFamilyIndex;

    rc = agb_call(&i->client, AGB_OP_CREATE_DEVICE, family, 1, 0, 0, 0, 0,
                  NULL, 0, &rep, NULL, 0);
    if (rc != 0) {
        memset(device, 0, sizeof(*device));
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    device->host_id = rep.a;
    queue->magic = AGB_ICD_MAGIC;
    queue->device = device;
    device->queue = (VkQueue) queue;
    g_device_token = (VkDevice) device;
    g_device_live = 1;
    *pDevice = g_device_token;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyDevice(VkDevice device,
                                           const VkAllocationCallbacks *pAllocator) {
    (void) pAllocator;
    if (device && device == g_device_token) {
        agb_icd_device *d = &g_device;
        d->magic = 0;
        memset(d, 0, sizeof(*d));
        memset(&g_queue, 0, sizeof(g_queue));
        g_device_live = 0;
        g_device_token = VK_NULL_HANDLE;
    }
}

VKAPI_ATTR void VKAPI_CALL vkGetDeviceQueue(VkDevice device, uint32_t queueFamilyIndex,
                                            uint32_t queueIndex, VkQueue *pQueue) {
    agb_icd_device *d = agb_device(device);
    (void) queueFamilyIndex;
    (void) queueIndex;
    if (pQueue) *pQueue = d ? d->queue : VK_NULL_HANDLE;
}

VKAPI_ATTR void VKAPI_CALL vkGetDeviceQueue2(VkDevice device,
                                             const VkDeviceQueueInfo2 *pQueueInfo,
                                             VkQueue *pQueue) {
    agb_icd_device *d = agb_device(device);
    (void) pQueueInfo;
    if (pQueue) *pQueue = d ? d->queue : VK_NULL_HANDLE;
}

VKAPI_ATTR VkResult VKAPI_CALL vkDeviceWaitIdle(VkDevice device) {
    agb_icd_device *d = agb_device(device);
    if (!d) return VK_ERROR_DEVICE_LOST;
    return (VkResult) agb_call(&d->instance->client, AGB_OP_DEVICE_WAIT_IDLE, 0, 0, 0, 0, 0, 0,
                               NULL, 0, NULL, NULL, 0);
}

/* ------------------------------------------------------------------- buffers */

VKAPI_ATTR VkResult VKAPI_CALL vkCreateBuffer(VkDevice device, const VkBufferCreateInfo *pCreateInfo,
                                              const VkAllocationCallbacks *pAllocator,
                                              VkBuffer *pBuffer) {
    agb_icd_device *d = agb_device(device);
    agb_icd_object *object;
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pBuffer) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    *pBuffer = VK_NULL_HANDLE;
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_BUFFER, pCreateInfo->size,
                  pCreateInfo->usage, 0, 0, 0, 0, NULL, 0, &rep, NULL, 0);
    if (rc != 0) {
        return (VkResult) rc;
    }
    object = (agb_icd_object *) malloc(sizeof(*object));
    if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(object, 0, sizeof(*object));
    object->kind = AGB_OBJ_BUFFER;
    object->host_id = rep.a;
    *pBuffer = (VkBuffer) object;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyBuffer(VkDevice device, VkBuffer buffer,
                                           const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !buffer) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_BUFFER,
             ((agb_icd_object *) buffer)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(buffer);
}

VKAPI_ATTR void VKAPI_CALL vkGetBufferMemoryRequirements(
        VkDevice device, VkBuffer buffer, VkMemoryRequirements *pMemoryRequirements) {
    agb_icd_device *d = agb_device(device);
    agb_rep rep;
    if (!d || !buffer || !pMemoryRequirements) return;
    if (agb_call(&d->instance->client, AGB_OP_BUFFER_REQ,
                 ((agb_icd_object *) buffer)->host_id, 0, 0, 0, 0, 0,
                 NULL, 0, &rep, NULL, 0) != 0) {
        return;
    }
    pMemoryRequirements->size = rep.a;
    pMemoryRequirements->alignment = rep.b;
    pMemoryRequirements->memoryTypeBits = (uint32_t) rep.c;
}

VKAPI_ATTR void VKAPI_CALL vkGetBufferMemoryRequirements2(
        VkDevice device, const VkBufferMemoryRequirementsInfo2 *pInfo,
        VkMemoryRequirements2 *pMemoryRequirements) {
    if (pInfo && pMemoryRequirements) {
        vkGetBufferMemoryRequirements(device, pInfo->buffer, &pMemoryRequirements->memoryRequirements);
    }
}

VKAPI_ATTR VkResult VKAPI_CALL vkBindBufferMemory(VkDevice device, VkBuffer buffer,
                                                  VkDeviceMemory memory, VkDeviceSize memoryOffset) {
    agb_icd_device *d = agb_device(device);
    if (!d || !buffer || !memory) return VK_ERROR_INITIALIZATION_FAILED;
    return (VkResult) agb_call(&d->instance->client, AGB_OP_BIND_BUFFER,
                               ((agb_icd_object *) buffer)->host_id,
                               ((agb_icd_object *) memory)->host_id, memoryOffset, 0, 0, 0,
                               NULL, 0, NULL, NULL, 0);
}

/* -------------------------------------------------------------------- images */

VKAPI_ATTR VkResult VKAPI_CALL vkCreateImage(VkDevice device, const VkImageCreateInfo *pCreateInfo,
                                             const VkAllocationCallbacks *pAllocator,
                                             VkImage *pImage) {
    agb_icd_device *d = agb_device(device);
    agb_icd_image *image;
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pImage) return VK_ERROR_INITIALIZATION_FAILED;
    *pImage = VK_NULL_HANDLE;
    if (pCreateInfo->imageType != VK_IMAGE_TYPE_2D || pCreateInfo->mipLevels != 1 ||
        pCreateInfo->arrayLayers != 1 || pCreateInfo->samples != VK_SAMPLE_COUNT_1_BIT) {
        return VK_ERROR_FORMAT_NOT_SUPPORTED;
    }
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_IMAGE, pCreateInfo->extent.width,
                  pCreateInfo->extent.height, pCreateInfo->format, pCreateInfo->usage,
                  pCreateInfo->tiling, 0, NULL, 0, &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    image = (agb_icd_image *) malloc(sizeof(*image));
    if (!image) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(image, 0, sizeof(*image));
    image->base.kind = AGB_OBJ_IMAGE;
    image->base.host_id = rep.a;
    image->width = pCreateInfo->extent.width;
    image->height = pCreateInfo->extent.height;
    image->format = pCreateInfo->format;
    *pImage = (VkImage) image;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyImage(VkDevice device, VkImage image,
                                          const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !image) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_IMAGE,
             ((agb_icd_object *) image)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(image);
}

VKAPI_ATTR void VKAPI_CALL vkGetImageMemoryRequirements(
        VkDevice device, VkImage image, VkMemoryRequirements *pMemoryRequirements) {
    agb_icd_device *d = agb_device(device);
    agb_rep rep;
    if (!d || !image || !pMemoryRequirements) return;
    if (agb_call(&d->instance->client, AGB_OP_IMAGE_REQ,
                 ((agb_icd_object *) image)->host_id, 0, 0, 0, 0, 0,
                 NULL, 0, &rep, NULL, 0) != 0) {
        return;
    }
    pMemoryRequirements->size = rep.a;
    pMemoryRequirements->alignment = rep.b;
    pMemoryRequirements->memoryTypeBits = (uint32_t) rep.c;
}

VKAPI_ATTR void VKAPI_CALL vkGetImageMemoryRequirements2(
        VkDevice device, const VkImageMemoryRequirementsInfo2 *pInfo,
        VkMemoryRequirements2 *pMemoryRequirements) {
    if (pInfo && pMemoryRequirements) {
        vkGetImageMemoryRequirements(device, pInfo->image, &pMemoryRequirements->memoryRequirements);
    }
}

VKAPI_ATTR VkResult VKAPI_CALL vkBindImageMemory(VkDevice device, VkImage image,
                                                 VkDeviceMemory memory, VkDeviceSize memoryOffset) {
    agb_icd_device *d = agb_device(device);
    if (!d || !image || !memory) return VK_ERROR_INITIALIZATION_FAILED;
    return (VkResult) agb_call(&d->instance->client, AGB_OP_BIND_IMAGE,
                               ((agb_icd_object *) image)->host_id,
                               ((agb_icd_object *) memory)->host_id, memoryOffset, 0, 0, 0,
                               NULL, 0, NULL, NULL, 0);
}

/* ------------------------------------------------------------------- memory */

VKAPI_ATTR VkResult VKAPI_CALL vkAllocateMemory(VkDevice device,
                                                const VkMemoryAllocateInfo *pAllocateInfo,
                                                const VkAllocationCallbacks *pAllocator,
                                                VkDeviceMemory *pMemory) {
    agb_icd_device *d = agb_device(device);
    agb_icd_object *object;
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pAllocateInfo || !pMemory) return VK_ERROR_INITIALIZATION_FAILED;
    *pMemory = VK_NULL_HANDLE;
    rc = agb_call(&d->instance->client, AGB_OP_ALLOC_MEMORY, pAllocateInfo->allocationSize,
                  pAllocateInfo->memoryTypeIndex, 0, 0, 0, 0, NULL, 0, &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    object = (agb_icd_object *) malloc(sizeof(*object));
    if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(object, 0, sizeof(*object));
    object->kind = AGB_OBJ_MEMORY;
    object->host_id = rep.a;
    object->size = pAllocateInfo->allocationSize;
    *pMemory = (VkDeviceMemory) object;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkFreeMemory(VkDevice device, VkDeviceMemory memory,
                                        const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    agb_icd_object *object = (agb_icd_object *) memory;
    (void) pAllocator;
    if (!d || !object) return;
    if (object->map) free(object->map);
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_MEMORY, object->host_id,
             0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(object);
}

VKAPI_ATTR VkResult VKAPI_CALL vkMapMemory(VkDevice device, VkDeviceMemory memory,
                                           VkDeviceSize offset, VkDeviceSize size,
                                           VkMemoryMapFlags flags, void **ppData) {
    agb_icd_device *d = agb_device(device);
    agb_icd_object *object = (agb_icd_object *) memory;
    uint64_t length;
    int rc;
    (void) flags;
    if (!d || !object || !ppData) return VK_ERROR_INITIALIZATION_FAILED;
    length = size == VK_WHOLE_SIZE ? object->size - offset : size;
    if (offset >= object->size || length == 0 || offset + length > object->size) {
        return VK_ERROR_MEMORY_MAP_FAILED;
    }
    if (!object->map) {
        object->map = malloc((size_t) object->size);
        if (!object->map) return VK_ERROR_OUT_OF_HOST_MEMORY;
        memset(object->map, 0, (size_t) object->size);
    }
    /* The guest works on its own shadow copy, so pull the host contents first:
       that is how the application sees what the GPU wrote (readback buffers). */
    rc = agb_download(&d->instance->client, object->host_id, 0, object->map, object->size);
    if (rc != 0) return (VkResult) rc;
    object->mapped = 1;
    *ppData = (uint8_t *) object->map + offset;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkUnmapMemory(VkDevice device, VkDeviceMemory memory) {
    agb_icd_device *d = agb_device(device);
    agb_icd_object *object = (agb_icd_object *) memory;
    if (!d || !object || !object->mapped) return;
    if (object->map && object->size) {
        agb_upload(&d->instance->client, object->host_id, 0, object->map, object->size);
    }
    free(object->map);
    object->map = NULL;
    object->mapped = 0;
}

VKAPI_ATTR VkResult VKAPI_CALL vkFlushMappedMemoryRanges(
        VkDevice device, uint32_t memoryRangeCount, const VkMappedMemoryRange *pMemoryRanges) {
    agb_icd_device *d = agb_device(device);
    if (!d) return VK_ERROR_DEVICE_LOST;
    for (uint32_t r = 0; r < memoryRangeCount; ++r) {
        agb_icd_object *object = (agb_icd_object *) pMemoryRanges[r].memory;
        uint64_t offset = pMemoryRanges[r].offset;
        uint64_t size = pMemoryRanges[r].size;
        if (!object || !object->map) continue;
        if (size == VK_WHOLE_SIZE) size = object->size - offset;
        if (agb_upload(&d->instance->client, object->host_id, offset,
                       (uint8_t *) object->map + offset, size) != 0) {
            return VK_ERROR_DEVICE_LOST;
        }
    }
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkInvalidateMappedMemoryRanges(
        VkDevice device, uint32_t memoryRangeCount, const VkMappedMemoryRange *pMemoryRanges) {
    agb_icd_device *d = agb_device(device);
    if (!d) return VK_ERROR_DEVICE_LOST;
    for (uint32_t r = 0; r < memoryRangeCount; ++r) {
        agb_icd_object *object = (agb_icd_object *) pMemoryRanges[r].memory;
        uint64_t offset = pMemoryRanges[r].offset;
        uint64_t size = pMemoryRanges[r].size;
        if (!object || !object->map) continue;
        if (size == VK_WHOLE_SIZE) size = object->size - offset;
        if (agb_download(&d->instance->client, object->host_id, offset,
                         (uint8_t *) object->map + offset, size) != 0) {
            return VK_ERROR_DEVICE_LOST;
        }
    }
    return VK_SUCCESS;
}

/* ------------------------------------------------------------ shaders/passes */

VKAPI_ATTR VkResult VKAPI_CALL vkCreateShaderModule(
        VkDevice device, const VkShaderModuleCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkShaderModule *pShaderModule) {
    agb_icd_device *d = agb_device(device);
    agb_icd_object *object;
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pShaderModule || !pCreateInfo->pCode) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    *pShaderModule = VK_NULL_HANDLE;
    if (pCreateInfo->codeSize == 0 || (pCreateInfo->codeSize & 3) ||
        pCreateInfo->codeSize > AGB_ICD_SHADER_LIMIT) {
        return VK_ERROR_INVALID_SHADER_NV;
    }
    memcpy((uint8_t *) d->instance->client.shm + AGB_ICD_SHADER_OFFSET,
           pCreateInfo->pCode, pCreateInfo->codeSize);
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_SHADER, AGB_ICD_SHADER_OFFSET,
                  pCreateInfo->codeSize, 0, 0, 0, 0, NULL, 0, &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    object = (agb_icd_object *) malloc(sizeof(*object));
    if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(object, 0, sizeof(*object));
    object->kind = AGB_OBJ_SHADER;
    object->host_id = rep.a;
    *pShaderModule = (VkShaderModule) object;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyShaderModule(VkDevice device, VkShaderModule shaderModule,
                                                 const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !shaderModule) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_SHADER,
             ((agb_icd_object *) shaderModule)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(shaderModule);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateRenderPass(
        VkDevice device, const VkRenderPassCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkRenderPass *pRenderPass) {
    agb_icd_device *d = agb_device(device);
    agb_icd_object *object;
    agb_render_pass_blob blob;
    const VkSubpassDescription *subpass;
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pRenderPass) return VK_ERROR_INITIALIZATION_FAILED;
    *pRenderPass = VK_NULL_HANDLE;
    if (pCreateInfo->attachmentCount < 1 ||
        pCreateInfo->attachmentCount > AGB_MAX_ATTACHMENTS ||
        pCreateInfo->subpassCount != 1 || !pCreateInfo->pAttachments ||
        !pCreateInfo->pSubpasses ||
        pCreateInfo->dependencyCount > AGB_MAX_ATTACHMENTS ||
        (pCreateInfo->dependencyCount && !pCreateInfo->pDependencies)) {
        return VK_ERROR_FORMAT_NOT_SUPPORTED;
    }
    memset(&blob, 0, sizeof(blob));
    blob.attachment_count = pCreateInfo->attachmentCount;
    for (uint32_t i = 0; i < pCreateInfo->attachmentCount; ++i) {
        const VkAttachmentDescription *src = &pCreateInfo->pAttachments[i];
        if (src->samples != VK_SAMPLE_COUNT_1_BIT) return VK_ERROR_FORMAT_NOT_SUPPORTED;
        blob.attachments[i].format = (uint32_t) src->format;
        blob.attachments[i].samples = (uint32_t) src->samples;
        blob.attachments[i].load_op = (uint32_t) src->loadOp;
        blob.attachments[i].store_op = (uint32_t) src->storeOp;
        blob.attachments[i].stencil_load_op = (uint32_t) src->stencilLoadOp;
        blob.attachments[i].stencil_store_op = (uint32_t) src->stencilStoreOp;
        blob.attachments[i].initial_layout = (uint32_t) src->initialLayout;
        blob.attachments[i].final_layout = (uint32_t) src->finalLayout;
    }
    subpass = &pCreateInfo->pSubpasses[0];
    if (subpass->colorAttachmentCount > AGB_MAX_ATTACHMENTS ||
        (subpass->colorAttachmentCount && !subpass->pColorAttachments)) {
        return VK_ERROR_FORMAT_NOT_SUPPORTED;
    }
    blob.color_count = subpass->colorAttachmentCount;
    for (uint32_t i = 0; i < subpass->colorAttachmentCount; ++i) {
        blob.color_refs[i] = (int32_t) subpass->pColorAttachments[i].attachment;
    }
    blob.depth_ref = -1;
    if (subpass->pDepthStencilAttachment &&
        subpass->pDepthStencilAttachment->attachment != VK_ATTACHMENT_UNUSED) {
        blob.depth_ref = (int32_t) subpass->pDepthStencilAttachment->attachment;
    }
    blob.dependency_count = pCreateInfo->dependencyCount;
    for (uint32_t i = 0; i < pCreateInfo->dependencyCount; ++i) {
        const VkSubpassDependency *dep = &pCreateInfo->pDependencies[i];
        blob.dependencies[i].src_subpass = dep->srcSubpass;
        blob.dependencies[i].dst_subpass = dep->dstSubpass;
        blob.dependencies[i].src_stage_mask = dep->srcStageMask;
        blob.dependencies[i].dst_stage_mask = dep->dstStageMask;
        blob.dependencies[i].src_access_mask = dep->srcAccessMask;
        blob.dependencies[i].dst_access_mask = dep->dstAccessMask;
        blob.dependencies[i].dependency_flags = dep->dependencyFlags;
    }
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_RENDER_PASS, 0, 0, 0, 0, 0, 0,
                  &blob, sizeof(blob), &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    object = (agb_icd_object *) malloc(sizeof(*object));
    if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(object, 0, sizeof(*object));
    object->kind = AGB_OBJ_RENDER_PASS;
    object->host_id = rep.a;
    *pRenderPass = (VkRenderPass) object;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyRenderPass(VkDevice device, VkRenderPass renderPass,
                                               const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !renderPass) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_RENDER_PASS,
             ((agb_icd_object *) renderPass)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(renderPass);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateImageView(
        VkDevice device, const VkImageViewCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkImageView *pView) {
    agb_icd_device *d = agb_device(device);
    agb_icd_object *object;
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pView) return VK_ERROR_INITIALIZATION_FAILED;
    *pView = VK_NULL_HANDLE;
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_VIEW,
                  ((agb_icd_object *) pCreateInfo->image)->host_id, pCreateInfo->format,
                  pCreateInfo->subresourceRange.aspectMask, 0, 0, 0, NULL, 0, &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    object = (agb_icd_object *) malloc(sizeof(*object));
    if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(object, 0, sizeof(*object));
    object->kind = AGB_OBJ_VIEW;
    object->host_id = rep.a;
    *pView = (VkImageView) object;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyImageView(VkDevice device, VkImageView imageView,
                                              const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !imageView) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_VIEW,
             ((agb_icd_object *) imageView)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(imageView);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateFramebuffer(
        VkDevice device, const VkFramebufferCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkFramebuffer *pFramebuffer) {
    agb_icd_device *d = agb_device(device);
    agb_icd_framebuffer *framebuffer;
    uint64_t attachments[AGB_MAX_ATTACHMENTS];
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pFramebuffer) return VK_ERROR_INITIALIZATION_FAILED;
    *pFramebuffer = VK_NULL_HANDLE;
    if (pCreateInfo->attachmentCount < 1 ||
        pCreateInfo->attachmentCount > AGB_MAX_ATTACHMENTS ||
        !pCreateInfo->pAttachments) {
        return VK_ERROR_FORMAT_NOT_SUPPORTED;
    }
    for (uint32_t i = 0; i < pCreateInfo->attachmentCount; ++i) {
        attachments[i] = ((agb_icd_object *) pCreateInfo->pAttachments[i])->host_id;
    }
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_FRAMEBUFFER,
                  ((agb_icd_object *) pCreateInfo->renderPass)->host_id,
                  pCreateInfo->attachmentCount,
                  pCreateInfo->width, pCreateInfo->height, 0, 0,
                  attachments, pCreateInfo->attachmentCount * sizeof(uint64_t),
                  &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    framebuffer = (agb_icd_framebuffer *) malloc(sizeof(*framebuffer));
    if (!framebuffer) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(framebuffer, 0, sizeof(*framebuffer));
    framebuffer->base.kind = AGB_OBJ_FRAMEBUFFER;
    framebuffer->base.host_id = rep.a;
    framebuffer->width = pCreateInfo->width;
    framebuffer->height = pCreateInfo->height;
    *pFramebuffer = (VkFramebuffer) framebuffer;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyFramebuffer(VkDevice device, VkFramebuffer framebuffer,
                                                const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !framebuffer) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_FRAMEBUFFER,
             ((agb_icd_object *) framebuffer)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(framebuffer);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreatePipelineLayout(
        VkDevice device, const VkPipelineLayoutCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkPipelineLayout *pPipelineLayout) {
    agb_icd_device *d = agb_device(device);
    agb_icd_pipeline_layout *layout;
    agb_pipeline_layout_blob blob;
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pPipelineLayout) return VK_ERROR_INITIALIZATION_FAILED;
    *pPipelineLayout = VK_NULL_HANDLE;
    if (pCreateInfo->setLayoutCount > AGB_MAX_DESCRIPTOR_BINDINGS ||
        pCreateInfo->pushConstantRangeCount > AGB_MAX_PUSH_RANGES ||
        (pCreateInfo->setLayoutCount && !pCreateInfo->pSetLayouts) ||
        (pCreateInfo->pushConstantRangeCount && !pCreateInfo->pPushConstantRanges)) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    memset(&blob, 0, sizeof(blob));
    blob.set_layout_count = pCreateInfo->setLayoutCount;
    for (uint32_t i = 0; i < pCreateInfo->setLayoutCount; ++i) {
        blob.set_layouts[i] = ((agb_icd_object *) pCreateInfo->pSetLayouts[i])->host_id;
    }
    blob.push_range_count = pCreateInfo->pushConstantRangeCount;
    for (uint32_t i = 0; i < pCreateInfo->pushConstantRangeCount; ++i) {
        blob.push_ranges[i].stage_flags = pCreateInfo->pPushConstantRanges[i].stageFlags;
        blob.push_ranges[i].offset = pCreateInfo->pPushConstantRanges[i].offset;
        blob.push_ranges[i].size = pCreateInfo->pPushConstantRanges[i].size;
    }
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_PIPELINE_LAYOUT, 0, 0, 0, 0, 0, 0,
                  &blob, sizeof(blob), &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    layout = (agb_icd_pipeline_layout *) malloc(sizeof(*layout));
    if (!layout) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(layout, 0, sizeof(*layout));
    layout->magic = AGB_ICD_MAGIC;
    layout->host_id = rep.a;
    *pPipelineLayout = (VkPipelineLayout) layout;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyPipelineLayout(VkDevice device, VkPipelineLayout pipelineLayout,
                                                   const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    agb_icd_pipeline_layout *layout = (agb_icd_pipeline_layout *) pipelineLayout;
    (void) pAllocator;
    if (!d || !layout) return;
    if (layout->magic == AGB_ICD_MAGIC) {
        agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_PIPELINE_LAYOUT,
                 layout->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    }
    free(layout);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateGraphicsPipelines(
        VkDevice device, VkPipelineCache pipelineCache, uint32_t createInfoCount,
        const VkGraphicsPipelineCreateInfo *pCreateInfos,
        const VkAllocationCallbacks *pAllocator, VkPipeline *pPipelines) {
    agb_icd_device *d = agb_device(device);
    const VkGraphicsPipelineCreateInfo *info;
    agb_pipeline_blob blob;
    agb_rep rep;
    int rc;
    (void) pipelineCache;
    (void) pAllocator;
    if (!d || !pCreateInfos || !pPipelines) return VK_ERROR_INITIALIZATION_FAILED;
    if (createInfoCount != 1) return VK_ERROR_INITIALIZATION_FAILED;
    info = &pCreateInfos[0];

    memset(&blob, 0, sizeof(blob));
    for (uint32_t s = 0; s < info->stageCount; ++s) {
        const VkPipelineShaderStageCreateInfo *stage = &info->pStages[s];
        uint64_t host = ((agb_icd_object *) stage->module)->host_id;
        if (stage->stage == VK_SHADER_STAGE_VERTEX_BIT) {
            blob.vs = host;
        } else if (stage->stage == VK_SHADER_STAGE_FRAGMENT_BIT) {
            blob.fs = host;
        } else {
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
    }
    if (!blob.vs || !blob.fs) return VK_ERROR_INITIALIZATION_FAILED;
    if (info->layout) {
        blob.layout = ((agb_icd_pipeline_layout *) info->layout)->host_id;
    }
    blob.render_pass = ((agb_icd_object *) info->renderPass)->host_id;
    blob.subpass = info->subpass;

    if (info->pInputAssemblyState) {
        blob.topology = (uint32_t) info->pInputAssemblyState->topology;
        blob.primitive_restart = info->pInputAssemblyState->primitiveRestartEnable;
    } else {
        blob.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
    }

    if (info->pRasterizationState) {
        const VkPipelineRasterizationStateCreateInfo *r = info->pRasterizationState;
        blob.cull_mode = r->cullMode;
        blob.front_face = (uint32_t) r->frontFace;
        blob.polygon_mode = (uint32_t) r->polygonMode;
        blob.depth_clamp_enable = r->depthClampEnable;
        blob.rasterizer_discard = r->rasterizerDiscardEnable;
        blob.depth_bias_enable = r->depthBiasEnable;
        memcpy(&blob.depth_bias_constant_bits, &r->depthBiasConstantFactor, 4);
        memcpy(&blob.depth_bias_slope_bits, &r->depthBiasSlopeFactor, 4);
        memcpy(&blob.depth_bias_clamp_bits, &r->depthBiasClamp, 4);
        memcpy(&blob.line_width_bits, &r->lineWidth, 4);
    } else {
        blob.front_face = VK_FRONT_FACE_COUNTER_CLOCKWISE;
        blob.polygon_mode = VK_POLYGON_MODE_FILL;
        memcpy(&blob.line_width_bits, &(const float){1.0f}, 4);
    }

    if (info->pMultisampleState) {
        const VkPipelineMultisampleStateCreateInfo *m = info->pMultisampleState;
        blob.rasterization_samples = (uint32_t) m->rasterizationSamples;
        blob.sample_shading_enable = m->sampleShadingEnable;
        memcpy(&blob.min_sample_shading_bits, &m->minSampleShading, 4);
        blob.alpha_to_coverage_enable = m->alphaToCoverageEnable;
        blob.alpha_to_one_enable = m->alphaToOneEnable;
    } else {
        blob.rasterization_samples = VK_SAMPLE_COUNT_1_BIT;
    }

    if (info->pDepthStencilState) {
        const VkPipelineDepthStencilStateCreateInfo *ds = info->pDepthStencilState;
        blob.depth_test_enable = ds->depthTestEnable;
        blob.depth_write_enable = ds->depthWriteEnable;
        blob.depth_compare_op = (uint32_t) ds->depthCompareOp;
        blob.depth_bounds_test_enable = ds->depthBoundsTestEnable;
        blob.stencil_test_enable = ds->stencilTestEnable;
        memcpy(&blob.depth_bounds_min_bits, &ds->minDepthBounds, 4);
        memcpy(&blob.depth_bounds_max_bits, &ds->maxDepthBounds, 4);
        blob.stencil_front.fail_op = (uint32_t) ds->front.failOp;
        blob.stencil_front.pass_op = (uint32_t) ds->front.passOp;
        blob.stencil_front.depth_fail_op = (uint32_t) ds->front.depthFailOp;
        blob.stencil_front.compare_op = (uint32_t) ds->front.compareOp;
        blob.stencil_front.compare_mask = ds->front.compareMask;
        blob.stencil_front.write_mask = ds->front.writeMask;
        blob.stencil_front.reference = ds->front.reference;
        blob.stencil_back.fail_op = (uint32_t) ds->back.failOp;
        blob.stencil_back.pass_op = (uint32_t) ds->back.passOp;
        blob.stencil_back.depth_fail_op = (uint32_t) ds->back.depthFailOp;
        blob.stencil_back.compare_op = (uint32_t) ds->back.compareOp;
        blob.stencil_back.compare_mask = ds->back.compareMask;
        blob.stencil_back.write_mask = ds->back.writeMask;
        blob.stencil_back.reference = ds->back.reference;
    } else {
        blob.depth_compare_op = VK_COMPARE_OP_ALWAYS;
        memcpy(&blob.depth_bounds_min_bits, &(const float){0.0f}, 4);
        memcpy(&blob.depth_bounds_max_bits, &(const float){1.0f}, 4);
    }

    if (info->pColorBlendState) {
        const VkPipelineColorBlendStateCreateInfo *cb = info->pColorBlendState;
        if (cb->attachmentCount > AGB_MAX_ATTACHMENTS) return VK_ERROR_FEATURE_NOT_PRESENT;
        blob.color_attachment_count = cb->attachmentCount;
        blob.logic_op_enable = cb->logicOpEnable;
        blob.logic_op = (uint32_t) cb->logicOp;
        for (int c = 0; c < 4; ++c) memcpy(&blob.blend_constant_bits[c], &cb->blendConstants[c], 4);
        for (uint32_t i = 0; i < cb->attachmentCount; ++i) {
            const VkPipelineColorBlendAttachmentState *a = &cb->pAttachments[i];
            blob.blends[i].blend_enable = a->blendEnable;
            blob.blends[i].src_color = (uint32_t) a->srcColorBlendFactor;
            blob.blends[i].dst_color = (uint32_t) a->dstColorBlendFactor;
            blob.blends[i].color_op = (uint32_t) a->colorBlendOp;
            blob.blends[i].src_alpha = (uint32_t) a->srcAlphaBlendFactor;
            blob.blends[i].dst_alpha = (uint32_t) a->dstAlphaBlendFactor;
            blob.blends[i].alpha_op = (uint32_t) a->alphaBlendOp;
            blob.blends[i].write_mask = a->colorWriteMask;
        }
    }

    blob.viewport_count = info->pViewportState ? info->pViewportState->viewportCount : 1;
    blob.scissor_count = info->pViewportState ? info->pViewportState->scissorCount : 1;
    if (blob.viewport_count < 1) blob.viewport_count = 1;
    if (blob.scissor_count < 1) blob.scissor_count = 1;
    if (blob.viewport_count > 8 || blob.scissor_count > 8) {
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }
    if (info->pDynamicState && info->pDynamicState->pDynamicStates) {
        uint32_t count = info->pDynamicState->dynamicStateCount;
        if (count > AGB_MAX_DYNAMIC_STATES) return VK_ERROR_FEATURE_NOT_PRESENT;
        blob.dynamic_state_count = count;
        for (uint32_t i = 0; i < count; ++i) {
            blob.dynamic_states[i] = (uint32_t) info->pDynamicState->pDynamicStates[i];
        }
    }

    if (info->pVertexInputState) {
        const VkPipelineVertexInputStateCreateInfo *vi = info->pVertexInputState;
        if (vi->vertexBindingDescriptionCount > AGB_MAX_VERTEX_BINDINGS ||
            vi->vertexAttributeDescriptionCount > AGB_MAX_VERTEX_ATTRIBS ||
            (vi->vertexBindingDescriptionCount && !vi->pVertexBindingDescriptions) ||
            (vi->vertexAttributeDescriptionCount && !vi->pVertexAttributeDescriptions)) {
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
        blob.vertex_binding_count = vi->vertexBindingDescriptionCount;
        for (uint32_t i = 0; i < vi->vertexBindingDescriptionCount; ++i) {
            const VkVertexInputBindingDescription *src = &vi->pVertexBindingDescriptions[i];
            blob.vertex_bindings[i].binding = src->binding;
            blob.vertex_bindings[i].stride = src->stride;
            blob.vertex_bindings[i].input_rate = (uint32_t) src->inputRate;
        }
        blob.vertex_attribute_count = vi->vertexAttributeDescriptionCount;
        for (uint32_t i = 0; i < vi->vertexAttributeDescriptionCount; ++i) {
            const VkVertexInputAttributeDescription *src = &vi->pVertexAttributeDescriptions[i];
            blob.vertex_attributes[i].location = src->location;
            blob.vertex_attributes[i].format = (uint32_t) src->format;
            blob.vertex_attributes[i].offset = src->offset;
            blob.vertex_attributes[i].reserved = src->binding;
        }
    }

    rc = agb_call(&d->instance->client, AGB_OP_CREATE_PIPELINE, 0, 0, 0, 0, 0, 0,
                  &blob, sizeof(blob), &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    {
        agb_icd_object *object = (agb_icd_object *) malloc(sizeof(*object));
        if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
        memset(object, 0, sizeof(*object));
        object->kind = AGB_OBJ_PIPELINE;
        object->host_id = rep.a;
        pPipelines[0] = (VkPipeline) object;
    }
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyPipeline(VkDevice device, VkPipeline pipeline,
                                             const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !pipeline) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_PIPELINE,
             ((agb_icd_object *) pipeline)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(pipeline);
}

/* --------------------------------------------------------- command recording */

VKAPI_ATTR VkResult VKAPI_CALL vkCreateCommandPool(
        VkDevice device, const VkCommandPoolCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkCommandPool *pCommandPool) {
    agb_icd_device *d = agb_device(device);
    agb_icd_object *object;
    agb_rep rep;
    int rc;
    (void) pCreateInfo;
    (void) pAllocator;
    if (!d || !pCommandPool) return VK_ERROR_INITIALIZATION_FAILED;
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_CMDPOOL, 0, 0, 0, 0, 0, 0,
                  NULL, 0, &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    object = (agb_icd_object *) malloc(sizeof(*object));
    if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(object, 0, sizeof(*object));
    object->kind = AGB_OBJ_CMDPOOL;
    object->host_id = rep.a;
    *pCommandPool = (VkCommandPool) object;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyCommandPool(VkDevice device, VkCommandPool commandPool,
                                                const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !commandPool) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_CMDPOOL,
             ((agb_icd_object *) commandPool)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(commandPool);
}

VKAPI_ATTR VkResult VKAPI_CALL vkAllocateCommandBuffers(
        VkDevice device, const VkCommandBufferAllocateInfo *pAllocateInfo,
        VkCommandBuffer *pCommandBuffers) {
    agb_icd_device *d = agb_device(device);
    agb_rep rep;
    int rc;
    if (!d || !pAllocateInfo || !pCommandBuffers || pAllocateInfo->commandBufferCount != 1) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    rc = agb_call(&d->instance->client, AGB_OP_ALLOC_CMD,
                  ((agb_icd_object *) pAllocateInfo->commandPool)->host_id, 0, 0, 0, 0, 0,
                  NULL, 0, &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    {
        agb_icd_object *object = (agb_icd_object *) malloc(sizeof(*object));
        if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
        memset(object, 0, sizeof(*object));
        object->kind = AGB_OBJ_CMD;
        object->host_id = rep.a;
        pCommandBuffers[0] = (VkCommandBuffer) object;
    }
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkFreeCommandBuffers(VkDevice device, VkCommandPool commandPool,
                                                uint32_t commandBufferCount,
                                                const VkCommandBuffer *pCommandBuffers) {
    (void) device;
    (void) commandPool;
    for (uint32_t c = 0; c < commandBufferCount; ++c) free(pCommandBuffers[c]);
}

VKAPI_ATTR VkResult VKAPI_CALL vkBeginCommandBuffer(
        VkCommandBuffer commandBuffer, const VkCommandBufferBeginInfo *pBeginInfo) {
    agb_icd_object *object = (agb_icd_object *) commandBuffer;
    agb_icd_device *d = g_instance ? NULL : NULL;
    (void) pBeginInfo;
    (void) d;
    if (!object || !g_instance) return VK_ERROR_INITIALIZATION_FAILED;
    return (VkResult) agb_call(&g_instance->client, AGB_OP_CMD_BEGIN, object->host_id,
                               0, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR VkResult VKAPI_CALL vkEndCommandBuffer(VkCommandBuffer commandBuffer) {
    agb_icd_object *object = (agb_icd_object *) commandBuffer;
    if (!object || !g_instance) return VK_ERROR_INITIALIZATION_FAILED;
    return (VkResult) agb_call(&g_instance->client, AGB_OP_CMD_END, object->host_id,
                               0, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdBeginRenderPass(VkCommandBuffer commandBuffer,
                                                const VkRenderPassBeginInfo *pRenderPassBegin,
                                                VkSubpassContents contents) {
    agb_icd_framebuffer *framebuffer;
    agb_begin_rp begin;
    (void) contents;
    if (!pRenderPassBegin || !g_instance) return;
    framebuffer = (agb_icd_framebuffer *) pRenderPassBegin->framebuffer;
    memset(&begin, 0, sizeof(begin));
    if (pRenderPassBegin->clearValueCount && pRenderPassBegin->pClearValues) {
        for (int c = 0; c < 4; ++c) begin.clear[c] = pRenderPassBegin->pClearValues[0].color.float32[c];
    }
    begin.width = pRenderPassBegin->renderArea.extent.width;
    begin.height = pRenderPassBegin->renderArea.extent.height;
    if (!begin.width && framebuffer) begin.width = framebuffer->width;
    if (!begin.height && framebuffer) begin.height = framebuffer->height;
    agb_call(&g_instance->client, AGB_OP_CMD_BEGIN_RP,
             ((agb_icd_object *) commandBuffer)->host_id,
             ((agb_icd_object *) pRenderPassBegin->renderPass)->host_id,
             ((agb_icd_object *) pRenderPassBegin->framebuffer)->host_id,
             0, 0, 0, &begin, sizeof(begin), NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdEndRenderPass(VkCommandBuffer commandBuffer) {
    if (!g_instance) return;
    agb_call(&g_instance->client, AGB_OP_CMD_END_RP,
             ((agb_icd_object *) commandBuffer)->host_id, 0, 0, 0, 0, 0,
             NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdBindPipeline(VkCommandBuffer commandBuffer,
                                             VkPipelineBindPoint pipelineBindPoint,
                                             VkPipeline pipeline) {
    if (!g_instance || pipelineBindPoint != VK_PIPELINE_BIND_POINT_GRAPHICS) return;
    agb_call(&g_instance->client, AGB_OP_CMD_BIND_PIPELINE,
             ((agb_icd_object *) commandBuffer)->host_id,
             ((agb_icd_object *) pipeline)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdBindVertexBuffers(VkCommandBuffer commandBuffer,
                                                  uint32_t firstBinding, uint32_t bindingCount,
                                                  const VkBuffer *pBuffers,
                                                  const VkDeviceSize *pOffsets) {
    if (!g_instance || firstBinding != 0) return;
    for (uint32_t b = 0; b < bindingCount; ++b) {
        agb_call(&g_instance->client, AGB_OP_CMD_BIND_VB,
                 ((agb_icd_object *) commandBuffer)->host_id,
                 ((agb_icd_object *) pBuffers[b])->host_id, pOffsets[b],
                 0, 0, 0, NULL, 0, NULL, NULL, 0);
    }
}

VKAPI_ATTR void VKAPI_CALL vkCmdDraw(VkCommandBuffer commandBuffer, uint32_t vertexCount,
                                     uint32_t instanceCount, uint32_t firstVertex,
                                     uint32_t firstInstance) {
    (void) instanceCount;
    (void) firstInstance;
    if (!g_instance) return;
    agb_call(&g_instance->client, AGB_OP_CMD_DRAW,
             ((agb_icd_object *) commandBuffer)->host_id, vertexCount, firstVertex,
             0, 0, 0, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdCopyImageToBuffer(
        VkCommandBuffer commandBuffer, VkImage srcImage, VkImageLayout srcImageLayout,
        VkBuffer dstBuffer, uint32_t regionCount, const VkBufferImageCopy *pRegions) {
    agb_icd_image *image = (agb_icd_image *) srcImage;
    (void) srcImageLayout;
    if (!g_instance || !image || regionCount != 1 || !pRegions) return;
    if (pRegions[0].bufferOffset != 0) return;
    agb_call(&g_instance->client, AGB_OP_CMD_COPY_IMAGE_TO_BUFFER,
             ((agb_icd_object *) commandBuffer)->host_id, image->base.host_id,
             ((agb_icd_object *) dstBuffer)->host_id, image->width, image->height,
             0, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdPipelineBarrier(
        VkCommandBuffer commandBuffer, VkPipelineStageFlags srcStageMask,
        VkPipelineStageFlags dstStageMask, VkDependencyFlags dependencyFlags,
        uint32_t memoryBarrierCount, const VkMemoryBarrier *pMemoryBarriers,
        uint32_t bufferMemoryBarrierCount, const VkBufferMemoryBarrier *pBufferMemoryBarriers,
        uint32_t imageMemoryBarrierCount, const VkImageMemoryBarrier *pImageMemoryBarriers) {
    /* Each image barrier is forwarded with its real layouts and access masks.
       Buffer barriers become one conservative device-wide memory barrier. */
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD) return;
    if ((memoryBarrierCount || bufferMemoryBarrierCount) &&
        (srcStageMask || dstStageMask)) {
        VkAccessFlags srcAccess = 0;
        VkAccessFlags dstAccess = 0;
        for (uint32_t i = 0; i < memoryBarrierCount && pMemoryBarriers; ++i) {
            srcAccess |= pMemoryBarriers[i].srcAccessMask;
            dstAccess |= pMemoryBarriers[i].dstAccessMask;
        }
        for (uint32_t i = 0; i < bufferMemoryBarrierCount && pBufferMemoryBarriers; ++i) {
            srcAccess |= pBufferMemoryBarriers[i].srcAccessMask;
            dstAccess |= pBufferMemoryBarriers[i].dstAccessMask;
        }
        agb_call(&g_instance->client, AGB_OP_CMD_MEMORY_BARRIER, cmd->host_id,
                 srcStageMask, dstStageMask, srcAccess, dstAccess, dependencyFlags,
                 NULL, 0, NULL, NULL, 0);
    }
    if (!imageMemoryBarrierCount || !pImageMemoryBarriers) return;
    for (uint32_t i = 0; i < imageMemoryBarrierCount; ++i) {
        const VkImageMemoryBarrier *b = &pImageMemoryBarriers[i];
        agb_image_barrier_blob blob;
        memset(&blob, 0, sizeof(blob));
        blob.old_layout = (uint32_t) b->oldLayout;
        blob.new_layout = (uint32_t) b->newLayout;
        blob.aspect_mask = b->subresourceRange.aspectMask;
        blob.base_mip = b->subresourceRange.baseMipLevel;
        blob.mip_count = b->subresourceRange.levelCount;
        blob.base_layer = b->subresourceRange.baseArrayLayer;
        blob.layer_count = b->subresourceRange.layerCount;
        blob.src_stage_mask = srcStageMask;
        blob.dst_stage_mask = dstStageMask;
        blob.src_access_mask = b->srcAccessMask;
        blob.dst_access_mask = b->dstAccessMask;
        blob.dependency_flags = dependencyFlags;
        agb_call(&g_instance->client, AGB_OP_CMD_IMAGE_BARRIER, cmd->host_id,
                 ((agb_icd_object *) b->image)->host_id, 0, 0, 0, 0,
                 &blob, sizeof(blob), NULL, NULL, 0);
    }
}

/* ------------------------------------------------- descriptors and samplers */

VKAPI_ATTR VkResult VKAPI_CALL vkCreateSampler(
        VkDevice device, const VkSamplerCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkSampler *pSampler) {
    agb_icd_device *d = agb_device(device);
    agb_sampler_blob blob;
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pSampler) return VK_ERROR_INITIALIZATION_FAILED;
    *pSampler = VK_NULL_HANDLE;
    memset(&blob, 0, sizeof(blob));
    blob.mag_filter = (uint32_t) pCreateInfo->magFilter;
    blob.min_filter = (uint32_t) pCreateInfo->minFilter;
    blob.mipmap_mode = (uint32_t) pCreateInfo->mipmapMode;
    blob.address_u = (uint32_t) pCreateInfo->addressModeU;
    blob.address_v = (uint32_t) pCreateInfo->addressModeV;
    blob.address_w = (uint32_t) pCreateInfo->addressModeW;
    blob.anisotropy_enable = pCreateInfo->anisotropyEnable;
    memcpy(&blob.max_anisotropy_bits, &pCreateInfo->maxAnisotropy, 4);
    blob.compare_enable = pCreateInfo->compareEnable;
    blob.compare_op = (uint32_t) pCreateInfo->compareOp;
    memcpy(&blob.min_lod_bits, &pCreateInfo->minLod, 4);
    memcpy(&blob.max_lod_bits, &pCreateInfo->maxLod, 4);
    memcpy(&blob.mip_lod_bias_bits, &pCreateInfo->mipLodBias, 4);
    blob.border_color = (uint32_t) pCreateInfo->borderColor;
    blob.unnormalized_coordinates = pCreateInfo->unnormalizedCoordinates;
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_SAMPLER, 0, 0, 0, 0, 0, 0,
                  &blob, sizeof(blob), &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    {
        agb_icd_object *object = (agb_icd_object *) malloc(sizeof(*object));
        if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
        memset(object, 0, sizeof(*object));
        object->kind = AGB_OBJ_SAMPLER;
        object->host_id = rep.a;
        *pSampler = (VkSampler) object;
    }
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroySampler(VkDevice device, VkSampler sampler,
                                            const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !sampler) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_SAMPLER,
             ((agb_icd_object *) sampler)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(sampler);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateDescriptorSetLayout(
        VkDevice device, const VkDescriptorSetLayoutCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkDescriptorSetLayout *pSetLayout) {
    agb_icd_device *d = agb_device(device);
    agb_binding_blob bindings[AGB_MAX_DESCRIPTOR_BINDINGS];
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pSetLayout) return VK_ERROR_INITIALIZATION_FAILED;
    *pSetLayout = VK_NULL_HANDLE;
    if (pCreateInfo->bindingCount > AGB_MAX_DESCRIPTOR_BINDINGS ||
        (pCreateInfo->bindingCount && !pCreateInfo->pBindings)) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    memset(bindings, 0, sizeof(bindings));
    for (uint32_t i = 0; i < pCreateInfo->bindingCount; ++i) {
        bindings[i].binding = pCreateInfo->pBindings[i].binding;
        bindings[i].descriptor_type = (uint32_t) pCreateInfo->pBindings[i].descriptorType;
        bindings[i].descriptor_count = pCreateInfo->pBindings[i].descriptorCount;
        bindings[i].stage_flags = pCreateInfo->pBindings[i].stageFlags;
        /* Immutable samplers are not forwarded: DXVK 1.10 does not use them. */
        if (pCreateInfo->pBindings[i].pImmutableSamplers) return VK_ERROR_FEATURE_NOT_PRESENT;
    }
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_DSL, 0, 0, 0, 0, 0, 0,
                  bindings, pCreateInfo->bindingCount * (uint32_t) sizeof(agb_binding_blob),
                  &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    {
        agb_icd_object *object = (agb_icd_object *) malloc(sizeof(*object));
        if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
        memset(object, 0, sizeof(*object));
        object->kind = AGB_OBJ_DSL;
        object->host_id = rep.a;
        *pSetLayout = (VkDescriptorSetLayout) object;
    }
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyDescriptorSetLayout(
        VkDevice device, VkDescriptorSetLayout descriptorSetLayout,
        const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !descriptorSetLayout) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_DSL,
             ((agb_icd_object *) descriptorSetLayout)->host_id, 0, 0, 0, 0,
             NULL, 0, NULL, NULL, 0);
    free(descriptorSetLayout);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateDescriptorPool(
        VkDevice device, const VkDescriptorPoolCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkDescriptorPool *pDescriptorPool) {
    agb_icd_device *d = agb_device(device);
    agb_pool_size_blob sizes[AGB_MAX_POOL_SIZES];
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pDescriptorPool) return VK_ERROR_INITIALIZATION_FAILED;
    *pDescriptorPool = VK_NULL_HANDLE;
    if (pCreateInfo->poolSizeCount > AGB_MAX_POOL_SIZES ||
        (pCreateInfo->poolSizeCount && !pCreateInfo->pPoolSizes)) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    memset(sizes, 0, sizeof(sizes));
    for (uint32_t i = 0; i < pCreateInfo->poolSizeCount; ++i) {
        sizes[i].descriptor_type = (uint32_t) pCreateInfo->pPoolSizes[i].type;
        sizes[i].descriptor_count = pCreateInfo->pPoolSizes[i].descriptorCount;
    }
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_DS_POOL, pCreateInfo->maxSets,
                  0, 0, 0, 0, 0, sizes,
                  pCreateInfo->poolSizeCount * (uint32_t) sizeof(agb_pool_size_blob),
                  &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    {
        agb_icd_object *object = (agb_icd_object *) malloc(sizeof(*object));
        if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
        memset(object, 0, sizeof(*object));
        object->kind = AGB_OBJ_DS_POOL;
        object->host_id = rep.a;
        *pDescriptorPool = (VkDescriptorPool) object;
    }
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyDescriptorPool(
        VkDevice device, VkDescriptorPool descriptorPool,
        const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !descriptorPool) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_DS_POOL,
             ((agb_icd_object *) descriptorPool)->host_id, 0, 0, 0, 0,
             NULL, 0, NULL, NULL, 0);
    free(descriptorPool);
}

VKAPI_ATTR VkResult VKAPI_CALL vkAllocateDescriptorSets(
        VkDevice device, const VkDescriptorSetAllocateInfo *pAllocateInfo,
        VkDescriptorSet *pDescriptorSets) {
    agb_icd_device *d = agb_device(device);
    agb_rep rep;
    int rc;
    if (!d || !pAllocateInfo || !pDescriptorSets) return VK_ERROR_INITIALIZATION_FAILED;
    if (pAllocateInfo->descriptorSetCount != 1 || !pAllocateInfo->pSetLayouts) {
        return VK_ERROR_OUT_OF_DEVICE_MEMORY;
    }
    rc = agb_call(&d->instance->client, AGB_OP_ALLOC_DS,
                  ((agb_icd_object *) pAllocateInfo->descriptorPool)->host_id,
                  ((agb_icd_object *) pAllocateInfo->pSetLayouts[0])->host_id,
                  0, 0, 0, 0, NULL, 0, &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    {
        agb_icd_object *object = (agb_icd_object *) malloc(sizeof(*object));
        if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
        memset(object, 0, sizeof(*object));
        object->kind = AGB_OBJ_DS;
        object->host_id = rep.a;
        pDescriptorSets[0] = (VkDescriptorSet) object;
    }
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkUpdateDescriptorSets(
        VkDevice device, uint32_t descriptorWriteCount,
        const VkWriteDescriptorSet *pDescriptorWrites, uint32_t descriptorCopyCount,
        const VkCopyDescriptorSet *pDescriptorCopies) {
    agb_icd_device *d = agb_device(device);
    agb_descriptor_write_blob writes[AGB_MAX_DESCRIPTOR_WRITES];
    uint32_t count = 0;
    (void) pDescriptorCopies;
    if (!d || descriptorCopyCount) return;
    if (descriptorWriteCount && !pDescriptorWrites) return;
    if (descriptorWriteCount > AGB_MAX_DESCRIPTOR_WRITES) return;
    memset(writes, 0, sizeof(writes));
    while (count < descriptorWriteCount) {
        const VkWriteDescriptorSet *src = &pDescriptorWrites[count];
        agb_descriptor_write_blob *dst = &writes[count];
        if (src->descriptorCount != 1) return;
        dst->set = ((agb_icd_object *) src->dstSet)->host_id;
        dst->binding = src->dstBinding;
        dst->array_element = src->dstArrayElement;
        dst->descriptor_type = (uint32_t) src->descriptorType;
        switch (src->descriptorType) {
            case VK_DESCRIPTOR_TYPE_SAMPLER:
            case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
            case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
            case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE: {
                if (!src->pImageInfo) return;
                dst->image_layout = (uint32_t) src->pImageInfo->imageLayout;
                if (src->pImageInfo->sampler) {
                    dst->sampler = ((agb_icd_object *) src->pImageInfo->sampler)->host_id;
                }
                if (src->pImageInfo->imageView) {
                    dst->image_view = ((agb_icd_object *) src->pImageInfo->imageView)->host_id;
                }
                break;
            }
            default: {
                if (!src->pBufferInfo) return;
                dst->buffer = ((agb_icd_object *) src->pBufferInfo->buffer)->host_id;
                dst->offset = src->pBufferInfo->offset;
                dst->range = src->pBufferInfo->range;
                break;
            }
        }
        count++;
    }
    if (!count) return;
    agb_call(&d->instance->client, AGB_OP_UPDATE_DS, 0, 0, 0, 0, 0, 0,
             writes, count * (uint32_t) sizeof(agb_descriptor_write_blob), NULL, NULL, 0);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateSemaphore(
        VkDevice device, const VkSemaphoreCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkSemaphore *pSemaphore) {
    agb_icd_device *d = agb_device(device);
    agb_rep rep;
    int rc;
    (void) pCreateInfo;
    (void) pAllocator;
    if (!d || !pSemaphore) return VK_ERROR_INITIALIZATION_FAILED;
    *pSemaphore = VK_NULL_HANDLE;
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_SEMAPHORE, 0, 0, 0, 0, 0, 0,
                  NULL, 0, &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    {
        agb_icd_object *object = (agb_icd_object *) malloc(sizeof(*object));
        if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
        memset(object, 0, sizeof(*object));
        object->kind = AGB_OBJ_SEMAPHORE;
        object->host_id = rep.a;
        *pSemaphore = (VkSemaphore) object;
    }
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroySemaphore(VkDevice device, VkSemaphore semaphore,
                                              const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !semaphore) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_SEMAPHORE,
             ((agb_icd_object *) semaphore)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(semaphore);
}

VKAPI_ATTR void VKAPI_CALL vkCmdBindDescriptorSets(
        VkCommandBuffer commandBuffer, VkPipelineBindPoint pipelineBindPoint,
        VkPipelineLayout layout, uint32_t firstSet, uint32_t descriptorSetCount,
        const VkDescriptorSet *pDescriptorSets, uint32_t dynamicOffsetCount,
        const uint32_t *pDynamicOffsets) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    uint64_t ids[AGB_MAX_DESCRIPTOR_BINDINGS];
    (void) pDynamicOffsets;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD || !layout) return;
    if (dynamicOffsetCount) return;
    if (descriptorSetCount < 1 || descriptorSetCount > AGB_MAX_DESCRIPTOR_BINDINGS) return;
    for (uint32_t i = 0; i < descriptorSetCount; ++i) {
        ids[i] = ((agb_icd_object *) pDescriptorSets[i])->host_id;
    }
    agb_call(&g_instance->client, AGB_OP_CMD_BIND_DS, cmd->host_id,
             ((agb_icd_pipeline_layout *) layout)->host_id, firstSet,
             descriptorSetCount, (uint64_t) pipelineBindPoint, 0,
             ids, descriptorSetCount * (uint32_t) sizeof(uint64_t), NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdPushConstants(
        VkCommandBuffer commandBuffer, VkPipelineLayout layout,
        VkShaderStageFlags stageFlags, uint32_t offset, uint32_t size,
        const void *pValues) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD || !layout) return;
    if (!pValues || size > AGB_MAX_PAYLOAD) return;
    agb_call(&g_instance->client, AGB_OP_CMD_PUSH_CONSTANTS, cmd->host_id,
             ((agb_icd_pipeline_layout *) layout)->host_id, stageFlags, offset, size, 0,
             pValues, size, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdBindIndexBuffer(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset,
        VkIndexType indexType) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD || !buffer) return;
    agb_call(&g_instance->client, AGB_OP_CMD_BIND_IB, cmd->host_id,
             ((agb_icd_object *) buffer)->host_id, offset, (uint64_t) indexType, 0, 0,
             NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdDrawIndexed(
        VkCommandBuffer commandBuffer, uint32_t indexCount, uint32_t instanceCount,
        uint32_t firstIndex, int32_t vertexOffset, uint32_t firstInstance) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD) return;
    agb_call(&g_instance->client, AGB_OP_CMD_DRAW_INDEXED, cmd->host_id,
             indexCount, instanceCount, firstIndex, (uint64_t) (int64_t) vertexOffset,
             firstInstance, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdCopyBuffer(
        VkCommandBuffer commandBuffer, VkBuffer srcBuffer, VkBuffer dstBuffer,
        uint32_t regionCount, const VkBufferCopy *pRegions) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD || !srcBuffer || !dstBuffer) return;
    if (!pRegions || regionCount != 1) return;
    agb_call(&g_instance->client, AGB_OP_CMD_COPY_BUFFER, cmd->host_id,
             ((agb_icd_object *) srcBuffer)->host_id,
             ((agb_icd_object *) dstBuffer)->host_id,
             pRegions[0].srcOffset, pRegions[0].dstOffset, pRegions[0].size,
             NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdCopyBufferToImage(
        VkCommandBuffer commandBuffer, VkBuffer srcBuffer, VkImage dstImage,
        VkImageLayout dstImageLayout, uint32_t regionCount,
        const VkBufferImageCopy *pRegions) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    agb_image_copy_blob blob;
    agb_icd_image *image = (agb_icd_image *) dstImage;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD || !srcBuffer || !image) return;
    if (!pRegions || regionCount != 1) return;
    memset(&blob, 0, sizeof(blob));
    blob.aspect_mask = pRegions[0].imageSubresource.aspectMask;
    blob.mip_level = pRegions[0].imageSubresource.mipLevel;
    blob.base_layer = pRegions[0].imageSubresource.baseArrayLayer;
    blob.layer_count = pRegions[0].imageSubresource.layerCount;
    blob.width = pRegions[0].imageExtent.width;
    blob.height = pRegions[0].imageExtent.height;
    blob.depth = pRegions[0].imageExtent.depth;
    blob.offset_x = (uint32_t) pRegions[0].imageOffset.x;
    blob.offset_y = (uint32_t) pRegions[0].imageOffset.y;
    blob.offset_z = (uint32_t) pRegions[0].imageOffset.z;
    blob.image_layout = (uint32_t) dstImageLayout;
    agb_call(&g_instance->client, AGB_OP_CMD_COPY_BUFFER_TO_IMAGE, cmd->host_id,
             ((agb_icd_object *) srcBuffer)->host_id, image->base.host_id,
             pRegions[0].bufferOffset, 0, 0, &blob, sizeof(blob), NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdCopyImage(
        VkCommandBuffer commandBuffer, VkImage srcImage, VkImageLayout srcImageLayout,
        VkImage dstImage, VkImageLayout dstImageLayout, uint32_t regionCount,
        const VkImageCopy *pRegions) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    agb_image_copy_blob blob;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD || !srcImage || !dstImage) return;
    if (!pRegions || regionCount != 1) return;
    memset(&blob, 0, sizeof(blob));
    blob.aspect_mask = pRegions[0].srcSubresource.aspectMask;
    blob.mip_level = pRegions[0].srcSubresource.mipLevel;
    blob.base_layer = pRegions[0].srcSubresource.baseArrayLayer;
    blob.layer_count = pRegions[0].srcSubresource.layerCount;
    blob.width = pRegions[0].extent.width;
    blob.height = pRegions[0].extent.height;
    blob.depth = pRegions[0].extent.depth;
    blob.offset_x = (uint32_t) pRegions[0].srcOffset.x;
    blob.offset_y = (uint32_t) pRegions[0].srcOffset.y;
    blob.offset_z = (uint32_t) pRegions[0].srcOffset.z;
    blob.dst_offset_x = (uint32_t) pRegions[0].dstOffset.x;
    blob.dst_offset_y = (uint32_t) pRegions[0].dstOffset.y;
    blob.dst_offset_z = (uint32_t) pRegions[0].dstOffset.z;
    agb_call(&g_instance->client, AGB_OP_CMD_COPY_IMAGE, cmd->host_id,
             ((agb_icd_object *) srcImage)->host_id,
             ((agb_icd_object *) dstImage)->host_id,
             (uint64_t) srcImageLayout, (uint64_t) dstImageLayout, 0,
             &blob, sizeof(blob), NULL, NULL, 0);
}

/* ---------------------------------------------------------- dynamic state */

VKAPI_ATTR void VKAPI_CALL vkCmdSetViewport(VkCommandBuffer commandBuffer, uint32_t firstViewport,
                                            uint32_t viewportCount, const VkViewport *pViewports) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD || !pViewports) return;
    if (viewportCount != 1) return;
    agb_viewport_blob blob;
    blob.x = pViewports[0].x;
    blob.y = pViewports[0].y;
    blob.width = pViewports[0].width;
    blob.height = pViewports[0].height;
    blob.min_depth = pViewports[0].minDepth;
    blob.max_depth = pViewports[0].maxDepth;
    agb_call(&g_instance->client, AGB_OP_CMD_SET_VIEWPORT, cmd->host_id, firstViewport,
             0, 0, 0, 0, &blob, sizeof(blob), NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetScissor(VkCommandBuffer commandBuffer, uint32_t firstScissor,
                                           uint32_t scissorCount, const VkRect2D *pScissors) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD || !pScissors) return;
    if (scissorCount != 1) return;
    agb_scissor_blob blob;
    blob.x = pScissors[0].offset.x;
    blob.y = pScissors[0].offset.y;
    blob.width = pScissors[0].extent.width;
    blob.height = pScissors[0].extent.height;
    agb_call(&g_instance->client, AGB_OP_CMD_SET_SCISSOR, cmd->host_id, firstScissor,
             0, 0, 0, 0, &blob, sizeof(blob), NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetBlendConstants(VkCommandBuffer commandBuffer,
                                                  const float blendConstants[4]) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD || !blendConstants) return;
    agb_call(&g_instance->client, AGB_OP_CMD_SET_BLEND_CONSTANTS, cmd->host_id,
             0, 0, 0, 0, 0, blendConstants, 4 * (uint32_t) sizeof(float),
             NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetDepthBias(VkCommandBuffer commandBuffer,
                                             float depthBiasConstantFactor,
                                             float depthBiasClamp, float depthBiasSlopeFactor) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    float values[3];
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD) return;
    values[0] = depthBiasConstantFactor;
    values[1] = depthBiasClamp;
    values[2] = depthBiasSlopeFactor;
    agb_call(&g_instance->client, AGB_OP_CMD_SET_DEPTH_BIAS, cmd->host_id,
             0, 0, 0, 0, 0, values, sizeof(values), NULL, NULL, 0);
}

static void agb_set_stencil(VkCommandBuffer commandBuffer, uint64_t which,
                            VkStencilFaceFlags faceMask, uint32_t value) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD) return;
    agb_call(&g_instance->client, AGB_OP_CMD_SET_STENCIL, cmd->host_id, which,
             faceMask, value, 0, 0, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetStencilCompareMask(VkCommandBuffer commandBuffer,
                                                      VkStencilFaceFlags faceMask,
                                                      uint32_t compareMask) {
    agb_set_stencil(commandBuffer, 0, faceMask, compareMask);
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetStencilWriteMask(VkCommandBuffer commandBuffer,
                                                    VkStencilFaceFlags faceMask,
                                                    uint32_t writeMask) {
    agb_set_stencil(commandBuffer, 1, faceMask, writeMask);
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetStencilReference(VkCommandBuffer commandBuffer,
                                                    VkStencilFaceFlags faceMask,
                                                    uint32_t reference) {
    agb_set_stencil(commandBuffer, 2, faceMask, reference);
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetLineWidth(VkCommandBuffer commandBuffer, float lineWidth) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD) return;
    agb_call(&g_instance->client, AGB_OP_CMD_SET_LINE_WIDTH, cmd->host_id,
             0, 0, 0, 0, 0, &lineWidth, sizeof(lineWidth), NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetDepthBounds(VkCommandBuffer commandBuffer,
                                               float minDepthBounds, float maxDepthBounds) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    float values[2];
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD) return;
    values[0] = minDepthBounds;
    values[1] = maxDepthBounds;
    agb_call(&g_instance->client, AGB_OP_CMD_SET_DEPTH_BOUNDS, cmd->host_id,
             0, 0, 0, 0, 0, values, sizeof(values), NULL, NULL, 0);
}

VKAPI_ATTR VkResult VKAPI_CALL vkResetCommandPool(VkDevice device, VkCommandPool commandPool,
                                                  VkCommandPoolResetFlags flags) {
    (void) device;
    (void) commandPool;
    (void) flags;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkResetCommandBuffer(VkCommandBuffer commandBuffer,
                                                    VkCommandBufferResetFlags flags) {
    (void) commandBuffer;
    (void) flags;
    return VK_SUCCESS;
}

/* ------------------------------------------------------------- queues/fences */

VKAPI_ATTR VkResult VKAPI_CALL vkCreateFence(VkDevice device, const VkFenceCreateInfo *pCreateInfo,
                                             const VkAllocationCallbacks *pAllocator,
                                             VkFence *pFence) {
    agb_icd_device *d = agb_device(device);
    agb_icd_object *object;
    agb_rep rep;
    int rc;
    (void) pCreateInfo;
    (void) pAllocator;
    if (!d || !pFence) return VK_ERROR_INITIALIZATION_FAILED;
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_FENCE, 0, 0, 0, 0, 0, 0,
                  NULL, 0, &rep, NULL, 0);
    if (rc != 0) return (VkResult) rc;
    object = (agb_icd_object *) malloc(sizeof(*object));
    if (!object) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(object, 0, sizeof(*object));
    object->kind = AGB_OBJ_FENCE;
    object->host_id = rep.a;
    *pFence = (VkFence) object;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyFence(VkDevice device, VkFence fence,
                                          const VkAllocationCallbacks *pAllocator) {
    agb_icd_device *d = agb_device(device);
    (void) pAllocator;
    if (!d || !fence) return;
    agb_call(&d->instance->client, AGB_OP_DESTROY, AGB_OBJ_FENCE,
             ((agb_icd_object *) fence)->host_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    free(fence);
}

VKAPI_ATTR VkResult VKAPI_CALL vkWaitForFences(VkDevice device, uint32_t fenceCount,
                                               const VkFence *pFences, VkBool32 waitAll,
                                               uint64_t timeout) {
    agb_icd_device *d = agb_device(device);
    VkResult result = VK_SUCCESS;
    if (!d) return VK_ERROR_DEVICE_LOST;
    for (uint32_t f = 0; f < fenceCount; ++f) {
        VkResult rc = (VkResult) agb_call(&d->instance->client, AGB_OP_WAIT_FENCE,
                                          ((agb_icd_object *) pFences[f])->host_id,
                                          timeout, 0, 0, 0, 0,
                                          NULL, 0, NULL, NULL, 0);
        if (rc != VK_SUCCESS) result = rc;
        if (rc != VK_SUCCESS && !waitAll) break;
    }
    return result;
}

VKAPI_ATTR VkResult VKAPI_CALL vkResetFences(VkDevice device, uint32_t fenceCount,
                                             const VkFence *pFences) {
    agb_icd_device *d = agb_device(device);
    if (!d) return VK_ERROR_DEVICE_LOST;
    for (uint32_t f = 0; f < fenceCount; ++f) {
        VkResult rc = (VkResult) agb_call(&d->instance->client, AGB_OP_RESET_FENCE,
                                          ((agb_icd_object *) pFences[f])->host_id,
                                          0, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
        if (rc != VK_SUCCESS) return rc;
    }
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetFenceStatus(VkDevice device, VkFence fence) {
    agb_icd_device *d = agb_device(device);
    if (!d) return VK_ERROR_DEVICE_LOST;
    return (VkResult) agb_call(&d->instance->client, AGB_OP_FENCE_STATUS,
                               ((agb_icd_object *) fence)->host_id, 0, 0, 0, 0, 0,
                               NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueueSubmit(VkQueue queue, uint32_t submitCount,
                                             const VkSubmitInfo *pSubmits, VkFence fence) {
    agb_icd_queue *q = (agb_icd_queue *) queue;
    agb_icd_device *d;
    uint64_t fence_id = 0;
    if (!g_device_live || q != &g_queue) return VK_ERROR_INITIALIZATION_FAILED;
    d = q->device;
    if (!d || submitCount != 1 || !pSubmits || pSubmits[0].commandBufferCount != 1) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    if (fence) fence_id = ((agb_icd_object *) fence)->host_id;
    return (VkResult) agb_call(&d->instance->client, AGB_OP_QUEUE_SUBMIT,
                               ((agb_icd_object *) pSubmits[0].pCommandBuffers[0])->host_id,
                               fence_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueueWaitIdle(VkQueue queue) {
    agb_icd_queue *q = (agb_icd_queue *) queue;
    if (!g_device_live || q != &g_queue) return VK_ERROR_INITIALIZATION_FAILED;
    return (VkResult) agb_call(&q->device->instance->client, AGB_OP_QUEUE_WAIT_IDLE,
                               0, 0, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
}

/* ------------------------------------------------------------- dispatch table */

typedef struct agb_fn_entry {
    const char *name;
    PFN_vkVoidFunction function;
} agb_fn_entry;

#define AGB_FN(name) { #name, (PFN_vkVoidFunction) name }

static const agb_fn_entry g_functions[] = {
    AGB_FN(vkCreateInstance),
    AGB_FN(vkDestroyInstance),
    AGB_FN(vkEnumerateInstanceVersion),
    AGB_FN(vkEnumerateInstanceExtensionProperties),
    AGB_FN(vkEnumerateInstanceLayerProperties),
    AGB_FN(vkEnumeratePhysicalDevices),
    AGB_FN(vkGetPhysicalDeviceProperties),
    AGB_FN(vkGetPhysicalDeviceFeatures),
    AGB_FN(vkGetPhysicalDeviceFormatProperties),
    AGB_FN(vkGetPhysicalDeviceImageFormatProperties),
    AGB_FN(vkGetPhysicalDeviceQueueFamilyProperties),
    AGB_FN(vkGetPhysicalDeviceMemoryProperties),
    AGB_FN(vkGetPhysicalDeviceFeatures2),
    AGB_FN(vkGetPhysicalDeviceProperties2),
    AGB_FN(vkGetPhysicalDeviceFormatProperties2),
    AGB_FN(vkGetPhysicalDeviceImageFormatProperties2),
    AGB_FN(vkGetPhysicalDeviceQueueFamilyProperties2),
    AGB_FN(vkGetPhysicalDeviceMemoryProperties2),
    AGB_FN(vkEnumerateDeviceExtensionProperties),
    AGB_FN(vkEnumerateDeviceLayerProperties),
    AGB_FN(vkCreateDevice),
    AGB_FN(vkDestroyDevice),
    AGB_FN(vkGetDeviceQueue),
    AGB_FN(vkGetDeviceQueue2),
    AGB_FN(vkDeviceWaitIdle),
    AGB_FN(vkCreateBuffer),
    AGB_FN(vkDestroyBuffer),
    AGB_FN(vkGetBufferMemoryRequirements),
    AGB_FN(vkGetBufferMemoryRequirements2),
    AGB_FN(vkBindBufferMemory),
    AGB_FN(vkCreateImage),
    AGB_FN(vkDestroyImage),
    AGB_FN(vkGetImageMemoryRequirements),
    AGB_FN(vkGetImageMemoryRequirements2),
    AGB_FN(vkBindImageMemory),
    AGB_FN(vkAllocateMemory),
    AGB_FN(vkFreeMemory),
    AGB_FN(vkMapMemory),
    AGB_FN(vkUnmapMemory),
    AGB_FN(vkFlushMappedMemoryRanges),
    AGB_FN(vkInvalidateMappedMemoryRanges),
    AGB_FN(vkCreateShaderModule),
    AGB_FN(vkDestroyShaderModule),
    AGB_FN(vkCreateRenderPass),
    AGB_FN(vkDestroyRenderPass),
    AGB_FN(vkCreateImageView),
    AGB_FN(vkDestroyImageView),
    AGB_FN(vkCreateFramebuffer),
    AGB_FN(vkDestroyFramebuffer),
    AGB_FN(vkCreatePipelineLayout),
    AGB_FN(vkDestroyPipelineLayout),
    AGB_FN(vkCreateGraphicsPipelines),
    AGB_FN(vkDestroyPipeline),
    AGB_FN(vkCreateCommandPool),
    AGB_FN(vkDestroyCommandPool),
    AGB_FN(vkAllocateCommandBuffers),
    AGB_FN(vkFreeCommandBuffers),
    AGB_FN(vkBeginCommandBuffer),
    AGB_FN(vkEndCommandBuffer),
    AGB_FN(vkCmdBeginRenderPass),
    AGB_FN(vkCmdEndRenderPass),
    AGB_FN(vkCmdBindPipeline),
    AGB_FN(vkCmdBindVertexBuffers),
    AGB_FN(vkCmdDraw),
    AGB_FN(vkCmdCopyImageToBuffer),
    AGB_FN(vkCmdPipelineBarrier),
    AGB_FN(vkCmdSetViewport),
    AGB_FN(vkCmdSetScissor),
    AGB_FN(vkCmdSetBlendConstants),
    AGB_FN(vkCmdSetDepthBias),
    AGB_FN(vkCmdSetStencilCompareMask),
    AGB_FN(vkCmdSetStencilWriteMask),
    AGB_FN(vkCmdSetStencilReference),
    AGB_FN(vkCmdSetLineWidth),
    AGB_FN(vkCmdSetDepthBounds),
    AGB_FN(vkCmdBindDescriptorSets),
    AGB_FN(vkCmdPushConstants),
    AGB_FN(vkCmdBindIndexBuffer),
    AGB_FN(vkCmdDrawIndexed),
    AGB_FN(vkCmdCopyBuffer),
    AGB_FN(vkCmdCopyBufferToImage),
    AGB_FN(vkCmdCopyImage),
    AGB_FN(vkCreateSampler),
    AGB_FN(vkDestroySampler),
    AGB_FN(vkCreateDescriptorSetLayout),
    AGB_FN(vkDestroyDescriptorSetLayout),
    AGB_FN(vkCreateDescriptorPool),
    AGB_FN(vkDestroyDescriptorPool),
    AGB_FN(vkAllocateDescriptorSets),
    AGB_FN(vkUpdateDescriptorSets),
    AGB_FN(vkCreateSemaphore),
    AGB_FN(vkDestroySemaphore),
    AGB_FN(vkResetCommandPool),
    AGB_FN(vkResetCommandBuffer),
    AGB_FN(vkCreateFence),
    AGB_FN(vkDestroyFence),
    AGB_FN(vkWaitForFences),
    AGB_FN(vkResetFences),
    AGB_FN(vkGetFenceStatus),
    AGB_FN(vkQueueSubmit),
    AGB_FN(vkQueueWaitIdle),
    AGB_FN(vkGetInstanceProcAddr),
    AGB_FN(vkGetDeviceProcAddr),
};

/* The Linux loader refuses an ICD that does not expose the whole Vulkan 1.0
 * entry point table, even for features this bridge never uses. Unimplemented
 * names resolve to a stub that reports VK_ERROR_FEATURE_NOT_PRESENT: the spec
 * allows every unimplemented entry point to fail, and a silent VK_SUCCESS
 * would make a missing dependency look like working code. The first few names
 * are printed on stderr so a real dependency cannot hide. */
static VKAPI_ATTR VkResult VKAPI_CALL agb_stub_entrypoint(void) {
    return VK_ERROR_FEATURE_NOT_PRESENT;
}

static PFN_vkVoidFunction agb_unimplemented_entrypoint(const char *name) {
    static uint32_t reported = 0;
    static const char prefix[] = "agb-icd: unimplemented entry point ";
    char line[128];
    size_t n = 0;
    size_t i = 0;

    if (name[0] != 'v' || name[1] != 'k') return NULL;
    if (reported >= 24) return (PFN_vkVoidFunction) agb_stub_entrypoint;
    while (prefix[n]) {
        line[n] = prefix[n];
        n++;
    }
    while (name[i] && n < sizeof(line) - 2) line[n++] = name[i++];
    line[n++] = '\n';
    write(2, line, n);
    reported++;
    return (PFN_vkVoidFunction) agb_stub_entrypoint;
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vkGetInstanceProcAddr(VkInstance instance,
                                                               const char *pName) {
    (void) instance;
    if (!pName) return NULL;
    for (size_t i = 0; i < sizeof(g_functions) / sizeof(g_functions[0]); ++i) {
        if (strcmp(g_functions[i].name, pName) == 0) return g_functions[i].function;
    }
    return agb_unimplemented_entrypoint(pName);
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vkGetDeviceProcAddr(VkDevice device, const char *pName) {
    (void) device;
    if (!pName) return NULL;
    for (size_t i = 0; i < sizeof(g_functions) / sizeof(g_functions[0]); ++i) {
        if (strcmp(g_functions[i].name, pName) == 0) {
            /* Device-level entry points only; the loader filters the rest. */
            return g_functions[i].function;
        }
    }
    return agb_unimplemented_entrypoint(pName);
}

/* --------------------------------------------------------- ICD loader exports */

VKAPI_ATTR VkResult VKAPI_CALL vk_icdNegotiateLoaderICDInterfaceVersion(uint32_t *pSupportedVersion) {
    if (!pSupportedVersion) return VK_ERROR_INITIALIZATION_FAILED;
    if (*pSupportedVersion > 5) *pSupportedVersion = 5;
    return VK_SUCCESS;
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetInstanceProcAddr(VkInstance instance,
                                                                   const char *pName) {
    return vkGetInstanceProcAddr(instance, pName);
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetPhysicalDeviceProcAddr(VkInstance instance,
                                                                         const char *pName) {
    return vkGetInstanceProcAddr(instance, pName);
}

VKAPI_ATTR VkResult VKAPI_CALL vk_icdEnumerateAdapterPhysicalDevices(VkInstance instance,
                                                                     void *adapterLuid,
                                                                     uint32_t *pCount,
                                                                     VkPhysicalDevice *pDevices) {
    (void) adapterLuid;
    return vkEnumeratePhysicalDevices(instance, pCount, pDevices);
}
