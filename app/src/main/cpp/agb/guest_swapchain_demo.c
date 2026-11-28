/*
 * AGB WSI demo: the smallest real presentation path.
 *
 * Creates an X11 window on the guest's X server (Xvfb inside the app's PRoot
 * rootfs), wraps it in a VK_KHR_xlib_surface, builds an AGB swapchain, clears
 * each image through a real render pass and presents it. The ICD reads the
 * rendered image back with a host-side copy and blits it into the X window, so
 * the pixel this demo reads back with XGetImage proves the whole
 * D3D11-style pipeline the Wine path needs: surface -> swapchain -> render ->
 * present -> X11 pixels.
 *
 * Run inside PRoot with DISPLAY set and VK_ICD_FILENAMES pointing at the AGB
 * manifest; the host executes every GPU command on Android's own Vulkan.
 */
#include <vulkan/vulkan_core.h>

#include <stdint.h>
#include <stddef.h>

#include "agb_x11.h"

extern int printf(const char *format, ...);
extern void *malloc(size_t size);
extern void free(void *ptr);
extern char *getenv(const char *name);
extern void *memcpy(void *dst, const void *src, size_t len);
extern void *memset(void *dst, int value, size_t len);

static int demo_write_ppm(const char *path, const uint8_t *bgra, unsigned width, unsigned height);
extern int open(const char *path, int flags, ...);
extern int close(int fd);
extern long write(int fd, const void *buf, unsigned long len);

#define AGB_O_WRONLY 1
#define AGB_O_CREAT 64
#define AGB_O_TRUNC 512

#define AGB_WINDOW 160

/* VK_KHR_xlib_surface is not compiled into the NDK headers (no platform
   macro), but the struct layout and the entry points are fixed by the
   extension. */
typedef struct agb_xlib_surface_info {
    VkStructureType sType;
    const void *pNext;
    VkFlags flags;
    Display *dpy;
    unsigned long window;
} agb_xlib_surface_info;

typedef VkResult (*agb_pfn_create_xlib_surface)(VkInstance, const agb_xlib_surface_info *,
                                                const VkAllocationCallbacks *, VkSurfaceKHR *);
typedef VkResult (*agb_pfn_surface_caps)(VkPhysicalDevice, VkSurfaceKHR,
                                         VkSurfaceCapabilitiesKHR *);
typedef VkResult (*agb_pfn_surface_formats)(VkPhysicalDevice, VkSurfaceKHR, uint32_t *,
                                            VkSurfaceFormatKHR *);

/* Packed B8G8R8A8 -> P6 for the evidence artefact. */
static int demo_write_ppm(const char *path, const uint8_t *bgra, unsigned width,
                          unsigned height) {
    char header[64];
    int fd, n = 0;
    const char *prefix = "P6\n";
    while (*prefix) header[n++] = *prefix++;
    {
        unsigned v = width;
        char tmp[12];
        int t = 0;
        while (v) { tmp[t++] = (char) ('0' + v % 10); v /= 10; }
        while (t) header[n++] = tmp[--t];
    }
    header[n++] = ' ';
    {
        unsigned v = height;
        char tmp[12];
        int t = 0;
        while (v) { tmp[t++] = (char) ('0' + v % 10); v /= 10; }
        while (t) header[n++] = tmp[--t];
    }
    header[n++] = '\n';
    header[n++] = '2';
    header[n++] = '5';
    header[n++] = '5';
    header[n++] = '\n';
    fd = open(path, AGB_O_WRONLY | AGB_O_CREAT | AGB_O_TRUNC, 0644);
    if (fd < 0) return -1;
    write(fd, header, (unsigned long) n);
    for (unsigned y = 0; y < height; ++y) {
        for (unsigned x = 0; x < width; ++x) {
            const uint8_t *p = bgra + ((unsigned long) y * width + x) * 4u;
            uint8_t rgb[3];
            rgb[0] = p[2];
            rgb[1] = p[1];
            rgb[2] = p[0];
            write(fd, rgb, 3);
        }
    }
    close(fd);
    return 0;
}

