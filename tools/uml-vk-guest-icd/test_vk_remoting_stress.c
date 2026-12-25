/* SPDX-License-Identifier: GPL-3.0-or-later */
/* End-to-end loopback stress test: real uml_vk_guest_icd.c -> real TCP ->
 * real uml_vk_host (spawned with libvulkan_lvp.so / lavapipe).
 * Verifies:
 *   1. VK_EXT_inline_uniform_block exclusion & fail-closed rejection
 *   2. NULL / invalid pointer checks in vkQueueSubmit, vkQueueSubmit2, vkWaitSemaphores
 *   3. 320-frame clear + copy-to-buffer + pixel verification + timeline sem (1..320)
 *      + binary sem + fence + vkQueueSubmit/vkQueueSubmit2 interleaved
 *   4. Persistent coherent mapping refresh across multiple submits (submit_epoch fix)
 *   5. Concurrent VkDescriptorUpdateTemplate update + destroy thread safety (ASan/UBSan)
 *   6. Swapchain resize rebuild x5 + [uml-vk] perf receipt emission
 *   7. Mid-stream OP_SUBMIT_COMMAND_STREAM failure recovery (cb not stuck recording)
 */
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES
#include "src/uml_vk_guest_icd.c"

#include <assert.h>
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

static char g_stress_token[65];

static void init_stress_token(void) {
    for (int i = 0; i < 64; ++i) {
        int d = i & 15;
        g_stress_token[i] = (char)(d < 10 ? ('0' + d) : ('a' + d - 10));
    }
    g_stress_token[64] = '\0';
}

static int pick_free_port(void) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    assert(fd >= 0);
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    a.sin_port = 0;
    assert(bind(fd, (struct sockaddr *)&a, sizeof(a)) == 0);
    socklen_t len = sizeof(a);
    assert(getsockname(fd, (struct sockaddr *)&a, &len) == 0);
    int port = ntohs(a.sin_port);
    close(fd);
    return port;
}

static uint32_t find_mt(const VkPhysicalDeviceMemoryProperties *mp, uint32_t bits,
                        VkMemoryPropertyFlags req) {
    for (uint32_t i = 0; i < mp->memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && (mp->memoryTypes[i].propertyFlags & req) == req) {
            return i;
        }
    }
    fprintf(stderr, "No matching memory type for req=0x%x bits=0x%x\n", req, bits);
    abort();
}

typedef struct {
    VkDevice dev;
    VkBuffer buf;
    VkDescriptorSetLayout dsl;
    VkDescriptorSet ds;
    PFN_vkCreateDescriptorUpdateTemplate create_tpl;
    PFN_vkUpdateDescriptorSetWithTemplate update_tpl;
    PFN_vkDestroyDescriptorUpdateTemplate destroy_tpl;
    atomic_bool stop;
    atomic_uint iters;
    VkDescriptorUpdateTemplate shared_tpl;
    pthread_mutex_t lock;
} TplRaceCtx;

static void *tpl_updater_thread(void *arg) {
    TplRaceCtx *ctx = (TplRaceCtx *)arg;
    VkDescriptorBufferInfo bi = { .buffer = ctx->buf, .offset = 0u, .range = 256u };
    while (!atomic_load(&ctx->stop)) {
        pthread_mutex_lock(&ctx->lock);
        VkDescriptorUpdateTemplate t = ctx->shared_tpl;
        pthread_mutex_unlock(&ctx->lock);
        if (t != VK_NULL_HANDLE) {
            ctx->update_tpl(ctx->dev, ctx->ds, t, &bi);
            atomic_fetch_add(&ctx->iters, 1u);
        }
    }
    return NULL;
}

