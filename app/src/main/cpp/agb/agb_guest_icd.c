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
    agb_rep rep;
    const VkAttachmentDescription *att;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pRenderPass) return VK_ERROR_INITIALIZATION_FAILED;
    *pRenderPass = VK_NULL_HANDLE;
    if (pCreateInfo->attachmentCount != 1 || pCreateInfo->subpassCount != 1 ||
        !pCreateInfo->pAttachments || !pCreateInfo->pSubpasses) {
        return VK_ERROR_FORMAT_NOT_SUPPORTED;
    }
    att = &pCreateInfo->pAttachments[0];
    if (att->samples != VK_SAMPLE_COUNT_1_BIT) return VK_ERROR_FORMAT_NOT_SUPPORTED;
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_RENDER_PASS, att->format,
                  att->loadOp, att->storeOp, att->initialLayout, att->finalLayout,
                  0, NULL, 0, &rep, NULL, 0);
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
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pFramebuffer) return VK_ERROR_INITIALIZATION_FAILED;
    *pFramebuffer = VK_NULL_HANDLE;
    if (pCreateInfo->attachmentCount != 1) return VK_ERROR_FORMAT_NOT_SUPPORTED;
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_FRAMEBUFFER,
                  ((agb_icd_object *) pCreateInfo->renderPass)->host_id,
                  ((agb_icd_object *) pCreateInfo->pAttachments[0])->host_id,
                  pCreateInfo->width, pCreateInfo->height, 0, 0, NULL, 0, &rep, NULL, 0);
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
    agb_icd_pipeline_layout *layout;
    (void) device;
    (void) pCreateInfo;
    (void) pAllocator;
    if (!pPipelineLayout) return VK_ERROR_INITIALIZATION_FAILED;
    layout = (agb_icd_pipeline_layout *) malloc(sizeof(*layout));
    if (!layout) return VK_ERROR_OUT_OF_HOST_MEMORY;
    layout->magic = AGB_ICD_MAGIC;
    *pPipelineLayout = (VkPipelineLayout) layout;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyPipelineLayout(VkDevice device, VkPipelineLayout pipelineLayout,
                                                   const VkAllocationCallbacks *pAllocator) {
    (void) device;
    (void) pAllocator;
    free(pipelineLayout);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateGraphicsPipelines(
        VkDevice device, VkPipelineCache pipelineCache, uint32_t createInfoCount,
        const VkGraphicsPipelineCreateInfo *pCreateInfos,
        const VkAllocationCallbacks *pAllocator, VkPipeline *pPipelines) {
    agb_icd_device *d = agb_device(device);
    const VkGraphicsPipelineCreateInfo *info;
    const VkPipelineVertexInputStateCreateInfo *vertex_input;
    agb_vertex_attr attributes[16];
    uint32_t attribute_count = 0;
    uint64_t vs = 0, fs = 0, render_pass = 0;
    uint32_t stride = 0;
    uint32_t topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
    uint32_t cull = VK_CULL_MODE_NONE;
    agb_rep rep;
    int rc;
    (void) pipelineCache;
    (void) pAllocator;
    if (!d || !pCreateInfos || !pPipelines) return VK_ERROR_INITIALIZATION_FAILED;
    if (createInfoCount != 1) return VK_ERROR_INITIALIZATION_FAILED;
    info = &pCreateInfos[0];
    if (!info->pVertexInputState || !info->pInputAssemblyState || !info->pRasterizationState) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    if (info->pDepthStencilState && info->pDepthStencilState->depthTestEnable) {
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }
    for (uint32_t s = 0; s < info->stageCount; ++s) {
        if (info->pStages[s].stage == VK_SHADER_STAGE_VERTEX_BIT) {
            vs = ((agb_icd_object *) info->pStages[s].module)->host_id;
        } else if (info->pStages[s].stage == VK_SHADER_STAGE_FRAGMENT_BIT) {
            fs = ((agb_icd_object *) info->pStages[s].module)->host_id;
        } else {
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
    }
    if (!vs || !fs) return VK_ERROR_INITIALIZATION_FAILED;
    vertex_input = info->pVertexInputState;
    if (vertex_input->vertexBindingDescriptionCount != 1 ||
        vertex_input->vertexAttributeDescriptionCount > 16) {
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }
    stride = vertex_input->pVertexBindingDescriptions[0].stride;
    for (uint32_t a = 0; a < vertex_input->vertexAttributeDescriptionCount; ++a) {
        attributes[a].location = vertex_input->pVertexAttributeDescriptions[a].location;
        attributes[a].format = vertex_input->pVertexAttributeDescriptions[a].format;
        attributes[a].offset = vertex_input->pVertexAttributeDescriptions[a].offset;
        attributes[a].reserved = 0;
    }
    attribute_count = vertex_input->vertexAttributeDescriptionCount;
    topology = info->pInputAssemblyState->topology;
    cull = info->pRasterizationState->cullMode;
    render_pass = ((agb_icd_object *) info->renderPass)->host_id;

    rc = agb_call(&d->instance->client, AGB_OP_CREATE_PIPELINE, vs, fs, render_pass, stride,
                  topology, cull, attributes, attribute_count * sizeof(agb_vertex_attr),
                  &rep, NULL, 0);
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
    /* Supported subset: a single image barrier. The host turns it into the
       colour-attachment -> transfer dependency that drivers such as Mali need
       after a render pass. */
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    (void) srcStageMask;
    (void) dstStageMask;
    (void) dependencyFlags;
    (void) memoryBarrierCount;
    (void) pMemoryBarriers;
    (void) bufferMemoryBarrierCount;
    (void) pBufferMemoryBarriers;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD) return;
    if (imageMemoryBarrierCount != 1 || !pImageMemoryBarriers) return;
    agb_call(&g_instance->client, AGB_OP_CMD_IMAGE_BARRIER, cmd->host_id,
             ((agb_icd_image *) pImageMemoryBarriers[0].image)->base.host_id,
             0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetViewport(VkCommandBuffer commandBuffer, uint32_t firstViewport,
                                            uint32_t viewportCount, const VkViewport *pViewports) {
    (void) commandBuffer;
    (void) firstViewport;
    (void) viewportCount;
    (void) pViewports;
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetScissor(VkCommandBuffer commandBuffer, uint32_t firstScissor,
                                           uint32_t scissorCount, const VkRect2D *pScissors) {
    (void) commandBuffer;
    (void) firstScissor;
    (void) scissorCount;
    (void) pScissors;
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
 * names therefore resolve to a stub that does nothing and returns VK_SUCCESS;
 * the first few are reported on stderr so a real dependency cannot hide.
 * (The subset that actually works is the explicit table above.) */
static VKAPI_ATTR VkResult VKAPI_CALL agb_stub_entrypoint(void) {
    return VK_SUCCESS;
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
