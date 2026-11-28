/*
 * AndroidPC Adaptive Graphics Bridge (AGB) - native Vulkan capability probe.
 *
 * Queries Android's OWN libvulkan.so (bionic), never Mesa/PRoot, and emits a
 * flat, line-based capability profile that the Kotlin side parses into a
 * persistent, versioned profile.
 *
 * Design rules:
 *  - Only call entry points the driver actually advertises: Vulkan 1.1/1.2/1.3
 *    structures are chained only when the physical device reports that core
 *    version, and vkGetPhysicalDeviceFeatures2/Properties2 are resolved through
 *    vkGetInstanceProcAddr instead of being linked directly.
 *  - Never invent capabilities. Every flag printed is read from the driver.
 *  - Bounded output so a hostile/broken ICD cannot flood JNI.
 */
#include <jni.h>
#include <vulkan/vulkan.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <ctype.h>

#define AGB_OUT_CAP 24576
#define AGB_MAX_EXT 256
#define AGB_MAX_EXT_NAME 96
#define AGB_PROFILER_VERSION 1

typedef struct {
    char buf[AGB_OUT_CAP];
    size_t len;
    int truncated;
} agb_out;

static void agb_line(agb_out *o, const char *fmt, ...) {
    if (o->truncated) return;
    if (o->len + 2 >= sizeof(o->buf)) { o->truncated = 1; return; }
    va_list args;
    va_start(args, fmt);
    int written = vsnprintf(o->buf + o->len, sizeof(o->buf) - o->len - 1, fmt, args);
    va_end(args);
    if (written < 0) { o->truncated = 1; return; }
    if ((size_t) written >= sizeof(o->buf) - o->len - 1) { o->truncated = 1; return; }
    o->len += (size_t) written;
    o->buf[o->len++] = '\n';
    o->buf[o->len] = 0;
}

static void agb_bool(agb_out *o, const char *key, VkBool32 value) {
    agb_line(o, "%s=%d", key, value ? 1 : 0);
}

static void agb_u32(agb_out *o, const char *key, unsigned value) {
    agb_line(o, "%s=%u", key, value);
}

static void agb_size(agb_out *o, const char *key, unsigned long long value) {
    agb_line(o, "%s=%llu", key, value);
}

/** Hex-format a byte array of VK_UUID_SIZE, or "-" when all zeros. */
static void agb_uuid(agb_out *o, const char *key, const uint8_t uuid[VK_UUID_SIZE]) {
    int all_zero = 1;
    for (unsigned i = 0; i < VK_UUID_SIZE; ++i) {
        if (uuid[i]) { all_zero = 0; break; }
    }
    if (all_zero) { agb_line(o, "%s=-", key); return; }
    char hex[VK_UUID_SIZE * 2 + 1];
    for (unsigned i = 0; i < VK_UUID_SIZE; ++i)
        snprintf(hex + i * 2, 3, "%02x", uuid[i]);
    agb_line(o, "%s=%s", key, hex);
}

static int agb_has_software_name(const char *s) {
    char lower[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE + 1];
    size_t n = strlen(s);
    if (n > VK_MAX_PHYSICAL_DEVICE_NAME_SIZE) n = VK_MAX_PHYSICAL_DEVICE_NAME_SIZE;
    for (size_t i = 0; i < n; ++i) lower[i] = (char) tolower((unsigned char) s[i]);
    lower[n] = 0;
    return strstr(lower, "llvmpipe") || strstr(lower, "lavapipe") ||
           strstr(lower, "softpipe") || strstr(lower, "swrast") ||
           strstr(lower, "swiftshader") || strstr(lower, "software") ||
           strstr(lower, "virgl");
}

/** Extension names go through a strict whitelist so k=v parsing stays trivial. */
static int agb_name_ok(const char *s) {
    if (!s || !*s) return 0;
    for (const char *p = s; *p; ++p) {
        if (!isalnum((unsigned char) *p) && *p != '_') return 0;
    }
    return 1;
}

static int agb_has_ext(const char names[AGB_MAX_EXT][AGB_MAX_EXT_NAME], uint32_t count, const char *name) {
    for (uint32_t i = 0; i < count; ++i) {
        if (strcmp(names[i], name) == 0) return 1;
    }
    return 0;
}

static int agb_format_supported(VkPhysicalDevice device, VkFormat format) {
    VkFormatProperties props;
    memset(&props, 0, sizeof(props));
    vkGetPhysicalDeviceFormatProperties(device, format, &props);
    // Any usable path (sampled/blit/attachment) means the GPU understands it.
    return (props.optimalTilingFeatures | props.linearTilingFeatures | props.bufferFeatures) != 0;
}

