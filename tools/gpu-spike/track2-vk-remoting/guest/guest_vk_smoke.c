// Orchestella W04-06 Track 2 Prototype — Guest Vulkan Verification & Benchmark Tool
// Linked against standard Khronos libvulkan.so.1 (NOT directly against our ICD).
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vulkan.h>

#include "../common/vk_remoting_proto.h"
#include "shaders_spv.h"

static uint64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)ts.tv_nsec / 1000ULL;
}

static const uint32_t SHA256_K[64] = {
    0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,0x923f82a4u,0xab1c5ed5u,
    0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,
    0xe49b69c1u,0xefbe4786u,0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
    0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,0x06ca6351u,0x14292967u,
    0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,
    0xa2bfe8a1u,0xa81a664bu,0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
    0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,0x5b9cca4fu,0x682e6ff3u,
    0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u
};
static inline uint32_t rotr32(uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); }
static void sha256_block(uint32_t h[8], const uint8_t blk[64]) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i)
        w[i] = ((uint32_t)blk[i*4]<<24)|((uint32_t)blk[i*4+1]<<16)|((uint32_t)blk[i*4+2]<<8)|blk[i*4+3];
    for (int i = 16; i < 64; ++i) {
        uint32_t s0 = rotr32(w[i-15],7)^rotr32(w[i-15],18)^(w[i-15]>>3);
        uint32_t s1 = rotr32(w[i-2],17)^rotr32(w[i-2],19)^(w[i-2]>>10);
        w[i] = w[i-16]+s0+w[i-7]+s1;
    }
    uint32_t a=h[0],b=h[1],c=h[2],d=h[3],e=h[4],f=h[5],g=h[6],hh=h[7];
    for (int i = 0; i < 64; ++i) {
        uint32_t S1 = rotr32(e,6)^rotr32(e,11)^rotr32(e,25);
        uint32_t ch = (e&f)^((~e)&g);
        uint32_t t1 = hh+S1+ch+SHA256_K[i]+w[i];
        uint32_t S0 = rotr32(a,2)^rotr32(a,13)^rotr32(a,22);
        uint32_t maj = (a&b)^(a&c)^(b&c);
        uint32_t t2 = S0+maj;
        hh=g; g=f; f=e; e=d+t1; d=c; c=b; b=a; a=t1+t2;
    }
    h[0]+=a; h[1]+=b; h[2]+=c; h[3]+=d; h[4]+=e; h[5]+=f; h[6]+=g; h[7]+=hh;
}
static void sha256_hex(const uint8_t *data, size_t len, char out_hex[65]) {
    uint32_t h[8] = {0x6a09e667u,0xbb67ae85u,0x3c6ef372u,0xa54ff53au,0x510e527fu,0x9b05688cu,0x1f83d9abu,0x5be0cd19u};
    size_t i = 0;
    while (len - i >= 64) { sha256_block(h, data + i); i += 64; }
    uint8_t tail[128] = {0};
    size_t rem = len - i;
    memcpy(tail, data + i, rem);
    tail[rem] = 0x80;
    size_t pad_len = (rem < 56) ? 64 : 128;
    uint64_t bit_len = (uint64_t)len * 8ULL;
    for (int j = 0; j < 8; ++j) tail[pad_len - 1 - j] = (uint8_t)((bit_len >> (j * 8)) & 0xffu);
    sha256_block(h, tail);
    if (pad_len == 128) sha256_block(h, tail + 64);
    for (int k = 0; k < 8; ++k) snprintf(out_hex + k * 8, 9, "%08x", h[k]);
    out_hex[64] = '\0';
}

static uint32_t find_mem_type(const VkPhysicalDeviceMemoryProperties *mp, uint32_t bits, VkMemoryPropertyFlags req) {
    for (uint32_t i = 0; i < mp->memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && ((mp->memoryTypes[i].propertyFlags & req) == req)) return i;
    }
    return UINT32_MAX;
}

static int cmp_u64(const void *a, const void *b) {
    uint64_t x = *(const uint64_t *)a, y = *(const uint64_t *)b;
    return (x < y) ? -1 : (x > y ? 1 : 0);
}

typedef struct {
    VkInstance inst;
    VkPhysicalDevice pd;
    VkPhysicalDeviceProperties props;
    VkPhysicalDeviceMemoryProperties mem_props;
    uint32_t qf;
    VkDevice dev;
    VkQueue queue;
} VkCtx;

