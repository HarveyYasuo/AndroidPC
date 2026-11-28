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
#include "agb_spirv.h"

#if defined(__aarch64__)
/* The Wine path loads this ICD through the native ARM64 loader, so the WSI
   blits into X11 with the rootfs' libX11. The x86_64 build (dlopen probe only)
   has no WSI and reports the surface extensions unsupported. */
#include "agb_x11.h"
#define AGB_HAVE_WSI 1
#else
#define AGB_HAVE_WSI 0
#endif

extern void *malloc(size_t size);
extern void free(void *ptr);
extern char *getenv(const char *name);
extern long write(int fd, const void *buf, unsigned long len);
extern int snprintf(char *str, size_t size, const char *format, ...);

/* glibc's gettimeofday, declared here because the NDK sysroot headers are
   Bionic and cannot be included in this aarch64-linux-gnu build. */
struct agb_timeval {
    long tv_sec;
    long tv_usec;
};
extern int gettimeofday(struct agb_timeval *tv, void *tz);

#define AGB_ICD_MAGIC 0x41474249u /* "AGBI" */
#define AGB_ICD_SHADER_OFFSET (64u * 1024u)
#define AGB_ICD_SHADER_LIMIT (1024u * 1024u)

typedef struct agb_icd_instance {
    uint32_t magic;
    agb_client client;
    agb_physical_info info;
    VkPhysicalDeviceFeatures features;
    VkPhysicalDeviceLimits limits;
    uint32_t bc_format_mask;
    uint32_t native_ext_flags;
    agb_acv_report acv;
    int connected;
} agb_icd_instance;

static agb_icd_instance *g_instance;
static VkPhysicalDevice g_physical;

static void icd_log(const char *text) {
    if (g_instance && g_instance->client.log) agb_log(&g_instance->client, text);
}

/* Monotonic-enough nanoseconds for the present cost counters (glibc guest). */
static uint64_t agb_now_ns(void) {
    struct agb_timeval tv;
    if (gettimeofday(&tv, NULL) != 0) return 0;
    return (uint64_t) tv.tv_sec * 1000000000ull + (uint64_t) tv.tv_usec * 1000ull;
}

/* BC formats are virtual sampled textures here: the bridge decodes them into
 * an ordinary colour image, which cannot be a render target or depth buffer
 * while still holding BC blocks. */
