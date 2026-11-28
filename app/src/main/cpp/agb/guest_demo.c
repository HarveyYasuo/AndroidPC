/*
 * AGB glibc demo: a normal Vulkan program run inside PRoot.
 *
 * It links against the Linux Vulkan loader (libvulkan.so.1) and discovers the
 * AGB ICD through VK_ICD_FILENAMES. All geometry and SPIR-V originate here;
 * the ICD forwards the commands to the Android host.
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

#define AGB_WIDTH 160u
#define AGB_HEIGHT 160u

#define AGB_O_WRONLY 1
#define AGB_O_CREAT 64
#define AGB_O_TRUNC 512

typedef struct demo_vertex {
    float x, y;
    float r, g, b;
} demo_vertex;

static float demo_sin(float x) {
    float x2 = x * x;
    return x * (1.0f - x2 / 6.0f + (x2 * x2) / 120.0f - (x2 * x2 * x2) / 5040.0f);
}

static float demo_cos(float x) {
    float x2 = x * x;
    return 1.0f - x2 / 2.0f + (x2 * x2) / 24.0f - (x2 * x2 * x2) / 720.0f;
}

static int demo_write_ppm(const char *path, const uint8_t *rgba, unsigned width, unsigned height) {
    char header[64];
    int fd;
    unsigned x, y;
    int n = 0;
    char digits[12];
    int d;
    const char *prefix = "P6\n";
    while (*prefix) header[n++] = *prefix++;
    d = 0;
    {
        unsigned v = width;
        char tmp[12];
        int t = 0;
        if (!v) tmp[t++] = '0';
        while (v) { tmp[t++] = (char) ('0' + v % 10); v /= 10; }
        while (t) digits[d++] = tmp[--t];
    }
    for (int i = 0; i < d; ++i) header[n++] = digits[i];
    header[n++] = ' ';
    d = 0;
    {
        unsigned v = height;
        char tmp[12];
        int t = 0;
        if (!v) tmp[t++] = '0';
        while (v) { tmp[t++] = (char) ('0' + v % 10); v /= 10; }
        while (t) digits[d++] = tmp[--t];
    }
    for (int i = 0; i < d; ++i) header[n++] = digits[i];
    header[n++] = '\n';
    header[n++] = '2';
    header[n++] = '5';
    header[n++] = '5';
    header[n++] = '\n';

    fd = open(path, AGB_O_WRONLY | AGB_O_CREAT | AGB_O_TRUNC, 0644);
    if (fd < 0) return -1;
    write(fd, header, (unsigned long) n);
    for (y = 0; y < height; ++y) {
        for (x = 0; x < width; ++x) {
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

int main(void) {
    const char *socket_path = getenv("AGB_SOCKET");
    const char *ppm_path = getenv("AGB_PPM");
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physical = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties props;
    VkPhysicalDeviceMemoryProperties memory;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    VkBuffer vertex_buffer = VK_NULL_HANDLE, readback = VK_NULL_HANDLE;
    VkDeviceMemory vertex_memory = VK_NULL_HANDLE, readback_memory = VK_NULL_HANDLE;
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory image_memory = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
    VkRenderPass pass = VK_NULL_HANDLE;
    VkFramebuffer framebuffer = VK_NULL_HANDLE;
    VkPipelineLayout layout = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
    VkShaderModule vs = VK_NULL_HANDLE, fs = VK_NULL_HANDLE;
    VkCommandPool pool = VK_NULL_HANDLE;
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    VkBufferMemoryBarrier barrier_hint;
    demo_vertex vertices[3];
    VkResult rc;
    uint32_t count = 0;
    uint32_t family = 0;
    int family_found = 0;
    const uint32_t width = AGB_WIDTH, height = AGB_HEIGHT;
    const VkDeviceSize vertex_bytes = sizeof(vertices);
    const VkDeviceSize readback_bytes = (VkDeviceSize) width * height * 4u;

    (void) barrier_hint;
    (void) socket_path;
    if (!ppm_path) ppm_path = "/agb/triangle-glibc.ppm";

    printf("[agb-demo] starting (socket=%s)\n", socket_path ? socket_path : "/agb/host.sock");

    {
        VkApplicationInfo app;
        VkInstanceCreateInfo create;
        memset(&app, 0, sizeof(app));
        app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        app.pApplicationName = "AGB glibc guest";
        app.apiVersion = VK_API_VERSION_1_1;
        memset(&create, 0, sizeof(create));
        create.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        create.pApplicationInfo = &app;
        rc = vkCreateInstance(&create, NULL, &instance);
        if (rc != VK_SUCCESS) {
            printf("[agb-demo] vkCreateInstance failed: %d\n", rc);
            return 2;
        }
    }
    count = 0;
    vkEnumeratePhysicalDevices(instance, &count, NULL);
    if (count < 1) {
        printf("[agb-demo] no physical devices\n");
        return 3;
    }
    count = 1;
    vkEnumeratePhysicalDevices(instance, &count, &physical);
    memset(&props, 0, sizeof(props));
    vkGetPhysicalDeviceProperties(physical, &props);
    printf("[agb-demo] device=%s api=%u.%u.%u vendor=0x%04X device=0x%04X driver=0x%08X\n",
           props.deviceName, VK_VERSION_MAJOR(props.apiVersion), VK_VERSION_MINOR(props.apiVersion),
           VK_VERSION_PATCH(props.apiVersion), props.vendorID, props.deviceID,
           props.driverVersion);

    {
        uint32_t queues = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(physical, &queues, NULL);
        VkQueueFamilyProperties *families = (VkQueueFamilyProperties *) malloc(queues * sizeof(*families));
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
        if (!family_found) {
            printf("[agb-demo] no graphics queue\n");
            return 5;
        }
    }
    vkGetPhysicalDeviceMemoryProperties(physical, &memory);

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
        if (rc != VK_SUCCESS) {
            printf("[agb-demo] vkCreateDevice failed: %d\n", rc);
            return 6;
        }
        vkGetDeviceQueue(device, family, 0, &queue);
    }

    /* Guest geometry. */
    {
        const float angle = 0.35f;
        const float c = demo_cos(angle), s = demo_sin(angle);
        const float base[3][2] = { { -0.62f, -0.48f }, { 0.62f, -0.48f }, { 0.0f, 0.68f } };
        const float colors[3][3] = {
            { 0.95f, 0.15f, 0.12f },
            { 0.15f, 0.85f, 0.25f },
            { 0.20f, 0.35f, 0.98f },
        };
        for (int i = 0; i < 3; ++i) {
            vertices[i].x = base[i][0] * c - base[i][1] * s;
            vertices[i].y = base[i][0] * s + base[i][1] * c;
            vertices[i].r = colors[i][0];
            vertices[i].g = colors[i][1];
            vertices[i].b = colors[i][2];
        }
    }

    {
        VkBufferCreateInfo info;
        VkMemoryRequirements req;
        VkMemoryAllocateInfo alloc;
        int type;
        void *mapped = NULL;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        info.size = vertex_bytes;
        info.usage = VK_BUFFER_USAGE_VERTEX_BUFFER_BIT;
        info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        rc = vkCreateBuffer(device, &info, NULL, &vertex_buffer);
        if (rc != VK_SUCCESS) { printf("[agb-demo] vertex buffer: %d\n", rc); return 7; }
        vkGetBufferMemoryRequirements(device, vertex_buffer, &req);
        type = demo_find_memory(&memory, req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
        if (type < 0) { printf("[agb-demo] no host-visible memory\n"); return 8; }
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        alloc.allocationSize = req.size;
        alloc.memoryTypeIndex = (uint32_t) type;
        rc = vkAllocateMemory(device, &alloc, NULL, &vertex_memory);
        if (rc != VK_SUCCESS) { printf("[agb-demo] vertex memory: %d\n", rc); return 9; }
        rc = vkBindBufferMemory(device, vertex_buffer, vertex_memory, 0);
        if (rc != VK_SUCCESS) { printf("[agb-demo] vertex bind: %d\n", rc); return 10; }
        rc = vkMapMemory(device, vertex_memory, 0, vertex_bytes, 0, &mapped);
        if (rc != VK_SUCCESS) { printf("[agb-demo] vertex map: %d\n", rc); return 11; }
        memcpy(mapped, vertices, sizeof(vertices));
        vkUnmapMemory(device, vertex_memory);
    }

    {
        VkShaderModuleCreateInfo info;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        info.codeSize = sizeof(agb_vertex_spirv);
        info.pCode = agb_vertex_spirv;
        rc = vkCreateShaderModule(device, &info, NULL, &vs);
        if (rc != VK_SUCCESS) { printf("[agb-demo] vertex shader: %d\n", rc); return 12; }
        info.codeSize = sizeof(agb_fragment_spirv);
        info.pCode = agb_fragment_spirv;
        rc = vkCreateShaderModule(device, &info, NULL, &fs);
        if (rc != VK_SUCCESS) { printf("[agb-demo] fragment shader: %d\n", rc); return 13; }

        /* SPIR-V probe: ClipDistance declared *and* stored. The ICD must reject
           it before upload because the bridge cannot reproduce it. */
        {
            static const uint32_t clip_used[] = {
                0x07230203u, 0x00010000u, 0u, 5u, 0u, /* header, bound 5 */
                0x00020011u, 32u,                     /* OpCapability ClipDistance */
                0x00040047u, 1u, 11u, 7u,             /* OpDecorate %1 BuiltIn ClipDistance */
                0x00040020u, 2u, 3u, 3u,              /* OpTypePointer %2 Output float */
                0x00030016u, 3u, 32u,                 /* OpTypeFloat %3 32 */
                0x0004003Bu, 2u, 1u, 3u,              /* OpVariable %2 %1 Output */
                0x0004002Bu, 3u, 4u, 0x3F800000u,     /* OpConstant %3 %4 1.0 */
                0x0003003Eu, 1u, 4u,                  /* OpStore %1 %4 */
            };
            VkShaderModule probe = VK_NULL_HANDLE;
            VkShaderModuleCreateInfo probe_info;
            memset(&probe_info, 0, sizeof(probe_info));
            probe_info.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
            probe_info.codeSize = sizeof(clip_used);
            probe_info.pCode = clip_used;
            rc = vkCreateShaderModule(device, &probe_info, NULL, &probe);
            printf("[agb-demo] probe clip-distance rc=%d expect=%d\n", rc, VK_ERROR_FEATURE_NOT_PRESENT);
            if (rc != VK_ERROR_FEATURE_NOT_PRESENT) {
                printf("[agb-demo] FAILED: clip/cull usage was not rejected\n");
                return 13;
            }
        }
    }

    {
        VkImageCreateInfo info;
        VkMemoryRequirements req;
        VkMemoryAllocateInfo alloc;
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
        rc = vkCreateImage(device, &info, NULL, &image);
        if (rc != VK_SUCCESS) { printf("[agb-demo] image: %d\n", rc); return 14; }
        vkGetImageMemoryRequirements(device, image, &req);
        type = demo_find_memory(&memory, req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (type < 0) type = demo_find_memory(&memory, req.memoryTypeBits, 0);
        if (type < 0) { printf("[agb-demo] no image memory\n"); return 15; }
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        alloc.allocationSize = req.size;
        alloc.memoryTypeIndex = (uint32_t) type;
        rc = vkAllocateMemory(device, &alloc, NULL, &image_memory);
        if (rc != VK_SUCCESS) { printf("[agb-demo] image memory: %d\n", rc); return 16; }
        vkBindImageMemory(device, image, image_memory, 0);
    }

    {
        VkImageViewCreateInfo info;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        info.image = image;
        info.viewType = VK_IMAGE_VIEW_TYPE_2D;
        info.format = VK_FORMAT_R8G8B8A8_UNORM;
        info.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        info.subresourceRange.levelCount = 1;
        info.subresourceRange.layerCount = 1;
        rc = vkCreateImageView(device, &info, NULL, &view);
        if (rc != VK_SUCCESS) { printf("[agb-demo] view: %d\n", rc); return 17; }
    }

    {
        VkAttachmentDescription attachment;
        VkAttachmentReference reference;
        VkSubpassDescription subpass;
        VkSubpassDependency dependency;
        VkRenderPassCreateInfo info;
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
        memset(&dependency, 0, sizeof(dependency));
        dependency.srcSubpass = VK_SUBPASS_EXTERNAL;
        dependency.dstSubpass = 0;
        dependency.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        dependency.dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        dependency.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
        info.attachmentCount = 1;
        info.pAttachments = &attachment;
        info.subpassCount = 1;
        info.pSubpasses = &subpass;
        info.dependencyCount = 1;
        info.pDependencies = &dependency;
        rc = vkCreateRenderPass(device, &info, NULL, &pass);
        if (rc != VK_SUCCESS) { printf("[agb-demo] render pass: %d\n", rc); return 18; }
    }

    {
        VkFramebufferCreateInfo info;
        VkImageView attachments[1];
        attachments[0] = view;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
        info.renderPass = pass;
        info.attachmentCount = 1;
        info.pAttachments = attachments;
        info.width = width;
        info.height = height;
        info.layers = 1;
        rc = vkCreateFramebuffer(device, &info, NULL, &framebuffer);
        if (rc != VK_SUCCESS) { printf("[agb-demo] framebuffer: %d\n", rc); return 19; }
    }

    {
        VkPipelineLayoutCreateInfo layout_info;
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
        VkGraphicsPipelineCreateInfo info;

        memset(&layout_info, 0, sizeof(layout_info));
        layout_info.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        rc = vkCreatePipelineLayout(device, &layout_info, NULL, &layout);
        if (rc != VK_SUCCESS) { printf("[agb-demo] pipeline layout: %d\n", rc); return 20; }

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
        binding.stride = sizeof(demo_vertex);
        binding.inputRate = VK_VERTEX_INPUT_RATE_VERTEX;
        memset(attributes, 0, sizeof(attributes));
        attributes[0].location = 0;
        attributes[0].binding = 0;
        attributes[0].format = VK_FORMAT_R32G32_SFLOAT;
        attributes[0].offset = 0;
        attributes[1].location = 1;
        attributes[1].binding = 0;
        attributes[1].format = VK_FORMAT_R32G32B32_SFLOAT;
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
        viewport.width = 1.0f;
        viewport.height = 1.0f;
        viewport.maxDepth = 1.0f;
        memset(&scissor, 0, sizeof(scissor));
        scissor.extent.width = 1;
        scissor.extent.height = 1;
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

        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
        info.stageCount = 2;
        info.pStages = stages;
        info.pVertexInputState = &vertex_input;
        info.pInputAssemblyState = &assembly;
        info.pViewportState = &viewport_state;
        info.pRasterizationState = &raster;
        info.pMultisampleState = &multisample;
        info.pColorBlendState = &blend;
        info.pDynamicState = &dynamic;
        info.layout = layout;
        info.renderPass = pass;
        info.subpass = 0;
        rc = vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &info, NULL, &pipeline);
        if (rc != VK_SUCCESS) { printf("[agb-demo] pipeline: %d\n", rc); return 21; }

        /* Negative probes: state the Mali driver lacks must be rejected with
           VK_ERROR_FEATURE_NOT_PRESENT instead of rendering something wrong. */
        {
            VkPipelineRasterizationStateCreateInfo bad_raster = raster;
            VkPipeline probe = VK_NULL_HANDLE;
            int failures = 0;

            bad_raster.depthClampEnable = VK_TRUE;
            info.pRasterizationState = &bad_raster;
            rc = vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &info, NULL, &probe);
            printf("[agb-demo] probe depthClamp rc=%d expect=%d\n", rc, VK_ERROR_FEATURE_NOT_PRESENT);
            if (rc != VK_ERROR_FEATURE_NOT_PRESENT) failures++;

            bad_raster = raster;
            bad_raster.polygonMode = VK_POLYGON_MODE_LINE;
            rc = vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &info, NULL, &probe);
            printf("[agb-demo] probe wireframe rc=%d expect=%d\n", rc, VK_ERROR_FEATURE_NOT_PRESENT);
            if (rc != VK_ERROR_FEATURE_NOT_PRESENT) failures++;

            info.pRasterizationState = &raster;
            blend.logicOpEnable = VK_TRUE;
            rc = vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &info, NULL, &probe);
            printf("[agb-demo] probe logicOp rc=%d expect=%d\n", rc, VK_ERROR_FEATURE_NOT_PRESENT);
            if (rc != VK_ERROR_FEATURE_NOT_PRESENT) failures++;
            blend.logicOpEnable = VK_FALSE;

            viewport_state.viewportCount = 2;
            viewport_state.scissorCount = 2;
            rc = vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &info, NULL, &probe);
            printf("[agb-demo] probe multiViewport rc=%d expect=%d\n", rc, VK_ERROR_FEATURE_NOT_PRESENT);
            if (rc != VK_ERROR_FEATURE_NOT_PRESENT) failures++;
            viewport_state.viewportCount = 1;
            viewport_state.scissorCount = 1;

            blend_attachment.srcColorBlendFactor = VK_BLEND_FACTOR_SRC1_COLOR;
            rc = vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &info, NULL, &probe);
            printf("[agb-demo] probe dualSrcBlend rc=%d expect=%d\n", rc, VK_ERROR_FEATURE_NOT_PRESENT);
            if (rc != VK_ERROR_FEATURE_NOT_PRESENT) failures++;
            blend_attachment.srcColorBlendFactor = VK_BLEND_FACTOR_ONE;

            if (failures) { printf("[agb-demo] FAILED: %d pipeline probe(s)\n", failures); return 21; }
        }
    }

    /* Readback buffer. */
    {
        VkBufferCreateInfo info;
        VkMemoryRequirements req;
        VkMemoryAllocateInfo alloc;
        int type;
        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        info.size = readback_bytes;
        info.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        rc = vkCreateBuffer(device, &info, NULL, &readback);
        if (rc != VK_SUCCESS) { printf("[agb-demo] readback buffer: %d\n", rc); return 22; }
        vkGetBufferMemoryRequirements(device, readback, &req);
        type = demo_find_memory(&memory, req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
        if (type < 0) { printf("[agb-demo] no readback memory\n"); return 23; }
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        alloc.allocationSize = req.size;
        alloc.memoryTypeIndex = (uint32_t) type;
        rc = vkAllocateMemory(device, &alloc, NULL, &readback_memory);
        if (rc != VK_SUCCESS) { printf("[agb-demo] readback memory: %d\n", rc); return 24; }
        vkBindBufferMemory(device, readback, readback_memory, 0);
    }

    {
        VkCommandPoolCreateInfo info;
        VkCommandBufferAllocateInfo alloc;
        VkCommandBufferBeginInfo begin;
        VkRenderPassBeginInfo rp_begin;
        VkClearValue clear;
        VkBuffer buffers[1];
        VkDeviceSize offsets[1];
        VkBufferImageCopy region;
        VkFenceCreateInfo fence_info;
        VkSubmitInfo submit;

        memset(&info, 0, sizeof(info));
        info.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        info.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        info.queueFamilyIndex = family;
        rc = vkCreateCommandPool(device, &info, NULL, &pool);
        if (rc != VK_SUCCESS) { printf("[agb-demo] pool: %d\n", rc); return 25; }
        memset(&alloc, 0, sizeof(alloc));
        alloc.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        alloc.commandPool = pool;
        alloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        alloc.commandBufferCount = 1;
        rc = vkAllocateCommandBuffers(device, &alloc, &cmd);
        if (rc != VK_SUCCESS) { printf("[agb-demo] cmd: %d\n", rc); return 26; }
        memset(&begin, 0, sizeof(begin));
        begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        vkBeginCommandBuffer(cmd, &begin);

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
        vkCmdDraw(cmd, 3, 1, 0, 0);
        vkCmdEndRenderPass(cmd);

        /* Mali only makes the attachment visible to the copy with an explicit
           dependency; without it vkCmdCopyImageToBuffer reads zeros. */
        {
            VkImageMemoryBarrier barrier;
            memset(&barrier, 0, sizeof(barrier));
            barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
            barrier.oldLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
            barrier.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
            barrier.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            barrier.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
            barrier.image = image;
            barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            barrier.subresourceRange.levelCount = 1;
            barrier.subresourceRange.layerCount = 1;
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                                 VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                                 0, NULL, 0, NULL, 1, &barrier);
        }

        memset(&region, 0, sizeof(region));
        region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        region.imageSubresource.layerCount = 1;
        region.imageExtent.width = width;
        region.imageExtent.height = height;
        region.imageExtent.depth = 1;
        vkCmdCopyImageToBuffer(cmd, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, readback, 1, &region);
        rc = vkEndCommandBuffer(cmd);
        if (rc != VK_SUCCESS) { printf("[agb-demo] end cmd: %d\n", rc); return 27; }

        memset(&fence_info, 0, sizeof(fence_info));
        fence_info.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        rc = vkCreateFence(device, &fence_info, NULL, &fence);
        if (rc != VK_SUCCESS) { printf("[agb-demo] fence: %d\n", rc); return 28; }
        memset(&submit, 0, sizeof(submit));
        submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &cmd;
        rc = vkQueueSubmit(queue, 1, &submit, fence);
        if (rc != VK_SUCCESS) { printf("[agb-demo] submit: %d\n", rc); return 29; }
        rc = vkWaitForFences(device, 1, &fence, VK_TRUE, 5000000000ull);
        if (rc != VK_SUCCESS) { printf("[agb-demo] wait: %d\n", rc); return 30; }
    }

    {
        void *mapped = NULL;
        uint8_t *rgba;
        unsigned nonbg = 0;
        uint64_t sum[3] = { 0, 0, 0 };
        uint32_t center;
        rc = vkMapMemory(device, readback_memory, 0, VK_WHOLE_SIZE, 0, &mapped);
        if (rc != VK_SUCCESS) { printf("[agb-demo] readback map: %d\n", rc); return 31; }
        rgba = (uint8_t *) mapped;
        for (unsigned i = 0; i < width * height; ++i) {
            if (rgba[i * 4] > 40 || rgba[i * 4 + 1] > 40 || rgba[i * 4 + 2] > 60) nonbg++;
            sum[0] += rgba[i * 4];
            sum[1] += rgba[i * 4 + 1];
            sum[2] += rgba[i * 4 + 2];
        }
        center = ((uint32_t) rgba[(height / 2 * width + width / 2) * 4] << 16) |
                 ((uint32_t) rgba[(height / 2 * width + width / 2) * 4 + 1] << 8) |
                 rgba[(height / 2 * width + width / 2) * 4 + 2];
        printf("[agb-demo] frame %ux%u nonbg=%u avg=%llu,%llu,%llu center=0x%06X\n",
               width, height, nonbg, (unsigned long long) (sum[0] / (width * height)),
               (unsigned long long) (sum[1] / (width * height)),
               (unsigned long long) (sum[2] / (width * height)), center);
        if (demo_write_ppm(ppm_path, rgba, width, height) != 0) {
            printf("[agb-demo] cannot write %s\n", ppm_path);
            return 32;
        }
        if (nonbg < 100) {
            printf("[agb-demo] FAILED: no triangle pixels\n");
            return 33;
        }
        vkUnmapMemory(device, readback_memory);
        printf("[agb-demo] OK ppm=%s\n", ppm_path);
    }

    vkDeviceWaitIdle(device);
    vkDestroyFence(device, fence, NULL);
    vkDestroyCommandPool(device, pool, NULL);
    vkDestroyPipeline(device, pipeline, NULL);
    vkDestroyPipelineLayout(device, layout, NULL);
    vkDestroyFramebuffer(device, framebuffer, NULL);
    vkDestroyRenderPass(device, pass, NULL);
    vkDestroyImageView(device, view, NULL);
    vkDestroyImage(device, image, NULL);
    vkFreeMemory(device, image_memory, NULL);
    vkDestroyBuffer(device, readback, NULL);
    vkFreeMemory(device, readback_memory, NULL);
    vkDestroyBuffer(device, vertex_buffer, NULL);
    vkFreeMemory(device, vertex_memory, NULL);
    vkDestroyShaderModule(device, vs, NULL);
    vkDestroyShaderModule(device, fs, NULL);
    vkDestroyDevice(device, NULL);
    vkDestroyInstance(instance, NULL);
    return 0;
}