static void agb_emit_limits(agb_out *o, const VkPhysicalDeviceLimits *l) {
    agb_u32(o, "limit.maxImageDimension1D", l->maxImageDimension1D);
    agb_u32(o, "limit.maxImageDimension2D", l->maxImageDimension2D);
    agb_u32(o, "limit.maxImageDimension3D", l->maxImageDimension3D);
    agb_u32(o, "limit.maxImageDimensionCube", l->maxImageDimensionCube);
    agb_u32(o, "limit.maxImageArrayLayers", l->maxImageArrayLayers);
    agb_u32(o, "limit.maxComputeWorkGroupInvocations", l->maxComputeWorkGroupInvocations);
    agb_u32(o, "limit.maxComputeWorkGroupSizeX", l->maxComputeWorkGroupSize[0]);
    agb_u32(o, "limit.maxComputeWorkGroupSizeY", l->maxComputeWorkGroupSize[1]);
    agb_u32(o, "limit.maxComputeWorkGroupSizeZ", l->maxComputeWorkGroupSize[2]);
    agb_u32(o, "limit.maxComputeWorkGroupCountX", l->maxComputeWorkGroupCount[0]);
    agb_u32(o, "limit.maxComputeSharedMemorySize", l->maxComputeSharedMemorySize);
    agb_size(o, "limit.maxStorageBufferRange", (unsigned long long) l->maxStorageBufferRange);
    agb_u32(o, "limit.maxUniformBufferRange", l->maxUniformBufferRange);
    agb_u32(o, "limit.maxPushConstantsSize", l->maxPushConstantsSize);
    agb_u32(o, "limit.maxPerStageDescriptorSamplers", l->maxPerStageDescriptorSamplers);
    agb_u32(o, "limit.maxPerStageDescriptorStorageBuffers", l->maxPerStageDescriptorStorageBuffers);
    agb_u32(o, "limit.maxDescriptorSetStorageBuffers", l->maxDescriptorSetStorageBuffers);
    agb_u32(o, "limit.maxVertexInputAttributes", l->maxVertexInputAttributes);
    agb_u32(o, "limit.maxVertexInputBindings", l->maxVertexInputBindings);
    agb_u32(o, "limit.maxFramebufferWidth", l->maxFramebufferWidth);
    agb_u32(o, "limit.maxFramebufferHeight", l->maxFramebufferHeight);
    agb_u32(o, "limit.maxColorAttachments", l->maxColorAttachments);
    agb_u32(o, "limit.maxSamplerAnisotropy", (unsigned) l->maxSamplerAnisotropy);
    agb_u32(o, "limit.maxMemoryAllocationCount", l->maxMemoryAllocationCount);
    agb_size(o, "limit.bufferImageGranularity", (unsigned long long) l->bufferImageGranularity);
    agb_u32(o, "limit.maxClipDistances", l->maxClipDistances);
    agb_u32(o, "limit.maxViewports", l->maxViewports);
    agb_u32(o, "limit.maxViewportDimensionsX", l->maxViewportDimensions[0]);
    agb_u32(o, "limit.maxViewportDimensionsY", l->maxViewportDimensions[1]);
}