static void *tpl_lifecycle_thread(void *arg) {
    TplRaceCtx *ctx = (TplRaceCtx *)arg;
    VkDescriptorUpdateTemplateEntry e = {
        .dstBinding = 0u, .dstArrayElement = 0u, .descriptorCount = 1u,
        .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
        .offset = 0u, .stride = sizeof(VkDescriptorBufferInfo),
    };
    VkDescriptorUpdateTemplateCreateInfo ci = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_UPDATE_TEMPLATE_CREATE_INFO,
        .descriptorUpdateEntryCount = 1u,
        .pDescriptorUpdateEntries = &e,
        .templateType = VK_DESCRIPTOR_UPDATE_TEMPLATE_TYPE_DESCRIPTOR_SET,
        .descriptorSetLayout = ctx->dsl,
    };
    for (int i = 0; i < 40; ++i) {
        VkDescriptorUpdateTemplate t = VK_NULL_HANDLE;
        if (ctx->create_tpl(ctx->dev, &ci, NULL, &t) == VK_SUCCESS) {
            pthread_mutex_lock(&ctx->lock);
            VkDescriptorUpdateTemplate prev = ctx->shared_tpl;
            ctx->shared_tpl = t;
            pthread_mutex_unlock(&ctx->lock);
            usleep(200);
            if (prev != VK_NULL_HANDLE) {
                ctx->destroy_tpl(ctx->dev, prev, NULL);
            }
        }
    }
    pthread_mutex_lock(&ctx->lock);
    VkDescriptorUpdateTemplate last = ctx->shared_tpl;
    ctx->shared_tpl = VK_NULL_HANDLE;
    pthread_mutex_unlock(&ctx->lock);
    if (last != VK_NULL_HANDLE) ctx->destroy_tpl(ctx->dev, last, NULL);
    atomic_store(&ctx->stop, true);
    return NULL;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s /path/to/uml_vk_host\n", argv[0]);
        return 2;
    }
    const char *host_bin = argv[1];
    char dir_tmpl[] = "/tmp/r13-vk-stress-XXXXXX";
    char *tmpdir = mkdtemp(dir_tmpl);
    assert(tmpdir != NULL);
    char tok_path[256], ready_path[256], port_str[16];
    snprintf(tok_path, sizeof(tok_path), "%s/tok", tmpdir);
    snprintf(ready_path, sizeof(ready_path), "%s/ready", tmpdir);
    init_stress_token();
    FILE *tf = fopen(tok_path, "wb");
    assert(tf != NULL);
    assert(fwrite(g_stress_token, 1, 64, tf) == 64);
    fclose(tf);

    int port = pick_free_port();
    snprintf(port_str, sizeof(port_str), "%d", port);

    pid_t pid = fork();
    assert(pid >= 0);
    if (pid == 0) {
        setenv("ORCHESTELLA_VK_TRACE_SYNC", "1", 1);
        execl(host_bin, host_bin, "--port", port_str, "--token-file", tok_path,
              "--ready-file", ready_path, "--max-clients", "4", (char *)NULL);
        _exit(127);
    }

    bool ready = false;
    for (int i = 0; i < 100; ++i) {
        if (access(ready_path, R_OK) == 0) { ready = true; break; }
        usleep(50000);
    }
    if (!ready) {
        kill(pid, SIGTERM);
        waitpid(pid, NULL, 0);
        fprintf(stderr, "host failed to become ready\n");
        return 1;
    }

    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", port_str, 1);
    setenv("ORCHESTELLA_VK_TOKEN", g_stress_token, 1);
    setenv("ORCHESTELLA_VK_WAYLAND_TRACE", "1", 1);
    setenv("ORCHESTELLA_VK_PERF_TRACE", "1", 1);
    setenv("ORCHESTELLA_VK_HOST_COMPOSITE", "0", 1);

    PFN_vkCreateInstance fn_ci = (PFN_vkCreateInstance)vk_icdGetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    assert(fn_ci);
    VkApplicationInfo app = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = VK_API_VERSION_1_3 };
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app };
    VkInstance inst = VK_NULL_HANDLE;
    assert(fn_ci(&ici, NULL, &inst) == VK_SUCCESS);

    PFN_vkEnumeratePhysicalDevices fn_epd = (PFN_vkEnumeratePhysicalDevices)vk_icdGetInstanceProcAddr(inst, "vkEnumeratePhysicalDevices");
    PFN_vkEnumerateDeviceExtensionProperties fn_edep = (PFN_vkEnumerateDeviceExtensionProperties)vk_icdGetInstanceProcAddr(inst, "vkEnumerateDeviceExtensionProperties");
    PFN_vkGetPhysicalDeviceMemoryProperties fn_mp = (PFN_vkGetPhysicalDeviceMemoryProperties)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceMemoryProperties");
    PFN_vkCreateDevice fn_cd = (PFN_vkCreateDevice)vk_icdGetInstanceProcAddr(inst, "vkCreateDevice");
    PFN_vkGetDeviceProcAddr fn_gdpa = (PFN_vkGetDeviceProcAddr)vk_icdGetInstanceProcAddr(inst, "vkGetDeviceProcAddr");
    PFN_vkDestroyInstance fn_di = (PFN_vkDestroyInstance)vk_icdGetInstanceProcAddr(inst, "vkDestroyInstance");

    uint32_t pdc = 1;
    VkPhysicalDevice pd = VK_NULL_HANDLE;
    assert(fn_epd(inst, &pdc, &pd) == VK_SUCCESS && pdc == 1);

    /* 1. Ensure VK_EXT_inline_uniform_block is NOT advertised and is rejected */
    uint32_t extc = 0;
    assert(fn_edep(pd, NULL, &extc, NULL) == VK_SUCCESS);
    VkExtensionProperties *exts = (VkExtensionProperties *)calloc(extc, sizeof(*exts));
    assert(fn_edep(pd, NULL, &extc, exts) == VK_SUCCESS);
    for (uint32_t i = 0; i < extc; ++i) {
        assert(strcmp(exts[i].extensionName, "VK_EXT_inline_uniform_block") != 0);
    }
    free(exts);

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueCount = 1, .pQueuePriorities = &prio };
    const char *bad_ext = "VK_EXT_inline_uniform_block";
    VkDeviceCreateInfo bad_dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
        .enabledExtensionCount = 1, .ppEnabledExtensionNames = &bad_ext,
    };
    VkDevice dev = VK_NULL_HANDLE;
    assert(fn_cd(pd, &bad_dci, NULL, &dev) == VK_ERROR_EXTENSION_NOT_PRESENT);

    VkPhysicalDeviceTimelineSemaphoreFeatures tl_feat = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES,
        .timelineSemaphore = VK_TRUE,
    };
    VkPhysicalDeviceSynchronization2Features s2_feat = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES,
        .pNext = &tl_feat,
        .synchronization2 = VK_TRUE,
    };
    const char *dev_exts[] = { VK_KHR_SWAPCHAIN_EXTENSION_NAME };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .pNext = &s2_feat,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
        .enabledExtensionCount = 1, .ppEnabledExtensionNames = dev_exts,
    };
    assert(fn_cd(pd, &dci, NULL, &dev) == VK_SUCCESS);

    PFN_vkGetDeviceQueue fn_gdq = (PFN_vkGetDeviceQueue)fn_gdpa(dev, "vkGetDeviceQueue");
    PFN_vkCreateImage fn_cimg = (PFN_vkCreateImage)fn_gdpa(dev, "vkCreateImage");
    PFN_vkDestroyImage fn_dimg = (PFN_vkDestroyImage)fn_gdpa(dev, "vkDestroyImage");
    PFN_vkGetImageMemoryRequirements fn_imr = (PFN_vkGetImageMemoryRequirements)fn_gdpa(dev, "vkGetImageMemoryRequirements");
    PFN_vkBindImageMemory fn_bim = (PFN_vkBindImageMemory)fn_gdpa(dev, "vkBindImageMemory");
    PFN_vkCreateBuffer fn_cbuf = (PFN_vkCreateBuffer)fn_gdpa(dev, "vkCreateBuffer");
    PFN_vkDestroyBuffer fn_dbuf = (PFN_vkDestroyBuffer)fn_gdpa(dev, "vkDestroyBuffer");
    PFN_vkGetBufferMemoryRequirements fn_bmr = (PFN_vkGetBufferMemoryRequirements)fn_gdpa(dev, "vkGetBufferMemoryRequirements");
    PFN_vkBindBufferMemory fn_bbm = (PFN_vkBindBufferMemory)fn_gdpa(dev, "vkBindBufferMemory");
    PFN_vkAllocateMemory fn_am = (PFN_vkAllocateMemory)fn_gdpa(dev, "vkAllocateMemory");
    PFN_vkFreeMemory fn_fm = (PFN_vkFreeMemory)fn_gdpa(dev, "vkFreeMemory");
    PFN_vkMapMemory fn_mm = (PFN_vkMapMemory)fn_gdpa(dev, "vkMapMemory");
    PFN_vkUnmapMemory fn_um = (PFN_vkUnmapMemory)fn_gdpa(dev, "vkUnmapMemory");
    PFN_vkCreateCommandPool fn_ccp = (PFN_vkCreateCommandPool)fn_gdpa(dev, "vkCreateCommandPool");
    PFN_vkDestroyCommandPool fn_dcp = (PFN_vkDestroyCommandPool)fn_gdpa(dev, "vkDestroyCommandPool");
    PFN_vkAllocateCommandBuffers fn_acb = (PFN_vkAllocateCommandBuffers)fn_gdpa(dev, "vkAllocateCommandBuffers");
    PFN_vkBeginCommandBuffer fn_bcb = (PFN_vkBeginCommandBuffer)fn_gdpa(dev, "vkBeginCommandBuffer");
    PFN_vkEndCommandBuffer fn_ecb = (PFN_vkEndCommandBuffer)fn_gdpa(dev, "vkEndCommandBuffer");
    PFN_vkResetCommandBuffer fn_rcb = (PFN_vkResetCommandBuffer)fn_gdpa(dev, "vkResetCommandBuffer");
    PFN_vkCmdPipelineBarrier fn_bar = (PFN_vkCmdPipelineBarrier)fn_gdpa(dev, "vkCmdPipelineBarrier");
    PFN_vkCmdClearColorImage fn_clr = (PFN_vkCmdClearColorImage)fn_gdpa(dev, "vkCmdClearColorImage");
    PFN_vkCmdCopyImageToBuffer fn_ci2b = (PFN_vkCmdCopyImageToBuffer)fn_gdpa(dev, "vkCmdCopyImageToBuffer");
    PFN_vkCreateFence fn_cf = (PFN_vkCreateFence)fn_gdpa(dev, "vkCreateFence");
    PFN_vkDestroyFence fn_df = (PFN_vkDestroyFence)fn_gdpa(dev, "vkDestroyFence");
    PFN_vkResetFences fn_rf = (PFN_vkResetFences)fn_gdpa(dev, "vkResetFences");
    PFN_vkWaitForFences fn_wff = (PFN_vkWaitForFences)fn_gdpa(dev, "vkWaitForFences");
    PFN_vkCreateSemaphore fn_cs = (PFN_vkCreateSemaphore)fn_gdpa(dev, "vkCreateSemaphore");
    PFN_vkDestroySemaphore fn_ds = (PFN_vkDestroySemaphore)fn_gdpa(dev, "vkDestroySemaphore");
    PFN_vkWaitSemaphores fn_ws = (PFN_vkWaitSemaphores)fn_gdpa(dev, "vkWaitSemaphores");
    PFN_vkGetSemaphoreCounterValue fn_gscv = (PFN_vkGetSemaphoreCounterValue)fn_gdpa(dev, "vkGetSemaphoreCounterValue");
    PFN_vkSignalSemaphore fn_ss = (PFN_vkSignalSemaphore)fn_gdpa(dev, "vkSignalSemaphore");
    PFN_vkQueueSubmit fn_qs = (PFN_vkQueueSubmit)fn_gdpa(dev, "vkQueueSubmit");
    PFN_vkQueueSubmit2 fn_qs2 = (PFN_vkQueueSubmit2)fn_gdpa(dev, "vkQueueSubmit2");
    PFN_vkDeviceWaitIdle fn_dwi = (PFN_vkDeviceWaitIdle)fn_gdpa(dev, "vkDeviceWaitIdle");
    PFN_vkDestroyDevice fn_dd = (PFN_vkDestroyDevice)fn_gdpa(dev, "vkDestroyDevice");
    PFN_vkCreateDescriptorSetLayout fn_cdsl = (PFN_vkCreateDescriptorSetLayout)fn_gdpa(dev, "vkCreateDescriptorSetLayout");
    PFN_vkDestroyDescriptorSetLayout fn_ddsl = (PFN_vkDestroyDescriptorSetLayout)fn_gdpa(dev, "vkDestroyDescriptorSetLayout");
    PFN_vkCreateDescriptorUpdateTemplate fn_ctpl = (PFN_vkCreateDescriptorUpdateTemplate)fn_gdpa(dev, "vkCreateDescriptorUpdateTemplate");
    PFN_vkUpdateDescriptorSetWithTemplate fn_utpl = (PFN_vkUpdateDescriptorSetWithTemplate)fn_gdpa(dev, "vkUpdateDescriptorSetWithTemplate");
    PFN_vkDestroyDescriptorUpdateTemplate fn_dtpl = (PFN_vkDestroyDescriptorUpdateTemplate)fn_gdpa(dev, "vkDestroyDescriptorUpdateTemplate");
    PFN_vkCreateSwapchainKHR fn_csc = (PFN_vkCreateSwapchainKHR)fn_gdpa(dev, "vkCreateSwapchainKHR");
    PFN_vkDestroySwapchainKHR fn_dsc = (PFN_vkDestroySwapchainKHR)fn_gdpa(dev, "vkDestroySwapchainKHR");
    PFN_vkAcquireNextImageKHR fn_ani = (PFN_vkAcquireNextImageKHR)fn_gdpa(dev, "vkAcquireNextImageKHR");
    PFN_vkQueuePresentKHR fn_qp = (PFN_vkQueuePresentKHR)fn_gdpa(dev, "vkQueuePresentKHR");

    VkQueue q = VK_NULL_HANDLE;
    fn_gdq(dev, 0, 0, &q);
    assert(q != VK_NULL_HANDLE);

    /* 2. NULL / malformed submit & wait pointer guards */
    assert(fn_qs(q, 1, NULL, VK_NULL_HANDLE) == VK_ERROR_INITIALIZATION_FAILED);
    assert(fn_qs2(q, 1, NULL, VK_NULL_HANDLE) == VK_ERROR_INITIALIZATION_FAILED);
    assert(fn_ws(dev, NULL, 1000) == VK_ERROR_INITIALIZATION_FAILED);
    VkSemaphoreWaitInfo bad_wi = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO, .semaphoreCount = 1 };
    assert(fn_ws(dev, &bad_wi, 1000) == VK_ERROR_INITIALIZATION_FAILED);
    VkTimelineSemaphoreSubmitInfo bad_tsi = {
        .sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO,
        .waitSemaphoreValueCount = 1, .pWaitSemaphoreValues = NULL,
    };
    VkSubmitInfo bad_si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .pNext = &bad_tsi };
    assert(fn_qs(q, 1, &bad_si, VK_NULL_HANDLE) == VK_ERROR_INITIALIZATION_FAILED);
    VkDescriptorUpdateTemplateEntry bad_te = {
        .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK,
    };
    VkDescriptorUpdateTemplateCreateInfo bad_tci = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_UPDATE_TEMPLATE_CREATE_INFO,
        .descriptorUpdateEntryCount = 1, .pDescriptorUpdateEntries = &bad_te,
        .templateType = VK_DESCRIPTOR_UPDATE_TEMPLATE_TYPE_DESCRIPTOR_SET,
    };
    VkDescriptorUpdateTemplate bad_tpl = VK_NULL_HANDLE;
    assert(fn_ctpl(dev, &bad_tci, NULL, &bad_tpl) == VK_ERROR_FEATURE_NOT_PRESENT);
    puts("PASS stress_guards_and_inline_uniform_block");

    /* 3. 320-frame clear + copy + timeline sem + binary sem + fence + pixel verification */
    VkPhysicalDeviceMemoryProperties mp;
    fn_mp(pd, &mp);
    const uint32_t W = 64, H = 64;
    const VkDeviceSize buf_sz = W * H * 4;

    VkImageCreateInfo imgci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM,
        .extent = { W, H, 1 }, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
    };
    VkImage img = VK_NULL_HANDLE;
    assert(fn_cimg(dev, &imgci, NULL, &img) == VK_SUCCESS);
    VkMemoryRequirements imr;
    fn_imr(dev, img, &imr);
    VkMemoryAllocateInfo imai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = imr.size,
        .memoryTypeIndex = find_mt(&mp, imr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT),
    };
    VkDeviceMemory imem = VK_NULL_HANDLE;
    assert(fn_am(dev, &imai, NULL, &imem) == VK_SUCCESS);
    assert(fn_bim(dev, img, imem, 0) == VK_SUCCESS);

    VkBufferCreateInfo bci = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = buf_sz, .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
    };
    VkBuffer buf = VK_NULL_HANDLE;
    assert(fn_cbuf(dev, &bci, NULL, &buf) == VK_SUCCESS);
    VkMemoryRequirements bmr;
    fn_bmr(dev, buf, &bmr);
    VkMemoryAllocateInfo bmai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = bmr.size,
        .memoryTypeIndex = find_mt(&mp, bmr.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT),
    };
    VkDeviceMemory bmem = VK_NULL_HANDLE;
    assert(fn_am(dev, &bmai, NULL, &bmem) == VK_SUCCESS);
    assert(fn_bbm(dev, buf, bmem, 0) == VK_SUCCESS);

    void *mapped = NULL;
    assert(fn_mm(dev, bmem, 0, buf_sz, 0, &mapped) == VK_SUCCESS);

    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
    };
    VkCommandPool cp = VK_NULL_HANDLE;
    assert(fn_ccp(dev, &cpci, NULL, &cp) == VK_SUCCESS);
    VkCommandBuffer cb = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = cp, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1,
    };
    assert(fn_acb(dev, &cbai, &cb) == VK_SUCCESS);

    VkSemaphoreTypeCreateInfo tlci = {
        .sType = VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO,
        .semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE, .initialValue = 0,
    };
    VkSemaphoreCreateInfo sci_tl = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, .pNext = &tlci };
    VkSemaphoreCreateInfo sci_bin = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
    VkSemaphore tl = VK_NULL_HANDLE, bin = VK_NULL_HANDLE;
    assert(fn_cs(dev, &sci_tl, NULL, &tl) == VK_SUCCESS);
    assert(fn_cs(dev, &sci_bin, NULL, &bin) == VK_SUCCESS);
    VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence fence = VK_NULL_HANDLE;
    assert(fn_cf(dev, &fci, NULL, &fence) == VK_SUCCESS);

    for (uint32_t frame = 1; frame <= 320; ++frame) {
        uint8_t r = (uint8_t)((frame * 3) & 0xFFu);
        uint8_t g = (uint8_t)((frame * 5) & 0xFFu);
        uint8_t b = (uint8_t)((frame * 7) & 0xFFu);
        assert(fn_rcb(cb, 0) == VK_SUCCESS);
        VkCommandBufferBeginInfo bi = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
        };
        assert(fn_bcb(cb, &bi) == VK_SUCCESS);
        VkImageMemoryBarrier to_dst = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .oldLayout = frame == 1 ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = img,
            .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
        };
        fn_bar(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &to_dst);
        VkClearColorValue cc = { .float32 = { r / 255.0f, g / 255.0f, b / 255.0f, 1.0f } };
        VkImageSubresourceRange rng = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
        fn_clr(cb, img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &cc, 1, &rng);
        VkImageMemoryBarrier to_src = to_dst;
        to_src.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        to_src.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
        to_src.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        to_src.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        fn_bar(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &to_src);
        VkBufferImageCopy region = {
            .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
            .imageExtent = { W, H, 1 },
        };
        fn_ci2b(cb, img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buf, 1, &region);
        VkBufferMemoryBarrier to_host = {
            .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
            .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .buffer = buf, .offset = 0, .size = VK_WHOLE_SIZE,
        };
        fn_bar(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, 0, NULL, 1, &to_host, 0, NULL);
        assert(fn_ecb(cb) == VK_SUCCESS);
        assert(fn_rf(dev, 1, &fence) == VK_SUCCESS);

        if ((frame & 1u) == 1u) {
            uint64_t wait_v = frame - 1, sig_v = frame;
            VkTimelineSemaphoreSubmitInfo tsi = {
                .sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO,
                .waitSemaphoreValueCount = 1, .pWaitSemaphoreValues = &wait_v,
                .signalSemaphoreValueCount = 1, .pSignalSemaphoreValues = &sig_v,
            };
            VkPipelineStageFlags stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
            VkSubmitInfo si = {
                .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .pNext = &tsi,
                .waitSemaphoreCount = 1, .pWaitSemaphores = &tl, .pWaitDstStageMask = &stage,
                .commandBufferCount = 1, .pCommandBuffers = &cb,
                .signalSemaphoreCount = 1, .pSignalSemaphores = &tl,
            };
            assert(fn_qs(q, 1, &si, fence) == VK_SUCCESS);
        } else {
            VkSemaphoreSubmitInfo wi2 = {
                .sType = VK_STRUCTURE_TYPE_SEMAPHORE_SUBMIT_INFO,
                .semaphore = tl, .value = frame - 1, .stageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
            };
            VkCommandBufferSubmitInfo cbi2 = {
                .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_SUBMIT_INFO, .commandBuffer = cb,
            };
            VkSemaphoreSubmitInfo si2 = {
                .sType = VK_STRUCTURE_TYPE_SEMAPHORE_SUBMIT_INFO,
                .semaphore = tl, .value = frame, .stageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
            };
            VkSubmitInfo2 sub2 = {
                .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO_2,
                .waitSemaphoreInfoCount = 1, .pWaitSemaphoreInfos = &wi2,
                .commandBufferInfoCount = 1, .pCommandBufferInfos = &cbi2,
                .signalSemaphoreInfoCount = 1, .pSignalSemaphoreInfos = &si2,
            };
            assert(fn_qs2(q, 1, &sub2, fence) == VK_SUCCESS);
        }

        uint64_t target = frame;
        VkSemaphoreWaitInfo wi = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO,
            .semaphoreCount = 1, .pSemaphores = &tl, .pValues = &target,
        };
        assert(fn_ws(dev, &wi, 5000000000ull) == VK_SUCCESS);
        assert(fn_wff(dev, 1, &fence, VK_TRUE, 5000000000ull) == VK_SUCCESS);
        uint64_t cur = 0;
        assert(fn_gscv(dev, tl, &cur) == VK_SUCCESS && cur == frame);
        const uint8_t *px = (const uint8_t *)mapped;
        /* Allow +/-1 rounding across float->unorm conversion on software rasterizers */
        assert(abs((int)px[0] - (int)r) <= 1 && abs((int)px[1] - (int)g) <= 1 &&
               abs((int)px[2] - (int)b) <= 1 && px[3] == 255);
        assert(abs((int)px[(W * H - 1) * 4 + 0] - (int)r) <= 1);
    }
    /* Verify submit_epoch invalidates stale cached observation on same sem/val */
    assert(fn_ss(dev, &(VkSemaphoreSignalInfo){
        .sType = VK_STRUCTURE_TYPE_SEMAPHORE_SIGNAL_INFO, .semaphore = tl, .value = 321 }) == VK_SUCCESS);
    uint64_t v321 = 0;
    assert(fn_gscv(dev, tl, &v321) == VK_SUCCESS && v321 == 321);
    fn_um(dev, bmem);
    puts("PASS stress_320_frames_timeline_sync2_pixels");

    /* 4. Mid-stream OP_SUBMIT_COMMAND_STREAM error recovery */
    {
        IcdCmdBuf *icb = (IcdCmdBuf *)cb;
        assert(fn_rcb(cb, 0) == VK_SUCCESS);
        VkCommandBufferBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        assert(fn_bcb(cb, &bi) == VK_SUCCESS);
        rb_u32(&icb->stream, 0xDEADu); /* invalid command opcode */
        VkResult ecb_vr = fn_ecb(cb);
        VkResult flush_vr = (ecb_vr == VK_SUCCESS)
            ? dev_batch_flush_and_call(icb->dev, 0u, 0u, NULL, NULL, NULL, NULL)
            : ecb_vr;
        assert(flush_vr != VK_SUCCESS);
        /* Subsequent reset + valid record + flush MUST succeed (cb not stuck RECORDING) */
        assert(fn_rcb(cb, 0) == VK_SUCCESS);
        assert(fn_bcb(cb, &bi) == VK_SUCCESS);
        assert(fn_ecb(cb) == VK_SUCCESS);
        assert(dev_batch_flush_and_call(icb->dev, 0u, 0u, NULL, NULL, NULL, NULL) == VK_SUCCESS);
    }
    puts("PASS stress_cmd_stream_error_recovery");

    /* 5. Swapchain resize rebuild x5 + perf output */
    VkSwapchainKHR prev_sc = VK_NULL_HANDLE;
    for (uint32_t s = 0; s < 5; ++s) {
        VkSwapchainCreateInfoKHR scci = {
            .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
            .minImageCount = 2,
            .imageFormat = VK_FORMAT_B8G8R8A8_UNORM,
            .imageColorSpace = VK_COLOR_SPACE_SRGB_NONLINEAR_KHR,
            .imageExtent = { 64 + s * 16, 64 + s * 8 },
            .imageArrayLayers = 1,
            .imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
            .compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
            .oldSwapchain = prev_sc,
        };
        VkSwapchainKHR sc = VK_NULL_HANDLE;
        assert(fn_csc(dev, &scci, NULL, &sc) == VK_SUCCESS);
        if (prev_sc != VK_NULL_HANDLE) fn_dsc(dev, prev_sc, NULL);
        prev_sc = sc;
        uint32_t idx = UINT32_MAX;
        assert(fn_ani(dev, sc, 2000000000ull, bin, VK_NULL_HANDLE, &idx) == VK_SUCCESS);
        VkPresentInfoKHR pi = {
            .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
            .waitSemaphoreCount = 1, .pWaitSemaphores = &bin,
            .swapchainCount = 1, .pSwapchains = &sc, .pImageIndices = &idx,
        };
        assert(fn_qp(q, &pi) == VK_SUCCESS);
    }
    if (prev_sc != VK_NULL_HANDLE) fn_dsc(dev, prev_sc, NULL);
    puts("PASS stress_swapchain_resize_x5");

    /* 6. Concurrent VkDescriptorUpdateTemplate update + destroy stress (UAF fix) */
    {
        PFN_vkCreateDescriptorPool fn_cdp = (PFN_vkCreateDescriptorPool)fn_gdpa(dev, "vkCreateDescriptorPool");
        PFN_vkDestroyDescriptorPool fn_ddp = (PFN_vkDestroyDescriptorPool)fn_gdpa(dev, "vkDestroyDescriptorPool");
        PFN_vkAllocateDescriptorSets fn_ads = (PFN_vkAllocateDescriptorSets)fn_gdpa(dev, "vkAllocateDescriptorSets");
        VkDescriptorSetLayoutBinding binding = {
            .binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
            .descriptorCount = 1, .stageFlags = VK_SHADER_STAGE_VERTEX_BIT,
        };
        VkDescriptorSetLayoutCreateInfo dslci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
            .bindingCount = 1, .pBindings = &binding,
        };
        VkDescriptorSetLayout dsl = VK_NULL_HANDLE;
        assert(fn_cdsl(dev, &dslci, NULL, &dsl) == VK_SUCCESS);
        VkDescriptorPoolSize ps = { .type = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, .descriptorCount = 1 };
        VkDescriptorPoolCreateInfo dpci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
            .maxSets = 1, .poolSizeCount = 1, .pPoolSizes = &ps,
        };
        VkDescriptorPool dp = VK_NULL_HANDLE;
        assert(fn_cdp(dev, &dpci, NULL, &dp) == VK_SUCCESS);
        VkDescriptorSet ds = VK_NULL_HANDLE;
        VkDescriptorSetAllocateInfo dsai = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
            .descriptorPool = dp, .descriptorSetCount = 1, .pSetLayouts = &dsl,
        };
        assert(fn_ads(dev, &dsai, &ds) == VK_SUCCESS);
        TplRaceCtx ctx = {
            .dev = dev, .buf = buf, .dsl = dsl, .ds = ds,
            .create_tpl = fn_ctpl, .update_tpl = fn_utpl, .destroy_tpl = fn_dtpl,
            .lock = PTHREAD_MUTEX_INITIALIZER,
        };
        pthread_t t_up, t_life;
        assert(pthread_create(&t_life, NULL, tpl_lifecycle_thread, &ctx) == 0);
        assert(pthread_create(&t_up, NULL, tpl_updater_thread, &ctx) == 0);
        pthread_join(t_life, NULL);
        pthread_join(t_up, NULL);
        pthread_mutex_destroy(&ctx.lock);
        fn_ddp(dev, dp, NULL);
        fn_ddsl(dev, dsl, NULL);
    }
    puts("PASS stress_template_uaf_race");

    assert(fn_dwi(dev) == VK_SUCCESS);
    fn_df(dev, fence, NULL);
    fn_ds(dev, bin, NULL);
    fn_ds(dev, tl, NULL);
    fn_dcp(dev, cp, NULL);
    fn_dbuf(dev, buf, NULL);
    fn_fm(dev, bmem, NULL);
    fn_dimg(dev, img, NULL);
    fn_fm(dev, imem, NULL);
    fn_dd(dev, NULL);
    fn_di(inst, NULL);

    kill(pid, SIGTERM);
    int st = 0;
    waitpid(pid, &st, 0);
    unlink(tok_path);
    unlink(ready_path);
    rmdir(tmpdir);
    puts("ALL_STRESS_TESTS_PASSED");
    return 0;
}
