/* SPDX-License-Identifier: GPL-3.0-or-later */
// Offscreen compute for labwc layer pairs. This device and queue are owned by
// the display worker, never by a guest VkInstance or a presentation Surface.
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>
#include <dlfcn.h>
#include <cstring>
#include <new>
#include <jni.h>

namespace {
constexpr uint32_t kMaxPixels = 262144;
constexpr VkDeviceSize kBytes = kMaxPixels * 8;
constexpr uint32_t kShader[] = {
#include "desktop_blend_spv.inc"
};

#define INSTANCE_API(F) \
    F(DestroyInstance) F(EnumeratePhysicalDevices) F(GetPhysicalDeviceProperties) \
    F(GetPhysicalDeviceQueueFamilyProperties) F(GetPhysicalDeviceMemoryProperties) \
    F(CreateDevice) F(GetDeviceProcAddr)
#define DEVICE_API(F) \
    F(DestroyDevice) F(GetDeviceQueue) F(CreateBuffer) F(GetBufferMemoryRequirements) \
    F(AllocateMemory) F(BindBufferMemory) F(MapMemory) F(CreateDescriptorSetLayout) \
    F(CreateDescriptorPool) F(AllocateDescriptorSets) F(UpdateDescriptorSets) \
    F(CreatePipelineLayout) F(CreateShaderModule) F(CreateComputePipelines) \
    F(CreateCommandPool) F(AllocateCommandBuffers) F(CreateFence) F(BeginCommandBuffer) \
    F(CmdBindPipeline) F(CmdBindDescriptorSets) F(CmdPushConstants) F(CmdDispatch) \
    F(CmdPipelineBarrier) F(EndCommandBuffer) F(ResetFences) F(QueueSubmit) F(WaitForFences) \
    F(DeviceWaitIdle) F(DestroyFence) F(DestroyCommandPool) F(DestroyPipeline) \
    F(DestroyShaderModule) F(DestroyPipelineLayout) F(DestroyDescriptorPool) \
    F(DestroyDescriptorSetLayout) F(UnmapMemory) F(DestroyBuffer) F(FreeMemory)

struct Blend {
    void *loader = nullptr, *mapped = nullptr;
    VkInstance instance{};
    VkDevice device{};
    VkQueue queue{};
    VkBuffer buffer{};
    VkDeviceMemory memory{};
    VkDescriptorSetLayout setLayout{};
    VkDescriptorPool descriptors{};
    VkDescriptorSet set{};
    VkPipelineLayout layout{};
    VkShaderModule shader{};
    VkPipeline pipeline{};
    VkCommandPool pool{};
    VkCommandBuffer cmd{};
    VkFence fence{};
    bool pending = false;
#define DECLARE(n) PFN_vk##n n = nullptr;
    INSTANCE_API(DECLARE)
    DEVICE_API(DECLARE)
#undef DECLARE

    ~Blend() {
        if (device && DestroyDevice) {
            if (pending) DeviceWaitIdle(device);
            if (fence) DestroyFence(device, fence, nullptr);
            if (pool) DestroyCommandPool(device, pool, nullptr);
            if (pipeline) DestroyPipeline(device, pipeline, nullptr);
            if (shader) DestroyShaderModule(device, shader, nullptr);
            if (layout) DestroyPipelineLayout(device, layout, nullptr);
            if (descriptors) DestroyDescriptorPool(device, descriptors, nullptr);
            if (setLayout) DestroyDescriptorSetLayout(device, setLayout, nullptr);
            if (mapped) UnmapMemory(device, memory);
            if (buffer) DestroyBuffer(device, buffer, nullptr);
            if (memory) FreeMemory(device, memory, nullptr);
            DestroyDevice(device, nullptr);
        }
        if (instance && DestroyInstance) DestroyInstance(instance, nullptr);
        if (loader) dlclose(loader);
    }

