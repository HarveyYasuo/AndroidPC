/*
 * AGB glibc BC texture demo.
 *
 * Proves the ACV BC module end to end on the real device: the guest creates a
 * texture with a compressed VkFormat, uploads BC blocks, and samples it. The
 * host never has a BC image: it decodes each block into an ordinary image
 * (RGBA8, R8, R8G8 or RGBA16F) and the guest samples the result through a
 * normal view, which is exactly what a D3D client does with BC resources.
 *
 * Each texture has three mip levels uploaded as three solid colours. Mip 0
 * and mip 1 are sampled separately (view baseMip/levelCount), so a wrong mip
 * forward or a wrong block decode changes the readback pixel.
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

#define BC_WIDTH 16u
#define BC_HEIGHT 16u
#define BC_MIPS 3u

typedef struct bc_vertex {
    float x, y;
    float u, v;
} bc_vertex;

typedef struct bc_case {
    VkFormat format;
    const char *name;
    uint32_t block_bytes;
    uint8_t block0[16];
    uint8_t block1[16];
    uint8_t block2[16];
    int check_mip0;
    int check_mip1;
    uint8_t expect_mask;
    uint8_t expect0[3];
    uint8_t expect1[3];
} bc_case;

static VkDevice g_device;
static VkPhysicalDeviceMemoryProperties g_memory;

static int find_memory(const VkPhysicalDeviceMemoryProperties *memory, uint32_t bits,
                       VkMemoryPropertyFlags required) {
    for (uint32_t i = 0; i < memory->memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && (memory->memoryTypes[i].propertyFlags & required) == required) {
            return (int) i;
        }
    }
    return -1;
}

static int make_buffer(VkDeviceSize size, VkBufferUsageFlags usage, VkBuffer *buffer,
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
    type = find_memory(&g_memory, req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
    if (type < 0) return -1;
    memset(&alloc, 0, sizeof(alloc));
    alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    alloc.allocationSize = req.size;
    alloc.memoryTypeIndex = (uint32_t) type;
    if (vkAllocateMemory(g_device, &alloc, NULL, memory) != VK_SUCCESS) return -1;
    if (vkBindBufferMemory(g_device, *buffer, *memory, 0) != VK_SUCCESS) return -1;
    return 0;
}

static void solid_block(uint8_t *dst, uint32_t bytes, const uint8_t *block) {
    memcpy(dst, block, bytes);
}

/* Builds the solid test blocks for the format. Colors are duplicated so each
 * 4x4 block has the same value: the exact block content is then irrelevant to
 * filtering or sampling coordinates. */
