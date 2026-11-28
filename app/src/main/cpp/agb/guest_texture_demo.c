/*
 * AGB glibc texture demo: exercises the parts of the bridge that DXVK needs
 * beyond a plain triangle — uniform buffer, combined image sampler, push
 * constants, a buffer->image copy, explicit layout transitions and an indexed
 * draw. Run inside PRoot against the AGB ICD; the host executes every command
 * on Android's own Vulkan device.
 *
 * The 2x2 texture is uploaded from guest memory and sampled with NEAREST
 * filtering; a push constant scales the sampled colour, so a correct result
 * proves the sampler, the descriptors and the push constant all reached the
 * GPU. The quad is drawn with an index buffer and offset from the UBO.
 */
#include <vulkan/vulkan_core.h>

#include <stdint.h>
#include <stddef.h>

#include "agb_shaders.h"

extern int printf(const char *format, ...);
extern void *malloc(size_t size);
extern void free(void *ptr);
extern char *getenv(const char *name);
extern void *memcpy(void *dst, const void *src, size_t len);
extern void *memset(void *dst, int value, size_t len);
extern int open(const char *path, int flags, ...);
extern int close(int fd);
extern long write(int fd, const void *buf, unsigned long len);

#define AGB_WIDTH 128u
#define AGB_HEIGHT 128u

#define AGB_O_WRONLY 1
#define AGB_O_CREAT 64
#define AGB_O_TRUNC 512

typedef struct tex_vertex {
    float x, y;
    float u, v;
} tex_vertex;

typedef struct tex_uniform {
    float offset[4];
} tex_uniform;

static int demo_write_ppm(const char *path, const uint8_t *rgba, unsigned width, unsigned height) {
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

static int demo_find_memory(const VkPhysicalDeviceMemoryProperties *memory, uint32_t bits,
                            VkMemoryPropertyFlags required) {
    for (uint32_t i = 0; i < memory->memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && (memory->memoryTypes[i].propertyFlags & required) == required) {
            return (int) i;
        }
    }
    return -1;
}

static VkDevice g_device;
static VkPhysicalDeviceMemoryProperties g_memory;