    bool init() {
#ifdef __ANDROID__
        loader = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
#else
        loader = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
#endif
        if (!loader) return false;
        auto get = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(loader, "vkGetInstanceProcAddr"));
        if (!get) return false;
        auto create = reinterpret_cast<PFN_vkCreateInstance>(get(nullptr, "vkCreateInstance"));
        VkInstanceCreateInfo info{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
        if (!create || create(&info, nullptr, &instance) != VK_SUCCESS) return false;
#define LOAD(n) if (!(n = reinterpret_cast<PFN_vk##n>(get(instance, "vk" #n)))) return false;
        INSTANCE_API(LOAD)
#undef LOAD
        VkPhysicalDevice physical[8]{};
        uint32_t count = 8;
        if (EnumeratePhysicalDevices(instance, &count, physical) != VK_SUCCESS) return false;
        for (uint32_t i = 0; i < count; ++i) {
            VkPhysicalDeviceProperties props{};
            GetPhysicalDeviceProperties(physical[i], &props);
            if (props.deviceType != VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU &&
                    props.deviceType != VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) continue;
            VkQueueFamilyProperties families[32]{};
            uint32_t n = 32;
            GetPhysicalDeviceQueueFamilyProperties(physical[i], &n, families);
            for (uint32_t family = 0; family < n; ++family) {
                if (families[family].queueCount && (families[family].queueFlags & VK_QUEUE_COMPUTE_BIT))
                    return setup(physical[i], family);
            }
        }
        return false;
    }