static bool vk_ctx_init(VkCtx *c) {
    memset(c, 0, sizeof(*c));
    VkApplicationInfo ai = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .pApplicationName = "guest_vk_smoke",
        .apiVersion = VK_API_VERSION_1_1,
    };
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &ai };
    if (vkCreateInstance(&ici, NULL, &c->inst) != VK_SUCCESS) { fprintf(stderr, "vkCreateInstance failed\n"); return false; }
    uint32_t cnt = 0;
    if (vkEnumeratePhysicalDevices(c->inst, &cnt, NULL) != VK_SUCCESS || cnt == 0) { fprintf(stderr, "no physdev\n"); return false; }
    VkPhysicalDevice pds[8];
    if (cnt > 8) cnt = 8;
    vkEnumeratePhysicalDevices(c->inst, &cnt, pds);
    c->pd = pds[0];
    vkGetPhysicalDeviceProperties(c->pd, &c->props);
    vkGetPhysicalDeviceMemoryProperties(c->pd, &c->mem_props);

    uint32_t qcnt = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(c->pd, &qcnt, NULL);
    VkQueueFamilyProperties qps[16];
    if (qcnt > 16) qcnt = 16;
    vkGetPhysicalDeviceQueueFamilyProperties(c->pd, &qcnt, qps);
    c->qf = UINT32_MAX;
    for (uint32_t i = 0; i < qcnt; ++i) {
        if (qps[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) { c->qf = i; break; }
    }
    if (c->qf == UINT32_MAX) return false;
    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = c->qf, .queueCount = 1, .pQueuePriorities = &prio,
    };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
    };
    if (vkCreateDevice(c->pd, &dci, NULL, &c->dev) != VK_SUCCESS) { fprintf(stderr, "vkCreateDevice failed\n"); return false; }
    vkGetDeviceQueue(c->dev, c->qf, 0, &c->queue);
    return true;
}

static void vk_ctx_destroy(VkCtx *c) {
    if (c->dev) vkDestroyDevice(c->dev, NULL);
    if (c->inst) vkDestroyInstance(c->inst, NULL);
}