int main(void) {
    const char *ppm_path = getenv("AGB_PPM");
    Display *dpy;
    Window window;
    int screen;
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physical = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t family = 0, count = 0;
    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    VkImage images[4];
    VkImageView views[4];
    VkFramebuffer framebuffers[4];
    VkRenderPass pass = VK_NULL_HANDLE;
    VkCommandPool pool = VK_NULL_HANDLE;
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    VkSurfaceFormatKHR format;
    VkSurfaceCapabilitiesKHR caps;
    VkExtent2D extent;
    uint32_t image_count = 0;
    VkResult rc;
    agb_pfn_create_xlib_surface create_surface;
    agb_pfn_surface_caps get_caps;
    agb_pfn_surface_formats get_formats;
    int result = 0;

    if (!ppm_path) ppm_path = "/opt/agb/swapchain.ppm";
    printf("[agb-wsi] starting (DISPLAY=%s)\n", getenv("DISPLAY") ? getenv("DISPLAY") : "?");

    dpy = XOpenDisplay(NULL);
    if (!dpy) { printf("[agb-wsi] XOpenDisplay failed\n"); return 2; }
    screen = XDefaultScreen(dpy);
    window = XCreateSimpleWindow(dpy, XDefaultRootWindow(dpy), 0, 0, AGB_WINDOW, AGB_WINDOW,
                                 0, 0, 0);
    if (!window) { printf("[agb-wsi] window\n"); return 2; }
    XStoreName(dpy, window, "agb-wsi");
    XMapWindow(dpy, window);
    XSync(dpy, 0);
    printf("[agb-wsi] window 0x%lx mapped, screen depth=%d\n", window,
           XDefaultDepth(dpy, screen));

    {
        VkApplicationInfo app;
        VkInstanceCreateInfo create;
        const char *extensions[] = { "VK_KHR_surface", "VK_KHR_xlib_surface" };
        memset(&app, 0, sizeof(app));
        app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        app.pApplicationName = "AGB WSI guest";
        app.apiVersion = VK_API_VERSION_1_1;
        memset(&create, 0, sizeof(create));
        create.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        create.pApplicationInfo = &app;
        create.enabledExtensionCount = 2;
        create.ppEnabledExtensionNames = extensions;
        rc = vkCreateInstance(&create, NULL, &instance);
        if (rc != VK_SUCCESS) { printf("[agb-wsi] instance: %d\n", rc); return 3; }
    }

    create_surface = (agb_pfn_create_xlib_surface)
        vkGetInstanceProcAddr(instance, "vkCreateXlibSurfaceKHR");
    get_caps = (agb_pfn_surface_caps)
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceSurfaceCapabilitiesKHR");
    get_formats = (agb_pfn_surface_formats)
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceSurfaceFormatsKHR");
    if (!create_surface || !get_caps || !get_formats) {
        printf("[agb-wsi] surface entry points missing\n");
        return 4;
    }

    count = 0;
    vkEnumeratePhysicalDevices(instance, &count, NULL);
    if (count < 1) { printf("[agb-wsi] no device\n"); return 5; }
    count = 1;
    vkEnumeratePhysicalDevices(instance, &count, &physical);
    {
        uint32_t queues = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(physical, &queues, NULL);
        VkQueueFamilyProperties *families =
            (VkQueueFamilyProperties *) malloc(queues * sizeof(*families));
        int found = 0;
        if (!families) return 5;
        vkGetPhysicalDeviceQueueFamilyProperties(physical, &queues, families);
        for (uint32_t f = 0; f < queues; ++f) {
            if ((families[f].queueFlags & VK_QUEUE_GRAPHICS_BIT) && families[f].queueCount) {
                family = f;
                found = 1;
                break;
            }
        }
        free(families);
        if (!found) { printf("[agb-wsi] no graphics queue\n"); return 5; }
    }
    {
        float priority = 1.0f;
        VkDeviceQueueCreateInfo queue_info;
        VkDeviceCreateInfo device_info;
        const char *extensions[] = { "VK_KHR_swapchain" };
        memset(&queue_info, 0, sizeof(queue_info));
        queue_info.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        queue_info.queueFamilyIndex = family;
        queue_info.queueCount = 1;
        queue_info.pQueuePriorities = &priority;
        memset(&device_info, 0, sizeof(device_info));
        device_info.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        device_info.queueCreateInfoCount = 1;
        device_info.pQueueCreateInfos = &queue_info;
        device_info.enabledExtensionCount = 1;
        device_info.ppEnabledExtensionNames = extensions;
        rc = vkCreateDevice(physical, &device_info, NULL, &device);
        if (rc != VK_SUCCESS) { printf("[agb-wsi] device: %d\n", rc); return 6; }
        vkGetDeviceQueue(device, family, 0, &queue);
    }

    {
        agb_xlib_surface_info info;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_XLIB_SURFACE_CREATE_INFO_KHR;
        info.dpy = dpy;
        info.window = window;
        rc = create_surface(instance, &info, NULL, &surface);
        if (rc != VK_SUCCESS) { printf("[agb-wsi] surface: %d\n", rc); return 7; }
    }
    {
        VkBool32 supported = VK_FALSE;
        vkGetPhysicalDeviceSurfaceSupportKHR(physical, family, surface, &supported);
        printf("[agb-wsi] present supported=%d\n", (int) supported);
        if (!supported) return 8;
    }
    memset(&caps, 0, sizeof(caps));
    rc = get_caps(physical, surface, &caps);
    if (rc != VK_SUCCESS) { printf("[agb-wsi] caps: %d\n", rc); return 8; }
    printf("[agb-wsi] caps images=%u..%u extent=%ux%u\n", caps.minImageCount,
           caps.maxImageCount, caps.currentExtent.width, caps.currentExtent.height);

    count = 0;
    rc = get_formats(physical, surface, &count, NULL);
    if (rc != VK_SUCCESS || count == 0) { printf("[agb-wsi] formats: %d/%u\n", rc, count); return 9; }
    {
        VkSurfaceFormatKHR *formats =
            (VkSurfaceFormatKHR *) malloc(count * sizeof(*formats));
        if (!formats) return 9;
        get_formats(physical, surface, &count, formats);
        format = formats[0];
        for (uint32_t i = 0; i < count; ++i) {
            if (formats[i].format == VK_FORMAT_B8G8R8A8_UNORM) format = formats[i];
        }
        free(formats);
    }
    printf("[agb-wsi] format=%d colourSpace=%d\n", (int) format.format,
           (int) format.colorSpace);

    extent = caps.currentExtent;
    if (extent.width == 0xFFFFFFFFu || extent.height == 0xFFFFFFFFu) {
        extent.width = AGB_WINDOW;
        extent.height = AGB_WINDOW;
    }
    {
        VkSwapchainCreateInfoKHR info;
        uint32_t wanted = caps.minImageCount + 1;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR;
        info.surface = surface;
        info.minImageCount = wanted;
        info.imageFormat = format.format;
        info.imageColorSpace = format.colorSpace;
        info.imageExtent = extent;
        info.imageArrayLayers = 1;
        info.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        info.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
        info.preTransform = caps.currentTransform;
        info.compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
        info.presentMode = VK_PRESENT_MODE_FIFO_KHR;
        info.clipped = VK_TRUE;
        rc = vkCreateSwapchainKHR(device, &info, NULL, &swapchain);
        if (rc != VK_SUCCESS) { printf("[agb-wsi] swapchain: %d\n", rc); return 10; }
    }
    count = 0;
    vkGetSwapchainImagesKHR(device, swapchain, &count, NULL);
    if (count < 1 || count > 4) { printf("[agb-wsi] image count %u\n", count); return 11; }
    image_count = count;
    vkGetSwapchainImagesKHR(device, swapchain, &count, images);
    printf("[agb-wsi] swapchain %ux%u images=%u\n", extent.width, extent.height, count);

    /* Color-only render pass. The final layout is COLOR_ATTACHMENT_OPTIMAL: the
       ICD maps PRESENT_SRC_KHR onto it, since a presented image here is just a
       host image that gets copied into the window. */
    {
        VkAttachmentDescription attachment;
        VkAttachmentReference reference;
        VkSubpassDescription subpass;
        VkRenderPassCreateInfo info;
        memset(&attachment, 0, sizeof(attachment));
        attachment.format = format.format;
        attachment.samples = VK_SAMPLE_COUNT_1_BIT;
        attachment.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        attachment.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        attachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        attachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        attachment.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        attachment.finalLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        memset(&reference, 0, sizeof(reference));
        reference.attachment = 0;
        reference.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        memset(&subpass, 0, sizeof(subpass));
        subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        subpass.colorAttachmentCount = 1;
        subpass.pColorAttachments = &reference;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
        info.attachmentCount = 1;
        info.pAttachments = &attachment;
        info.subpassCount = 1;
        info.pSubpasses = &subpass;
        rc = vkCreateRenderPass(device, &info, NULL, &pass);
        if (rc != VK_SUCCESS) { printf("[agb-wsi] render pass: %d\n", rc); return 12; }
    }
    for (uint32_t i = 0; i < image_count; ++i) {
        VkImageViewCreateInfo view_info;
        VkFramebufferCreateInfo fb_info;
        memset(&view_info, 0, sizeof(view_info));
        view_info.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        view_info.image = images[i];
        view_info.viewType = VK_IMAGE_VIEW_TYPE_2D;
        view_info.format = format.format;
        view_info.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        view_info.subresourceRange.levelCount = 1;
        view_info.subresourceRange.layerCount = 1;
        rc = vkCreateImageView(device, &view_info, NULL, &views[i]);
        if (rc != VK_SUCCESS) { printf("[agb-wsi] view %u: %d\n", i, rc); return 13; }
        memset(&fb_info, 0, sizeof(fb_info));
        fb_info.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
        fb_info.renderPass = pass;
        fb_info.attachmentCount = 1;
        fb_info.pAttachments = &views[i];
        fb_info.width = extent.width;
        fb_info.height = extent.height;
        fb_info.layers = 1;
        rc = vkCreateFramebuffer(device, &fb_info, NULL, &framebuffers[i]);
        if (rc != VK_SUCCESS) { printf("[agb-wsi] framebuffer %u: %d\n", i, rc); return 14; }
    }
    {
        VkCommandPoolCreateInfo info;
        VkCommandBufferAllocateInfo alloc;
        VkFenceCreateInfo fence_info;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        info.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        rc = vkCreateCommandPool(device, &info, NULL, &pool);
        if (rc != VK_SUCCESS) { printf("[agb-wsi] pool: %d\n", rc); return 15; }
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        alloc.commandPool = pool;
        alloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        alloc.commandBufferCount = 1;
        rc = vkAllocateCommandBuffers(device, &alloc, &cmd);
        if (rc != VK_SUCCESS) { printf("[agb-wsi] cmd: %d\n", rc); return 15; }
        memset(&fence_info, 0, sizeof(fence_info));
        fence_info.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        rc = vkCreateFence(device, &fence_info, NULL, &fence);
        if (rc != VK_SUCCESS) { printf("[agb-wsi] fence: %d\n", rc); return 15; }
    }

    /* Three frames with different clear colours. */
    {
        const VkClearValue clears[3] = {
            { .color = { .float32 = { 0.10f, 0.70f, 0.20f, 1.0f } } },
            { .color = { .float32 = { 0.80f, 0.20f, 0.55f, 1.0f } } },
            { .color = { .float32 = { 0.15f, 0.25f, 0.90f, 1.0f } } },
        };
        for (uint32_t frame = 0; frame < 3; ++frame) {
            uint32_t index = 0;
            VkCommandBufferBeginInfo begin;
            VkRenderPassBeginInfo rp;
            VkSubmitInfo submit;
            uint8_t *pixels;
            XImage *shot;
            unsigned x = extent.width / 2, y = extent.height / 2;
            int got_b = -1, got_g = -1, got_r = -1;
            int want_b = (int) (clears[frame].color.float32[2] * 255.0f + 0.5f);
            int want_g = (int) (clears[frame].color.float32[1] * 255.0f + 0.5f);
            int want_r = (int) (clears[frame].color.float32[0] * 255.0f + 0.5f);

            rc = vkAcquireNextImageKHR(device, swapchain, 1000000000ull, VK_NULL_HANDLE,
                                       VK_NULL_HANDLE, &index);
            if (rc != VK_SUCCESS) { printf("[agb-wsi] acquire: %d\n", rc); return 16; }
            vkResetCommandBuffer(cmd, 0);
            memset(&begin, 0, sizeof(begin));
            begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
            begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
            rc = vkBeginCommandBuffer(cmd, &begin);
            if (rc != VK_SUCCESS) { printf("[agb-wsi] begin: %d\n", rc); return 17; }
            memset(&rp, 0, sizeof(rp));
            rp.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
            rp.renderPass = pass;
            rp.framebuffer = framebuffers[index];
            rp.renderArea.extent = extent;
            rp.clearValueCount = 1;
            rp.pClearValues = &clears[frame];
            vkCmdBeginRenderPass(cmd, &rp, VK_SUBPASS_CONTENTS_INLINE);
            vkCmdEndRenderPass(cmd);
            rc = vkEndCommandBuffer(cmd);
            if (rc != VK_SUCCESS) { printf("[agb-wsi] end: %d\n", rc); return 17; }
            memset(&submit, 0, sizeof(submit));
            submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
            submit.commandBufferCount = 1;
            submit.pCommandBuffers = &cmd;
            rc = vkQueueSubmit(queue, 1, &submit, fence);
            if (rc != VK_SUCCESS) { printf("[agb-wsi] submit: %d\n", rc); return 18; }
            rc = vkWaitForFences(device, 1, &fence, VK_TRUE, 5000000000ull);
            if (rc != VK_SUCCESS) { printf("[agb-wsi] fence: %d\n", rc); return 18; }
            vkResetFences(device, 1, &fence);

            {
                VkPresentInfoKHR present;
                memset(&present, 0, sizeof(present));
                present.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
                present.swapchainCount = 1;
                present.pSwapchains = &swapchain;
                present.pImageIndices = &index;
                rc = vkQueuePresentKHR(queue, &present);
                if (rc != VK_SUCCESS) {
                    printf("[agb-wsi] present %u: %d\n", frame, rc);
                    return 19;
                }
            }

            /* Read the window back: proves the pixels really landed in X11. */
            shot = XGetImage(dpy, window, 0, 0, extent.width, extent.height,
                             AGB_X_ALL_PLANES, AGB_X_ZPIXMAP);
            if (!shot) { printf("[agb-wsi] XGetImage failed\n"); return 20; }
            pixels = (uint8_t *) shot->data + (unsigned long) y * shot->bytes_per_line
                     + (unsigned long) x * 4u;
            got_b = pixels[0];
            got_g = pixels[1];
            got_r = pixels[2];
            {
                int dx = got_r - want_r, dy = got_g - want_g, dz = got_b - want_b;
                if (dx < 0) dx = -dx;
                if (dy < 0) dy = -dy;
                if (dz < 0) dz = -dz;
                printf("[agb-wsi] frame %u index=%u window pixel bgr=%d,%d,%d "
                       "expected=%d,%d,%d\n", frame, index, got_b, got_g, got_r,
                       want_b, want_g, want_r);
                if (dx > 3 || dy > 3 || dz > 3) {
                    printf("[agb-wsi] MISMATCH frame %u\n", frame);
                    result = 21;
                }
            }
            if (frame == 2) {
                demo_write_ppm(ppm_path, (const uint8_t *) shot->data,
                               extent.width, extent.height);
            }
            if (shot->f.destroy_image) shot->f.destroy_image(shot);
            if (result) return result;
        }
    }

    vkDeviceWaitIdle(device);
    vkDestroySwapchainKHR(device, swapchain, NULL);
    if (surface) vkDestroySurfaceKHR(instance, surface, NULL);
    vkDestroyDevice(device, NULL);
    vkDestroyInstance(instance, NULL);
    printf("[agb-wsi] OK\n");
    return 0;
}