static void init_cases(bc_case *cases, uint32_t *count) {
    uint32_t n = 0;
    {
        bc_case *c = &cases[n++];
        memset(c, 0, sizeof(*c));
        c->format = VK_FORMAT_BC1_RGBA_UNORM_BLOCK;
        c->name = "bc1";
        c->block_bytes = 8;
        /* 565 red / 565 green, all indices 0. */
        c->block0[0] = 0x00; c->block0[1] = 0xF8;
        c->block0[2] = 0x1F; c->block0[3] = 0x00;
        c->block1[0] = 0xE0; c->block1[1] = 0x07;
        c->block1[2] = 0x1F; c->block1[3] = 0x00;
        c->block2[0] = 0x1F; c->block2[1] = 0x00;
        c->block2[2] = 0x00; c->block2[3] = 0xF8;
        c->check_mip0 = 1; c->check_mip1 = 1;
        c->expect0[0] = 255; c->expect0[1] = 0; c->expect0[2] = 0;
        c->expect1[0] = 0; c->expect1[1] = 255; c->expect1[2] = 0;
    }
    {
        bc_case *c = &cases[n++];
        memset(c, 0, sizeof(*c));
        c->format = VK_FORMAT_BC2_UNORM_BLOCK;
        c->name = "bc2";
        c->block_bytes = 16;
        memset(c->block0, 0xFF, 8);
        c->block0[8] = 0x00; c->block0[9] = 0xF8;
        c->block0[10] = 0x1F; c->block0[11] = 0x00;
        memset(c->block1, 0xFF, 8);
        c->block1[8] = 0xE0; c->block1[9] = 0x07;
        c->block1[10] = 0x1F; c->block1[11] = 0x00;
        memset(c->block2, 0xFF, 8);
        c->block2[8] = 0x1F; c->block2[9] = 0x00;
        c->block2[10] = 0x00; c->block2[11] = 0xF8;
        c->check_mip0 = 1; c->check_mip1 = 1;
        c->expect0[0] = 255; c->expect0[1] = 0; c->expect0[2] = 0;
        c->expect1[0] = 0; c->expect1[1] = 255; c->expect1[2] = 0;
    }
    {
        bc_case *c = &cases[n++];
        memset(c, 0, sizeof(*c));
        c->format = VK_FORMAT_BC3_UNORM_BLOCK;
        c->name = "bc3";
        c->block_bytes = 16;
        c->block0[0] = 0xFF;
        c->block0[8] = 0x00; c->block0[9] = 0xF8;
        c->block0[10] = 0x1F; c->block0[11] = 0x00;
        c->block1[0] = 0xFF;
        c->block1[8] = 0xE0; c->block1[9] = 0x07;
        c->block1[10] = 0x1F; c->block1[11] = 0x00;
        c->block2[0] = 0xFF;
        c->block2[8] = 0x1F; c->block2[9] = 0x00;
        c->block2[10] = 0x00; c->block2[11] = 0xF8;
        c->check_mip0 = 1; c->check_mip1 = 1;
        c->expect0[0] = 255; c->expect0[1] = 0; c->expect0[2] = 0;
        c->expect1[0] = 0; c->expect1[1] = 255; c->expect1[2] = 0;
    }
    {
        bc_case *c = &cases[n++];
        memset(c, 0, sizeof(*c));
        c->format = VK_FORMAT_BC4_UNORM_BLOCK;
        c->name = "bc4";
        c->block_bytes = 8;
        c->block0[0] = 0xFF; c->block0[1] = 0x00;
        c->block1[0] = 0x80; c->block1[1] = 0x00;
        c->block2[0] = 0x00; c->block2[1] = 0xFF;
        c->check_mip0 = 1; c->check_mip1 = 1;
        c->expect0[0] = 255; c->expect0[1] = 255; c->expect0[2] = 255;
        c->expect1[0] = 128; c->expect1[1] = 128; c->expect1[2] = 128;
    }
    {
        bc_case *c = &cases[n++];
        memset(c, 0, sizeof(*c));
        c->format = VK_FORMAT_BC5_UNORM_BLOCK;
        c->name = "bc5";
        c->block_bytes = 16;
        c->block0[0] = 0xFF; c->block0[1] = 0x00;
        c->block0[8] = 0x00; c->block0[9] = 0xFF;
        c->block1[0] = 0x00; c->block1[1] = 0xFF;
        c->block1[8] = 0xFF; c->block1[9] = 0x00;
        c->block2[0] = 0x80; c->block2[1] = 0x00;
        c->block2[8] = 0x80; c->block2[9] = 0x00;
        c->check_mip0 = 1; c->check_mip1 = 1;
        c->expect0[0] = 255; c->expect0[1] = 0; c->expect0[2] = 0;
        c->expect1[0] = 0; c->expect1[1] = 255; c->expect1[2] = 0;
    }
    {
        bc_case *c = &cases[n++];
        memset(c, 0, sizeof(*c));
        c->format = VK_FORMAT_BC7_UNORM_BLOCK;
        c->name = "bc7";
        c->block_bytes = 16;
        memset(c->block0, 0xFF, 16); /* mode 0, max endpoints -> white */
        memset(c->block1, 0x00, 16);
        memset(c->block2, 0x00, 16);
        c->check_mip0 = 1; c->check_mip1 = 0;
        c->expect0[0] = 255; c->expect0[1] = 255; c->expect0[2] = 255;
    }
    {
        bc_case *c = &cases[n++];
        memset(c, 0, sizeof(*c));
        c->format = VK_FORMAT_BC6H_UFLOAT_BLOCK;
        c->name = "bc6h";
        c->block_bytes = 16;
        memset(c->block0, 0x00, 16); /* zero HDR block */
        memset(c->block1, 0xFF, 16);
        memset(c->block2, 0xFF, 16);
        c->check_mip0 = 1; c->check_mip1 = 0;
        c->expect0[0] = 0; c->expect0[1] = 0; c->expect0[2] = 0;
    }
    *count = n;
    for (uint32_t i = 0; i < n; ++i) {
        /* The host picks the narrowest replacement the driver supports, so a
           one/two-channel BC format returns R (and G) only; check just those. */
        if (cases[i].format == VK_FORMAT_BC4_UNORM_BLOCK) {
            cases[i].expect_mask = 0x1;
        } else if (cases[i].format == VK_FORMAT_BC5_UNORM_BLOCK) {
            cases[i].expect_mask = 0x3;
        } else {
            cases[i].expect_mask = 0x7;
        }
    }
}