static int run_render_frames(VkCtx *c, uint32_t W, uint32_t H, uint32_t frames, bool check_tri) {
    VkDeviceSize buf_size = (VkDeviceSize)W * H * 4;
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM, .extent = {W, H, 1}, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    VkImage img = VK_NULL_HANDLE;
    if (vkCreateImage(c->dev, &ici, NULL, &img) != VK_SUCCESS) return 1;
    VkMemoryRequirements ireq; vkGetImageMemoryRequirements(c->dev, img, &ireq);
    uint32_t imt = find_mem_type(&c->mem_props, ireq.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    VkMemoryAllocateInfo imai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = ireq.size, .memoryTypeIndex = imt };
    VkDeviceMemory imem = VK_NULL_HANDLE;
    if (vkAllocateMemory(c->dev, &imai, NULL, &imem) != VK_SUCCESS) return 2;
    if (vkBindImageMemory(c->dev, img, imem, 0) != VK_SUCCESS) return 3;

    VkImageViewCreateInfo ivci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = img, .viewType = VK_IMAGE_VIEW_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
    };
    VkImageView iv = VK_NULL_HANDLE;
    if (vkCreateImageView(c->dev, &ivci, NULL, &iv) != VK_SUCCESS) return 4;

    VkBufferCreateInfo bci = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = buf_size,
        .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT, .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    VkBuffer sbuf = VK_NULL_HANDLE;
    if (vkCreateBuffer(c->dev, &bci, NULL, &sbuf) != VK_SUCCESS) return 5;
    VkMemoryRequirements breq; vkGetBufferMemoryRequirements(c->dev, sbuf, &breq);
    uint32_t smt = find_mem_type(&c->mem_props, breq.memoryTypeBits,
                                 VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    VkMemoryAllocateInfo smai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = breq.size, .memoryTypeIndex = smt };
    VkDeviceMemory smem = VK_NULL_HANDLE;
    if (vkAllocateMemory(c->dev, &smai, NULL, &smem) != VK_SUCCESS) return 6;
    if (vkBindBufferMemory(c->dev, sbuf, smem, 0) != VK_SUCCESS) return 7;

    VkAttachmentDescription att = {
        .format = VK_FORMAT_R8G8B8A8_UNORM, .samples = VK_SAMPLE_COUNT_1_BIT,
        .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR, .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
        .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE, .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED, .finalLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
    };
    VkAttachmentReference aref = {0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkSubpassDescription sub = { .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS, .colorAttachmentCount = 1, .pColorAttachments = &aref };
    VkSubpassDependency dep = {
        .srcSubpass = 0, .dstSubpass = VK_SUBPASS_EXTERNAL,
        .srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, .dstStageMask = VK_PIPELINE_STAGE_TRANSFER_BIT,
        .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
    };
    VkRenderPassCreateInfo rpci = {
        .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
        .attachmentCount = 1, .pAttachments = &att, .subpassCount = 1, .pSubpasses = &sub, .dependencyCount = 1, .pDependencies = &dep,
    };
    VkRenderPass rp = VK_NULL_HANDLE;
    if (vkCreateRenderPass(c->dev, &rpci, NULL, &rp) != VK_SUCCESS) return 8;

    VkFramebufferCreateInfo fbci = {
        .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .renderPass = rp,
        .attachmentCount = 1, .pAttachments = &iv, .width = W, .height = H, .layers = 1,
    };
    VkFramebuffer fb = VK_NULL_HANDLE;
    if (vkCreateFramebuffer(c->dev, &fbci, NULL, &fb) != VK_SUCCESS) return 9;

    VkShaderModuleCreateInfo vsci = { .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, .codeSize = sizeof(TRI_VERT_SPV), .pCode = TRI_VERT_SPV };
    VkShaderModuleCreateInfo fsci = { .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, .codeSize = sizeof(TRI_FRAG_SPV), .pCode = TRI_FRAG_SPV };
    VkShaderModule vs = VK_NULL_HANDLE, fs = VK_NULL_HANDLE;
    if (vkCreateShaderModule(c->dev, &vsci, NULL, &vs) != VK_SUCCESS) return 10;
    if (vkCreateShaderModule(c->dev, &fsci, NULL, &fs) != VK_SUCCESS) return 11;

    VkPipelineLayoutCreateInfo plci = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO };
    VkPipelineLayout pl = VK_NULL_HANDLE;
    if (vkCreatePipelineLayout(c->dev, &plci, NULL, &pl) != VK_SUCCESS) return 12;

    VkPipelineShaderStageCreateInfo stages[2] = {
        { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_VERTEX_BIT, .module = vs, .pName = "main" },
        { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_FRAGMENT_BIT, .module = fs, .pName = "main" },
    };
    VkPipelineVertexInputStateCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO };
    VkPipelineInputAssemblyStateCreateInfo ia = { .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO, .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST };
    VkViewport vp = {0.0f, 0.0f, (float)W, (float)H, 0.0f, 1.0f};
    VkRect2D sc = {{0, 0}, {W, H}};
    VkPipelineViewportStateCreateInfo vps = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO, .viewportCount = 1, .pViewports = &vp, .scissorCount = 1, .pScissors = &sc };
    VkPipelineRasterizationStateCreateInfo rs = { .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO, .polygonMode = VK_POLYGON_MODE_FILL, .cullMode = VK_CULL_MODE_NONE, .frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE, .lineWidth = 1.0f };
    VkPipelineMultisampleStateCreateInfo ms = { .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO, .rasterizationSamples = VK_SAMPLE_COUNT_1_BIT };
    VkPipelineColorBlendAttachmentState cba = { .colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT };
    VkPipelineColorBlendStateCreateInfo cb = { .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, .attachmentCount = 1, .pAttachments = &cba };
    VkGraphicsPipelineCreateInfo gpci = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .stageCount = 2, .pStages = stages,
        .pVertexInputState = &vi, .pInputAssemblyState = &ia, .pViewportState = &vps,
        .pRasterizationState = &rs, .pMultisampleState = &ms, .pColorBlendState = &cb,
        .layout = pl, .renderPass = rp, .subpass = 0,
    };
    VkPipeline pipe = VK_NULL_HANDLE;
    if (vkCreateGraphicsPipelines(c->dev, VK_NULL_HANDLE, 1, &gpci, NULL, &pipe) != VK_SUCCESS) return 13;

    VkCommandPoolCreateInfo cpci = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, .queueFamilyIndex = c->qf };
    VkCommandPool cp = VK_NULL_HANDLE;
    if (vkCreateCommandPool(c->dev, &cpci, NULL, &cp) != VK_SUCCESS) return 14;
    VkCommandBufferAllocateInfo cbai = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandPool = cp, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1 };
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    if (vkAllocateCommandBuffers(c->dev, &cbai, &cmd) != VK_SUCCESS) return 15;

    VkCommandBufferBeginInfo cbbi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    vkBeginCommandBuffer(cmd, &cbbi);
    VkClearValue clear_val = {.color = {.float32 = {1.0f, 0.0f, 0.0f, 1.0f}}};
    VkRenderPassBeginInfo rpbi = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass = rp, .framebuffer = fb, .renderArea = {{0, 0}, {W, H}}, .clearValueCount = 1, .pClearValues = &clear_val };
    vkCmdBeginRenderPass(cmd, &rpbi, VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
    vkCmdDraw(cmd, 3, 1, 0, 0);
    vkCmdEndRenderPass(cmd);
    VkBufferImageCopy region = { .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1}, .imageExtent = {W, H, 1} };
    vkCmdCopyImageToBuffer(cmd, img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, sbuf, 1, &region);
    VkBufferMemoryBarrier bmb = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .buffer = sbuf, .offset = 0, .size = buf_size,
    };
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, 0, NULL, 1, &bmb, 0, NULL);
    if (vkEndCommandBuffer(cmd) != VK_SUCCESS) return 16;

    VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence fence = VK_NULL_HANDLE;
    if (vkCreateFence(c->dev, &fci, NULL, &fence) != VK_SUCCESS) return 17;

    uint8_t *pixels = (uint8_t *)malloc((size_t)buf_size);
    uint64_t *lat_us = (uint64_t *)calloc(frames, sizeof(uint64_t));
    uint64_t total_us = 0;

    for (uint32_t f = 0; f < frames; ++f) {
        vkResetFences(c->dev, 1, &fence);
        uint64_t t0 = now_us();
        VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd };
        if (vkQueueSubmit(c->queue, 1, &si, fence) != VK_SUCCESS) return 18;
        if (vkWaitForFences(c->dev, 1, &fence, VK_TRUE, 10000000000ULL) != VK_SUCCESS) return 19;
        void *mapped = NULL;
        if (vkMapMemory(c->dev, smem, 0, buf_size, 0, &mapped) != VK_SUCCESS) return 20;
        memcpy(pixels, mapped, (size_t)buf_size);
        vkUnmapMemory(c->dev, smem);
        uint64_t dt = now_us() - t0;
        lat_us[f] = dt;
        total_us += dt;
    }

    char hex[65];
    sha256_hex(pixels, (size_t)buf_size, hex);
    uint32_t green_px = 0, red_px = 0;
    for (uint32_t i = 0; i < W * H; ++i) {
        const uint8_t *p = pixels + i * 4;
        if (p[0] == 0 && p[1] == 255 && p[2] == 0 && p[3] == 255) green_px++;
        if (p[0] == 255 && p[1] == 0 && p[2] == 0 && p[3] == 255) red_px++;
    }
    const uint8_t *ctr = pixels + ((H / 2) * W + (W / 2)) * 4;
    const uint8_t *crn = pixels;

    qsort(lat_us, frames, sizeof(uint64_t), cmp_u64);
    double p50_ms = (double)lat_us[frames / 2] / 1000.0;
    size_t p95_idx = (size_t)((frames * 95 + 99) / 100);
    if (p95_idx >= frames) p95_idx = frames - 1;
    double p95_ms = (double)lat_us[p95_idx] / 1000.0;
    double mean_ms = ((double)total_us / (double)frames) / 1000.0;
    double bw_mbps = ((double)buf_size * (double)frames / (1024.0 * 1024.0)) / ((double)total_us / 1e6);

    if (check_tri) {
        printf("TRIANGLE_RESULT ok=1 width=%u height=%u latency_us=%llu center=[%u,%u,%u,%u] corner=[%u,%u,%u,%u] green=%u red=%u sha256=%s\n",
               W, H, (unsigned long long)lat_us[0],
               ctr[0], ctr[1], ctr[2], ctr[3], crn[0], crn[1], crn[2], crn[3],
               green_px, red_px, hex);
    } else {
        printf("BENCH_RESULT res=%ux%u frames=%u bytes=%llu p50_ms=%.3f p95_ms=%.3f mean_ms=%.3f bw_mbs=%.2f center=[%u,%u,%u,%u] sha256=%s\n",
               W, H, frames, (unsigned long long)buf_size, p50_ms, p95_ms, mean_ms, bw_mbps,
               ctr[0], ctr[1], ctr[2], ctr[3], hex);
    }

    free(lat_us); free(pixels);
    vkDestroyFence(c->dev, fence, NULL);
    vkDestroyCommandPool(c->dev, cp, NULL);
    vkDestroyPipeline(c->dev, pipe, NULL);
    vkDestroyPipelineLayout(c->dev, pl, NULL);
    vkDestroyShaderModule(c->dev, fs, NULL);
    vkDestroyShaderModule(c->dev, vs, NULL);
    vkDestroyFramebuffer(c->dev, fb, NULL);
    vkDestroyRenderPass(c->dev, rp, NULL);
    vkDestroyBuffer(c->dev, sbuf, NULL);
    vkFreeMemory(c->dev, smem, NULL);
    vkDestroyImageView(c->dev, iv, NULL);
    vkDestroyImage(c->dev, img, NULL);
    vkFreeMemory(c->dev, imem, NULL);
    return 0;
}