static void agb_emit_core_features(agb_out *o, const VkPhysicalDeviceFeatures *f) {
    agb_bool(o, "feature.geometryShader", f->geometryShader);
    agb_bool(o, "feature.tessellationShader", f->tessellationShader);
    agb_bool(o, "feature.depthClamp", f->depthClamp);
    agb_bool(o, "feature.fillModeNonSolid", f->fillModeNonSolid);
    agb_bool(o, "feature.wideLines", f->wideLines);
    agb_bool(o, "feature.largePoints", f->largePoints);
    agb_bool(o, "feature.dualSrcBlend", f->dualSrcBlend);
    agb_bool(o, "feature.logicOp", f->logicOp);
    agb_bool(o, "feature.multiDrawIndirect", f->multiDrawIndirect);
    agb_bool(o, "feature.drawIndirectFirstInstance", f->drawIndirectFirstInstance);
    agb_bool(o, "feature.depthBiasClamp", f->depthBiasClamp);
    agb_bool(o, "feature.fragmentStoresAndAtomics", f->fragmentStoresAndAtomics);
    agb_bool(o, "feature.shaderImageGatherExtended", f->shaderImageGatherExtended);
    agb_bool(o, "feature.shaderStorageImageExtendedFormats", f->shaderStorageImageExtendedFormats);
    agb_bool(o, "feature.shaderStorageImageMultisample", f->shaderStorageImageMultisample);
    agb_bool(o, "feature.shaderStorageImageReadWithoutFormat", f->shaderStorageImageReadWithoutFormat);
    agb_bool(o, "feature.shaderStorageImageWriteWithoutFormat", f->shaderStorageImageWriteWithoutFormat);
    agb_bool(o, "feature.shaderUniformBufferArrayDynamicIndexing", f->shaderUniformBufferArrayDynamicIndexing);
    agb_bool(o, "feature.shaderSampledImageArrayDynamicIndexing", f->shaderSampledImageArrayDynamicIndexing);
    agb_bool(o, "feature.shaderStorageBufferArrayDynamicIndexing", f->shaderStorageBufferArrayDynamicIndexing);
    agb_bool(o, "feature.shaderStorageImageArrayDynamicIndexing", f->shaderStorageImageArrayDynamicIndexing);
    agb_bool(o, "feature.shaderClipDistance", f->shaderClipDistance);
    agb_bool(o, "feature.shaderCullDistance", f->shaderCullDistance);
    agb_bool(o, "feature.shaderFloat64", f->shaderFloat64);
    agb_bool(o, "feature.shaderInt64", f->shaderInt64);
    agb_bool(o, "feature.shaderInt16", f->shaderInt16);
    agb_bool(o, "feature.occlusionQueryPrecise", f->occlusionQueryPrecise);
    agb_bool(o, "feature.pipelineStatisticsQuery", f->pipelineStatisticsQuery);
    agb_bool(o, "feature.vertexPipelineStoresAndAtomics", f->vertexPipelineStoresAndAtomics);
    agb_bool(o, "feature.textureCompressionETC2", f->textureCompressionETC2);
    agb_bool(o, "feature.textureCompressionASTC_LDR", f->textureCompressionASTC_LDR);
    agb_bool(o, "feature.textureCompressionBC", f->textureCompressionBC);
    agb_bool(o, "feature.samplerAnisotropy", f->samplerAnisotropy);
    agb_bool(o, "feature.shaderTessellationAndGeometryPointSize", f->shaderTessellationAndGeometryPointSize);
    agb_bool(o, "feature.sparseBinding", f->sparseBinding);
}

static void agb_emit_formats(agb_out *o, VkPhysicalDevice device) {
    struct { VkFormat format; const char *name; } formats[] = {
        { VK_FORMAT_R8G8B8A8_UNORM, "R8G8B8A8_UNORM" },
        { VK_FORMAT_R8G8B8A8_SRGB, "R8G8B8A8_SRGB" },
        { VK_FORMAT_B8G8R8A8_UNORM, "B8G8R8A8_UNORM" },
        { VK_FORMAT_A2B10G10R10_UNORM_PACK32, "A2B10G10R10_UNORM_PACK32" },
        { VK_FORMAT_D24_UNORM_S8_UINT, "D24_UNORM_S8_UINT" },
        { VK_FORMAT_D32_SFLOAT_S8_UINT, "D32_SFLOAT_S8_UINT" },
        { VK_FORMAT_R16G16B16A16_SFLOAT, "R16G16B16A16_SFLOAT" },
        { VK_FORMAT_R16G16B16A16_UNORM, "R16G16B16A16_UNORM" },
        { VK_FORMAT_R32G32B32A32_SFLOAT, "R32G32B32A32_SFLOAT" },
        { VK_FORMAT_R32G32_SFLOAT, "R32G32_SFLOAT" },
        { VK_FORMAT_B10G11R11_UFLOAT_PACK32, "B10G11R11_UFLOAT_PACK32" },
        { VK_FORMAT_E5B9G9R9_UFLOAT_PACK32, "E5B9G9R9_UFLOAT_PACK32" },
        { VK_FORMAT_BC1_RGBA_UNORM_BLOCK, "BC1_RGBA_UNORM_BLOCK" },
        { VK_FORMAT_BC3_UNORM_BLOCK, "BC3_UNORM_BLOCK" },
        { VK_FORMAT_BC5_UNORM_BLOCK, "BC5_UNORM_BLOCK" },
        { VK_FORMAT_BC7_UNORM_BLOCK, "BC7_UNORM_BLOCK" },
        { VK_FORMAT_ASTC_4x4_UNORM_BLOCK, "ASTC_4x4_UNORM_BLOCK" },
        { VK_FORMAT_ASTC_8x8_UNORM_BLOCK, "ASTC_8x8_UNORM_BLOCK" },
        { VK_FORMAT_ETC2_R8G8B8_UNORM_BLOCK, "ETC2_R8G8B8_UNORM_BLOCK" },
        { VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK, "ETC2_R8G8B8A8_UNORM_BLOCK" },
    };
    for (size_t i = 0; i < sizeof(formats) / sizeof(formats[0]); ++i) {
        char key[64];
        snprintf(key, sizeof(key), "format.%s", formats[i].name);
        agb_bool(o, key, agb_format_supported(device, formats[i].format) ? VK_TRUE : VK_FALSE);
    }
}

