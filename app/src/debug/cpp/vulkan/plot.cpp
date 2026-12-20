// SPDX-License-Identifier: GPL-3.0-or-later
// Single-shot Android Vulkan renderer. Linux provides numbers only. No guest
// paths, shader strings, native handles or executable code cross this interface.
#define VK_USE_PLATFORM_ANDROID_KHR
#include <android/hardware_buffer_jni.h>
#include <vulkan/vulkan.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace {

constexpr uint32_t kMaxSamples = 2048;
constexpr uint32_t kVertex[] = {
#include "plot.vert.inc"
};
constexpr uint32_t kFragment[] = {
#include "plot.frag.inc"
};
constexpr VkFormat kFormat = VK_FORMAT_R8G8B8A8_UNORM;
constexpr auto kAhb = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
constexpr VkImageSubresourceRange kRange{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
struct Params {
    float width, height, count, radius;
    float ink[4];
};

void unpack(uint32_t color, float* dest) {
    dest[0] = ((color >> 16) & 255) / 255.f;
    dest[1] = ((color >> 8) & 255) / 255.f;
    dest[2] = (color & 255) / 255.f;
    dest[3] = 1.f;
}

// Every handle is local to a render, including during partial initialization.
// This path runs on demand off the UI thread, never on a per-vsync timer.
struct Plot {
    VkInstance instance{};
    VkPhysicalDevice gpu{};
    VkDevice device{};
    uint32_t family{};
    VkDeviceMemory imageMemory{}, vertexMemory{};
    VkBuffer vertices{};
    VkImage image{};
    VkImageView view{};
    VkShaderModule vert{}, frag{};
    VkRenderPass pass{};
    VkFramebuffer framebuffer{};
    VkPipelineLayout layout{};
    VkPipeline pipeline{};
    VkCommandPool pool{};
    VkExtent2D extent{};

    ~Plot() {
        if (device) {
            vkDestroyCommandPool(device, pool, nullptr);
            vkDestroyPipeline(device, pipeline, nullptr);
            vkDestroyPipelineLayout(device, layout, nullptr);
            vkDestroyFramebuffer(device, framebuffer, nullptr);
            vkDestroyRenderPass(device, pass, nullptr);
            vkDestroyShaderModule(device, frag, nullptr);
            vkDestroyShaderModule(device, vert, nullptr);
            vkDestroyImageView(device, view, nullptr);
            vkDestroyImage(device, image, nullptr);
            vkDestroyBuffer(device, vertices, nullptr);
            vkFreeMemory(device, imageMemory, nullptr);
            vkFreeMemory(device, vertexMemory, nullptr);
            vkDestroyDevice(device, nullptr);
        }
        if (instance) vkDestroyInstance(instance, nullptr);
    }

    bool start() {
        VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
        app.apiVersion = VK_API_VERSION_1_1;
        VkInstanceCreateInfo info{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
        info.pApplicationInfo = &app;
        if (vkCreateInstance(&info, nullptr, &instance) != VK_SUCCESS) return false;
        std::array<VkPhysicalDevice, 8> devices{};
        uint32_t count = devices.size();
        if (vkEnumeratePhysicalDevices(instance, &count, devices.data()) != VK_SUCCESS) return false;
        for (uint32_t d = 0; d < count; ++d) {
            VkPhysicalDeviceProperties props{};
            vkGetPhysicalDeviceProperties(devices[d], &props);
            if (props.apiVersion < VK_API_VERSION_1_1 ||
                (props.deviceType != VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU &&
                 props.deviceType != VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU)) continue;
            std::array<VkQueueFamilyProperties, 32> queues{};
            uint32_t n = queues.size();
            vkGetPhysicalDeviceQueueFamilyProperties(devices[d], &n, queues.data());
            for (uint32_t q = 0; q < n; ++q) {
                if (!(queues[q].queueFlags & VK_QUEUE_GRAPHICS_BIT)) continue;
                const float priority = 1.f;
                VkDeviceQueueCreateInfo qi{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
                qi.queueFamilyIndex = q;
                qi.queueCount = 1;
                qi.pQueuePriorities = &priority;
                const char* extensions[] = {
                    VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME,
                    VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME,
                };
                VkDeviceCreateInfo ci{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
                ci.queueCreateInfoCount = 1;
                ci.pQueueCreateInfos = &qi;
                ci.enabledExtensionCount = 2;
                ci.ppEnabledExtensionNames = extensions;
                VkDevice candidate{};
                if (vkCreateDevice(devices[d], &ci, nullptr, &candidate) == VK_SUCCESS) {
                    device = candidate;
                    gpu = devices[d];
                    family = q;
                    return true;
                }
            }
        }
        return false;
    }

    bool target(AHardwareBuffer* buffer, const AHardwareBuffer_Desc& desc) {
        auto query = reinterpret_cast<PFN_vkGetAndroidHardwareBufferPropertiesANDROID>(
            vkGetDeviceProcAddr(device, "vkGetAndroidHardwareBufferPropertiesANDROID"));
        VkAndroidHardwareBufferFormatPropertiesANDROID format{
            VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID};
        VkAndroidHardwareBufferPropertiesANDROID props{
            VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID, &format};
        if (!query || query(device, buffer, &props) != VK_SUCCESS || format.format != kFormat ||
            !(format.formatFeatures & VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT) ||
            props.memoryTypeBits == 0) return false;
        extent = {desc.width, desc.height};
        VkExternalMemoryImageCreateInfo ext{VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO};
        ext.handleTypes = kAhb;
        VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &ext};
        ci.imageType = VK_IMAGE_TYPE_2D;
        ci.format = kFormat;
        ci.extent = {extent.width, extent.height, 1};
        ci.mipLevels = ci.arrayLayers = 1;
        ci.samples = VK_SAMPLE_COUNT_1_BIT;
        ci.tiling = VK_IMAGE_TILING_OPTIMAL;
        ci.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        if (vkCreateImage(device, &ci, nullptr, &image) != VK_SUCCESS) return false;
        VkMemoryDedicatedAllocateInfo dedicated{VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO};
        dedicated.image = image;
        VkImportAndroidHardwareBufferInfoANDROID importInfo{
            VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, &dedicated, buffer};
        VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &importInfo};
        alloc.allocationSize = props.allocationSize;
        alloc.memoryTypeIndex = __builtin_ctz(props.memoryTypeBits);
        if (vkAllocateMemory(device, &alloc, nullptr, &imageMemory) != VK_SUCCESS ||
            vkBindImageMemory(device, image, imageMemory, 0) != VK_SUCCESS) return false;
        VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        vi.image = image;
        vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
        vi.format = kFormat;
        vi.subresourceRange = kRange;
        return vkCreateImageView(device, &vi, nullptr, &view) == VK_SUCCESS;
    }

    bool upload(const float* values, uint32_t count) {
        VkBufferCreateInfo ci{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
        ci.size = count * sizeof(float);
        ci.usage = VK_BUFFER_USAGE_VERTEX_BUFFER_BIT;
        if (vkCreateBuffer(device, &ci, nullptr, &vertices) != VK_SUCCESS) return false;
        VkMemoryRequirements req{};
        vkGetBufferMemoryRequirements(device, vertices, &req);
        VkPhysicalDeviceMemoryProperties types{};
        vkGetPhysicalDeviceMemoryProperties(gpu, &types);
        constexpr auto flags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
        uint32_t type = 0;
        for (; type < types.memoryTypeCount; ++type) {
            if ((req.memoryTypeBits & (1u << type)) &&
                (types.memoryTypes[type].propertyFlags & flags) == flags) break;
        }
        if (type == types.memoryTypeCount) return false;
        VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, nullptr, req.size, type};
        void* ptr = nullptr;
        if (vkAllocateMemory(device, &alloc, nullptr, &vertexMemory) != VK_SUCCESS ||
            vkBindBufferMemory(device, vertices, vertexMemory, 0) != VK_SUCCESS ||
            vkMapMemory(device, vertexMemory, 0, ci.size, 0, &ptr) != VK_SUCCESS) return false;
        std::memcpy(ptr, values, ci.size);
        vkUnmapMemory(device, vertexMemory);
        return true;
    }

    bool setupPass() {
        VkAttachmentDescription color{};
        color.format = kFormat;
        color.samples = VK_SAMPLE_COUNT_1_BIT;
        color.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        color.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        color.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        color.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        color.initialLayout = color.finalLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        VkAttachmentReference ref{0, color.initialLayout};
        VkSubpassDescription subpass{};
        subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        subpass.colorAttachmentCount = 1;
        subpass.pColorAttachments = &ref;
        VkRenderPassCreateInfo rp{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
        rp.attachmentCount = rp.subpassCount = 1;
        rp.pAttachments = &color;
        rp.pSubpasses = &subpass;
        if (vkCreateRenderPass(device, &rp, nullptr, &pass) != VK_SUCCESS) return false;
        VkFramebufferCreateInfo fb{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
        fb.renderPass = pass;
        fb.attachmentCount = 1;
        fb.pAttachments = &view;
        fb.width = extent.width;
        fb.height = extent.height;
        fb.layers = 1;
        return vkCreateFramebuffer(device, &fb, nullptr, &framebuffer) == VK_SUCCESS;
    }

    static constexpr auto stages = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
    bool setupPipeline() {
        VkShaderModuleCreateInfo shader{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        shader.pCode = kVertex;
        shader.codeSize = sizeof(kVertex);
        if (vkCreateShaderModule(device, &shader, nullptr, &vert) != VK_SUCCESS) return false;
        shader.pCode = kFragment;
        shader.codeSize = sizeof(kFragment);
        if (vkCreateShaderModule(device, &shader, nullptr, &frag) != VK_SUCCESS) return false;
        VkPipelineShaderStageCreateInfo shaders[] = {
            {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, 0, VK_SHADER_STAGE_VERTEX_BIT, vert, "main"},
            {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, 0, VK_SHADER_STAGE_FRAGMENT_BIT, frag, "main"},
        };
        VkPushConstantRange pc{stages, 0, sizeof(Params)};
        VkPipelineLayoutCreateInfo pl{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
        pl.pushConstantRangeCount = 1;
        pl.pPushConstantRanges = &pc;
        if (vkCreatePipelineLayout(device, &pl, nullptr, &layout) != VK_SUCCESS) return false;

        // Two views of the same input buffer, offset by one sample.
        const VkVertexInputBindingDescription bindings[] = {
            {0, sizeof(float), VK_VERTEX_INPUT_RATE_INSTANCE},
            {1, sizeof(float), VK_VERTEX_INPUT_RATE_INSTANCE},
        };
        const VkVertexInputAttributeDescription attrs[] = {
            {0, 0, VK_FORMAT_R32_SFLOAT, 0}, {1, 1, VK_FORMAT_R32_SFLOAT, 0},
        };
        VkPipelineVertexInputStateCreateInfo vi{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
        vi.vertexBindingDescriptionCount = vi.vertexAttributeDescriptionCount = 2;
        vi.pVertexBindingDescriptions = bindings;
        vi.pVertexAttributeDescriptions = attrs;
        VkPipelineInputAssemblyStateCreateInfo ia{VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
        ia.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
        VkViewport viewport{0, 0, static_cast<float>(extent.width), static_cast<float>(extent.height), 0, 1};
        VkRect2D scissor{{0, 0}, extent};
        VkPipelineViewportStateCreateInfo vs{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
        vs.viewportCount = vs.scissorCount = 1;
        vs.pViewports = &viewport;
        vs.pScissors = &scissor;
        VkPipelineRasterizationStateCreateInfo rs{VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
        rs.lineWidth = 1.f;
        VkPipelineMultisampleStateCreateInfo ms{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
        ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
        VkPipelineColorBlendAttachmentState ba{};
        ba.colorWriteMask = 0xf;
        ba.blendEnable = VK_TRUE;
        ba.srcColorBlendFactor = VK_BLEND_FACTOR_SRC_ALPHA;
        ba.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
        ba.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE;
        VkPipelineColorBlendStateCreateInfo blend{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
        blend.attachmentCount = 1;
        blend.pAttachments = &ba;
        VkGraphicsPipelineCreateInfo ci{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
        ci.stageCount = 2;
        ci.pStages = shaders;
        ci.pVertexInputState = &vi;
        ci.pInputAssemblyState = &ia;
        ci.pViewportState = &vs;
        ci.pRasterizationState = &rs;
        ci.pMultisampleState = &ms;
        ci.pColorBlendState = &blend;
        ci.renderPass = pass;
        ci.layout = layout;
        return vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &ci, nullptr, &pipeline) == VK_SUCCESS;
    }

    bool render(uint32_t count, float radius, uint32_t ink, uint32_t background) {
        VkCommandPoolCreateInfo cp{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
        cp.queueFamilyIndex = family;
        if (vkCreateCommandPool(device, &cp, nullptr, &pool) != VK_SUCCESS) return false;
        VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        ai.commandPool = pool;
        ai.commandBufferCount = 1;
        VkCommandBuffer cmd{};
        VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        if (vkAllocateCommandBuffers(device, &ai, &cmd) != VK_SUCCESS ||
            vkBeginCommandBuffer(cmd, &bi) != VK_SUCCESS) return false;
        VkImageMemoryBarrier barrier{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        barrier.image = image;
        barrier.subresourceRange = kRange;
        barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT;
        barrier.dstQueueFamilyIndex = family;
        barrier.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        barrier.newLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        barrier.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                             0, 0, nullptr, 0, nullptr, 1, &barrier);

        VkClearValue clear{};
        unpack(background, clear.color.float32);
        VkRenderPassBeginInfo rp{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
        rp.renderPass = pass;
        rp.framebuffer = framebuffer;
        rp.renderArea.extent = extent;
        rp.clearValueCount = 1;
        rp.pClearValues = &clear;
        vkCmdBeginRenderPass(cmd, &rp, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        const VkBuffer inputs[]{vertices, vertices};
        const VkDeviceSize offsets[]{0, sizeof(float)};
        vkCmdBindVertexBuffers(cmd, 0, 2, inputs, offsets);
        Params params{static_cast<float>(extent.width), static_cast<float>(extent.height),
                      static_cast<float>(count), radius};
        unpack(ink, params.ink);
        vkCmdPushConstants(cmd, layout, stages, 0, sizeof(params), &params);
        vkCmdDraw(cmd, 6, count - 1, 0, 0);
        vkCmdDraw(cmd, 6, count - 1, 6, 0);
        vkCmdEndRenderPass(cmd);

        // Android takes ownership only after this one submission is complete.
        barrier.srcQueueFamilyIndex = family;
        barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT;
        barrier.oldLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        barrier.newLayout = VK_IMAGE_LAYOUT_GENERAL;
        barrier.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
        barrier.dstAccessMask = 0;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                             VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, nullptr, 0, nullptr, 1, &barrier);
        if (vkEndCommandBuffer(cmd) != VK_SUCCESS) return false;
        VkQueue queue{};
        vkGetDeviceQueue(device, family, 0, &queue);
        VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &cmd;
        if (vkQueueSubmit(queue, 1, &submit, VK_NULL_HANDLE) != VK_SUCCESS) return false;
        return vkQueueWaitIdle(queue) == VK_SUCCESS;
    }
};
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_compat_VulkanPlot_draw(
    JNIEnv* env, jobject, jobject target, jfloatArray samples, jfloat radius, jint ink, jint background) {
    if (!target || !samples || !std::isfinite(radius) || radius < 0.5f || radius > 12.f) return JNI_FALSE;
    jsize count = env->GetArrayLength(samples);
    if (count < 2 || count > static_cast<jsize>(kMaxSamples)) return JNI_FALSE;
    std::array<float, kMaxSamples> values{};
    env->GetFloatArrayRegion(samples, 0, count, values.data());
    if (env->ExceptionCheck()) return JNI_FALSE;
    for (jsize i = 0; i < count; ++i) {
        if (!std::isfinite(values[i]) || values[i] < 0.f || values[i] > 1.f) return JNI_FALSE;
    }
    // Borrowed from the Java object for this synchronous JNI call.
    AHardwareBuffer* buffer = AHardwareBuffer_fromHardwareBuffer(env, target);
    if (!buffer || env->ExceptionCheck()) return JNI_FALSE;
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(buffer, &desc);
    constexpr uint64_t usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
    if (desc.width == 0 || desc.height == 0 || desc.width > 2048 || desc.height > 2048 ||
        desc.layers != 1 || desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM ||
        (desc.usage & usage) != usage || (desc.usage & AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT)) return JNI_FALSE;
    Plot plot;
    return plot.start() && plot.target(buffer, desc) && plot.upload(values.data(), count) &&
           plot.setupPass() && plot.setupPipeline() && plot.render(count, radius, ink, background);
}
