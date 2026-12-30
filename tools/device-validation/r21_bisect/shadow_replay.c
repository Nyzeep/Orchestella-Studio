/* SPDX-License-Identifier: GPL-3.0-or-later
 * Isolated R21 Niri overview. Inputs are local captures, never shipped.
 * Usage: shadow_replay vertex.spv fragment.spv draws.bin mask output [static|stride|topology|both] [source8|source32|packed10]
 * Cursor trial: replace fragment with the captured texture FS, mask=1, static,
 * then linear|nearest (suffix 8 for unblended, 10 for native RGB10) and the external 24x24 premultiplied BGRA.
 * Single-target scene: vs shadow_fs draws 15 output static scene8|scene16|scene32 cursor.bgra texture_fs
 * Append "nearest" to the scene name for nearest sampling. No region is read back separately.
 * scene32base renders the entire scene with the inner nearest cursor only.
 * The independent output cursor is composited after projection by r21_scene.py.
 * 1/2/4/8 select the four strips, 15 reproduces all four in order. */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

#define WIDTH 1278
#define HEIGHT 692
#define IMAGE_BYTES (WIDTH * HEIGHT * 4u)
#define CHECK(cond) do { if (!(cond)) { fprintf(stderr, "failed line %d: %s\n", __LINE__, #cond); exit(1); } } while (0)
#define VK(call) do { VkResult result = (call); if (result != VK_SUCCESS) { \
    fprintf(stderr, "VkResult=%d line %d: %s\n", result, __LINE__, #call); exit(1); } } while (0)

typedef struct {
    uint8_t vs[72], fs[148], corners[32], rectangle[16];
} Draw;
_Static_assert(sizeof(Draw) == 268, "unexpected padding");
static VkDevice device;
static VkPhysicalDeviceMemoryProperties mem;

static VkDeviceMemory allocate(VkMemoryRequirements req, VkMemoryPropertyFlags flags) {
    uint32_t i = 0;
    for (; i < mem.memoryTypeCount; ++i)
        if ((req.memoryTypeBits & (1u << i)) && (mem.memoryTypes[i].propertyFlags & flags) == flags) break;
    CHECK(i < mem.memoryTypeCount);
    VkMemoryAllocateInfo info = {.sType=VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                                 .allocationSize=req.size, .memoryTypeIndex=i};
    VkDeviceMemory out;
    VK(vkAllocateMemory(device, &info, NULL, &out));
    return out;
}

static VkShaderModule shader(const char *path) {
    FILE *f = fopen(path, "rb");
    CHECK(f && fseek(f, 0, SEEK_END) == 0);
    long n = ftell(f);
    CHECK(n >= 20 && n <= 1024*1024 && n % 4 == 0);
    rewind(f);
    uint32_t *words = malloc(n);
    CHECK(words && fread(words, n, 1, f) == 1 && fclose(f) == 0 && words[0] == 0x07230203);
    VkShaderModuleCreateInfo info = {.sType=VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
                                     .codeSize=(size_t)n, .pCode=words};
    VkShaderModule out;
    VK(vkCreateShaderModule(device, &info, NULL, &out));
    free(words);
    return out;
}

/* A texture-array slot in set 2 is used by the unmodified cursor fragment module.
 * Use the same vertex shader and a reconstructed 1:1 placement, not shadow UBOs. */
typedef struct {
    VkImage image;
    VkImageView view;
    VkDeviceMemory memory;
    VkSampler sampler;
    VkDescriptorPool pool;
    VkDescriptorSet set;
    VkDescriptorSetLayout layouts[2];
} Cursor;

static void cursor_init(Cursor *c, VkFilter filter) {
    VkImageCreateInfo ci = {.sType=VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType=VK_IMAGE_TYPE_2D,
        .format=VK_FORMAT_B8G8R8A8_UNORM, .extent={24,24,1}, .mipLevels=1, .arrayLayers=1,
        .samples=VK_SAMPLE_COUNT_1_BIT, .usage=VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT};
    VK(vkCreateImage(device, &ci, NULL, &c->image));
    VkMemoryRequirements req;
    vkGetImageMemoryRequirements(device, c->image, &req);
    c->memory = allocate(req, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    VK(vkBindImageMemory(device, c->image, c->memory, 0));
    VkImageViewCreateInfo vi = {.sType=VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image=c->image,
        .viewType=VK_IMAGE_VIEW_TYPE_2D, .format=ci.format, .subresourceRange={VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1}};
    VK(vkCreateImageView(device, &vi, NULL, &c->view));
    VkSamplerCreateInfo si = {.sType=VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO, .magFilter=filter, .minFilter=filter,
        .addressModeU=VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, .addressModeV=VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE};
    VK(vkCreateSampler(device, &si, NULL, &c->sampler));
    VkDescriptorSetLayoutCreateInfo dl = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    VK(vkCreateDescriptorSetLayout(device, &dl, NULL, &c->layouts[0]));
    VkDescriptorSetLayoutBinding binding = {128, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1,
                                            VK_SHADER_STAGE_FRAGMENT_BIT, NULL};
    dl.bindingCount = 1;
    dl.pBindings = &binding;
    VK(vkCreateDescriptorSetLayout(device, &dl, NULL, &c->layouts[1]));
    VkDescriptorPoolSize size = {binding.descriptorType, 1};
    VkDescriptorPoolCreateInfo pool = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
        .maxSets=1, .poolSizeCount=1, .pPoolSizes=&size};
    VK(vkCreateDescriptorPool(device, &pool, NULL, &c->pool));
    VkDescriptorSetAllocateInfo ai = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool=c->pool, .descriptorSetCount=1, .pSetLayouts=&c->layouts[1]};
    VK(vkAllocateDescriptorSets(device, &ai, &c->set));
    VkDescriptorImageInfo info = {c->sampler, c->view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    VkWriteDescriptorSet write = {.sType=VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet=c->set, .dstBinding=128,
        .descriptorCount=1, .descriptorType=binding.descriptorType, .pImageInfo=&info};
    vkUpdateDescriptorSets(device, 1, &write, 0, NULL);
}

static void cursor_upload(Cursor *c, VkCommandBuffer cmd, VkBuffer buffer) {
    VkImageMemoryBarrier barrier = {.sType=VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .image=c->image,
        .srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED,
        .newLayout=VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .dstAccessMask=VK_ACCESS_TRANSFER_WRITE_BIT,
        .subresourceRange={VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1}};
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         0, 0, NULL, 0, NULL, 1, &barrier);
    VkBufferImageCopy copy = {.bufferOffset=6656, .imageSubresource={VK_IMAGE_ASPECT_COLOR_BIT,0,0,1},
                               .imageExtent={24,24,1}};
    vkCmdCopyBufferToImage(cmd, buffer, c->image, barrier.newLayout, 1, &copy);
    barrier.oldLayout = barrier.newLayout;
    barrier.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    barrier.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                         0, 0, NULL, 0, NULL, 1, &barrier);
}