static int run_badauth(void) {
    const char *host = getenv("ORCHESTELLA_VK_HOST");
    if (!host || !host[0]) host = "10.0.2.2";
    int port = atoi(getenv("ORCHESTELLA_VK_PORT") ? getenv("ORCHESTELLA_VK_PORT") : "0");
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return 1;
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    inet_pton(AF_INET, host, &addr.sin_addr);
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) { close(fd); return 2; }
    VkRemAuthReq req;
    req.magic = VKREM_MAGIC;
    req.version = VKREM_PROTO_VERSION;
    memset(req.token, '0', VKREM_TOKEN_HEX_LEN);
    sock_send_all(fd, &req, sizeof(req));
    VkRemAuthResp resp;
    memset(&resp, 0, sizeof(resp));
    bool got_resp = sock_recv_all(fd, &resp, sizeof(resp));
    uint8_t extra = 0;
    ssize_t eof_check = recv(fd, &extra, 1, 0);
    close(fd);
    bool rejected = got_resp && resp.status == VKREM_AUTH_FAILED && eof_check <= 0;
    printf("BADAUTH_RESULT rejected=%d status=%u eof_after_reject=%d\n",
           rejected ? 1 : 0, resp.status, (eof_check <= 0) ? 1 : 0);
    return rejected ? 0 : 3;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: guest_vk_smoke <triangle|bench [N]|badauth|quota [MB]|waitkill <marker>>\n");
        return 2;
    }
    if (strcmp(argv[1], "badauth") == 0) {
        return run_badauth();
    }
    VkCtx c;
    if (!vk_ctx_init(&c)) return 10;
    printf("DEVICE_INFO name=\"%s\" api=%u.%u.%u type=%d\n",
           c.props.deviceName,
           VK_VERSION_MAJOR(c.props.apiVersion), VK_VERSION_MINOR(c.props.apiVersion),
           VK_VERSION_PATCH(c.props.apiVersion), (int)c.props.deviceType);

    int rc = 0;
    if (strcmp(argv[1], "triangle") == 0) {
        rc = run_render_frames(&c, 64, 64, 1, true);
    } else if (strcmp(argv[1], "bench") == 0) {
        uint32_t n = (argc >= 3) ? (uint32_t)atoi(argv[2]) : 30u;
        rc |= run_render_frames(&c, 64, 64, n, false);
        rc |= run_render_frames(&c, 512, 512, n, false);
        rc |= run_render_frames(&c, 1280, 720, n, false);
    } else if (strcmp(argv[1], "quota") == 0) {
        uint64_t mb = (argc >= 3) ? strtoull(argv[2], NULL, 10) : 300ULL;
        uint32_t mt = find_mem_type(&c.mem_props, 0xFFFFFFFFu, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        VkMemoryAllocateInfo mai = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = mb * 1024ULL * 1024ULL,
            .memoryTypeIndex = mt,
        };
        VkDeviceMemory bad_mem = VK_NULL_HANDLE;
        VkResult vr = vkAllocateMemory(c.dev, &mai, NULL, &bad_mem);
        if (bad_mem) vkFreeMemory(c.dev, bad_mem, NULL);
        // Verify daemon stays 100% healthy after quota rejection
        int health_rc = run_render_frames(&c, 64, 64, 1, true);
        printf("QUOTA_RESULT alloc_mb=%llu vkResult=%d daemon_still_healthy=%d\n",
               (unsigned long long)mb, (int)vr, (health_rc == 0) ? 1 : 0);
        rc = (vr == VK_ERROR_OUT_OF_DEVICE_MEMORY && health_rc == 0) ? 0 : 1;
    } else if (strcmp(argv[1], "waitkill") == 0 && argc >= 3) {
        FILE *mf = fopen(argv[2], "wb");
        if (mf) { fprintf(mf, "READY\n"); fclose(mf); }
        VkResult vr = VK_SUCCESS;
        for (int i = 0; i < 200; ++i) {
            usleep(50000);
            vr = vkDeviceWaitIdle(c.dev);
            if (vr == VK_ERROR_DEVICE_LOST) break;
        }
        printf("WAITKILL_RESULT vkResult=%d device_lost=%d\n", (int)vr, (vr == VK_ERROR_DEVICE_LOST) ? 1 : 0);
        rc = (vr == VK_ERROR_DEVICE_LOST) ? 0 : 1;
    }
    vk_ctx_destroy(&c);
    return rc;
}