static int demo_buffer(VkDeviceSize size, VkBufferUsageFlags usage, VkBuffer *buffer,
                       VkDeviceMemory *memory) {
    VkBufferCreateInfo info;
    VkMemoryRequirements req;
    VkMemoryAllocateInfo alloc;
    int type;
    memset(&info, 0, sizeof(info));
    info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    info.size = size;
    info.usage = usage;
    info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (vkCreateBuffer(g_device, &info, NULL, buffer) != VK_SUCCESS) return -1;
    vkGetBufferMemoryRequirements(g_device, *buffer, &req);
    type = demo_find_memory(&g_memory, req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
    if (type < 0) return -1;
    memset(&alloc, 0, sizeof(alloc));
    alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    alloc.allocationSize = req.size;
    alloc.memoryTypeIndex = (uint32_t) type;
    if (vkAllocateMemory(g_device, &alloc, NULL, memory) != VK_SUCCESS) return -1;
    if (vkBindBufferMemory(g_device, *buffer, *memory, 0) != VK_SUCCESS) return -1;
    return 0;
}

int main(void) {
    const char *socket_path = getenv("AGB_SOCKET");
    const char *ppm_path = getenv("AGB_PPM");
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physical = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties props;
    VkPhysicalDeviceMemoryProperties memory;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t family = 0;
    const uint32_t width = AGB_WIDTH, height = AGB_HEIGHT;
    const VkDeviceSize readback_bytes = (VkDeviceSize) width * height * 4u;
    VkBuffer vertex_buffer = VK_NULL_HANDLE, index_buffer = VK_NULL_HANDLE;
    VkBuffer ubo_buffer = VK_NULL_HANDLE, staging_buffer = VK_NULL_HANDLE;
    VkBuffer readback = VK_NULL_HANDLE;
    VkDeviceMemory vertex_memory = VK_NULL_HANDLE, index_memory = VK_NULL_HANDLE;
    VkDeviceMemory ubo_memory = VK_NULL_HANDLE, staging_memory = VK_NULL_HANDLE;
    VkDeviceMemory readback_memory = VK_NULL_HANDLE;
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory image_memory = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
    VkImage color_image = VK_NULL_HANDLE;
    VkDeviceMemory color_memory = VK_NULL_HANDLE;
    VkImageView color_view = VK_NULL_HANDLE;
    VkSampler sampler = VK_NULL_HANDLE;
    VkRenderPass pass = VK_NULL_HANDLE;
    VkFramebuffer framebuffer = VK_NULL_HANDLE;
    VkDescriptorSetLayout set_layout = VK_NULL_HANDLE;
    VkDescriptorPool ds_pool = VK_NULL_HANDLE;
    VkDescriptorSet ds = VK_NULL_HANDLE;
    VkPipelineLayout layout = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
    VkShaderModule vs = VK_NULL_HANDLE, fs = VK_NULL_HANDLE;
    VkCommandPool pool = VK_NULL_HANDLE;
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    VkResult rc;
    uint32_t count = 0;
    int family_found = 0;

    (void) socket_path;
    if (!ppm_path) ppm_path = "/opt/agb/texture.ppm";
    printf("[agb-tex] starting (socket=%s)\n", socket_path ? socket_path : "?");

    {
        VkApplicationInfo app;
        VkInstanceCreateInfo create;
        memset(&app, 0, sizeof(app));
        app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        app.pApplicationName = "AGB texture guest";
        app.apiVersion = VK_API_VERSION_1_1;
        memset(&create, 0, sizeof(create));
        create.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        create.pApplicationInfo = &app;
        rc = vkCreateInstance(&create, NULL, &instance);
        if (rc != VK_SUCCESS) { printf("[agb-tex] instance: %d\n", rc); return 2; }
    }
    count = 0;
    vkEnumeratePhysicalDevices(instance, &count, NULL);
    if (count < 1) { printf("[agb-tex] no device\n"); return 3; }
    count = 1;
    vkEnumeratePhysicalDevices(instance, &count, &physical);
    memset(&props, 0, sizeof(props));
    vkGetPhysicalDeviceProperties(physical, &props);
    printf("[agb-tex] device=%s api=%u.%u.%u\n", props.deviceName,
           VK_VERSION_MAJOR(props.apiVersion), VK_VERSION_MINOR(props.apiVersion),
           VK_VERSION_PATCH(props.apiVersion));
    {
        uint32_t queues = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(physical, &queues, NULL);
        VkQueueFamilyProperties *families =
            (VkQueueFamilyProperties *) malloc(queues * sizeof(*families));
        if (!families) return 4;
        vkGetPhysicalDeviceQueueFamilyProperties(physical, &queues, families);
        for (uint32_t f = 0; f < queues; ++f) {
            if ((families[f].queueFlags & VK_QUEUE_GRAPHICS_BIT) && families[f].queueCount) {
                family = f;
                family_found = 1;
                break;
            }
        }
        free(families);
        if (!family_found) { printf("[agb-tex] no graphics queue\n"); return 5; }
    }
    vkGetPhysicalDeviceMemoryProperties(physical, &memory);
    g_memory = memory;
    g_device = device;
    {
        float priority = 1.0f;
        VkDeviceQueueCreateInfo queue_info;
        VkDeviceCreateInfo device_info;
        memset(&queue_info, 0, sizeof(queue_info));
        queue_info.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        queue_info.queueFamilyIndex = family;
        queue_info.queueCount = 1;
        queue_info.pQueuePriorities = &priority;
        memset(&device_info, 0, sizeof(device_info));
        device_info.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        device_info.queueCreateInfoCount = 1;
        device_info.pQueueCreateInfos = &queue_info;
        rc = vkCreateDevice(physical, &device_info, NULL, &device);
        if (rc != VK_SUCCESS) { printf("[agb-tex] device: %d\n", rc); return 6; }
        vkGetDeviceQueue(device, family, 0, &queue);
        g_device = device;
    }

    /* Geometry: one quad drawn with six indices, offset by the UBO. */
    {
        const tex_vertex vertices[4] = {
            { -0.6f, -0.6f, 0.0f, 0.0f },
            {  0.6f, -0.6f, 1.0f, 0.0f },
            {  0.6f,  0.6f, 1.0f, 1.0f },
            { -0.6f,  0.6f, 0.0f, 1.0f },
        };
        const uint16_t indices[6] = { 0, 1, 2, 0, 2, 3 };
        const tex_uniform uniform_data = { { 0.03f, -0.02f, 0.0f, 0.0f } };
        void *mapped = NULL;

        if (demo_buffer(sizeof(vertices), VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                        &vertex_buffer, &vertex_memory) != 0) {
            printf("[agb-tex] vertex buffer\n");
            return 7;
        }
        rc = vkMapMemory(device, vertex_memory, 0, sizeof(vertices), 0, &mapped);
        if (rc != VK_SUCCESS) { printf("[agb-tex] vertex map: %d\n", rc); return 11; }
        memcpy(mapped, vertices, sizeof(vertices));
        vkUnmapMemory(device, vertex_memory);

        if (demo_buffer(sizeof(indices), VK_BUFFER_USAGE_INDEX_BUFFER_BIT,
                        &index_buffer, &index_memory) != 0) {
            printf("[agb-tex] index buffer\n");
            return 8;
        }
        mapped = NULL;
        rc = vkMapMemory(device, index_memory, 0, sizeof(indices), 0, &mapped);
        if (rc != VK_SUCCESS) { printf("[agb-tex] index map: %d\n", rc); return 12; }
        memcpy(mapped, indices, sizeof(indices));
        vkUnmapMemory(device, index_memory);

        if (demo_buffer(sizeof(uniform_data), VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                        &ubo_buffer, &ubo_memory) != 0) {
            printf("[agb-tex] ubo buffer\n");
            return 9;
        }
        mapped = NULL;
        rc = vkMapMemory(device, ubo_memory, 0, sizeof(uniform_data), 0, &mapped);
        if (rc != VK_SUCCESS) { printf("[agb-tex] ubo map: %d\n", rc); return 13; }
        memcpy(mapped, &uniform_data, sizeof(uniform_data));
        vkUnmapMemory(device, ubo_memory);
    }

    /* 2x2 texture: red, green / blue, white; uploaded from a staging buffer. */
    {
        const uint8_t texels[16] = {
            255, 0, 0, 255,    0, 255, 0, 255,
            0, 0, 255, 255,    255, 255, 255, 255,
        };
        if (demo_buffer(sizeof(texels), VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                        &staging_buffer, &staging_memory) != 0) {
            printf("[agb-tex] staging buffer\n");
            return 10;
        }
        {
            void *mapped = NULL;
            rc = vkMapMemory(device, staging_memory, 0, sizeof(texels), 0, &mapped);
            if (rc != VK_SUCCESS) { printf("[agb-tex] staging map: %d\n", rc); return 14; }
            memcpy(mapped, texels, sizeof(texels));
            vkUnmapMemory(device, staging_memory);
        }

        {
            VkImageCreateInfo info;
            VkMemoryRequirements req;
            VkMemoryAllocateInfo alloc;
            VkImageViewCreateInfo view_info;
            VkSamplerCreateInfo sampler_info;
            int type;

            memset(&info, 0, sizeof(info));
            info.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
            info.imageType = VK_IMAGE_TYPE_2D;
            info.format = VK_FORMAT_R8G8B8A8_UNORM;
            info.extent.width = 2;
            info.extent.height = 2;
            info.extent.depth = 1;
            info.mipLevels = 1;
            info.arrayLayers = 1;
            info.samples = VK_SAMPLE_COUNT_1_BIT;
            info.tiling = VK_IMAGE_TILING_OPTIMAL;
            info.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
            info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
            info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
            rc = vkCreateImage(device, &info, NULL, &image);
            if (rc != VK_SUCCESS) { printf("[agb-tex] image: %d\n", rc); return 15; }
            vkGetImageMemoryRequirements(device, image, &req);
            type = demo_find_memory(&memory, req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
            if (type < 0) type = demo_find_memory(&memory, req.memoryTypeBits, 0);
            if (type < 0) { printf("[agb-tex] no image memory\n"); return 16; }
            memset(&alloc, 0, sizeof(alloc));
            alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
            alloc.allocationSize = req.size;
            alloc.memoryTypeIndex = (uint32_t) type;
            rc = vkAllocateMemory(device, &alloc, NULL, &image_memory);
            if (rc != VK_SUCCESS) { printf("[agb-tex] image memory: %d\n", rc); return 17; }
            vkBindImageMemory(device, image, image_memory, 0);

            memset(&view_info, 0, sizeof(view_info));
            view_info.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
            view_info.image = image;
            view_info.viewType = VK_IMAGE_VIEW_TYPE_2D;
            view_info.format = VK_FORMAT_R8G8B8A8_UNORM;
            view_info.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            view_info.subresourceRange.levelCount = 1;
            view_info.subresourceRange.layerCount = 1;
            rc = vkCreateImageView(device, &view_info, NULL, &view);
            if (rc != VK_SUCCESS) { printf("[agb-tex] view: %d\n", rc); return 18; }

            memset(&sampler_info, 0, sizeof(sampler_info));
            sampler_info.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
            sampler_info.magFilter = VK_FILTER_NEAREST;
            sampler_info.minFilter = VK_FILTER_NEAREST;
            sampler_info.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
            sampler_info.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
            sampler_info.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
            sampler_info.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
            sampler_info.maxLod = 0.0f;
            rc = vkCreateSampler(device, &sampler_info, NULL, &sampler);
            if (rc != VK_SUCCESS) { printf("[agb-tex] sampler: %d\n", rc); return 19; }
        }
    }

    /* Colour target, view, render pass and framebuffer. */
    {
        VkImageCreateInfo info;
        VkMemoryRequirements req;
        VkMemoryAllocateInfo alloc;
        VkImageViewCreateInfo view_info;
        VkAttachmentDescription attachment;
        VkAttachmentReference reference;
        VkSubpassDescription subpass;
        VkRenderPassCreateInfo pass_info;
        VkFramebufferCreateInfo fb_info;
        int type;

        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        info.imageType = VK_IMAGE_TYPE_2D;
        info.format = VK_FORMAT_R8G8B8A8_UNORM;
        info.extent.width = width;
        info.extent.height = height;
        info.extent.depth = 1;
        info.mipLevels = 1;
        info.arrayLayers = 1;
        info.samples = VK_SAMPLE_COUNT_1_BIT;
        info.tiling = VK_IMAGE_TILING_OPTIMAL;
        info.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        rc = vkCreateImage(device, &info, NULL, &color_image);
        if (rc != VK_SUCCESS) { printf("[agb-tex] colour image: %d\n", rc); return 20; }
        vkGetImageMemoryRequirements(device, color_image, &req);
        type = demo_find_memory(&memory, req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (type < 0) type = demo_find_memory(&memory, req.memoryTypeBits, 0);
        if (type < 0) { printf("[agb-tex] no colour memory\n"); return 21; }
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        alloc.allocationSize = req.size;
        alloc.memoryTypeIndex = (uint32_t) type;
        rc = vkAllocateMemory(device, &alloc, NULL, &color_memory);
        if (rc != VK_SUCCESS) { printf("[agb-tex] colour memory: %d\n", rc); return 22; }
        vkBindImageMemory(device, color_image, color_memory, 0);

        memset(&view_info, 0, sizeof(view_info));
        view_info.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        view_info.image = color_image;
        view_info.viewType = VK_IMAGE_VIEW_TYPE_2D;
        view_info.format = VK_FORMAT_R8G8B8A8_UNORM;
        view_info.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        view_info.subresourceRange.levelCount = 1;
        view_info.subresourceRange.layerCount = 1;
        rc = vkCreateImageView(device, &view_info, NULL, &color_view);
        if (rc != VK_SUCCESS) { printf("[agb-tex] colour view: %d\n", rc); return 23; }

        memset(&attachment, 0, sizeof(attachment));
        attachment.format = VK_FORMAT_R8G8B8A8_UNORM;
        attachment.samples = VK_SAMPLE_COUNT_1_BIT;
        attachment.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        attachment.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        attachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        attachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        attachment.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        attachment.finalLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        memset(&reference, 0, sizeof(reference));
        reference.attachment = 0;
        reference.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        memset(&subpass, 0, sizeof(subpass));
        subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        subpass.colorAttachmentCount = 1;
        subpass.pColorAttachments = &reference;
        memset(&pass_info, 0, sizeof(pass_info));
        pass_info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
        pass_info.attachmentCount = 1;
        pass_info.pAttachments = &attachment;
        pass_info.subpassCount = 1;
        pass_info.pSubpasses = &subpass;
        rc = vkCreateRenderPass(device, &pass_info, NULL, &pass);
        if (rc != VK_SUCCESS) { printf("[agb-tex] render pass: %d\n", rc); return 24; }

        memset(&fb_info, 0, sizeof(fb_info));
        fb_info.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
        fb_info.renderPass = pass;
        fb_info.attachmentCount = 1;
        fb_info.pAttachments = &color_view;
        fb_info.width = width;
        fb_info.height = height;
        fb_info.layers = 1;
        rc = vkCreateFramebuffer(device, &fb_info, NULL, &framebuffer);
        if (rc != VK_SUCCESS) { printf("[agb-tex] framebuffer: %d\n", rc); return 25; }
    }

    /* Descriptors: UBO at binding 0, combined image sampler at binding 1. */
    {
        VkDescriptorSetLayoutBinding bindings[2];
        VkDescriptorSetLayoutCreateInfo set_info;
        VkDescriptorPoolSize sizes[2];
        VkDescriptorPoolCreateInfo pool_info;
        VkDescriptorSetAllocateInfo alloc_info;
        VkDescriptorBufferInfo ub_info;
        VkDescriptorImageInfo img_info;
        VkWriteDescriptorSet writes[2];
        VkPipelineLayoutCreateInfo layout_info;
        VkPushConstantRange push_range;

        memset(bindings, 0, sizeof(bindings));
        bindings[0].binding = 0;
        bindings[0].descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
        bindings[0].descriptorCount = 1;
        bindings[0].stageFlags = VK_SHADER_STAGE_VERTEX_BIT;
        bindings[1].binding = 1;
        bindings[1].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        bindings[1].descriptorCount = 1;
        bindings[1].stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
        memset(&set_info, 0, sizeof(set_info));
        set_info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        set_info.bindingCount = 2;
        set_info.pBindings = bindings;
        rc = vkCreateDescriptorSetLayout(device, &set_info, NULL, &set_layout);
        if (rc != VK_SUCCESS) { printf("[agb-tex] set layout: %d\n", rc); return 26; }

        memset(sizes, 0, sizeof(sizes));
        sizes[0].type = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
        sizes[0].descriptorCount = 1;
        sizes[1].type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        sizes[1].descriptorCount = 1;
        memset(&pool_info, 0, sizeof(pool_info));
        pool_info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
        pool_info.maxSets = 1;
        pool_info.poolSizeCount = 2;
        pool_info.pPoolSizes = sizes;
        rc = vkCreateDescriptorPool(device, &pool_info, NULL, &ds_pool);
        if (rc != VK_SUCCESS) { printf("[agb-tex] pool: %d\n", rc); return 27; }

        memset(&alloc_info, 0, sizeof(alloc_info));
        alloc_info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        alloc_info.descriptorPool = ds_pool;
        alloc_info.descriptorSetCount = 1;
        alloc_info.pSetLayouts = &set_layout;
        rc = vkAllocateDescriptorSets(device, &alloc_info, &ds);
        if (rc != VK_SUCCESS) { printf("[agb-tex] set: %d\n", rc); return 28; }

        memset(&ub_info, 0, sizeof(ub_info));
        ub_info.buffer = ubo_buffer;
        ub_info.offset = 0;
        ub_info.range = sizeof(tex_uniform);
        memset(&img_info, 0, sizeof(img_info));
        img_info.sampler = sampler;
        img_info.imageView = view;
        img_info.imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        memset(writes, 0, sizeof(writes));
        writes[0].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[0].dstSet = ds;
        writes[0].dstBinding = 0;
        writes[0].descriptorCount = 1;
        writes[0].descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
        writes[0].pBufferInfo = &ub_info;
        writes[1].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[1].dstSet = ds;
        writes[1].dstBinding = 1;
        writes[1].descriptorCount = 1;
        writes[1].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        writes[1].pImageInfo = &img_info;
        vkUpdateDescriptorSets(device, 2, writes, 0, NULL);

        memset(&layout_info, 0, sizeof(layout_info));
        layout_info.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        layout_info.setLayoutCount = 1;
        layout_info.pSetLayouts = &set_layout;
        push_range.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
        push_range.offset = 0;
        push_range.size = 16;
        layout_info.pushConstantRangeCount = 1;
        layout_info.pPushConstantRanges = &push_range;
        rc = vkCreatePipelineLayout(device, &layout_info, NULL, &layout);
        if (rc != VK_SUCCESS) { printf("[agb-tex] pipeline layout: %d\n", rc); return 29; }
    }

    /* Shaders and pipeline. */
    {
        VkShaderModuleCreateInfo info;
        VkPipelineShaderStageCreateInfo stages[2];
        VkVertexInputBindingDescription binding;
        VkVertexInputAttributeDescription attributes[2];
        VkPipelineVertexInputStateCreateInfo vertex_input;
        VkPipelineInputAssemblyStateCreateInfo assembly;
        VkViewport viewport;
        VkRect2D scissor;
        VkPipelineViewportStateCreateInfo viewport_state;
        VkPipelineRasterizationStateCreateInfo raster;
        VkPipelineMultisampleStateCreateInfo multisample;
        VkPipelineColorBlendAttachmentState blend_attachment;
        VkPipelineColorBlendStateCreateInfo blend;
        VkPipelineDynamicStateCreateInfo dynamic;
        VkDynamicState dynamics[2] = { VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR };
        VkGraphicsPipelineCreateInfo pipe_info;

        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        info.codeSize = sizeof(agb_texture_vertex_spirv);
        info.pCode = agb_texture_vertex_spirv;
        rc = vkCreateShaderModule(device, &info, NULL, &vs);
        if (rc != VK_SUCCESS) { printf("[agb-tex] vertex shader: %d\n", rc); return 30; }
        info.codeSize = sizeof(agb_texture_fragment_spirv);
        info.pCode = agb_texture_fragment_spirv;
        rc = vkCreateShaderModule(device, &info, NULL, &fs);
        if (rc != VK_SUCCESS) { printf("[agb-tex] fragment shader: %d\n", rc); return 31; }

        memset(stages, 0, sizeof(stages));
        stages[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
        stages[0].module = vs;
        stages[0].pName = "main";
        stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
        stages[1].module = fs;
        stages[1].pName = "main";

        memset(&binding, 0, sizeof(binding));
        binding.binding = 0;
        binding.stride = sizeof(tex_vertex);
        binding.inputRate = VK_VERTEX_INPUT_RATE_VERTEX;
        memset(attributes, 0, sizeof(attributes));
        attributes[0].location = 0;
        attributes[0].binding = 0;
        attributes[0].format = VK_FORMAT_R32G32_SFLOAT;
        attributes[0].offset = 0;
        attributes[1].location = 1;
        attributes[1].binding = 0;
        attributes[1].format = VK_FORMAT_R32G32_SFLOAT;
        attributes[1].offset = 8;

        memset(&vertex_input, 0, sizeof(vertex_input));
        vertex_input.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
        vertex_input.vertexBindingDescriptionCount = 1;
        vertex_input.pVertexBindingDescriptions = &binding;
        vertex_input.vertexAttributeDescriptionCount = 2;
        vertex_input.pVertexAttributeDescriptions = attributes;

        memset(&assembly, 0, sizeof(assembly));
        assembly.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
        assembly.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;

        memset(&viewport, 0, sizeof(viewport));
        viewport.width = (float) width;
        viewport.height = (float) height;
        viewport.maxDepth = 1.0f;
        memset(&scissor, 0, sizeof(scissor));
        scissor.extent.width = width;
        scissor.extent.height = height;
        memset(&viewport_state, 0, sizeof(viewport_state));
        viewport_state.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
        viewport_state.viewportCount = 1;
        viewport_state.pViewports = &viewport;
        viewport_state.scissorCount = 1;
        viewport_state.pScissors = &scissor;

        memset(&raster, 0, sizeof(raster));
        raster.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
        raster.polygonMode = VK_POLYGON_MODE_FILL;
        raster.cullMode = VK_CULL_MODE_NONE;
        raster.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
        raster.lineWidth = 1.0f;
        memset(&multisample, 0, sizeof(multisample));
        multisample.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
        multisample.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
        memset(&blend_attachment, 0, sizeof(blend_attachment));
        blend_attachment.colorWriteMask = 0xF;
        memset(&blend, 0, sizeof(blend));
        blend.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
        blend.attachmentCount = 1;
        blend.pAttachments = &blend_attachment;
        memset(&dynamic, 0, sizeof(dynamic));
        dynamic.sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
        dynamic.dynamicStateCount = 2;
        dynamic.pDynamicStates = dynamics;

        memset(&pipe_info, 0, sizeof(pipe_info));
        pipe_info.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
        pipe_info.stageCount = 2;
        pipe_info.pStages = stages;
        pipe_info.pVertexInputState = &vertex_input;
        pipe_info.pInputAssemblyState = &assembly;
        pipe_info.pViewportState = &viewport_state;
        pipe_info.pRasterizationState = &raster;
        pipe_info.pMultisampleState = &multisample;
        pipe_info.pColorBlendState = &blend;
        pipe_info.pDynamicState = &dynamic;
        pipe_info.layout = layout;
        pipe_info.renderPass = pass;
        pipe_info.subpass = 0;
        rc = vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &pipe_info, NULL, &pipeline);
        if (rc != VK_SUCCESS) { printf("[agb-tex] pipeline: %d\n", rc); return 32; }
    }

    if (demo_buffer(readback_bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT, &readback,
                    &readback_memory) != 0) {
        printf("[agb-tex] readback buffer\n");
        return 33;
    }

    /* Record: upload the texture, then draw and copy the frame back. */
    {
        VkCommandPoolCreateInfo info;
        VkCommandBufferAllocateInfo alloc;
        VkCommandBufferBeginInfo begin;
        VkImageMemoryBarrier to_dst, to_sample, to_copy;
        VkBufferImageCopy region;
        VkRenderPassBeginInfo rp_begin;
        VkClearValue clear;
        VkBuffer buffers[1];
        VkDeviceSize offsets[1];
        const float tint[4] = { 0.5f, 1.0f, 0.5f, 1.0f };
        VkFenceCreateInfo fence_info;
        VkSubmitInfo submit;

        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        info.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        info.queueFamilyIndex = family;
        rc = vkCreateCommandPool(device, &info, NULL, &pool);
        if (rc != VK_SUCCESS) { printf("[agb-tex] pool: %d\n", rc); return 34; }
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        alloc.commandPool = pool;
        alloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        alloc.commandBufferCount = 1;
        rc = vkAllocateCommandBuffers(device, &alloc, &cmd);
        if (rc != VK_SUCCESS) { printf("[agb-tex] cmd: %d\n", rc); return 35; }
        memset(&begin, 0, sizeof(begin));
        begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        vkBeginCommandBuffer(cmd, &begin);

        memset(&to_dst, 0, sizeof(to_dst));
        to_dst.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        to_dst.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        to_dst.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        to_dst.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        to_dst.image = image;
        to_dst.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        to_dst.subresourceRange.levelCount = 1;
        to_dst.subresourceRange.layerCount = 1;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                             VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                             0, NULL, 0, NULL, 1, &to_dst);

        memset(&region, 0, sizeof(region));
        region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        region.imageSubresource.layerCount = 1;
        region.imageExtent.width = 2;
        region.imageExtent.height = 2;
        region.imageExtent.depth = 1;
        vkCmdCopyBufferToImage(cmd, staging_buffer, image,
                               VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);

        memset(&to_sample, 0, sizeof(to_sample));
        to_sample.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        to_sample.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        to_sample.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        to_sample.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        to_sample.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        to_sample.image = image;
        to_sample.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        to_sample.subresourceRange.levelCount = 1;
        to_sample.subresourceRange.layerCount = 1;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                             VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0,
                             0, NULL, 0, NULL, 1, &to_sample);

        memset(&clear, 0, sizeof(clear));
        clear.color.float32[0] = 0.05f;
        clear.color.float32[1] = 0.06f;
        clear.color.float32[2] = 0.10f;
        clear.color.float32[3] = 1.0f;
        memset(&rp_begin, 0, sizeof(rp_begin));
        rp_begin.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
        rp_begin.renderPass = pass;
        rp_begin.framebuffer = framebuffer;
        rp_begin.renderArea.extent.width = width;
        rp_begin.renderArea.extent.height = height;
        rp_begin.clearValueCount = 1;
        rp_begin.pClearValues = &clear;
        vkCmdBeginRenderPass(cmd, &rp_begin, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        buffers[0] = vertex_buffer;
        offsets[0] = 0;
        vkCmdBindVertexBuffers(cmd, 0, 1, buffers, offsets);
        vkCmdBindIndexBuffer(cmd, index_buffer, 0, VK_INDEX_TYPE_UINT16);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, 1, &ds, 0, NULL);
        vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(tint), tint);
        {
            VkViewport viewport;
            VkRect2D scissor;
            viewport.x = 0.0f;
            viewport.y = 0.0f;
            viewport.width = (float) width;
            viewport.height = (float) height;
            viewport.minDepth = 0.0f;
            viewport.maxDepth = 1.0f;
            scissor.offset.x = 0;
            scissor.offset.y = 0;
            scissor.extent.width = width;
            scissor.extent.height = height;
            vkCmdSetViewport(cmd, 0, 1, &viewport);
            vkCmdSetScissor(cmd, 0, 1, &scissor);
        }
        vkCmdDrawIndexed(cmd, 6, 1, 0, 0, 0);
        vkCmdEndRenderPass(cmd);

        /* Mali needs the explicit dependency before the copy; the render pass
           already left the image in TRANSFER_SRC_OPTIMAL. */
        memset(&to_copy, 0, sizeof(to_copy));
        to_copy.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        to_copy.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        to_copy.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        to_copy.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
        to_copy.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
        to_copy.image = color_image;
        to_copy.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        to_copy.subresourceRange.levelCount = 1;
        to_copy.subresourceRange.layerCount = 1;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                             VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                             0, NULL, 0, NULL, 1, &to_copy);

        memset(&region, 0, sizeof(region));
        region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        region.imageSubresource.layerCount = 1;
        region.imageExtent.width = width;
        region.imageExtent.height = height;
        region.imageExtent.depth = 1;
        vkCmdCopyImageToBuffer(cmd, color_image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                               readback, 1, &region);
        rc = vkEndCommandBuffer(cmd);
        if (rc != VK_SUCCESS) { printf("[agb-tex] end cmd: %d\n", rc); return 36; }

        memset(&fence_info, 0, sizeof(fence_info));
        fence_info.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        rc = vkCreateFence(device, &fence_info, NULL, &fence);
        if (rc != VK_SUCCESS) { printf("[agb-tex] fence: %d\n", rc); return 37; }
        memset(&submit, 0, sizeof(submit));
        submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &cmd;
        rc = vkQueueSubmit(queue, 1, &submit, fence);
        if (rc != VK_SUCCESS) { printf("[agb-tex] submit: %d\n", rc); return 38; }
        rc = vkWaitForFences(device, 1, &fence, VK_TRUE, 5000000000ull);
        if (rc != VK_SUCCESS) { printf("[agb-tex] wait: %d\n", rc); return 39; }
    }

    {
        void *mapped = NULL;
        uint8_t *rgba;
        unsigned nonbg = 0;
        rc = vkMapMemory(device, readback_memory, 0, VK_WHOLE_SIZE, 0, &mapped);
        if (rc != VK_SUCCESS) { printf("[agb-tex] readback map: %d\n", rc); return 40; }
        rgba = (uint8_t *) mapped;
        for (unsigned i = 0; i < width * height; ++i) {
            if (rgba[i * 4] > 40 || rgba[i * 4 + 1] > 40 || rgba[i * 4 + 2] > 60) nonbg++;
        }
        {
            const unsigned xs[4] = { width / 3, width * 2 / 3, width / 3, width * 2 / 3 };
            const unsigned ys[4] = { height / 3, height / 3, height * 2 / 3, height * 2 / 3 };
            const unsigned expect[4][3] = {
                { 128, 0, 0 },     /* red   * 0.5 */
                { 0, 255, 0 },     /* green * 1.0 */
                { 0, 0, 128 },     /* blue  * 0.5 */
                { 128, 255, 128 }, /* white * tint */
            };
            int ok = 1;
            for (int i = 0; i < 4; ++i) {
                const uint8_t *p = rgba + (ys[i] * width + xs[i]) * 4u;
                printf("[agb-tex] sample%d at %u,%u = %u,%u,%u (expect %u,%u,%u)\n",
                       i, xs[i], ys[i], p[0], p[1], p[2],
                       expect[i][0], expect[i][1], expect[i][2]);
                if (p[0] > expect[i][0] + 12 || p[0] + 12 < expect[i][0] ||
                    p[1] > expect[i][1] + 12 || p[1] + 12 < expect[i][1] ||
                    p[2] > expect[i][2] + 12 || p[2] + 12 < expect[i][2]) {
                    ok = 0;
                }
            }
            if (demo_write_ppm(ppm_path, rgba, width, height) != 0) {
                printf("[agb-tex] cannot write %s\n", ppm_path);
                return 41;
            }
            printf("[agb-tex] nonbg=%u samples=%s ppm=%s\n", nonbg, ok ? "ok" : "MISMATCH", ppm_path);
            if (!ok || nonbg < 200) {
                printf("[agb-tex] FAILED\n");
                return 42;
            }
        }
        vkUnmapMemory(device, readback_memory);
    }

    printf("[agb-tex] OK\n");
    vkDeviceWaitIdle(device);
    return 0;
}