    bool setup(VkPhysicalDevice physical, uint32_t family) {
        float priority = 0.5f;
        VkDeviceQueueCreateInfo q{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
        q.queueFamilyIndex = family;
        q.queueCount = 1;
        q.pQueuePriorities = &priority;
        VkDeviceCreateInfo d{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
        d.queueCreateInfoCount = 1;
        d.pQueueCreateInfos = &q;
        if (CreateDevice(physical, &d, nullptr, &device) != VK_SUCCESS) return false;
#define LOAD(n) if (!(n = reinterpret_cast<PFN_vk##n>(GetDeviceProcAddr(device, "vk" #n)))) return false;
        DEVICE_API(LOAD)
#undef LOAD
        GetDeviceQueue(device, family, 0, &queue);
        VkBufferCreateInfo b{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
        b.size = kBytes;
        b.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        if (!queue || CreateBuffer(device, &b, nullptr, &buffer) != VK_SUCCESS) return false;
        VkMemoryRequirements req{};
        GetBufferMemoryRequirements(device, buffer, &req);
        VkPhysicalDeviceMemoryProperties mem{};
        GetPhysicalDeviceMemoryProperties(physical, &mem);
        constexpr auto flags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
        uint32_t type = 0;
        while (type < mem.memoryTypeCount && (!(req.memoryTypeBits & (1u << type)) ||
                (mem.memoryTypes[type].propertyFlags & flags) != flags)) ++type;
        VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        alloc.allocationSize = req.size;
        alloc.memoryTypeIndex = type;
        if (type == mem.memoryTypeCount || AllocateMemory(device, &alloc, nullptr, &memory) != VK_SUCCESS ||
                BindBufferMemory(device, buffer, memory, 0) != VK_SUCCESS ||
                MapMemory(device, memory, 0, kBytes, 0, &mapped) != VK_SUCCESS) return false;

        VkDescriptorSetLayoutBinding binding{0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1,
                                              VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
        VkDescriptorSetLayoutCreateInfo sl{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
        sl.bindingCount = 1;
        sl.pBindings = &binding;
        VkDescriptorPoolSize size{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1};
        VkDescriptorPoolCreateInfo dp{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
        dp.maxSets = dp.poolSizeCount = 1;
        dp.pPoolSizes = &size;
        if (CreateDescriptorSetLayout(device, &sl, nullptr, &setLayout) != VK_SUCCESS ||
                CreateDescriptorPool(device, &dp, nullptr, &descriptors) != VK_SUCCESS) return false;
        VkDescriptorSetAllocateInfo ds{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
        ds.descriptorPool = descriptors;
        ds.descriptorSetCount = 1;
        ds.pSetLayouts = &setLayout;
        if (AllocateDescriptorSets(device, &ds, &set) != VK_SUCCESS) return false;
        VkDescriptorBufferInfo buf{buffer, 0, kBytes};
        VkWriteDescriptorSet write{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
        write.dstSet = set;
        write.descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        write.descriptorCount = 1;
        write.pBufferInfo = &buf;
        UpdateDescriptorSets(device, 1, &write, 0, nullptr);

        VkPushConstantRange push{VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(uint32_t)};
        VkPipelineLayoutCreateInfo pl{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
        pl.setLayoutCount = pl.pushConstantRangeCount = 1;
        pl.pSetLayouts = &setLayout;
        pl.pPushConstantRanges = &push;
        VkShaderModuleCreateInfo sm{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        sm.codeSize = sizeof(kShader);
        sm.pCode = kShader;
        if (CreatePipelineLayout(device, &pl, nullptr, &layout) != VK_SUCCESS ||
                CreateShaderModule(device, &sm, nullptr, &shader) != VK_SUCCESS) return false;
        VkComputePipelineCreateInfo compute{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
        compute.layout = layout;
        compute.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        compute.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        compute.stage.module = shader;
        compute.stage.pName = "main";
        if (CreateComputePipelines(device, VK_NULL_HANDLE, 1, &compute, nullptr, &pipeline) != VK_SUCCESS)
            return false;
        VkCommandPoolCreateInfo pc{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
        pc.queueFamilyIndex = family;
        pc.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        if (CreateCommandPool(device, &pc, nullptr, &pool) != VK_SUCCESS) return false;
        VkCommandBufferAllocateInfo cb{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        cb.commandPool = pool;
        cb.commandBufferCount = 1;
        VkFenceCreateInfo fc{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        return AllocateCommandBuffers(device, &cb, &cmd) == VK_SUCCESS &&
                CreateFence(device, &fc, nullptr, &fence) == VK_SUCCESS;
    }

    bool apply(void *pixels, uint32_t count) {
        if (!pixels || !count || count > kMaxPixels || pending) return false;
        // Only the warm-up and the isolated CPU fixture use external storage.
        if (pixels != mapped) std::memcpy(mapped, pixels, 8u * count);
        VkCommandBufferBeginInfo start{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        start.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        if (BeginCommandBuffer(cmd, &start) != VK_SUCCESS) return false;
        CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
        CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, 1, &set, 0, nullptr);
        CmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(count), &count);
        CmdDispatch(cmd, (count + 127u) / 128u, 1, 1);
        VkMemoryBarrier barrier{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
        barrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        barrier.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
        CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                           0, 1, &barrier, 0, nullptr, 0, nullptr);
        if (EndCommandBuffer(cmd) != VK_SUCCESS || ResetFences(device, 1, &fence) != VK_SUCCESS)
            return false;
        VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &cmd;
        if (QueueSubmit(queue, 1, &submit, fence) != VK_SUCCESS) return false;
        pending = true;
        if (WaitForFences(device, 1, &fence, VK_TRUE, 80000000) != VK_SUCCESS) return false;
        pending = false;
        if (pixels != mapped) std::memcpy(pixels, mapped, 4u * count);
        return true;
    }
};
} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_nyzeep_orchestella_DesktopLayerBlend_nativeCreate(JNIEnv *, jclass) {
    auto *gpu = new(std::nothrow) Blend();
    // Warm up the driver before connecting to labwc. This synthetic pair never
    // enters the display stream and cannot increment the applied layer count.
    uint32_t check[] = {0x8000007f, 0xff00ff00};
    if (gpu && gpu->init() && gpu->apply(check, 1) && check[0] == 0xff007f7f)
        return reinterpret_cast<jlong>(gpu);
    delete gpu;
    return 0;
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_nyzeep_orchestella_DesktopLayerBlend_nativeMapping(
        JNIEnv *env, jclass, jlong handle) {
    auto *gpu = reinterpret_cast<Blend *>(handle);
    if (!gpu || !gpu->mapped || gpu->pending) return nullptr;
    jobject data = env->NewDirectByteBuffer(gpu->mapped, kBytes);
    return env->ExceptionCheck() ? nullptr : data;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_DesktopLayerBlend_nativeApply(
        JNIEnv *env, jclass, jlong handle, jobject data, jint count) {
    if (!handle || !data || count <= 0 || static_cast<uint32_t>(count) > kMaxPixels) return JNI_FALSE;
    jlong capacity = env->GetDirectBufferCapacity(data);
    if (env->ExceptionCheck() || capacity < 8LL * count) return JNI_FALSE;
    void *pixels = env->GetDirectBufferAddress(data);
    auto *gpu = reinterpret_cast<Blend *>(handle);
    if (env->ExceptionCheck() || !pixels || pixels != gpu->mapped) return JNI_FALSE;
    return gpu->apply(pixels, count);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_DesktopLayerBlend_nativeDestroy(JNIEnv *, jclass, jlong handle) {
    delete reinterpret_cast<Blend *>(handle);
}