JNIEXPORT jstring JNICALL
Java_com_harvey_pcruntimeparaandroid_data_graphics_AgbVulkanProfiler_runNative(
        JNIEnv *env, jobject receiver) {
    (void) receiver;
    agb_out out;
    out.len = 0;
    out.truncated = 0;
    out.buf[0] = 0;

    agb_line(&out, "AGB=%d", AGB_PROFILER_VERSION);

    VkApplicationInfo app = {0};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "AndroidPC AGB capability profiler";
    app.applicationVersion = AGB_PROFILER_VERSION;
    app.apiVersion = VK_API_VERSION_1_1; // Request 1.1; fall back to 1.0 if refused.

    const char *instance_exts[] = { VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME };
    VkInstanceCreateInfo create = {0};
    create.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    create.pApplicationInfo = &app;
    create.enabledExtensionCount = 1;
    create.ppEnabledExtensionNames = instance_exts;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult rc = vkCreateInstance(&create, NULL, &instance);
    if (rc != VK_SUCCESS) {
        app.apiVersion = VK_API_VERSION_1_0;
        create.enabledExtensionCount = 0;
        create.ppEnabledExtensionNames = NULL;
        rc = vkCreateInstance(&create, NULL, &instance);
    }
    if (rc != VK_SUCCESS) {
        agb_line(&out, "status=ERROR_INSTANCE");
        agb_line(&out, "error=%d", (int) rc);
        return (*env)->NewStringUTF(env, out.buf);
    }

    uint32_t count = 0;
    rc = vkEnumeratePhysicalDevices(instance, &count, NULL);
    if (rc != VK_SUCCESS || count == 0) {
        agb_line(&out, "status=NO_DEVICE");
        agb_line(&out, "error=%d", (int) rc);
        vkDestroyInstance(instance, NULL);
        return (*env)->NewStringUTF(env, out.buf);
    }
    if (count > 8) count = 8;
    VkPhysicalDevice devices[8] = {0};
    rc = vkEnumeratePhysicalDevices(instance, &count, devices);
    if (rc != VK_SUCCESS && rc != VK_INCOMPLETE) {
        agb_line(&out, "status=ERROR_ENUMERATE");
        vkDestroyInstance(instance, NULL);
        return (*env)->NewStringUTF(env, out.buf);
    }

    VkPhysicalDevice device = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties props;
    memset(&props, 0, sizeof(props));
    int skipped_software = 0;
    int skipped_non_physical = 0;
    for (uint32_t i = 0; i < count; ++i) {
        VkPhysicalDeviceProperties candidate;
        memset(&candidate, 0, sizeof(candidate));
        vkGetPhysicalDeviceProperties(devices[i], &candidate);
        if (candidate.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU ||
            agb_has_software_name(candidate.deviceName)) {
            skipped_software++;
            continue;
        }
        if (candidate.deviceType != VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU &&
            candidate.deviceType != VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
            skipped_non_physical++;
            if (device == VK_NULL_HANDLE) { device = devices[i]; props = candidate; }
            continue;
        }
        device = devices[i];
        props = candidate;
        break;
    }
    agb_u32(&out, "devices.total", count);
    agb_u32(&out, "devices.software", (unsigned) skipped_software);
    agb_u32(&out, "devices.other", (unsigned) skipped_non_physical);
    if (device == VK_NULL_HANDLE) {
        agb_line(&out, "status=NO_HARDWARE_DEVICE");
        vkDestroyInstance(instance, NULL);
        return (*env)->NewStringUTF(env, out.buf);
    }
    agb_line(&out, "status=PROFILED");

    char name[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE + 1];
    snprintf(name, sizeof(name), "%s", props.deviceName);
    for (char *p = name; *p; ++p) {
        if (*p == '=' || *p == '\n' || *p == '\r' || (unsigned char) *p > 126) *p = '_';
    }
    agb_line(&out, "device.name=%s", name);
    agb_u32(&out, "device.type", (unsigned) props.deviceType);
    agb_line(&out, "device.vendor=0x%04X", (unsigned) props.vendorID);
    agb_line(&out, "device.id=0x%04X", (unsigned) props.deviceID);
    agb_line(&out, "device.api=%u.%u.%u", VK_VERSION_MAJOR(props.apiVersion),
             VK_VERSION_MINOR(props.apiVersion), VK_VERSION_PATCH(props.apiVersion));
    agb_line(&out, "device.driverVersion=0x%08X", (unsigned) props.driverVersion);
    agb_u32(&out, "device.maxComputeSharedMemory", props.limits.maxComputeSharedMemorySize);
    agb_bool(&out, "device.hostUnifiedMemory", props.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU);
    agb_emit_limits(&out, &props.limits);

    // ---- capability entry points, resolved dynamically -------------------
    PFN_vkGetPhysicalDeviceFeatures2 pfn_features2 =
            (PFN_vkGetPhysicalDeviceFeatures2) vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceFeatures2");
    if (!pfn_features2) {
        pfn_features2 = (PFN_vkGetPhysicalDeviceFeatures2) vkGetInstanceProcAddr(
                instance, "vkGetPhysicalDeviceFeatures2KHR");
    }
    PFN_vkGetPhysicalDeviceProperties2 pfn_properties2 =
            (PFN_vkGetPhysicalDeviceProperties2) vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceProperties2");
    if (!pfn_properties2) {
        pfn_properties2 = (PFN_vkGetPhysicalDeviceProperties2) vkGetInstanceProcAddr(
                instance, "vkGetPhysicalDeviceProperties2KHR");
    }
    const uint32_t api11 = VK_VERSION_MAJOR(props.apiVersion) > 1 ||
            (VK_VERSION_MAJOR(props.apiVersion) == 1 && VK_VERSION_MINOR(props.apiVersion) >= 1);
    const uint32_t api12 = VK_VERSION_MAJOR(props.apiVersion) > 1 ||
            (VK_VERSION_MAJOR(props.apiVersion) == 1 && VK_VERSION_MINOR(props.apiVersion) >= 2);
    const uint32_t api13 = VK_VERSION_MAJOR(props.apiVersion) > 1 ||
            (VK_VERSION_MAJOR(props.apiVersion) == 1 && VK_VERSION_MINOR(props.apiVersion) >= 3);

    // ---- device extensions ------------------------------------------------
    static char ext_names[AGB_MAX_EXT][AGB_MAX_EXT_NAME];
    uint32_t ext_count = 0;
    uint32_t available = 0;
    if (vkEnumerateDeviceExtensionProperties(device, NULL, &available, NULL) == VK_SUCCESS && available) {
        if (available > 512) available = 512;
        VkExtensionProperties *list = (VkExtensionProperties *) calloc(available, sizeof(VkExtensionProperties));
        if (list) {
            uint32_t written = available;
            if (vkEnumerateDeviceExtensionProperties(device, NULL, &written, list) == VK_SUCCESS ||
                written > 0) {
                for (uint32_t i = 0; i < written && ext_count < AGB_MAX_EXT; ++i) {
                    if (!agb_name_ok(list[i].extensionName)) continue;
                    snprintf(ext_names[ext_count], AGB_MAX_EXT_NAME, "%s", list[i].extensionName);
                    ext_count++;
                }
            }
            free(list);
        }
    }
    agb_u32(&out, "extensions.count", ext_count);
    for (uint32_t i = 0; i < ext_count; ++i) {
        agb_line(&out, "ext.%s=1", ext_names[i]);
    }

    // ---- queue families ---------------------------------------------------
    uint32_t queue_count = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(device, &queue_count, NULL);
    if (queue_count > 16) queue_count = 16;
    VkQueueFamilyProperties queues[16];
    memset(queues, 0, sizeof(queues));
    if (queue_count) vkGetPhysicalDeviceQueueFamilyProperties(device, &queue_count, queues);
    agb_u32(&out, "queue.count", queue_count);
    for (uint32_t i = 0; i < queue_count; ++i) {
        char key[48];
        snprintf(key, sizeof(key), "queue.%u.flags", i);
        agb_line(&out, "%s=0x%02X", key, (unsigned) queues[i].queueFlags);
        snprintf(key, sizeof(key), "queue.%u.count", i);
        agb_u32(&out, key, queues[i].queueCount);
        snprintf(key, sizeof(key), "queue.%u.timestampBits", i);
        agb_u32(&out, key, queues[i].timestampValidBits);
        snprintf(key, sizeof(key), "queue.%u.graphics", i);
        agb_bool(&out, key, (queues[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) && queues[i].queueCount);
        snprintf(key, sizeof(key), "queue.%u.compute", i);
        agb_bool(&out, key, (queues[i].queueFlags & VK_QUEUE_COMPUTE_BIT) && queues[i].queueCount);
        snprintf(key, sizeof(key), "queue.%u.transfer", i);
        agb_bool(&out, key, (queues[i].queueFlags & VK_QUEUE_TRANSFER_BIT) && queues[i].queueCount);
    }

    // ---- memory -----------------------------------------------------------
    VkPhysicalDeviceMemoryProperties memory;
    memset(&memory, 0, sizeof(memory));
    vkGetPhysicalDeviceMemoryProperties(device, &memory);
    agb_u32(&out, "memory.heapCount", memory.memoryHeapCount);
    for (uint32_t i = 0; i < memory.memoryHeapCount && i < 8; ++i) {
        char key[48];
        snprintf(key, sizeof(key), "memory.heap.%u.size", i);
        agb_size(&out, key, (unsigned long long) memory.memoryHeaps[i].size);
        snprintf(key, sizeof(key), "memory.heap.%u.flags", i);
        agb_line(&out, "%s=0x%02X", key, (unsigned) memory.memoryHeaps[i].flags);
    }
    agb_u32(&out, "memory.typeCount", memory.memoryTypeCount);
    for (uint32_t i = 0; i < memory.memoryTypeCount && i < 16; ++i) {
        char key[48];
        snprintf(key, sizeof(key), "memory.type.%u.heap", i);
        agb_u32(&out, key, memory.memoryTypes[i].heapIndex);
        snprintf(key, sizeof(key), "memory.type.%u.flags", i);
        agb_line(&out, "%s=0x%02X", key, (unsigned) memory.memoryTypes[i].propertyFlags);
    }

    // ---- core 1.0 features ------------------------------------------------
    VkPhysicalDeviceFeatures features;
    memset(&features, 0, sizeof(features));
    vkGetPhysicalDeviceFeatures(device, &features);
    agb_emit_core_features(&out, &features);

    // ---- 1.1+ features/properties ----------------------------------------
    if (api11 && pfn_features2) {
        VkPhysicalDeviceVulkan11Features f11;
        memset(&f11, 0, sizeof(f11));
        f11.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES;

        VkPhysicalDeviceVulkan12Features f12;
        memset(&f12, 0, sizeof(f12));
        f12.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES;

        VkPhysicalDeviceVulkan13Features f13;
        memset(&f13, 0, sizeof(f13));
        f13.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES;

        VkPhysicalDeviceFeatures2 f2;
        memset(&f2, 0, sizeof(f2));
        f2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
        f2.pNext = &f11;
        if (api12) { f11.pNext = &f12; }
        if (api13) { f12.pNext = &f13; }
        pfn_features2(device, &f2);

        agb_bool(&out, "feature.storageBuffer16BitAccess", f11.storageBuffer16BitAccess);
        agb_bool(&out, "feature.uniformAndStorageBuffer16BitAccess", f11.uniformAndStorageBuffer16BitAccess);
        agb_bool(&out, "feature.storagePushConstant16", f11.storagePushConstant16);
        agb_bool(&out, "feature.storageInputOutput16", f11.storageInputOutput16);
        agb_bool(&out, "feature.multiview", f11.multiview);
        agb_bool(&out, "feature.samplerYcbcrConversion", f11.samplerYcbcrConversion);
        agb_bool(&out, "feature.variablePointers", f11.variablePointers);
        agb_bool(&out, "feature.shaderDrawParameters", f11.shaderDrawParameters);

        if (api12) {
            agb_bool(&out, "feature.drawIndirectCount", f12.drawIndirectCount);
            agb_bool(&out, "feature.storageBuffer8BitAccess", f12.storageBuffer8BitAccess);
            agb_bool(&out, "feature.uniformAndStorageBuffer8BitAccess", f12.uniformAndStorageBuffer8BitAccess);
            agb_bool(&out, "feature.shaderFloat16", f12.shaderFloat16);
            agb_bool(&out, "feature.shaderInt8", f12.shaderInt8);
            agb_bool(&out, "feature.descriptorIndexing", f12.descriptorIndexing);
            agb_bool(&out, "feature.shaderSampledImageArrayNonUniformIndexing",
                     f12.shaderSampledImageArrayNonUniformIndexing);
            agb_bool(&out, "feature.runtimeDescriptorArray", f12.runtimeDescriptorArray);
            agb_bool(&out, "feature.timelineSemaphore", f12.timelineSemaphore);
            agb_bool(&out, "feature.bufferDeviceAddress", f12.bufferDeviceAddress);
            agb_bool(&out, "feature.imagelessFramebuffer", f12.imagelessFramebuffer);
            agb_bool(&out, "feature.scalarBlockLayout", f12.scalarBlockLayout);
            agb_bool(&out, "feature.uniformBufferStandardLayout", f12.uniformBufferStandardLayout);
            agb_bool(&out, "feature.separateDepthStencilLayouts", f12.separateDepthStencilLayouts);
            agb_bool(&out, "feature.hostQueryReset", f12.hostQueryReset);
            agb_bool(&out, "feature.vulkanMemoryModel", f12.vulkanMemoryModel);
            agb_bool(&out, "feature.samplerFilterMinmax", f12.samplerFilterMinmax);
            agb_bool(&out, "feature.shaderSubgroupExtendedTypes", f12.shaderSubgroupExtendedTypes);
        }
        if (api13) {
            agb_bool(&out, "feature.dynamicRendering", f13.dynamicRendering);
            agb_bool(&out, "feature.synchronization2", f13.synchronization2);
            agb_bool(&out, "feature.computeFullSubgroups", f13.computeFullSubgroups);
            agb_bool(&out, "feature.subgroupSizeControl", f13.subgroupSizeControl);
            agb_bool(&out, "feature.maintenance4", f13.maintenance4);
            agb_bool(&out, "feature.textureCompressionASTC_HDR", f13.textureCompressionASTC_HDR);
            agb_bool(&out, "feature.shaderDemoteToHelperInvocation", f13.shaderDemoteToHelperInvocation);
            agb_bool(&out, "feature.shaderIntegerDotProduct", f13.shaderIntegerDotProduct);
        }
        agb_bool(&out, "feature.dynamicRenderingKhr",
                 agb_has_ext(ext_names, ext_count, "VK_KHR_dynamic_rendering") ? VK_TRUE : VK_FALSE);
        agb_bool(&out, "feature.graphicsPipelineLibrary",
                 agb_has_ext(ext_names, ext_count, "VK_EXT_graphics_pipeline_library") ? VK_TRUE : VK_FALSE);
    } else {
        agb_line(&out, "feature.features2=0");
    }

    if (api11 && pfn_properties2) {
        VkPhysicalDeviceIDProperties id;
        memset(&id, 0, sizeof(id));
        id.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ID_PROPERTIES;

        VkPhysicalDeviceSubgroupProperties subgroup;
        memset(&subgroup, 0, sizeof(subgroup));
        subgroup.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES;

        VkPhysicalDeviceDriverProperties driver;
        memset(&driver, 0, sizeof(driver));
        driver.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;

        VkPhysicalDeviceProperties2 p2;
        memset(&p2, 0, sizeof(p2));
        p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
        p2.pNext = &id;
        id.pNext = &subgroup;
        if (api12) subgroup.pNext = &driver;
        pfn_properties2(device, &p2);

        agb_uuid(&out, "uuid.device", id.deviceUUID);
        agb_uuid(&out, "uuid.driver", id.driverUUID);
        agb_uuid(&out, "uuid.pipelineCache", props.pipelineCacheUUID);
        agb_u32(&out, "subgroup.size", subgroup.subgroupSize);
        agb_line(&out, "subgroup.stages=0x%08X", (unsigned) subgroup.supportedStages);
        agb_line(&out, "subgroup.operations=0x%08X", (unsigned) subgroup.supportedOperations);
        agb_bool(&out, "subgroup.quadOperations", subgroup.quadOperationsInAllStages);
        if (api12) {
            agb_u32(&out, "driver.id", (unsigned) driver.driverID);
            char driverName[VK_MAX_DRIVER_NAME_SIZE + 1];
            char driverInfo[VK_MAX_DRIVER_INFO_SIZE + 1];
            snprintf(driverName, sizeof(driverName), "%s", driver.driverName);
            snprintf(driverInfo, sizeof(driverInfo), "%s", driver.driverInfo);
            for (char *p = driverName; *p; ++p) if (*p == '=' || *p == '\n') *p = '_';
            for (char *p = driverInfo; *p; ++p) if (*p == '=' || *p == '\n') *p = '_';
            agb_line(&out, "driver.name=%s", driverName);
            agb_line(&out, "driver.info=%s", driverInfo);
            agb_line(&out, "driver.conformance=%u.%u", driver.conformanceVersion.major,
                     driver.conformanceVersion.minor);
        }
    }

    // ---- image formats ----------------------------------------------------
    agb_emit_formats(&out, device);

    // ---- external memory / sync / AHB ------------------------------------
    agb_bool(&out, "cap.ahardwarebuffer",
             agb_has_ext(ext_names, ext_count, "VK_ANDROID_external_memory_android_hardware_buffer")
                     ? VK_TRUE : VK_FALSE);
    agb_bool(&out, "cap.externalMemory",
             agb_has_ext(ext_names, ext_count, "VK_KHR_external_memory") ? VK_TRUE : VK_FALSE);
    agb_bool(&out, "cap.externalMemoryFd",
             agb_has_ext(ext_names, ext_count, "VK_KHR_external_memory_fd") ? VK_TRUE : VK_FALSE);
    agb_bool(&out, "cap.externalSemaphoreFd",
             agb_has_ext(ext_names, ext_count, "VK_KHR_external_semaphore_fd") ? VK_TRUE : VK_FALSE);
    agb_bool(&out, "cap.externalFenceFd",
             agb_has_ext(ext_names, ext_count, "VK_KHR_external_fence_fd") ? VK_TRUE : VK_FALSE);
    agb_bool(&out, "cap.swapchain",
             agb_has_ext(ext_names, ext_count, "VK_KHR_swapchain") ? VK_TRUE : VK_FALSE);
    agb_bool(&out, "cap.presentId",
             agb_has_ext(ext_names, ext_count, "VK_KHR_present_id") ? VK_TRUE : VK_FALSE);
    agb_bool(&out, "cap.presentWait",
             agb_has_ext(ext_names, ext_count, "VK_KHR_present_wait") ? VK_TRUE : VK_FALSE);

    // AHardwareBuffer external memory properties (only if the extension exists).
    if (agb_has_ext(ext_names, ext_count, "VK_ANDROID_external_memory_android_hardware_buffer")) {
        PFN_vkGetPhysicalDeviceExternalBufferProperties pfn_buffer =
                (PFN_vkGetPhysicalDeviceExternalBufferProperties) vkGetInstanceProcAddr(
                        instance, "vkGetPhysicalDeviceExternalBufferProperties");
        if (!pfn_buffer) {
            pfn_buffer = (PFN_vkGetPhysicalDeviceExternalBufferProperties) vkGetInstanceProcAddr(
                    instance, "vkGetPhysicalDeviceExternalBufferPropertiesKHR");
        }
        if (pfn_buffer) {
            VkPhysicalDeviceExternalBufferInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_BUFFER_INFO;
            info.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT |
                         VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
            info.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
            VkExternalBufferProperties bufferProps;
            memset(&bufferProps, 0, sizeof(bufferProps));
            bufferProps.sType = VK_STRUCTURE_TYPE_EXTERNAL_BUFFER_PROPERTIES;
            pfn_buffer(device, &info, &bufferProps);
            agb_line(&out, "ahb.compatibleHandles=0x%08X",
                     (unsigned) bufferProps.externalMemoryProperties.compatibleHandleTypes);
            agb_line(&out, "ahb.features=0x%08X",
                     (unsigned) bufferProps.externalMemoryProperties.externalMemoryFeatures);
            agb_bool(&out, "ahb.importable",
                     (bufferProps.externalMemoryProperties.externalMemoryFeatures &
                      VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) ? VK_TRUE : VK_FALSE);
            agb_bool(&out, "ahb.exportable",
                     (bufferProps.externalMemoryProperties.externalMemoryFeatures &
                      VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT) ? VK_TRUE : VK_FALSE);
            agb_bool(&out, "ahb.dedicatedOnly",
                     (bufferProps.externalMemoryProperties.externalMemoryFeatures &
                      VK_EXTERNAL_MEMORY_FEATURE_DEDICATED_ONLY_BIT) ? VK_TRUE : VK_FALSE);
        }
    }

    // ---- external semaphore (opaque fd) -----------------------------------
    if (api11) {
        PFN_vkGetPhysicalDeviceExternalSemaphoreProperties pfn_sem =
                (PFN_vkGetPhysicalDeviceExternalSemaphoreProperties) vkGetInstanceProcAddr(
                        instance, "vkGetPhysicalDeviceExternalSemaphoreProperties");
        if (pfn_sem) {
            VkPhysicalDeviceExternalSemaphoreInfo info;
            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO;
            info.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_FD_BIT;
            VkExternalSemaphoreProperties semProps;
            memset(&semProps, 0, sizeof(semProps));
            semProps.sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES;
            pfn_sem(device, &info, &semProps);
            agb_line(&out, "sync.semaphoreFdHandles=0x%08X", (unsigned) semProps.compatibleHandleTypes);
            agb_line(&out, "sync.semaphoreFdFeatures=0x%08X", (unsigned) semProps.externalSemaphoreFeatures);
        }
    }

    vkDestroyInstance(instance, NULL);
    if (out.truncated) {
        // Keep the document parseable: an explicit marker instead of a cut key.
        const char *marker = "\ntruncated=1\n";
        size_t marker_len = strlen(marker);
        if (out.len + marker_len < sizeof(out.buf)) {
            memcpy(out.buf + out.len, marker, marker_len + 1);
        }
    }
    return (*env)->NewStringUTF(env, out.buf);
}