static int expect_rgb(const uint8_t *p, const uint8_t *e, int tol, uint8_t mask) {
    int c;
    for (c = 0; c < 3; ++c) {
        if (!(mask & (1u << c))) continue;
        if (p[c] > e[c] + tol || p[c] + tol < e[c]) return 0;
    }
    return 1;
}

int main(void) {
    const char *socket_path = getenv("AGB_SOCKET");
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physical = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties props;
    VkPhysicalDeviceMemoryProperties memory;
    VkPhysicalDeviceFeatures features;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t family = 0;
    VkBuffer vertex_buffer = VK_NULL_HANDLE, ubo_buffer = VK_NULL_HANDLE;
    VkBuffer readback = VK_NULL_HANDLE;
    VkDeviceMemory vertex_memory = VK_NULL_HANDLE, ubo_memory = VK_NULL_HANDLE;
    VkDeviceMemory readback_memory = VK_NULL_HANDLE;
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
    int family_found = 0, failures = 0;
    bc_case cases[8];
    uint32_t case_count = 0;
    const uint32_t width = 128, height = 128;
    const VkDeviceSize readback_bytes = (VkDeviceSize) width * height * 4u;

    if (!socket_path) socket_path = "?";
    printf("[agb-bc] starting (socket=%s)\n", socket_path);

    {
        VkApplicationInfo app;
        VkInstanceCreateInfo create;
        memset(&app, 0, sizeof(app));
        app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        app.pApplicationName = "AGB BC guest";
        app.apiVersion = VK_API_VERSION_1_1;
        memset(&create, 0, sizeof(create));
        create.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        create.pApplicationInfo = &app;
        rc = vkCreateInstance(&create, NULL, &instance);
        if (rc != VK_SUCCESS) { printf("[agb-bc] instance: %d\n", rc); return 2; }
    }
    count = 0;
    vkEnumeratePhysicalDevices(instance, &count, NULL);
    if (count < 1) { printf("[agb-bc] no device\n"); return 3; }
    count = 1;
    vkEnumeratePhysicalDevices(instance, &count, &physical);
    memset(&props, 0, sizeof(props));
    vkGetPhysicalDeviceProperties(physical, &props);
    memset(&features, 0, sizeof(features));
    vkGetPhysicalDeviceFeatures(physical, &features);
    printf("[agb-bc] device=%s textureCompressionBC=%d\n", props.deviceName,
           features.textureCompressionBC);
    if (!features.textureCompressionBC) {
        printf("[agb-bc] FAILED: virtual BC not advertised\n");
        return 4;
    }
    {
        VkPhysicalDeviceFeatures2 f2;
        memset(&f2, 0, sizeof(f2));
        f2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
        vkGetPhysicalDeviceFeatures2(physical, &f2);
        printf("[agb-bc] features2 geometry=%d bc=%d\n",
               f2.features.geometryShader, f2.features.textureCompressionBC);
    }
    {
        VkFormatProperties fp;
        memset(&fp, 0, sizeof(fp));
        vkGetPhysicalDeviceFormatProperties(physical, VK_FORMAT_BC1_RGBA_UNORM_BLOCK, &fp);
        printf("[agb-bc] bc1 props linear=0x%X optimal=0x%X buffer=0x%X\n",
               fp.linearTilingFeatures, fp.optimalTilingFeatures, fp.bufferFeatures);
    }
    {
        uint32_t queues = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(physical, &queues, NULL);
        VkQueueFamilyProperties *families =
            (VkQueueFamilyProperties *) malloc(queues * sizeof(*families));
        if (!families) return 5;
        vkGetPhysicalDeviceQueueFamilyProperties(physical, &queues, families);
        for (uint32_t f = 0; f < queues; ++f) {
            if ((families[f].queueFlags & VK_QUEUE_GRAPHICS_BIT) && families[f].queueCount) {
                family = f;
                family_found = 1;
                break;
            }
        }
        free(families);
        if (!family_found) { printf("[agb-bc] no graphics queue\n"); return 6; }
    }
    vkGetPhysicalDeviceMemoryProperties(physical, &memory);
    g_memory = memory;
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
        if (rc != VK_SUCCESS) { printf("[agb-bc] device: %d\n", rc); return 7; }
        vkGetDeviceQueue(device, family, 0, &queue);
        g_device = device;
    }

    /* Full-screen triangle and a zero UBO (the shared vertex shader adds it). */
    {
        const bc_vertex vertices[3] = {
            { -1.0f, -1.0f, 0.0f, 0.0f },
            {  3.0f, -1.0f, 2.0f, 0.0f },
            { -1.0f,  3.0f, 0.0f, 2.0f },
        };
        const float ubo[4] = { 0.0f, 0.0f, 0.0f, 0.0f };
        void *mapped = NULL;
        if (make_buffer(sizeof(vertices), VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                        &vertex_buffer, &vertex_memory) != 0) return 8;
        if (vkMapMemory(device, vertex_memory, 0, sizeof(vertices), 0, &mapped) != VK_SUCCESS) return 8;
        memcpy(mapped, vertices, sizeof(vertices));
        vkUnmapMemory(device, vertex_memory);
        if (make_buffer(sizeof(ubo), VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                        &ubo_buffer, &ubo_memory) != 0) return 9;
        mapped = NULL;
        if (vkMapMemory(device, ubo_memory, 0, sizeof(ubo), 0, &mapped) != VK_SUCCESS) return 9;
        memcpy(mapped, ubo, sizeof(ubo));
        vkUnmapMemory(device, ubo_memory);
    }

    /* 128x128 colour target and the readback buffer. */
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
        if (rc != VK_SUCCESS) { printf("[agb-bc] colour image: %d\n", rc); return 10; }
        vkGetImageMemoryRequirements(device, color_image, &req);
        type = find_memory(&memory, req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (type < 0) type = find_memory(&memory, req.memoryTypeBits, 0);
        if (type < 0) return 10;
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        alloc.allocationSize = req.size;
        alloc.memoryTypeIndex = (uint32_t) type;
        if (vkAllocateMemory(device, &alloc, NULL, &color_memory) != VK_SUCCESS) return 10;
        vkBindImageMemory(device, color_image, color_memory, 0);

        memset(&view_info, 0, sizeof(view_info));
        view_info.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        view_info.image = color_image;
        view_info.viewType = VK_IMAGE_VIEW_TYPE_2D;
        view_info.format = VK_FORMAT_R8G8B8A8_UNORM;
        view_info.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        view_info.subresourceRange.levelCount = 1;
        view_info.subresourceRange.layerCount = 1;
        if (vkCreateImageView(device, &view_info, NULL, &color_view) != VK_SUCCESS) return 11;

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
        if (vkCreateRenderPass(device, &pass_info, NULL, &pass) != VK_SUCCESS) return 12;

        memset(&fb_info, 0, sizeof(fb_info));
        fb_info.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
        fb_info.renderPass = pass;
        fb_info.attachmentCount = 1;
        fb_info.pAttachments = &color_view;
        fb_info.width = width;
        fb_info.height = height;
        fb_info.layers = 1;
        if (vkCreateFramebuffer(device, &fb_info, NULL, &framebuffer) != VK_SUCCESS) return 13;

        if (make_buffer(readback_bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                        &readback, &readback_memory) != 0) return 14;
    }

    /* Sampler, descriptor set and pipeline. */
    {
        VkSamplerCreateInfo sampler_info;
        VkDescriptorSetLayoutBinding bindings[2];
        VkDescriptorSetLayoutCreateInfo set_info;
        VkDescriptorPoolSize sizes[2];
        VkDescriptorPoolCreateInfo pool_info;
        VkDescriptorSetAllocateInfo alloc_info;
        VkPipelineLayoutCreateInfo layout_info;
        VkPushConstantRange push_range;
        VkShaderModuleCreateInfo module_info;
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

        memset(&sampler_info, 0, sizeof(sampler_info));
        sampler_info.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
        sampler_info.magFilter = VK_FILTER_NEAREST;
        sampler_info.minFilter = VK_FILTER_NEAREST;
        sampler_info.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
        sampler_info.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sampler_info.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sampler_info.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sampler_info.maxLod = 0.0f;
        if (vkCreateSampler(device, &sampler_info, NULL, &sampler) != VK_SUCCESS) return 15;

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
        if (vkCreateDescriptorSetLayout(device, &set_info, NULL, &set_layout) != VK_SUCCESS) return 16;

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
        if (vkCreateDescriptorPool(device, &pool_info, NULL, &ds_pool) != VK_SUCCESS) return 17;
        memset(&alloc_info, 0, sizeof(alloc_info));
        alloc_info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        alloc_info.descriptorPool = ds_pool;
        alloc_info.descriptorSetCount = 1;
        alloc_info.pSetLayouts = &set_layout;
        if (vkAllocateDescriptorSets(device, &alloc_info, &ds) != VK_SUCCESS) return 18;

        memset(&layout_info, 0, sizeof(layout_info));
        layout_info.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        layout_info.setLayoutCount = 1;
        layout_info.pSetLayouts = &set_layout;
        push_range.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
        push_range.offset = 0;
        push_range.size = 16;
        layout_info.pushConstantRangeCount = 1;
        layout_info.pPushConstantRanges = &push_range;
        if (vkCreatePipelineLayout(device, &layout_info, NULL, &layout) != VK_SUCCESS) return 19;

        memset(&module_info, 0, sizeof(module_info));
        module_info.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        module_info.codeSize = sizeof(agb_texture_vertex_spirv);
        module_info.pCode = agb_texture_vertex_spirv;
        if (vkCreateShaderModule(device, &module_info, NULL, &vs) != VK_SUCCESS) return 20;
        module_info.codeSize = sizeof(agb_texture_fragment_spirv);
        module_info.pCode = agb_texture_fragment_spirv;
        if (vkCreateShaderModule(device, &module_info, NULL, &fs) != VK_SUCCESS) return 21;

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
        binding.stride = sizeof(bc_vertex);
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
        if (vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &pipe_info, NULL, &pipeline) != VK_SUCCESS) {
            printf("[agb-bc] pipeline\n");
            return 22;
        }
    }

    {
        VkCommandPoolCreateInfo info;
        VkCommandBufferAllocateInfo alloc;
        VkFenceCreateInfo fence_info;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        info.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        info.queueFamilyIndex = family;
        if (vkCreateCommandPool(device, &info, NULL, &pool) != VK_SUCCESS) return 23;
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        alloc.commandPool = pool;
        alloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        alloc.commandBufferCount = 1;
        if (vkAllocateCommandBuffers(device, &alloc, &cmd) != VK_SUCCESS) return 24;
        memset(&fence_info, 0, sizeof(fence_info));
        fence_info.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        if (vkCreateFence(device, &fence_info, NULL, &fence) != VK_SUCCESS) return 25;
    }

    init_cases(cases, &case_count);

    for (uint32_t ci = 0; ci < case_count; ++ci) {
        const bc_case *c = &cases[ci];
        VkImage image = VK_NULL_HANDLE;
        VkDeviceMemory image_memory = VK_NULL_HANDLE;
        VkBuffer staging = VK_NULL_HANDLE;
        VkDeviceMemory staging_memory = VK_NULL_HANDLE;
        VkImageCreateInfo info;
        VkMemoryRequirements req;
        VkMemoryAllocateInfo alloc;
        VkImageMemoryBarrier barrier;
        VkBufferImageCopy region;
        VkImageSubresourceRange range;
        void *mapped = NULL;
        uint8_t *staging_base;
        VkDeviceSize offset;
        uint32_t blocks[BC_MIPS] = { 16, 4, 1 };
        uint32_t sizes[BC_MIPS] = { 16, 8, 4 };
        uint32_t total = 0;
        int type;

        for (uint32_t m = 0; m < BC_MIPS; ++m) total += blocks[m] * c->block_bytes;

        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        info.imageType = VK_IMAGE_TYPE_2D;
        info.format = c->format;
        info.extent.width = BC_WIDTH;
        info.extent.height = BC_HEIGHT;
        info.extent.depth = 1;
        info.mipLevels = BC_MIPS;
        info.arrayLayers = 1;
        info.samples = VK_SAMPLE_COUNT_1_BIT;
        info.tiling = VK_IMAGE_TILING_OPTIMAL;
        info.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        rc = vkCreateImage(device, &info, NULL, &image);
        if (rc != VK_SUCCESS) {
            printf("[agb-bc] %s image: %d\n", c->name, rc);
            failures++;
            continue;
        }
        vkGetImageMemoryRequirements(device, image, &req);
        type = find_memory(&memory, req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (type < 0) type = find_memory(&memory, req.memoryTypeBits, 0);
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        alloc.allocationSize = req.size;
        alloc.memoryTypeIndex = (uint32_t) type;
        if (vkAllocateMemory(device, &alloc, NULL, &image_memory) != VK_SUCCESS) {
            printf("[agb-bc] %s memory\n", c->name);
            failures++;
            continue;
        }
        vkBindImageMemory(device, image, image_memory, 0);

        if (make_buffer(total, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, &staging, &staging_memory) != 0) {
            printf("[agb-bc] %s staging\n", c->name);
            failures++;
            continue;
        }
        if (vkMapMemory(device, staging_memory, 0, VK_WHOLE_SIZE, 0, &mapped) != VK_SUCCESS) {
            printf("[agb-bc] %s staging map\n", c->name);
            failures++;
            continue;
        }
        staging_base = (uint8_t *) mapped;
        memset(staging_base, 0, (size_t) total);
        offset = 0;
        {
            const uint8_t *blocks_src[BC_MIPS] = { c->block0, c->block1, c->block2 };
            for (uint32_t m = 0; m < BC_MIPS; ++m) {
                for (uint32_t b = 0; b < blocks[m]; ++b) {
                    solid_block(staging_base + offset, c->block_bytes, blocks_src[m]);
                    offset += c->block_bytes;
                }
            }
        }
        vkUnmapMemory(device, staging_memory);

        for (uint32_t view_mip = 0; view_mip < 2; ++view_mip) {
            VkImageView view = VK_NULL_HANDLE;
            VkImageViewCreateInfo view_info;
            VkDescriptorBufferInfo ub_info;
            VkDescriptorImageInfo img_info;
            VkWriteDescriptorSet writes[2];
            VkCommandBufferBeginInfo begin;
            VkRenderPassBeginInfo rp_begin;
            VkClearValue clear;
            VkBuffer buffers[1];
            VkDeviceSize offsets[1];
            const float tint[4] = { 1.0f, 1.0f, 1.0f, 1.0f };
            uint8_t *rgba;

            memset(&view_info, 0, sizeof(view_info));
            view_info.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
            view_info.image = image;
            view_info.viewType = VK_IMAGE_VIEW_TYPE_2D;
            view_info.format = c->format;
            view_info.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            view_info.subresourceRange.baseMipLevel = view_mip;
            view_info.subresourceRange.levelCount = 1;
            view_info.subresourceRange.layerCount = 1;
            rc = vkCreateImageView(device, &view_info, NULL, &view);
            if (rc != VK_SUCCESS) {
                printf("[agb-bc] %s view mip%u: %d\n", c->name, view_mip, rc);
                failures++;
                break;
            }

            memset(&ub_info, 0, sizeof(ub_info));
            ub_info.buffer = ubo_buffer;
            ub_info.offset = 0;
            ub_info.range = 16;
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

            vkResetCommandBuffer(cmd, 0);
            memset(&begin, 0, sizeof(begin));
            begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
            begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
            vkBeginCommandBuffer(cmd, &begin);

            memset(&range, 0, sizeof(range));
            range.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            range.baseMipLevel = 0;
            range.levelCount = BC_MIPS;
            range.layerCount = 1;
            memset(&barrier, 0, sizeof(barrier));
            barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
            barrier.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
            barrier.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
            barrier.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
            barrier.image = image;
            barrier.subresourceRange = range;
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                                 VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &barrier);

            offset = 0;
            for (uint32_t m = 0; m < BC_MIPS; ++m) {
                memset(&region, 0, sizeof(region));
                region.bufferOffset = offset;
                region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
                region.imageSubresource.mipLevel = m;
                region.imageSubresource.layerCount = 1;
                region.imageExtent.width = sizes[m];
                region.imageExtent.height = sizes[m];
                region.imageExtent.depth = 1;
                vkCmdCopyBufferToImage(cmd, staging, image,
                                       VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
                offset += blocks[m] * c->block_bytes;
            }

            memset(&barrier, 0, sizeof(barrier));
            barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
            barrier.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
            barrier.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
            barrier.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
            barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
            barrier.image = image;
            barrier.subresourceRange = range;
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                 VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0,
                                 0, NULL, 0, NULL, 1, &barrier);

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
            vkCmdDraw(cmd, 3, 1, 0, 0);
            vkCmdEndRenderPass(cmd);

            memset(&barrier, 0, sizeof(barrier));
            barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
            barrier.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
            barrier.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
            barrier.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            barrier.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
            barrier.image = color_image;
            barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            barrier.subresourceRange.levelCount = 1;
            barrier.subresourceRange.layerCount = 1;
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                                 VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                                 0, NULL, 0, NULL, 1, &barrier);

            memset(&region, 0, sizeof(region));
            region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            region.imageSubresource.layerCount = 1;
            region.imageExtent.width = width;
            region.imageExtent.height = height;
            region.imageExtent.depth = 1;
            vkCmdCopyImageToBuffer(cmd, color_image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                   readback, 1, &region);
            vkEndCommandBuffer(cmd);

            {
                VkSubmitInfo submit_info;
                memset(&submit_info, 0, sizeof(submit_info));
                submit_info.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
                submit_info.commandBufferCount = 1;
                submit_info.pCommandBuffers = &cmd;
                vkResetFences(device, 1, &fence);
                rc = vkQueueSubmit(queue, 1, &submit_info, fence);
                if (rc == VK_SUCCESS) rc = vkWaitForFences(device, 1, &fence, VK_TRUE, 5000000000ull);
                if (rc != VK_SUCCESS) {
                    printf("[agb-bc] %s mip%u submit: %d\n", c->name, view_mip, rc);
                    failures++;
                    vkDestroyImageView(device, view, NULL);
                    break;
                }
            }

            mapped = NULL;
            if (vkMapMemory(device, readback_memory, 0, VK_WHOLE_SIZE, 0, &mapped) != VK_SUCCESS) {
                printf("[agb-bc] %s mip%u readback map\n", c->name, view_mip);
                failures++;
                vkDestroyImageView(device, view, NULL);
                break;
            }
            rgba = (uint8_t *) mapped;
            {
                const uint8_t *p = rgba + ((height / 2) * width + width / 2) * 4u;
                const uint8_t *expect = view_mip ? c->expect1 : c->expect0;
                int check = view_mip ? c->check_mip1 : c->check_mip0;
                printf("[agb-bc] %s mip%u sample=%u,%u,%u expect=%u,%u,%u mask=0x%X\n",
                       c->name, view_mip, p[0], p[1], p[2],
                       expect[0], expect[1], expect[2], c->expect_mask);
                if (check && !expect_rgb(p, expect, 4, c->expect_mask)) {
                    printf("[agb-bc] %s mip%u MISMATCH\n", c->name, view_mip);
                    failures++;
                }
            }
            vkUnmapMemory(device, readback_memory);
            vkDestroyImageView(device, view, NULL);
        }

        vkDestroyBuffer(device, staging, NULL);
        vkFreeMemory(device, staging_memory, NULL);
        vkDestroyImage(device, image, NULL);
        vkFreeMemory(device, image_memory, NULL);
    }

    printf("[agb-bc] result=%s failures=%d\n", failures ? "FAILED" : "ok", failures);
    vkDeviceWaitIdle(device);
    return failures ? 1 : 0;
}
