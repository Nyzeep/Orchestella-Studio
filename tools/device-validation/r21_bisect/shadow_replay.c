/* SPDX-License-Identifier: GPL-3.0-or-later
 * Isolated R21 Niri overview. Inputs are local captures, never shipped.
 * Usage: shadow_replay vertex.spv fragment.spv draws.bin mask output.bgra [stride|topology|both]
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

int main(int argc, char **argv) {
    CHECK(argc == 6 || argc == 7);
    const char *mode = argc == 7 ? argv[6] : "static";
    int stride = !strcmp(mode, "stride") || !strcmp(mode, "both");
    int topology = !strcmp(mode, "topology") || !strcmp(mode, "both");
    CHECK(stride || topology || !strcmp(mode, "static"));
    char *end;
    unsigned long mask = strtoul(argv[4], &end, 10);
    CHECK(!*end && mask && mask <= 15);
    Draw draws[4];
    FILE *in = fopen(argv[3], "rb");
    CHECK(in && fread(draws, sizeof(draws), 1, in) == 1 && fgetc(in) == EOF && !ferror(in) && fclose(in) == 0);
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
        .format=VK_FORMAT_B8G8R8A8_UNORM, .extent={WIDTH, HEIGHT, 1}, .mipLevels=1, .arrayLayers=1,
        .samples=VK_SAMPLE_COUNT_1_BIT, .usage=VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT};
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
    const VkDeviceSize read_offset = 8192;
    VkBufferCreateInfo bci = {.sType=VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size=read_offset+IMAGE_BYTES,
        .usage=VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_VERTEX_BUFFER_BIT};
    VkBuffer buffer;
    VK(vkCreateBuffer(device, &bci, NULL, &buffer));
    vkGetBufferMemoryRequirements(device, buffer, &req);
    VkDeviceMemory memory = allocate(req, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    VK(vkBindBufferMemory(device, buffer, memory, 0));
    void *mapping;
    VK(vkMapMemory(device, memory, 0, VK_WHOLE_SIZE, 0, &mapping));
    uint8_t *data = mapping;
    memset(data, 0, read_offset);
    for (unsigned i = 0; i < 4; i++) {
        memcpy(data+base+i*step, draws[i].vs, sizeof(draws[i].vs));
        memcpy(data+base+i*step+delta, draws[i].fs, sizeof(draws[i].fs));
        memcpy(data+i*64, draws[i].corners, sizeof(draws[i].corners));
        memcpy(data+i*64+32, draws[i].rectangle, sizeof(draws[i].rectangle));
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
    VkPipelineLayoutCreateInfo pl_info = {.sType=VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
        .setLayoutCount=1, .pSetLayouts=&layout};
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
    VkPipelineColorBlendAttachmentState blend = {.blendEnable=VK_TRUE,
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
    VkCommandPoolCreateInfo pool_info = {.sType=VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .queueFamilyIndex=index};
    VkCommandPool pool;
    VK(vkCreateCommandPool(device, &pool_info, NULL, &pool));
    VkCommandBufferAllocateInfo ai = {.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool=pool, .level=VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount=1};
    VkCommandBuffer cmd;
    VK(vkAllocateCommandBuffers(device, &ai, &cmd));
    VkCommandBufferBeginInfo begin = {.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    VK(vkBeginCommandBuffer(cmd, &begin));
    const float gray = 38.0f / 255.0f;
    VkClearValue clear = {.color={{gray,gray,gray,1}}};
    VkRenderPassBeginInfo render = {.sType=VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass=pass,
        .framebuffer=fb, .renderArea=rect, .clearValueCount=1, .pClearValues=&clear};
    vkCmdBeginRenderPass(cmd, &render, VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
    if (topology) set_topology(cmd, ia.topology);
    for (unsigned i = 0; i < 4; i++) {
        if (!(mask & (1u << i))) continue;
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
    CHECK(out && fwrite(data+read_offset, IMAGE_BYTES, 1, out) == 1 && fclose(out) == 0);
    vkDestroyCommandPool(device, pool, NULL);
    vkDestroyPipeline(device, pipeline, NULL);
    for (unsigned j = 0; j < 2; j++) vkDestroyShaderModule(device, stages[j].module, NULL);
    vkDestroyPipelineLayout(device, pl, NULL);
    vkDestroyDescriptorSetLayout(device, layout, NULL);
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