int main(int argc, char **argv) {
    CHECK(argc >= 6 && argc <= 10);
    const char *mode = argc >= 7 ? argv[6] : "static";
    int scene = argc == 10;
    int cursor = argc >= 9;
    int scene8 = scene && (!strcmp(argv[7], "scene8") || !strcmp(argv[7], "scene8nearest"));
    int scene16 = scene && (!strcmp(argv[7], "scene16") || !strcmp(argv[7], "scene16nearest"));
    int separate = scene && !strcmp(argv[7], "scene32base");
    int scene32 = separate || (scene && (!strcmp(argv[7], "scene32") || !strcmp(argv[7], "scene32nearest")));
    CHECK(!scene || scene8 || scene16 || scene32);
    int packed = cursor ? (!strcmp(argv[7], "linear10") || !strcmp(argv[7], "nearest10"))
                        : (argc == 8 && !strcmp(argv[7], "packed10"));
    int source = (argc == 8 && !packed) || (cursor && (!strcmp(argv[7], "linear8") || !strcmp(argv[7], "nearest8")));
    int linear = cursor && (!strcmp(argv[7], "linear") || !strcmp(argv[7], "linear8") || !strcmp(argv[7], "linear10"));
    if (scene) linear = !separate && !strstr(argv[7], "nearest");
    CHECK(!cursor || scene || packed || source || linear || !strcmp(argv[7], "nearest"));
    int fp32 = scene32 || (source && !strcmp(argv[7], "source32"));
    CHECK(!source || cursor || fp32 || !strcmp(argv[7], "source8"));
    const size_t image_bytes = IMAGE_BYTES * (fp32 ? sizeof(float) : scene16 ? 2u : 1u);
    int stride = !strcmp(mode, "stride") || !strcmp(mode, "both");
    int topology = !strcmp(mode, "topology") || !strcmp(mode, "both");
    CHECK(stride || topology || !strcmp(mode, "static"));
    char *end;
    unsigned long mask = strtoul(argv[4], &end, 10);
    CHECK(!*end && mask && mask <= 15);
    CHECK(!cursor || (mask == (scene ? 15u : 1u) && !strcmp(mode, "static")));
    Draw draws[6];
    FILE *in = fopen(argv[3], "rb");
    CHECK(in && fread(draws, sizeof(Draw), 4, in) == 4 && fgetc(in) == EOF && !ferror(in) && fclose(in) == 0);
    for (unsigned j = 0; cursor && j < (scene ? 2u : 1u); ++j) {
        unsigned idx = scene ? 4+j : 0;
        float x = j ? 96 : 637, y = j ? 72 : 399;
        const float vs[18] = {2.f/WIDTH,0,0, 0,-2.f/HEIGHT,0, 2.f*x/WIDTH-1,1-2.f*y/HEIGHT,1,
                              1.f/24,0,0, 0,1.f/24,0, 0,0,1};
        const float rect[4] = {0,0,24,24}, alpha = 1;
        if (scene) draws[idx] = draws[0];
        memcpy(draws[idx].vs, vs, sizeof(vs));
        memcpy(draws[idx].fs, &alpha, sizeof(alpha));
        memcpy(draws[idx].rectangle, rect, sizeof(rect));
    }
    VkApplicationInfo app = {.sType=VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion=VK_API_VERSION_1_1};
    VkInstanceCreateInfo ici = {.sType=VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo=&app};
    VkInstance instance;
    VK(vkCreateInstance(&ici, NULL, &instance));
    uint32_t count = 0;
    VK(vkEnumeratePhysicalDevices(instance, &count, NULL));
    CHECK(count == 1); /* pin Lavapipe via VK_DRIVER_FILES */
    VkPhysicalDevice physical;
    VK(vkEnumeratePhysicalDevices(instance, &count, &physical));
    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(physical, &props);
    fprintf(stderr, "deviceType=%u mask=%lu mode=%s\n", props.deviceType, mask, mode);
#ifdef __ANDROID__
    CHECK(props.deviceType != VK_PHYSICAL_DEVICE_TYPE_CPU);
#endif
    vkGetPhysicalDeviceMemoryProperties(physical, &mem);
    VkQueueFamilyProperties queues[32];
    count = 32;
    vkGetPhysicalDeviceQueueFamilyProperties(physical, &count, queues);
    uint32_t index = 0;
    while (index < count && !(queues[index].queueFlags & VK_QUEUE_GRAPHICS_BIT)) ++index;
    CHECK(index < count);
    float priority = 1;
    VkDeviceQueueCreateInfo qci = {.sType=VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueFamilyIndex=index,
                                   .queueCount=1, .pQueuePriorities=&priority};
    VkPhysicalDeviceExtendedDynamicStateFeaturesEXT dynamic = {
        .sType=VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT, .extendedDynamicState=VK_TRUE};
    VkPhysicalDeviceScalarBlockLayoutFeaturesEXT scalar = {
        .sType=VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SCALAR_BLOCK_LAYOUT_FEATURES_EXT, .scalarBlockLayout=VK_TRUE,
        .pNext=(stride || topology) ? &dynamic : NULL};
    VkPhysicalDeviceFeatures features = {.shaderInt16=VK_TRUE};
    const char *extensions[] = {VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME, VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME,
                                VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME};
    VkDeviceCreateInfo dci = {.sType=VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .pNext=&scalar,
        .pEnabledFeatures=&features, .queueCreateInfoCount=1, .pQueueCreateInfos=&qci,
        .enabledExtensionCount=(stride || topology) ? 3u : 2u, .ppEnabledExtensionNames=extensions};
    VK(vkCreateDevice(physical, &dci, NULL, &device));
    PFN_vkCmdPushDescriptorSetKHR push = (PFN_vkCmdPushDescriptorSetKHR)
        vkGetDeviceProcAddr(device, "vkCmdPushDescriptorSetKHR");
    CHECK(push);
    PFN_vkCmdBindVertexBuffers2EXT bind = (PFN_vkCmdBindVertexBuffers2EXT)
        vkGetDeviceProcAddr(device, "vkCmdBindVertexBuffers2EXT");
    PFN_vkCmdSetPrimitiveTopologyEXT set_topology = (PFN_vkCmdSetPrimitiveTopologyEXT)
        vkGetDeviceProcAddr(device, "vkCmdSetPrimitiveTopologyEXT");
    CHECK((!stride || bind) && (!topology || set_topology));
    VkQueue queue;
    vkGetDeviceQueue(device, index, 0, &queue);

    VkImageCreateInfo image_info = {.sType=VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType=VK_IMAGE_TYPE_2D,
        .format=fp32 ? VK_FORMAT_R32G32B32A32_SFLOAT :
                scene16 ? VK_FORMAT_R16G16B16A16_SFLOAT :
                packed ? VK_FORMAT_A2R10G10B10_UNORM_PACK32 : VK_FORMAT_B8G8R8A8_UNORM,
        .extent={WIDTH, HEIGHT, 1}, .mipLevels=1, .arrayLayers=1,
        .samples=VK_SAMPLE_COUNT_1_BIT, .usage=VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT};
    VkFormatProperties format;
    vkGetPhysicalDeviceFormatProperties(physical, image_info.format, &format);
    if (scene && !(format.optimalTilingFeatures & VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT)) {
        fprintf(stderr, "unsupported blend format %u\n", image_info.format);
        vkDestroyDevice(device, NULL);
        vkDestroyInstance(instance, NULL);
        return 77;
    }
    CHECK((format.optimalTilingFeatures & VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT) &&
          (source || (format.optimalTilingFeatures & VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT)));
    VkImage image;
    VK(vkCreateImage(device, &image_info, NULL, &image));
    VkMemoryRequirements req;
    vkGetImageMemoryRequirements(device, image, &req);
    VkDeviceMemory pixels = allocate(req, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    VK(vkBindImageMemory(device, image, pixels, 0));
    VkImageViewCreateInfo view_info = {.sType=VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image=image,
        .viewType=VK_IMAGE_VIEW_TYPE_2D, .format=image_info.format, .subresourceRange={VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1}};
    VkImageView view;
    VK(vkCreateImageView(device, &view_info, NULL, &view));

    /* Preserve the captured UBO offsets (64-byte device alignment) where possible. */
    VkDeviceSize align = props.limits.minUniformBufferOffsetAlignment;
    VkDeviceSize step = align <= 64 ? 320 : 1024;
    VkDeviceSize delta = align <= 64 ? 128 : 256;
    VkDeviceSize base = 768;
    CHECK(align && base % align == 0 && delta % align == 0);
    const VkDeviceSize read_offset = 9216;
    VkBufferCreateInfo bci = {.sType=VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size=read_offset+image_bytes,
        .usage=VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT |
               VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_VERTEX_BUFFER_BIT};
    VkBuffer buffer;
    VK(vkCreateBuffer(device, &bci, NULL, &buffer));
    vkGetBufferMemoryRequirements(device, buffer, &req);
    VkDeviceMemory memory = allocate(req, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    VK(vkBindBufferMemory(device, buffer, memory, 0));
    void *mapping;
    VK(vkMapMemory(device, memory, 0, VK_WHOLE_SIZE, 0, &mapping));
    uint8_t *data = mapping;
    memset(data, 0, read_offset);
    for (unsigned i = 0; i < (scene ? 6u : 4u); i++) {
        memcpy(data+base+i*step, draws[i].vs, sizeof(draws[i].vs));
        memcpy(data+base+i*step+delta, draws[i].fs, sizeof(draws[i].fs));
        memcpy(data+i*64, draws[i].corners, sizeof(draws[i].corners));
        memcpy(data+i*64+32, draws[i].rectangle, sizeof(draws[i].rectangle));
    }
    Cursor texture = {0};
    if (cursor) {
        FILE *input = fopen(argv[8], "rb");
        CHECK(input && fread(data+6656, 24*24*4, 1, input) == 1 && fgetc(input) == EOF && !ferror(input));
        CHECK(fclose(input) == 0);
        cursor_init(&texture, linear ? VK_FILTER_LINEAR : VK_FILTER_NEAREST);
    }
    VkAttachmentDescription color = {.format=image_info.format, .samples=VK_SAMPLE_COUNT_1_BIT,
        .loadOp=VK_ATTACHMENT_LOAD_OP_CLEAR, .storeOp=VK_ATTACHMENT_STORE_OP_STORE,
        .stencilLoadOp=VK_ATTACHMENT_LOAD_OP_DONT_CARE, .stencilStoreOp=VK_ATTACHMENT_STORE_OP_DONT_CARE,
        .finalLayout=VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL};
    VkAttachmentReference ref = {0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkSubpassDescription sub = {.pipelineBindPoint=VK_PIPELINE_BIND_POINT_GRAPHICS,
        .colorAttachmentCount=1, .pColorAttachments=&ref};
    VkSubpassDependency dep = {.srcSubpass=0, .dstSubpass=VK_SUBPASS_EXTERNAL,
        .srcStageMask=VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, .dstStageMask=VK_PIPELINE_STAGE_TRANSFER_BIT,
        .srcAccessMask=VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, .dstAccessMask=VK_ACCESS_TRANSFER_READ_BIT};
    VkRenderPassCreateInfo pass_info = {.sType=VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
        .attachmentCount=1, .pAttachments=&color, .subpassCount=1, .pSubpasses=&sub,
        .dependencyCount=1, .pDependencies=&dep};
    VkRenderPass pass;
    VK(vkCreateRenderPass(device, &pass_info, NULL, &pass));
    VkFramebufferCreateInfo fb_info = {.sType=VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .renderPass=pass,
        .attachmentCount=1, .pAttachments=&view, .width=WIDTH, .height=HEIGHT, .layers=1};
    VkFramebuffer fb;
    VK(vkCreateFramebuffer(device, &fb_info, NULL, &fb));

    VkDescriptorSetLayoutBinding bindings[] = {
        {0, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1, VK_SHADER_STAGE_VERTEX_BIT, NULL},
        {4, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1, VK_SHADER_STAGE_FRAGMENT_BIT, NULL}};
    VkDescriptorSetLayoutCreateInfo layout_info = {.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .flags=VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR, .bindingCount=2, .pBindings=bindings};
    VkDescriptorSetLayout layout;
    VK(vkCreateDescriptorSetLayout(device, &layout_info, NULL, &layout));
    VkDescriptorSetLayout layouts[] = {layout, texture.layouts[0], texture.layouts[1]};
    VkPipelineLayoutCreateInfo pl_info = {.sType=VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
        .setLayoutCount=cursor ? 3u : 1u, .pSetLayouts=layouts};
    VkPipelineLayout pl;
    VK(vkCreatePipelineLayout(device, &pl_info, NULL, &pl));
    VkPipelineShaderStageCreateInfo stages[] = {
        {.sType=VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage=VK_SHADER_STAGE_VERTEX_BIT,
         .module=shader(argv[1]), .pName="main"},
        {.sType=VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage=VK_SHADER_STAGE_FRAGMENT_BIT,
         .module=shader(argv[2]), .pName="main"}};
    VkVertexInputBindingDescription streams[] = {{0,8,VK_VERTEX_INPUT_RATE_VERTEX}, {1,16,VK_VERTEX_INPUT_RATE_INSTANCE}};
    VkDynamicState states[2];
    uint32_t nstate = 0;
    if (stride) {
        streams[0].stride = streams[1].stride = 0;
        states[nstate++] = VK_DYNAMIC_STATE_VERTEX_INPUT_BINDING_STRIDE_EXT;
    }
    if (topology) states[nstate++] = VK_DYNAMIC_STATE_PRIMITIVE_TOPOLOGY_EXT;
    VkPipelineDynamicStateCreateInfo dynamics = {.sType=VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO,
        .dynamicStateCount=nstate, .pDynamicStates=states};
    VkVertexInputAttributeDescription attrs[] = {{0,0,VK_FORMAT_R32G32_SFLOAT,0}, {1,1,VK_FORMAT_R32G32B32A32_SFLOAT,0}};
    VkPipelineVertexInputStateCreateInfo vi = {.sType=VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .vertexBindingDescriptionCount=2, .pVertexBindingDescriptions=streams,
        .vertexAttributeDescriptionCount=2, .pVertexAttributeDescriptions=attrs};
    VkPipelineInputAssemblyStateCreateInfo ia = {.sType=VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO,
        .topology=VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP};
    VkViewport vp = {0, HEIGHT, WIDTH, -HEIGHT, 0, 1};
    VkRect2D rect = {{0,0}, {WIDTH,HEIGHT}};
    VkPipelineViewportStateCreateInfo viewport = {.sType=VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
        .viewportCount=1, .pViewports=&vp, .scissorCount=1, .pScissors=&rect};
    VkPipelineRasterizationStateCreateInfo raster = {.sType=VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO,
        .lineWidth=1.0f};
    VkPipelineMultisampleStateCreateInfo ms = {.sType=VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
        .rasterizationSamples=VK_SAMPLE_COUNT_1_BIT};
    VkPipelineColorBlendAttachmentState blend = {.blendEnable=source ? VK_FALSE : VK_TRUE,
        .srcColorBlendFactor=VK_BLEND_FACTOR_ONE, .dstColorBlendFactor=VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
        .srcAlphaBlendFactor=VK_BLEND_FACTOR_ONE, .dstAlphaBlendFactor=VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
        .colorWriteMask=15};
    VkPipelineColorBlendStateCreateInfo cb = {.sType=VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
        .attachmentCount=1, .pAttachments=&blend};
    VkGraphicsPipelineCreateInfo pi = {.sType=VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount=2, .pStages=stages, .pVertexInputState=&vi, .pInputAssemblyState=&ia, .pViewportState=&viewport,
        .pRasterizationState=&raster, .pMultisampleState=&ms, .pColorBlendState=&cb,
        .pDynamicState=nstate ? &dynamics : NULL, .layout=pl, .renderPass=pass};
    VkPipeline pipeline;
    VK(vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &pi, NULL, &pipeline));
    VkPipeline icon_pipeline = VK_NULL_HANDLE;
    if (scene) {
        vkDestroyShaderModule(device, stages[1].module, NULL);
        stages[1].module = shader(argv[9]);
        VK(vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &pi, NULL, &icon_pipeline));
    }
    VkCommandPoolCreateInfo pool_info = {.sType=VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .queueFamilyIndex=index};
    VkCommandPool pool;
    VK(vkCreateCommandPool(device, &pool_info, NULL, &pool));
    VkCommandBufferAllocateInfo ai = {.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool=pool, .level=VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount=1};
    VkCommandBuffer cmd;
    VK(vkAllocateCommandBuffers(device, &ai, &cmd));
    VkCommandBufferBeginInfo begin = {.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    VK(vkBeginCommandBuffer(cmd, &begin));
    if (cursor) cursor_upload(&texture, cmd, buffer);
    /* Reconstruct the opaque layers and both pointer placements. For floating
     * point trials use the documented normalized 10-bit background hypothesis. */
    const float gray = scene ? (scene8 ? 38.f/255 : 153.f/1023) :
                       source ? 0.0f : packed ? (cursor ? 0.25f : 0.15f) : (cursor ? 64.0f : 38.0f) / 255.0f;
    VkClearValue clear = {.color={{gray,gray,gray,source ? 0.0f : 1.0f}}};
    VkRenderPassBeginInfo render = {.sType=VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass=pass,
        .framebuffer=fb, .renderArea=rect, .clearValueCount=1, .pClearValues=&clear};
    vkCmdBeginRenderPass(cmd, &render, VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
    if (cursor) vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pl, 2, 1, &texture.set, 0, NULL);
    if (topology) set_topology(cmd, ia.topology);
    for (unsigned i = 0; i < (scene ? 6u : 4u); i++) {
        if (separate && i == 5) break;
        if (i < 4 && !(mask & (1u << i))) continue;
        if (i == 4) {
            const float g = scene8 ? 64.f/255 : 256.f/1023;
            VkClearAttachment panel = {.aspectMask=VK_IMAGE_ASPECT_COLOR_BIT,
                .clearValue={.color={{g,g,g,1.f}}}};
            VkClearRect bounds = {.rect={{320,173},{639,346}}, .layerCount=1};
            vkCmdClearAttachments(cmd, 1, &panel, 1, &bounds);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, icon_pipeline);
        }
        VkDeviceSize offsets[] = {i*64, i*64+32};
        VkBuffer buffers[] = {buffer, buffer};
        if (stride) {
            VkDeviceSize strides[] = {8,16};
            bind(cmd, 0, 2, buffers, offsets, NULL, strides);
        } else {
            vkCmdBindVertexBuffers(cmd, 0, 2, buffers, offsets);
        }
        VkDescriptorBufferInfo infos[] = {{buffer,base+i*step,sizeof(draws[i].vs)},
                                          {buffer,base+i*step+delta,sizeof(draws[i].fs)}};
        VkWriteDescriptorSet writes[2];
        for (unsigned j = 0; j < 2; j++)
            writes[j] = (VkWriteDescriptorSet){.sType=VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                .dstBinding=bindings[j].binding, .descriptorCount=1,
                .descriptorType=VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, .pBufferInfo=&infos[j]};
        push(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pl, 0, 2, writes);
        vkCmdDraw(cmd, 4, 1, 0, 0);
    }
    vkCmdEndRenderPass(cmd);
    VkBufferImageCopy copy = {.bufferOffset=read_offset, .imageSubresource={VK_IMAGE_ASPECT_COLOR_BIT,0,0,1},
                              .imageExtent=image_info.extent};
    vkCmdCopyImageToBuffer(cmd, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer, 1, &copy);
    VkMemoryBarrier host = {.sType=VK_STRUCTURE_TYPE_MEMORY_BARRIER,
        .srcAccessMask=VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask=VK_ACCESS_HOST_READ_BIT};
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, 1, &host, 0, NULL, 0, NULL);
    VK(vkEndCommandBuffer(cmd));
    VkSubmitInfo submit = {.sType=VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount=1, .pCommandBuffers=&cmd};
    VK(vkQueueSubmit(queue, 1, &submit, VK_NULL_HANDLE));
    VK(vkQueueWaitIdle(queue));
    FILE *out = fopen(argv[5], "wb");
    CHECK(out && fwrite(data+read_offset, image_bytes, 1, out) == 1 && fclose(out) == 0);
    vkDestroyCommandPool(device, pool, NULL);
    if (scene) vkDestroyPipeline(device, icon_pipeline, NULL);
    vkDestroyPipeline(device, pipeline, NULL);
    for (unsigned j = 0; j < 2; j++) vkDestroyShaderModule(device, stages[j].module, NULL);
    vkDestroyPipelineLayout(device, pl, NULL);
    vkDestroyDescriptorSetLayout(device, layout, NULL);
    if (cursor) {
        vkDestroyDescriptorPool(device, texture.pool, NULL);
        for (unsigned j = 0; j < 2; j++) vkDestroyDescriptorSetLayout(device, texture.layouts[j], NULL);
        vkDestroySampler(device, texture.sampler, NULL);
        vkDestroyImageView(device, texture.view, NULL);
        vkDestroyImage(device, texture.image, NULL);
        vkFreeMemory(device, texture.memory, NULL);
    }
    vkDestroyFramebuffer(device, fb, NULL);
    vkDestroyRenderPass(device, pass, NULL);
    vkUnmapMemory(device, memory);
    vkDestroyBuffer(device, buffer, NULL);
    vkFreeMemory(device, memory, NULL);
    vkDestroyImageView(device, view, NULL);
    vkDestroyImage(device, image, NULL);
    vkFreeMemory(device, pixels, NULL);
    vkDestroyDevice(device, NULL);
    vkDestroyInstance(instance, NULL);
    return 0;
}