static int agb_format_is_bc(VkFormat format) {
    switch (format) {
        case VK_FORMAT_BC1_RGB_UNORM_BLOCK:
        case VK_FORMAT_BC1_RGB_SRGB_BLOCK:
        case VK_FORMAT_BC1_RGBA_UNORM_BLOCK:
        case VK_FORMAT_BC1_RGBA_SRGB_BLOCK:
        case VK_FORMAT_BC2_UNORM_BLOCK:
        case VK_FORMAT_BC2_SRGB_BLOCK:
        case VK_FORMAT_BC3_UNORM_BLOCK:
        case VK_FORMAT_BC3_SRGB_BLOCK:
        case VK_FORMAT_BC4_UNORM_BLOCK:
        case VK_FORMAT_BC4_SNORM_BLOCK:
        case VK_FORMAT_BC5_UNORM_BLOCK:
        case VK_FORMAT_BC5_SNORM_BLOCK:
        case VK_FORMAT_BC6H_UFLOAT_BLOCK:
        case VK_FORMAT_BC6H_SFLOAT_BLOCK:
        case VK_FORMAT_BC7_UNORM_BLOCK:
        case VK_FORMAT_BC7_SRGB_BLOCK:
            return 1;
        default:
            return 0;
    }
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
    /* AGB_SPV_* usage for shader modules, 0 otherwise. */
    uint32_t shader_usage;
    /* First error recorded by a void command; reported by vkEndCommandBuffer
       and vkQueueSubmit instead of dropping the command silently. */
    VkResult recorded_error;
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

/* ---------------------------------------------------------------- WSI state */
/* A surface is just the X11 window; presentation blits the rendered image into
   it, so no swapchain image lives in X11 memory (zero-copy is a later step). */
typedef struct agb_icd_surface {
    uint32_t magic;
    unsigned long window;
    int width;
    int height;
} agb_icd_surface;

#define AGB_WSI_MAX_IMAGES 4

typedef struct agb_icd_swapchain {
    uint32_t magic;
    VkFormat format;
    uint32_t width;
    uint32_t height;
    uint32_t count;
    VkImage images[AGB_WSI_MAX_IMAGES];
    VkDeviceMemory image_memory[AGB_WSI_MAX_IMAGES];
    VkBuffer readback;
    VkDeviceMemory readback_memory;
    VkCommandPool pool;
    VkCommandBuffer cmd;
    void *x11_display;
    void *x11_gc;
    void *x11_image;
    unsigned long window;
    unsigned char *pixels; /* W*H*4, both XPutImage source and download target */
    uint32_t next;
    /* Measured present cost, logged when the swapchain is destroyed. */
    uint64_t frames;
    uint64_t wait_ns;
    uint64_t blit_ns;
    uint64_t download_ns;
    uint64_t xput_ns;
    uint64_t present_bytes;
} agb_icd_swapchain;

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
    /* Only extensions this ICD really implements are advertised. */
    static const VkExtensionProperties extensions[] = {
        { "VK_KHR_surface", 25 },
        { "VK_KHR_xlib_surface", 6 },
    };
    const uint32_t count = AGB_HAVE_WSI
        ? (uint32_t) (sizeof(extensions) / sizeof(extensions[0])) : 0u;
    (void) pLayerName;
    if (!pPropertyCount) return VK_ERROR_INITIALIZATION_FAILED;
    if (!pProperties) {
        *pPropertyCount = count;
        return VK_SUCCESS;
    }
    {
        uint32_t n = *pPropertyCount < count ? *pPropertyCount : count;
        for (uint32_t i = 0; i < n; ++i) pProperties[i] = extensions[i];
        *pPropertyCount = n;
    }
    return *pPropertyCount < count ? VK_INCOMPLETE : VK_SUCCESS;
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
    rc = agb_call(&instance->client, AGB_OP_PHYSICAL_FEATURES, 0, 0, 0, 0, 0, 0, NULL,
                  0, &reply, &instance->features, sizeof(instance->features));
    if (rc != 0) {
        agb_client_close(&instance->client);
        free(instance);
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    rc = agb_call(&instance->client, AGB_OP_PHYSICAL_LIMITS, 0, 0, 0, 0, 0, 0, NULL,
                  0, &reply, &instance->limits, sizeof(instance->limits));
    if (rc != 0) {
        agb_client_close(&instance->client);
        free(instance);
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    /* ACV: virtual capabilities are advertised to apps only after the host
       reports them as implemented and verified. They stay out of the physical
       device's enabled feature set because the driver does not have them. */
    rc = agb_call(&instance->client, AGB_OP_ACV_REPORT, 0, 0, 0, 0, 0, 0, NULL,
                  0, &reply, &instance->acv, sizeof(instance->acv));
    if (rc == 0 && instance->acv.version == AGB_ACV_VERSION) {
        instance->bc_format_mask = instance->acv.bc_format_mask;
        instance->native_ext_flags = instance->acv.native_ext_flags;
        if (instance->acv.virtual_features & AGB_VFEAT_TEXTURE_COMPRESSION_BC) {
            instance->features.textureCompressionBC = VK_TRUE;
        }
    } else {
        memset(&instance->acv, 0, sizeof(instance->acv));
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
    pProperties->limits = i->limits;
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceFeatures(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceFeatures *pFeatures) {
    agb_icd_instance *i = agb_instance_of(physicalDevice);
    if (!pFeatures) return;
    if (!i) {
        memset(pFeatures, 0, sizeof(*pFeatures));
        return;
    }
    *pFeatures = i->features;
}

VKAPI_ATTR void VKAPI_CALL vkGetPhysicalDeviceFormatProperties(
        VkPhysicalDevice physicalDevice, VkFormat format, VkFormatProperties *pFormatProperties) {
    agb_icd_instance *i = agb_instance_of(physicalDevice);
    agb_rep rep;
    if (!pFormatProperties) return;
    memset(pFormatProperties, 0, sizeof(*pFormatProperties));
    if (!i) return;
    if (agb_call(&i->client, AGB_OP_FORMAT_PROPERTIES, (uint64_t) format, 0, 0, 0, 0, 0,
                 NULL, 0, &rep, pFormatProperties, sizeof(*pFormatProperties)) != 0) {
        memset(pFormatProperties, 0, sizeof(*pFormatProperties));
    }
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetPhysicalDeviceImageFormatProperties(
        VkPhysicalDevice physicalDevice, VkFormat format, VkImageType type, VkImageTiling tiling,
        VkImageUsageFlags usage, VkImageCreateFlags flags, VkImageFormatProperties *pProperties) {
    agb_icd_instance *i = agb_instance_of(physicalDevice);
    agb_rep rep;
    if (!pProperties) return VK_ERROR_INITIALIZATION_FAILED;
    memset(pProperties, 0, sizeof(*pProperties));
    if (!i) return VK_ERROR_INITIALIZATION_FAILED;
    return (VkResult) agb_call(&i->client, AGB_OP_IMAGE_FORMAT_PROPERTIES, (uint64_t) format,
                               (uint64_t) type, (uint64_t) tiling, (uint64_t) usage,
                               (uint64_t) flags, 0, NULL, 0, &rep, pProperties,
                               sizeof(*pProperties));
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
    agb_icd_instance *i = agb_instance_of(physicalDevice);
    if (!pFeatures) return;
    memset(&pFeatures->features, 0, sizeof(pFeatures->features));
    if (i) {
        pFeatures->features = i->features;
        /* DXVK always chains shaderDrawParameters, which is a Vulkan 1.1
           core feature and present on the host. The rest of the chain is
           left to zero: the extensions it belongs to are not advertised. */
        if (i->native_ext_flags & AGB_XFEAT_SHADER_DRAW_PARAMETERS) {
            VkBaseOutStructure *s = (VkBaseOutStructure *) pFeatures->pNext;
            while (s) {
                if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_DRAW_PARAMETERS_FEATURES) {
                    ((VkPhysicalDeviceShaderDrawParametersFeatures *) s)->shaderDrawParameters = VK_TRUE;
                }
                s = s->pNext;
            }
        }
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
    static const VkExtensionProperties extensions[] = {
        { "VK_KHR_swapchain", 70 },
    };
    const uint32_t count = AGB_HAVE_WSI
        ? (uint32_t) (sizeof(extensions) / sizeof(extensions[0])) : 0u;
    (void) physicalDevice;
    if (!pLayerName && pProperties && pPropertyCount) {
        uint32_t n = *pPropertyCount < count ? *pPropertyCount : count;
        for (uint32_t i = 0; i < n; ++i) pProperties[i] = extensions[i];
        *pPropertyCount = n;
        return n < count ? VK_INCOMPLETE : VK_SUCCESS;
    }
    if (pPropertyCount) *pPropertyCount = count;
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
    if (pCreateInfo->imageType != VK_IMAGE_TYPE_2D ||
        pCreateInfo->arrayLayers != 1 || pCreateInfo->samples != VK_SAMPLE_COUNT_1_BIT ||
        pCreateInfo->mipLevels < 1 || pCreateInfo->mipLevels > 16) {
        return VK_ERROR_FORMAT_NOT_SUPPORTED;
    }
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_IMAGE, pCreateInfo->extent.width,
                  pCreateInfo->extent.height, pCreateInfo->format, pCreateInfo->usage,
                  pCreateInfo->tiling, pCreateInfo->mipLevels, NULL, 0, &rep, NULL, 0);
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
    agb_spirv_usage usage;
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pShaderModule || !pCreateInfo->pCode) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    memset(&usage, 0, sizeof(usage));
    *pShaderModule = VK_NULL_HANDLE;
    if (pCreateInfo->codeSize == 0 || (pCreateInfo->codeSize & 3) ||
        pCreateInfo->codeSize > AGB_ICD_SHADER_LIMIT) {
        return VK_ERROR_INVALID_SHADER_NV;
    }
    {
        /* Scan before uploading: a declared-but-unused capability is harmless,
           while an operation the bridge cannot reproduce must fail here with a
           concrete diagnosis instead of producing a wrong image later. */
        if (agb_spirv_scan(pCreateInfo->pCode, (size_t) pCreateInfo->codeSize, &usage) != 0) {
            icd_log("[agb-icd] shader rejected: malformed SPIR-V");
            return VK_ERROR_INVALID_SHADER_NV;
        }
        if (usage.declared_builtin & (AGB_SPV_CLIP | AGB_SPV_CULL)) {
            char msg[160];
            snprintf(msg, sizeof(msg),
                     "[agb-icd] shader clip/cull declared=%s used=%s",
                     agb_spirv_bits_name(usage.declared_builtin),
                     agb_spirv_bits_name(usage.used));
            icd_log(msg);
        }
        if (usage.used & (AGB_SPV_CLIP | AGB_SPV_CULL)) {
            icd_log("[agb-icd] shader rejected: active clip/cull distance is not reproducible");
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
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
    object->shader_usage = usage.declared_builtin;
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
        if (agb_format_is_bc(src->format)) return VK_ERROR_FORMAT_NOT_SUPPORTED;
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
    agb_view_blob range;
    agb_rep rep;
    int rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pView) return VK_ERROR_INITIALIZATION_FAILED;
    *pView = VK_NULL_HANDLE;
    memset(&range, 0, sizeof(range));
    range.base_mip = pCreateInfo->subresourceRange.baseMipLevel;
    range.level_count = pCreateInfo->subresourceRange.levelCount;
    range.base_layer = pCreateInfo->subresourceRange.baseArrayLayer;
    range.layer_count = pCreateInfo->subresourceRange.layerCount;
    range.view_type = (uint32_t) pCreateInfo->viewType;
    rc = agb_call(&d->instance->client, AGB_OP_CREATE_VIEW,
                  ((agb_icd_object *) pCreateInfo->image)->host_id, pCreateInfo->format,
                  pCreateInfo->subresourceRange.aspectMask, 0, 0, 0, &range, sizeof(range),
                  &rep, NULL, 0);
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

/* Blend factors that read the second colour output (dualSrcBlend). */
static int agb_factor_is_dual_source(VkBlendFactor factor) {
    return factor == VK_BLEND_FACTOR_SRC1_COLOR ||
           factor == VK_BLEND_FACTOR_ONE_MINUS_SRC1_COLOR ||
           factor == VK_BLEND_FACTOR_SRC1_ALPHA ||
           factor == VK_BLEND_FACTOR_ONE_MINUS_SRC1_ALPHA;
}

/* Rejects graphics state the bridge cannot reproduce, with the exact reason.
   The physical Mali driver lacks these features, so silently dropping them
   would render a wrong image instead of failing loudly. */
static VkResult agb_validate_graphics_pipeline(const VkGraphicsPipelineCreateInfo *info) {
    char msg[192];

    if (info->pRasterizationState) {
        const VkPipelineRasterizationStateCreateInfo *r = info->pRasterizationState;
        if (r->depthClampEnable) {
            icd_log("[agb-icd] pipeline rejected: depthClampEnable (no depthClamp)");
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
        if (r->polygonMode != VK_POLYGON_MODE_FILL) {
            snprintf(msg, sizeof(msg),
                     "[agb-icd] pipeline rejected: polygonMode=%u (no fillModeNonSolid)",
                     (unsigned) r->polygonMode);
            icd_log(msg);
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
    }
    if (info->pViewportState) {
        const VkPipelineViewportStateCreateInfo *v = info->pViewportState;
        if (v->viewportCount > 1 || v->scissorCount > 1) {
            snprintf(msg, sizeof(msg),
                     "[agb-icd] pipeline rejected: viewports=%u scissors=%u (no multiViewport)",
                     v->viewportCount, v->scissorCount);
            icd_log(msg);
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
    }
    if (info->pColorBlendState) {
        const VkPipelineColorBlendStateCreateInfo *cb = info->pColorBlendState;
        if (cb->logicOpEnable) {
            icd_log("[agb-icd] pipeline rejected: logicOpEnable (no logicOp)");
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
        for (uint32_t i = 0; i < cb->attachmentCount; ++i) {
            const VkPipelineColorBlendAttachmentState *a = &cb->pAttachments[i];
            if (agb_factor_is_dual_source(a->srcColorBlendFactor) ||
                agb_factor_is_dual_source(a->dstColorBlendFactor) ||
                agb_factor_is_dual_source(a->srcAlphaBlendFactor) ||
                agb_factor_is_dual_source(a->dstAlphaBlendFactor)) {
                snprintf(msg, sizeof(msg),
                         "[agb-icd] pipeline rejected: attachment %u uses SRC1 blend factor "
                         "(no dualSrcBlend)", i);
                icd_log(msg);
                return VK_ERROR_FEATURE_NOT_PRESENT;
            }
        }
    }
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateGraphicsPipelines(
        VkDevice device, VkPipelineCache pipelineCache, uint32_t createInfoCount,
        const VkGraphicsPipelineCreateInfo *pCreateInfos,
        const VkAllocationCallbacks *pAllocator, VkPipeline *pPipelines) {
    agb_icd_device *d = agb_device(device);
    const VkGraphicsPipelineCreateInfo *info;
    agb_pipeline_blob blob;
    agb_rep rep;
    VkResult check;
    int rc;
    (void) pipelineCache;
    (void) pAllocator;
    if (!d || !pCreateInfos || !pPipelines) return VK_ERROR_INITIALIZATION_FAILED;
    if (createInfoCount != 1) return VK_ERROR_INITIALIZATION_FAILED;
    info = &pCreateInfos[0];
    check = agb_validate_graphics_pipeline(info);
    if (check != VK_SUCCESS) return check;

    for (uint32_t s = 0; s < info->stageCount; ++s) {
        const VkPipelineShaderStageCreateInfo *stage = &info->pStages[s];
        uint64_t host = ((agb_icd_object *) stage->module)->host_id;
        if (stage->stage == VK_SHADER_STAGE_VERTEX_BIT) {
            blob.vs = host;
        } else if (stage->stage == VK_SHADER_STAGE_FRAGMENT_BIT) {
            blob.fs = host;
        } else {
            char msg[160];
            snprintf(msg, sizeof(msg),
                     "[agb-icd] pipeline rejected: shader stage 0x%x is not implemented",
                     (unsigned) stage->stage);
            icd_log(msg);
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
    object->recorded_error = VK_SUCCESS;
    return (VkResult) agb_call(&g_instance->client, AGB_OP_CMD_BEGIN, object->host_id,
                               0, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR VkResult VKAPI_CALL vkEndCommandBuffer(VkCommandBuffer commandBuffer) {
    agb_icd_object *object = (agb_icd_object *) commandBuffer;
    VkResult recorded;
    VkResult result;
    if (!object || !g_instance) return VK_ERROR_INITIALIZATION_FAILED;
    recorded = object->recorded_error;
    if (recorded != VK_SUCCESS) {
        char msg[128];
        snprintf(msg, sizeof(msg),
                 "[agb-icd] vkEndCommandBuffer: reporting rejected command (0x%x)",
                 (unsigned) recorded);
        icd_log(msg);
        object->recorded_error = VK_SUCCESS;
        return recorded;
    }
    result = (VkResult) agb_call(&g_instance->client, AGB_OP_CMD_END, object->host_id,
                                 0, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    return result;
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

/* Swapchain images are ordinary host images here: presentation is a copy, so
   PRESENT_SRC_KHR is represented by the last real layout. This keeps every
   layout handed to the host legal for a non-swapchain image. */
static VkImageLayout agb_wire_layout(VkImageLayout layout) {
    if (layout == VK_IMAGE_LAYOUT_PRESENT_SRC_KHR) {
        return VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    }
    return layout;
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
        blob.old_layout = (uint32_t) agb_wire_layout(b->oldLayout);
        blob.new_layout = (uint32_t) agb_wire_layout(b->newLayout);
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
    if (viewportCount != 1 || firstViewport != 0) {
        char msg[128];
        snprintf(msg, sizeof(msg),
                 "[agb-icd] vkCmdSetViewport rejected: first=%u count=%u (no multiViewport)",
                 firstViewport, viewportCount);
        icd_log(msg);
        if (cmd->recorded_error == VK_SUCCESS) cmd->recorded_error = VK_ERROR_FEATURE_NOT_PRESENT;
        return;
    }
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
    if (scissorCount != 1 || firstScissor != 0) {
        char msg[128];
        snprintf(msg, sizeof(msg),
                 "[agb-icd] vkCmdSetScissor rejected: first=%u count=%u (no multiViewport)",
                 firstScissor, scissorCount);
        icd_log(msg);
        if (cmd->recorded_error == VK_SUCCESS) cmd->recorded_error = VK_ERROR_FEATURE_NOT_PRESENT;
        return;
    }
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
    agb_icd_device *d = agb_device(device);
    agb_icd_object *pool = (agb_icd_object *) commandPool;
    if (!d || !pool || pool->kind != AGB_OBJ_CMDPOOL) return VK_ERROR_INITIALIZATION_FAILED;
    return (VkResult) agb_call(&d->instance->client, AGB_OP_CMDPOOL_RESET, pool->host_id,
                               flags, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
}

VKAPI_ATTR VkResult VKAPI_CALL vkResetCommandBuffer(VkCommandBuffer commandBuffer,
                                                    VkCommandBufferResetFlags flags) {
    agb_icd_object *cmd = (agb_icd_object *) commandBuffer;
    if (!g_instance || !cmd || cmd->kind != AGB_OBJ_CMD) return VK_ERROR_INITIALIZATION_FAILED;
    cmd->recorded_error = VK_SUCCESS;
    return (VkResult) agb_call(&g_instance->client, AGB_OP_CMD_RESET, cmd->host_id,
                               flags, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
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
    {
        agb_icd_object *cmd = (agb_icd_object *) pSubmits[0].pCommandBuffers[0];
        if (cmd && cmd->kind == AGB_OBJ_CMD && cmd->recorded_error != VK_SUCCESS) {
            VkResult recorded = cmd->recorded_error;
            char msg[128];
            snprintf(msg, sizeof(msg),
                     "[agb-icd] vkQueueSubmit: command buffer holds error 0x%x",
                     (unsigned) recorded);
            icd_log(msg);
            return recorded;
        }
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

/* -------------------------------------------------------------------- WSI */

#if AGB_HAVE_WSI

static Display *g_wsi_display;
static volatile int g_wsi_busy;

/* Xlib has no per-thread guarantee: caps queries and presents may come from
   different application threads, so every use of our own display is serialised
   with a tiny spinlock (no libpthread in this freestanding build). */
static void wsi_lock(void) {
    while (__sync_lock_test_and_set(&g_wsi_busy, 1)) { }
}

static void wsi_unlock(void) {
    __sync_lock_release(&g_wsi_busy);
}

static Display *wsi_display(void) {
    if (!g_wsi_display) g_wsi_display = XOpenDisplay(NULL);
    return g_wsi_display;
}

static void wsi_geometry(unsigned long window, uint32_t *width, uint32_t *height) {
    Window root = 0;
    int x = 0, y = 0;
    unsigned int w = 0, h = 0, border = 0, depth = 0;
    *width = 0;
    *height = 0;
    wsi_lock();
    if (wsi_display() && XGetGeometry(g_wsi_display, (Drawable) window, &root, &x, &y,
                                      &w, &h, &border, &depth)) {
        *width = w;
        *height = h;
    }
    wsi_unlock();
}

static int wsi_memory_type(uint32_t bits, VkMemoryPropertyFlags want,
                           VkMemoryPropertyFlags avoid) {
    VkPhysicalDeviceMemoryProperties props;
    vkGetPhysicalDeviceMemoryProperties(g_physical, &props);
    for (uint32_t i = 0; i < props.memoryTypeCount; ++i) {
        VkMemoryPropertyFlags flags = props.memoryTypes[i].propertyFlags;
        if (!(bits & (1u << i))) continue;
        if ((flags & want) != want) continue;
        if (avoid && (flags & avoid)) continue;
        return (int) i;
    }
    return -1;
}

/* libX11 is not in the NDK headers: the layout of this struct is fixed by the
   Xlib ABI and matches VkXlibSurfaceCreateInfoKHR's wire layout. */
typedef struct agb_xlib_surface_info {
    VkStructureType sType;
    const void *pNext;
    uint32_t flags;
    Display *dpy;
    unsigned long window;
} agb_xlib_surface_info;

VKAPI_ATTR VkResult VKAPI_CALL vkCreateXlibSurfaceKHR(VkInstance instance,
                                                      const void *pCreateInfo,
                                                      const VkAllocationCallbacks *pAllocator,
                                                      VkSurfaceKHR *pSurface) {
    const agb_xlib_surface_info *info = (const agb_xlib_surface_info *) pCreateInfo;
    agb_icd_surface *surface;
    uint32_t width = 0, height = 0;
    (void) instance;
    (void) pAllocator;
    if (!info || !pSurface) return VK_ERROR_INITIALIZATION_FAILED;
    *pSurface = VK_NULL_HANDLE;
    if (!info->window) return VK_ERROR_INITIALIZATION_FAILED;
    surface = (agb_icd_surface *) malloc(sizeof(*surface));
    if (!surface) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(surface, 0, sizeof(*surface));
    surface->magic = AGB_ICD_MAGIC;
    surface->window = info->window;
    wsi_geometry(surface->window, &width, &height);
    surface->width = (int) width;
    surface->height = (int) height;
    *pSurface = (VkSurfaceKHR) surface;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroySurfaceKHR(VkInstance instance, VkSurfaceKHR surface,
                                               const VkAllocationCallbacks *pAllocator) {
    (void) instance;
    (void) surface;
    (void) pAllocator;
    /* The surface only stores the window id; the X11 connection belongs to the
       guest (Wine) and must not be closed here. */
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetPhysicalDeviceSurfaceSupportKHR(
        VkPhysicalDevice physicalDevice, uint32_t queueFamilyIndex, VkSurfaceKHR surface,
        VkBool32 *pSupported) {
    (void) physicalDevice;
    (void) queueFamilyIndex;
    (void) surface;
    if (!pSupported) return VK_ERROR_INITIALIZATION_FAILED;
    *pSupported = VK_TRUE;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetPhysicalDeviceXlibPresentationSupportKHR(
        VkPhysicalDevice physicalDevice, uint32_t queueFamilyIndex, Display *dpy,
        unsigned long visualId) {
    (void) physicalDevice;
    (void) queueFamilyIndex;
    (void) dpy;
    (void) visualId;
    return VK_TRUE;
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetPhysicalDeviceSurfaceCapabilitiesKHR(
        VkPhysicalDevice physicalDevice, VkSurfaceKHR surface,
        VkSurfaceCapabilitiesKHR *pCapabilities) {
    agb_icd_surface *s = (agb_icd_surface *) surface;
    uint32_t width = 0, height = 0;
    (void) physicalDevice;
    if (!s || !pCapabilities) return VK_ERROR_INITIALIZATION_FAILED;
    wsi_geometry(s->window, &width, &height);
    s->width = (int) width;
    s->height = (int) height;
    memset(pCapabilities, 0, sizeof(*pCapabilities));
    pCapabilities->minImageCount = 2;
    pCapabilities->maxImageCount = AGB_WSI_MAX_IMAGES;
    if (width && height) {
        pCapabilities->currentExtent.width = width;
        pCapabilities->currentExtent.height = height;
    } else {
        pCapabilities->currentExtent.width = 0xFFFFFFFFu;
        pCapabilities->currentExtent.height = 0xFFFFFFFFu;
    }
    pCapabilities->minImageExtent.width = 1;
    pCapabilities->minImageExtent.height = 1;
    pCapabilities->maxImageExtent.width = 4096;
    pCapabilities->maxImageExtent.height = 4096;
    pCapabilities->maxImageArrayLayers = 1;
    pCapabilities->supportedTransforms = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    pCapabilities->currentTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    pCapabilities->supportedCompositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
    pCapabilities->supportedUsageFlags =
        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT |
        VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetPhysicalDeviceSurfaceFormatsKHR(
        VkPhysicalDevice physicalDevice, VkSurfaceKHR surface, uint32_t *pCount,
        VkSurfaceFormatKHR *pFormats) {
    /* B8G8R8A8 matches Xvfb's 32-bit ZPixmap byte order, so the present blit is
       a straight copy and the app's X11 display keeps working. */
    static const VkSurfaceFormatKHR formats[] = {
        { VK_FORMAT_B8G8R8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
        { VK_FORMAT_B8G8R8A8_SRGB, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
    };
    const uint32_t count = (uint32_t) (sizeof(formats) / sizeof(formats[0]));
    (void) physicalDevice;
    (void) surface;
    if (!pCount) return VK_ERROR_INITIALIZATION_FAILED;
    if (!pFormats) {
        *pCount = count;
        return VK_SUCCESS;
    }
    {
        uint32_t n = *pCount < count ? *pCount : count;
        for (uint32_t i = 0; i < n; ++i) pFormats[i] = formats[i];
        *pCount = n;
    }
    return *pCount < count ? VK_INCOMPLETE : VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetPhysicalDeviceSurfacePresentModesKHR(
        VkPhysicalDevice physicalDevice, VkSurfaceKHR surface, uint32_t *pCount,
        VkPresentModeKHR *pModes) {
    (void) physicalDevice;
    (void) surface;
    if (!pCount) return VK_ERROR_INITIALIZATION_FAILED;
    if (!pModes) {
        *pCount = 1;
        return VK_SUCCESS;
    }
    if (*pCount < 1) {
        *pCount = 0;
        return VK_INCOMPLETE;
    }
    pModes[0] = VK_PRESENT_MODE_FIFO_KHR;
    *pCount = 1;
    return VK_SUCCESS;
}

static int wsi_setup_x11(agb_icd_swapchain *sc, unsigned long window) {
    Display *dpy;
    Visual *visual;
    int screen;
    wsi_lock();
    dpy = wsi_display();
    if (!dpy) {
        wsi_unlock();
        return -1;
    }
    screen = XDefaultScreen(dpy);
    visual = XDefaultVisual(dpy, screen);
    sc->x11_display = dpy;
    sc->x11_gc = XCreateGC(dpy, (Drawable) window, 0, NULL);
    sc->pixels = (unsigned char *) malloc((size_t) sc->width * sc->height * 4u);
    if (!sc->x11_gc || !sc->pixels) {
        wsi_unlock();
        return -1;
    }
    memset(sc->pixels, 0, (size_t) sc->width * sc->height * 4u);
    sc->x11_image = XCreateImage(dpy, visual, (unsigned int) XDefaultDepth(dpy, screen),
                                 AGB_X_ZPIXMAP, 0, (char *) sc->pixels,
                                 sc->width, sc->height, 32, (int) sc->width * 4);
    wsi_unlock();
    return sc->x11_image ? 0 : -1;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateSwapchainKHR(
        VkDevice device, const VkSwapchainCreateInfoKHR *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkSwapchainKHR *pSwapchain) {
    agb_icd_device *d = agb_device(device);
    agb_icd_surface *surface;
    agb_icd_swapchain *sc;
    uint32_t count;
    uint64_t bytes;
    VkResult rc;
    (void) pAllocator;
    if (!d || !pCreateInfo || !pSwapchain) return VK_ERROR_INITIALIZATION_FAILED;
    *pSwapchain = VK_NULL_HANDLE;
    surface = (agb_icd_surface *) pCreateInfo->surface;
    if (!surface) return VK_ERROR_INITIALIZATION_FAILED;
    if (pCreateInfo->imageFormat != VK_FORMAT_B8G8R8A8_UNORM &&
        pCreateInfo->imageFormat != VK_FORMAT_B8G8R8A8_SRGB) {
        return VK_ERROR_FORMAT_NOT_SUPPORTED;
    }
    count = pCreateInfo->minImageCount;
    if (count < 2) count = 2;
    if (count > AGB_WSI_MAX_IMAGES) count = AGB_WSI_MAX_IMAGES;
    sc = (agb_icd_swapchain *) malloc(sizeof(*sc));
    if (!sc) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(sc, 0, sizeof(*sc));
    sc->magic = AGB_ICD_MAGIC;
    sc->format = pCreateInfo->imageFormat;
    sc->width = pCreateInfo->imageExtent.width;
    sc->height = pCreateInfo->imageExtent.height;
    if (!sc->width || !sc->height) {
        uint32_t w = 0, h = 0;
        wsi_geometry(surface->window, &w, &h);
        sc->width = w;
        sc->height = h;
    }
    if (!sc->width || !sc->height) {
        free(sc);
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    sc->count = count;

    for (uint32_t i = 0; i < count; ++i) {
        VkImageCreateInfo info;
        VkMemoryRequirements req;
        VkMemoryAllocateInfo alloc;
        int type;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        info.imageType = VK_IMAGE_TYPE_2D;
        info.format = sc->format;
        info.extent.width = sc->width;
        info.extent.height = sc->height;
        info.extent.depth = 1;
        info.mipLevels = 1;
        info.arrayLayers = 1;
        info.samples = VK_SAMPLE_COUNT_1_BIT;
        info.tiling = VK_IMAGE_TILING_OPTIMAL;
        info.usage = pCreateInfo->imageUsage | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        rc = vkCreateImage(device, &info, NULL, &sc->images[i]);
        if (rc != VK_SUCCESS) goto fail;
        vkGetImageMemoryRequirements(device, sc->images[i], &req);
        type = wsi_memory_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, 0);
        if (type < 0) { rc = VK_ERROR_OUT_OF_DEVICE_MEMORY; goto fail; }
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        alloc.allocationSize = req.size;
        alloc.memoryTypeIndex = (uint32_t) type;
        rc = vkAllocateMemory(device, &alloc, NULL, &sc->image_memory[i]);
        if (rc != VK_SUCCESS) goto fail;
        rc = vkBindImageMemory(device, sc->images[i], sc->image_memory[i], 0);
        if (rc != VK_SUCCESS) goto fail;
    }

    bytes = (uint64_t) sc->width * sc->height * 4u;
    {
        VkBufferCreateInfo info;
        VkMemoryRequirements req;
        VkMemoryAllocateInfo alloc;
        int type;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        info.size = bytes;
        info.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        rc = vkCreateBuffer(device, &info, NULL, &sc->readback);
        if (rc != VK_SUCCESS) goto fail;
        vkGetBufferMemoryRequirements(device, sc->readback, &req);
        type = wsi_memory_type(req.memoryTypeBits,
                               VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                               VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
        if (type < 0) { rc = VK_ERROR_OUT_OF_DEVICE_MEMORY; goto fail; }
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        alloc.allocationSize = req.size;
        alloc.memoryTypeIndex = (uint32_t) type;
        rc = vkAllocateMemory(device, &alloc, NULL, &sc->readback_memory);
        if (rc != VK_SUCCESS) goto fail;
        rc = vkBindBufferMemory(device, sc->readback, sc->readback_memory, 0);
        if (rc != VK_SUCCESS) goto fail;
    }

    {
        VkCommandPoolCreateInfo info;
        VkCommandBufferAllocateInfo alloc;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        info.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        rc = vkCreateCommandPool(device, &info, NULL, &sc->pool);
        if (rc != VK_SUCCESS) goto fail;
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        alloc.commandPool = sc->pool;
        alloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        alloc.commandBufferCount = 1;
        rc = vkAllocateCommandBuffers(device, &alloc, &sc->cmd);
        if (rc != VK_SUCCESS) goto fail;
    }

    sc->window = 0;
    if (wsi_setup_x11(sc, surface->window) != 0) {
        rc = VK_ERROR_INITIALIZATION_FAILED;
        goto fail;
    }
    sc->window = surface->window;
    *pSwapchain = (VkSwapchainKHR) sc;
    return VK_SUCCESS;

fail:
    vkDestroySwapchainKHR(device, (VkSwapchainKHR) sc, NULL);
    return rc;
}

VKAPI_ATTR void VKAPI_CALL vkDestroySwapchainKHR(VkDevice device, VkSwapchainKHR swapchain,
                                                 const VkAllocationCallbacks *pAllocator) {
    agb_icd_swapchain *sc = (agb_icd_swapchain *) swapchain;
    (void) pAllocator;
    if (!sc || sc->magic != AGB_ICD_MAGIC) return;
    if (sc->frames) {
        char line[256];
        uint64_t n = sc->frames;
        snprintf(line, sizeof(line),
                 "[agb-wsi] present stats: frames=%llu bytes=%llu wait_ms=%llu "
                 "blit_ms=%llu download_ms=%llu xput_ms=%llu",
                 (unsigned long long) n,
                 (unsigned long long) sc->present_bytes,
                 (unsigned long long) (sc->wait_ns / 1000000ull),
                 (unsigned long long) (sc->blit_ns / 1000000ull),
                 (unsigned long long) (sc->download_ns / 1000000ull),
                 (unsigned long long) (sc->xput_ns / 1000000ull));
        icd_log(line);
    }
    for (uint32_t i = 0; i < AGB_WSI_MAX_IMAGES; ++i) {
        if (sc->image_memory[i]) vkFreeMemory(device, sc->image_memory[i], NULL);
        if (sc->images[i]) vkDestroyImage(device, sc->images[i], NULL);
    }
    if (sc->readback_memory) vkFreeMemory(device, sc->readback_memory, NULL);
    if (sc->readback) vkDestroyBuffer(device, sc->readback, NULL);
    if (sc->pool) vkDestroyCommandPool(device, sc->pool, NULL);
    if (sc->x11_display) {
        wsi_lock();
        if (sc->x11_gc) XFreeGC((Display *) sc->x11_display, (GC) sc->x11_gc);
        if (sc->x11_image) XFree(sc->x11_image);
        wsi_unlock();
    }
    free(sc->pixels);
    sc->magic = 0;
    free(sc);
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetSwapchainImagesKHR(VkDevice device, VkSwapchainKHR swapchain,
                                                       uint32_t *pCount, VkImage *pImages) {
    agb_icd_swapchain *sc = (agb_icd_swapchain *) swapchain;
    (void) device;
    if (!sc || !pCount) return VK_ERROR_INITIALIZATION_FAILED;
    if (!pImages) {
        *pCount = sc->count;
        return VK_SUCCESS;
    }
    {
        uint32_t n = *pCount < sc->count ? *pCount : sc->count;
        for (uint32_t i = 0; i < n; ++i) pImages[i] = sc->images[i];
        *pCount = n;
    }
    return *pCount < sc->count ? VK_INCOMPLETE : VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkAcquireNextImageKHR(VkDevice device, VkSwapchainKHR swapchain,
                                                     uint64_t timeout, VkSemaphore semaphore,
                                                     VkFence fence, uint32_t *pImageIndex) {
    agb_icd_swapchain *sc = (agb_icd_swapchain *) swapchain;
    uint64_t semaphore_id = 0, fence_id = 0;
    if (!sc || !pImageIndex) return VK_ERROR_INITIALIZATION_FAILED;
    if (semaphore) semaphore_id = ((agb_icd_object *) semaphore)->host_id;
    if (fence) fence_id = ((agb_icd_object *) fence)->host_id;
    *pImageIndex = sc->next % sc->count;
    sc->next = (sc->next + 1) % sc->count;
    /* The image is always ready here (frames are serialised in present), but
       the caller's semaphore/fence must still be signalled: apps wait on them
       before submitting the frame that renders into this image. */
    if (semaphore_id || fence_id) {
        (void) agb_call(&g_instance->client, AGB_OP_SEMAPHORE_SIGNAL,
                        semaphore_id, fence_id, 0, 0, 0, 0, NULL, 0, NULL, NULL, 0);
    }
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueuePresentKHR(VkQueue queue, const VkPresentInfoKHR *pInfo) {
    agb_icd_swapchain *sc;
    uint32_t index;
    uint64_t t_wait, t_blit, t_download, t_xput;
    VkImageMemoryBarrier barrier;
    VkBufferImageCopy region;
    VkCommandBufferBeginInfo begin;
    VkSubmitInfo submit;
    VkFenceCreateInfo fence_info;
    VkFence fence = VK_NULL_HANDLE;
    VkResult rc;
    if (!pInfo || pInfo->swapchainCount != 1 || !pInfo->pSwapchains || !pInfo->pImageIndices) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    sc = (agb_icd_swapchain *) pInfo->pSwapchains[0];
    if (!sc || sc->magic != AGB_ICD_MAGIC) return VK_ERROR_INITIALIZATION_FAILED;
    index = pInfo->pImageIndices[0];
    if (index >= sc->count) return VK_ERROR_OUT_OF_DATE_KHR;

    /* The frame's commands were submitted to this queue (or a queue of the same
       device): serialise before reading the image back. */
    t_wait = agb_now_ns();
    rc = vkQueueWaitIdle(queue);
    sc->wait_ns += agb_now_ns() - t_wait;
    if (rc != VK_SUCCESS) return rc;
    t_blit = agb_now_ns();
    rc = vkResetCommandBuffer(sc->cmd, 0);
    if (rc != VK_SUCCESS) return rc;
    memset(&begin, 0, sizeof(begin));
    begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    rc = vkBeginCommandBuffer(sc->cmd, &begin);
    if (rc != VK_SUCCESS) return rc;

    memset(&barrier, 0, sizeof(barrier));
    barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    barrier.oldLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    barrier.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    barrier.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    barrier.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    barrier.image = sc->images[index];
    barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    barrier.subresourceRange.levelCount = 1;
    barrier.subresourceRange.layerCount = 1;
    vkCmdPipelineBarrier(sc->cmd, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                         VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &barrier);

    memset(&region, 0, sizeof(region));
    region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.imageSubresource.layerCount = 1;
    region.imageExtent.width = sc->width;
    region.imageExtent.height = sc->height;
    region.imageExtent.depth = 1;
    vkCmdCopyImageToBuffer(sc->cmd, sc->images[index], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                           sc->readback, 1, &region);

    memset(&barrier, 0, sizeof(barrier));
    barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    barrier.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    barrier.newLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    barrier.srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    barrier.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    barrier.image = sc->images[index];
    barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    barrier.subresourceRange.levelCount = 1;
    barrier.subresourceRange.layerCount = 1;
    vkCmdPipelineBarrier(sc->cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, 0,
                         0, NULL, 0, NULL, 1, &barrier);
    rc = vkEndCommandBuffer(sc->cmd);
    if (rc != VK_SUCCESS) return rc;

    memset(&fence_info, 0, sizeof(fence_info));
    fence_info.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    rc = vkCreateFence(g_device_token, &fence_info, NULL, &fence);
    if (rc != VK_SUCCESS) return rc;
    memset(&submit, 0, sizeof(submit));
    submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &sc->cmd;
    rc = vkQueueSubmit(queue, 1, &submit, fence);
    if (rc == VK_SUCCESS) rc = vkWaitForFences(g_device_token, 1, &fence, VK_TRUE, 5000000000ull);
    vkDestroyFence(g_device_token, fence, NULL);
    if (rc != VK_SUCCESS) return rc;
    sc->blit_ns += agb_now_ns() - t_blit;

    /* Pull the frame into the X11 buffer and blit it into the window. */
    t_download = agb_now_ns();
    rc = (VkResult) agb_download(&g_instance->client,
                                 ((agb_icd_object *) sc->readback_memory)->host_id, 0,
                                 sc->pixels,
                                 (uint64_t) sc->width * sc->height * 4u);
    sc->download_ns += agb_now_ns() - t_download;
    if (rc != VK_SUCCESS) return rc;
    t_xput = agb_now_ns();
    wsi_lock();
    if (sc->x11_display && sc->x11_gc && sc->x11_image) {
        XPutImage((Display *) sc->x11_display, (Drawable) sc->window, (GC) sc->x11_gc,
                  (XImage *) sc->x11_image, 0, 0, 0, 0, sc->width, sc->height);
        XFlush((Display *) sc->x11_display);
    }
    wsi_unlock();
    sc->xput_ns += agb_now_ns() - t_xput;
    sc->frames += 1;
    sc->present_bytes += (uint64_t) sc->width * sc->height * 4u;
    return VK_SUCCESS;
}

#else /* !AGB_HAVE_WSI: no platform surface on this architecture. */

VKAPI_ATTR VkResult VKAPI_CALL vkCreateXlibSurfaceKHR(VkInstance instance,
                                                      const void *pCreateInfo,
                                                      const VkAllocationCallbacks *pAllocator,
                                                      VkSurfaceKHR *pSurface) {
    (void) instance;
    (void) pCreateInfo;
    (void) pAllocator;
    if (pSurface) *pSurface = VK_NULL_HANDLE;
    return VK_ERROR_FEATURE_NOT_PRESENT;
}

#endif /* AGB_HAVE_WSI */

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
#if AGB_HAVE_WSI
    AGB_FN(vkCreateXlibSurfaceKHR),
    AGB_FN(vkDestroySurfaceKHR),
    AGB_FN(vkGetPhysicalDeviceSurfaceSupportKHR),
    AGB_FN(vkGetPhysicalDeviceXlibPresentationSupportKHR),
    AGB_FN(vkGetPhysicalDeviceSurfaceCapabilitiesKHR),
    AGB_FN(vkGetPhysicalDeviceSurfaceFormatsKHR),
    AGB_FN(vkGetPhysicalDeviceSurfacePresentModesKHR),
    AGB_FN(vkCreateSwapchainKHR),
    AGB_FN(vkDestroySwapchainKHR),
    AGB_FN(vkGetSwapchainImagesKHR),
    AGB_FN(vkAcquireNextImageKHR),
    AGB_FN(vkQueuePresentKHR),
#endif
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
