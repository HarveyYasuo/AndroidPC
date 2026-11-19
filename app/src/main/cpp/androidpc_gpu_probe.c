#include <jni.h>
#include <vulkan/vulkan.h>
#include <stdio.h>
#include <ctype.h>
#include <string.h>

// Android's OWN libvulkan.so is queried here, not Ubuntu/PRoot.
// No kernel ioctls, vendor overrides, filesystem writes or custom ICD loads.
static int has_software_name(const char *s) {
    char lower[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE + 1];
    size_t n = strlen(s);
    if (n > VK_MAX_PHYSICAL_DEVICE_NAME_SIZE) n = VK_MAX_PHYSICAL_DEVICE_NAME_SIZE;
    for (size_t i = 0; i < n; ++i) lower[i] = (char) tolower((unsigned char) s[i]);
    lower[n] = 0;
    return strstr(lower, "llvmpipe") || strstr(lower, "lavapipe") ||
           strstr(lower, "softpipe") || strstr(lower, "swrast") ||
           strstr(lower, "swiftshader") || strstr(lower, "software");
}

static void sanitize(char *s) {
    for (; *s; s++) {
        // Keep the JNI diagnostic valid modified UTF-8 even for vendor strings.
        if (*s == '|' || (unsigned char)*s < 32 || (unsigned char)*s > 126)
            *s = '_';
    }
}

JNIEXPORT jstring JNICALL
Java_com_harvey_pcruntimeparaandroid_data_runtime_AndroidVulkanProbe_runNative(
        JNIEnv *env, jobject receiver) {
    (void)receiver;
    char result[512];
    VkApplicationInfo app = {0};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "AndroidPC native Vulkan diagnostic";
    app.apiVersion = VK_API_VERSION_1_0;

    VkInstanceCreateInfo create = {0};
    create.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    create.pApplicationInfo = &app;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult rc = vkCreateInstance(&create, NULL, &instance);
    if (rc != VK_SUCCESS) {
        snprintf(result, sizeof(result), "ERROR|create_instance=%d", (int)rc);
        return (*env)->NewStringUTF(env, result);
    }

    uint32_t count = 0;
    rc = vkEnumeratePhysicalDevices(instance, &count, NULL);
    if (rc != VK_SUCCESS || count == 0) {
        snprintf(result, sizeof(result), "%s|enumerate=%d|count=%u",
                 rc == VK_SUCCESS ? "NO_DEVICE" : "ERROR", (int)rc, (unsigned)count);
        vkDestroyInstance(instance, NULL);
        return (*env)->NewStringUTF(env, result);
    }
    if (count > 16) count = 16; // Bounded JNI/native allocations.
    VkPhysicalDevice devices[16] = {0};
    rc = vkEnumeratePhysicalDevices(instance, &count, devices);
    if (rc != VK_SUCCESS && rc != VK_INCOMPLETE) {
        snprintf(result, sizeof(result), "ERROR|enumerate_devices=%d", (int)rc);
        vkDestroyInstance(instance, NULL);
        return (*env)->NewStringUTF(env, result);
    }

    int saw_software = 0;
    int saw_other = 0;
    int saw_hardware = 0;
    int saw_graphics_queue = 0;
    VkResult last_device_error = VK_SUCCESS;
    int usable_hardware = 0;
    snprintf(result, sizeof(result), "NO_DEVICE|no_usable_hardware");
    for (uint32_t i = 0; i < count; ++i) {
        VkPhysicalDeviceProperties props = {0};
        vkGetPhysicalDeviceProperties(devices[i], &props);
        const int physical = props.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU ||
                             props.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU;
        if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU ||
            has_software_name(props.deviceName)) {
            saw_software++;
            continue;
        }
        if (!physical) {
            saw_other++;
            continue;
        }
        saw_hardware++;
        uint32_t queue_count = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(devices[i], &queue_count, NULL);
        if (!queue_count) continue;
        if (queue_count > 32) queue_count = 32;
        VkQueueFamilyProperties queues[32] = {0};
        vkGetPhysicalDeviceQueueFamilyProperties(devices[i], &queue_count, queues);
        for (uint32_t j = 0; j < queue_count; ++j) {
            if (!(queues[j].queueFlags & VK_QUEUE_GRAPHICS_BIT) || !queues[j].queueCount)
                continue;
            saw_graphics_queue++;
            float priority = 1.f;
            VkDeviceQueueCreateInfo qi = {0};
            qi.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
            qi.queueFamilyIndex = j;
            qi.queueCount = 1;
            qi.pQueuePriorities = &priority;
            VkDeviceCreateInfo di = {0};
            di.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
            di.queueCreateInfoCount = 1;
            di.pQueueCreateInfos = &qi;
            VkDevice logical = VK_NULL_HANDLE;
            VkResult device_rc = vkCreateDevice(devices[i], &di, NULL, &logical);
            last_device_error = device_rc;
            if (device_rc == VK_SUCCESS) {
                vkDestroyDevice(logical, NULL);
                char safe_name[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE + 1];
                snprintf(safe_name, sizeof(safe_name), "%s", props.deviceName);
                sanitize(safe_name);
                snprintf(result, sizeof(result),
                         "HARDWARE|name=%s|type=%u|api=%u.%u.%u|vendor=%u|device=%u|queue=%u",
                         safe_name, (unsigned)props.deviceType,
                         VK_VERSION_MAJOR(props.apiVersion), VK_VERSION_MINOR(props.apiVersion),
                         VK_VERSION_PATCH(props.apiVersion), (unsigned)props.vendorID,
                         (unsigned)props.deviceID, (unsigned)j);
                usable_hardware = 1;
                break;
            }
        }
        if (usable_hardware) break;
    }
    if (!usable_hardware) {
        snprintf(result, sizeof(result),
                 "%s|hardware_candidates=%d|software_devices=%d|other_devices=%d|graphics_queues=%d|create_device=%d",
                 saw_hardware ? "UNUSABLE" : (saw_software ? "SOFTWARE" : "NO_DEVICE"),
                 saw_hardware, saw_software, saw_other, saw_graphics_queue,
                 (int)last_device_error);
    }
    vkDestroyInstance(instance, NULL);
    return (*env)->NewStringUTF(env, result);
}
