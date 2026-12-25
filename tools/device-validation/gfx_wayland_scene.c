/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Isolated QA Wayland client. Two real wl_surfaces and swapchains share one
 * Vulkan queue. The test owns their scene geometry, not labwc's window tree. */
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES
#define VK_USE_PLATFORM_WAYLAND_KHR
#include <vulkan/vulkan.h>
#include <dlfcn.h>
#include <inttypes.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

static void fail(const char *step, int result) {
    fprintf(stderr, "GFX_FAIL_%s_%d\n", step, result);
    exit(EXIT_FAILURE);
}

#define CHECK(expr, label) do { if (!(expr)) fail(label, 0); } while (0)
#define VK(call) do { VkResult r_ = (call); if (r_ != VK_SUCCESS) fail(#call, r_); } while (0)

/* Like the guest ICD, only require the Wayland client runtime on the target. */
struct wl_interface;
struct wl_proxy;
static struct wl_proxy *(*construct)(struct wl_proxy *, uint32_t, const struct wl_interface *, ...);
static struct wl_proxy *(*bind_version)(struct wl_proxy *, uint32_t, const struct wl_interface *,
                                       uint32_t, ...);
static const struct wl_interface *compositor_interface;
static struct wl_proxy *compositor;
static void global(void *data, struct wl_proxy *registry, uint32_t id, const char *name, uint32_t v) {
    (void)data;
    if (!compositor && !strcmp(name, "wl_compositor") && v >= 1) {
        compositor = bind_version(registry, 0, compositor_interface, 1u, id, name, 1u, NULL);
    }
}
static void removed(void *data, struct wl_proxy *registry, uint32_t id) {
    (void)data; (void)registry; (void)id;
}

static struct wl_display *create_surfaces_n(struct wl_surface **surfaces, int n,
                                            void (**out_disconnect)(struct wl_display *),
                                            void (**out_destroy)(struct wl_proxy *)) {
    void *lib = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    CHECK(lib, "wl_library");
    struct wl_display *(*connect_display)(const char *) = dlsym(lib, "wl_display_connect");
    int (*roundtrip)(struct wl_display *) = dlsym(lib, "wl_display_roundtrip");
    int (*listen_proxy)(struct wl_proxy *, void (**)(void), void *) = dlsym(lib, "wl_proxy_add_listener");
    void (*disconnect)(struct wl_display *) = dlsym(lib, "wl_display_disconnect");
    void (*destroy_proxy)(struct wl_proxy *) = dlsym(lib, "wl_proxy_destroy");
    construct = dlsym(lib, "wl_proxy_marshal_constructor");
    bind_version = dlsym(lib, "wl_proxy_marshal_constructor_versioned");
    compositor_interface = dlsym(lib, "wl_compositor_interface");
    const struct wl_interface *registry_if = dlsym(lib, "wl_registry_interface");
    const struct wl_interface *surface_if = dlsym(lib, "wl_surface_interface");
    CHECK(connect_display && roundtrip && listen_proxy && construct && bind_version &&
          compositor_interface && registry_if && surface_if, "wl_api");
    struct wl_display *display = connect_display(NULL);
    CHECK(display, "wl_connect");
    struct wl_proxy *registry = construct((struct wl_proxy *)display, 1, registry_if, NULL);
    static void (*listeners[])(void) = {(void (*)(void))global, (void (*)(void))removed};
    CHECK(registry && listen_proxy(registry, listeners, NULL) == 0 &&
          roundtrip(display) >= 0 && compositor, "wl_registry");
    for (int i = 0; i < n; ++i) {
        surfaces[i] = (struct wl_surface *)construct(compositor, 0, surface_if, NULL);
        CHECK(surfaces[i], "wl_surface");
    }
    CHECK(roundtrip(display) >= 0, "wl_roundtrip");
    if (out_disconnect) *out_disconnect = disconnect;
    if (out_destroy) *out_destroy = destroy_proxy;
    return display;
}

static struct wl_display *create_surfaces(struct wl_surface *surfaces[2]) {
    return create_surfaces_n(surfaces, 2, NULL, NULL);
}

static const char *socket_name = "orchestella-layers.sock";
static void remove_socket(void) { unlink(socket_name); }

static int open_layers(void) {
    const char *runtime = getenv("XDG_RUNTIME_DIR");
    CHECK(runtime && chdir(runtime) == 0 && chdir("orchestella") == 0, "runtime");
    struct stat st;
    CHECK(stat(".", &st) == 0 && st.st_uid == geteuid() && !(st.st_mode & 077), "runtime_mode");
    umask(0077);
    struct sockaddr_un sa = {.sun_family = AF_UNIX};
    strcpy(sa.sun_path, socket_name);
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    CHECK(server >= 0 && bind(server, (struct sockaddr *)&sa, sizeof(sa)) == 0, "bind");
    atexit(remove_socket);
    CHECK(chmod(socket_name, 0600) == 0 && listen(server, 1) == 0, "listen");
    puts("GFX_READY");
    struct pollfd wait = {.fd = server, .events = POLLIN};
    CHECK(poll(&wait, 1, 15000) == 1 && (wait.revents & POLLIN), "layers_timeout");
    int peer = accept4(server, NULL, NULL, SOCK_CLOEXEC);
    close(server);
    struct ucred cred;
    socklen_t size = sizeof(cred);
    CHECK(peer >= 0 && getsockopt(peer, SOL_SOCKET, SO_PEERCRED, &cred, &size) == 0 &&
          cred.uid == geteuid(), "layers_peer");
    return peer;
}

static void publish(int fd, int step, int width, int height) {
    // The guest ICD numbers its first two composited swapchains (pid << 32) | 1,2.
    uint64_t prefix = (uint64_t)(uint32_t)getpid() << 32;
    if (step == 5) {
        CHECK(dprintf(fd, "{\"generation\":5,\"layers\":[]}\n") > 0, "empty");
        return;
    }
    CHECK(dprintf(fd,
        "{\"generation\":%d,\"layers\":["
        "{\"surface_id\":%" PRIu64 ",\"z_order\":%d,\"x\":%d,\"y\":%d,\"w\":%d,\"h\":%d},"
        "{\"surface_id\":%" PRIu64 ",\"z_order\":2,\"x\":%d,\"y\":%d,\"w\":%d,\"h\":%d,"
        "\"alpha\":%s}]}\n", step, prefix | 1, step == 3 ? 3 : 1,
        width / 8, height / 4, width / 2, height / 2, prefix | 2,
        step == 4 ? width / 8 : 3 * width / 8, height / 4, width / 2, height / 2,
        step == 2 ? "0.5" : "1") > 0, "publish");
}

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static uint32_t find_mem_type(const VkPhysicalDeviceMemoryProperties *mp, uint32_t bits,
                              VkMemoryPropertyFlags req) {
    for (uint32_t i = 0u; i < mp->memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && (mp->memoryTypes[i].propertyFlags & req) == req) {
            return i;
        }
    }
    fail("mem_type", (int)req);
    return 0u;
}

static int run_single_window(int target_frames, int width, int height) {
    CHECK(target_frames >= 1 && target_frames <= 2000, "frames");
    CHECK(width >= 128 && height >= 72 && width <= 4096 && height <= 4096, "dimensions");
    struct wl_surface *wl = NULL;
    void (*wl_disconnect)(struct wl_display *) = NULL;
    void (*wl_destroy)(struct wl_proxy *) = NULL;
    struct wl_display *display = create_surfaces_n(&wl, 1, &wl_disconnect, &wl_destroy);
    void *lib = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    CHECK(lib, "vk_library");
#define LOAD(fn) PFN_##fn fn = dlsym(lib, #fn); CHECK(fn, #fn)
    LOAD(vkCreateInstance);
    LOAD(vkEnumeratePhysicalDevices);
    LOAD(vkGetPhysicalDeviceQueueFamilyProperties);
    LOAD(vkGetPhysicalDeviceMemoryProperties);
    LOAD(vkCreateWaylandSurfaceKHR);
    LOAD(vkCreateDevice);
    LOAD(vkGetDeviceQueue);
    LOAD(vkCreateSwapchainKHR);
    LOAD(vkGetSwapchainImagesKHR);
    LOAD(vkCreateBuffer);
    LOAD(vkGetBufferMemoryRequirements);
    LOAD(vkAllocateMemory);
    LOAD(vkBindBufferMemory);
    LOAD(vkMapMemory);
    LOAD(vkUnmapMemory);
    LOAD(vkDestroyBuffer);
    LOAD(vkFreeMemory);
    LOAD(vkCreateSemaphore);
    LOAD(vkCreateCommandPool);
    LOAD(vkAllocateCommandBuffers);
    LOAD(vkAcquireNextImageKHR);
    LOAD(vkBeginCommandBuffer);
    LOAD(vkCmdPipelineBarrier);
    LOAD(vkCmdCopyBufferToImage);
    LOAD(vkEndCommandBuffer);
    LOAD(vkQueueSubmit);
    LOAD(vkQueuePresentKHR);
    LOAD(vkQueueWaitIdle);
    LOAD(vkDestroyCommandPool);
    LOAD(vkDestroySemaphore);
    LOAD(vkDestroySwapchainKHR);
    LOAD(vkDestroySurfaceKHR);
    LOAD(vkDestroyDevice);
    LOAD(vkDestroyInstance);
#undef LOAD
    const char *ext[] = {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME};
    VkInstanceCreateInfo ci = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .enabledExtensionCount = 2, .ppEnabledExtensionNames = ext};
    VkInstance instance;
    VK(vkCreateInstance(&ci, NULL, &instance));
    uint32_t count = 1;
    VkPhysicalDevice gpu;
    VkResult vr = vkEnumeratePhysicalDevices(instance, &count, &gpu);
    CHECK((vr == VK_SUCCESS || vr == VK_INCOMPLETE) && count == 1, "gpu");
    VkPhysicalDeviceMemoryProperties mp;
    vkGetPhysicalDeviceMemoryProperties(gpu, &mp);
    VkQueueFamilyProperties props[32];
    count = 32;
    vkGetPhysicalDeviceQueueFamilyProperties(gpu, &count, props);
    uint32_t family = 0;
    while (family < count && !(props[family].queueFlags & VK_QUEUE_GRAPHICS_BIT)) ++family;
    CHECK(family < count, "queue_family");
    float priority = 1.f;
    VkDeviceQueueCreateInfo qci = {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = family, .queueCount = 1, .pQueuePriorities = &priority};
    const char *swapchain_ext = VK_KHR_SWAPCHAIN_EXTENSION_NAME;
    VkDeviceCreateInfo dci = {.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
        .enabledExtensionCount = 1, .ppEnabledExtensionNames = &swapchain_ext};
    VkDevice device;
    VK(vkCreateDevice(gpu, &dci, NULL, &device));
    VkQueue queue;
    vkGetDeviceQueue(device, family, 0, &queue);
    VkSurfaceKHR surface;
    VkWaylandSurfaceCreateInfoKHR wci = {.sType = VK_STRUCTURE_TYPE_WAYLAND_SURFACE_CREATE_INFO_KHR,
        .display = display, .surface = wl};
    VK(vkCreateWaylandSurfaceKHR(instance, &wci, NULL, &surface));
    VkSwapchainCreateInfoKHR sci = {.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
        .surface = surface, .minImageCount = 3, .imageFormat = VK_FORMAT_B8G8R8A8_UNORM,
        .imageColorSpace = VK_COLOR_SPACE_SRGB_NONLINEAR_KHR,
        .imageExtent = {(uint32_t)width, (uint32_t)height},
        .imageArrayLayers = 1,
        .imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
        .preTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR,
        .compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
        .presentMode = VK_PRESENT_MODE_FIFO_KHR, .clipped = VK_TRUE};
    VkSwapchainKHR chain;
    VK(vkCreateSwapchainKHR(device, &sci, NULL, &chain));
    VkImage images[8];
    count = 8;
    VK(vkGetSwapchainImagesKHR(device, chain, &count, images));
    CHECK(count >= 2, "swapchain_images");

    VkDeviceSize buf_sz = (VkDeviceSize)width * (VkDeviceSize)height * 4u;
    VkBufferCreateInfo bci = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = buf_sz, .usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE};
    VkBuffer staging;
    VK(vkCreateBuffer(device, &bci, NULL, &staging));
    VkMemoryRequirements bmr;
    vkGetBufferMemoryRequirements(device, staging, &bmr);
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = bmr.size,
        .memoryTypeIndex = find_mem_type(&mp, bmr.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)};
    VkDeviceMemory staging_mem;
    VK(vkAllocateMemory(device, &mai, NULL, &staging_mem));
    VK(vkBindBufferMemory(device, staging, staging_mem, 0));
    void *mapped = NULL;
    VK(vkMapMemory(device, staging_mem, 0, buf_sz, 0, &mapped));

    VkSemaphoreCreateInfo sem_ci = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    VkSemaphore acquired, ready;
    VK(vkCreateSemaphore(device, &sem_ci, NULL, &acquired));
    VK(vkCreateSemaphore(device, &sem_ci, NULL, &ready));
    VkCommandPoolCreateInfo pool_info = {.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, .queueFamilyIndex = family};
    VkCommandPool pool;
    VK(vkCreateCommandPool(device, &pool_info, NULL, &pool));
    VkCommandBufferAllocateInfo alloc = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1};
    VkCommandBuffer cmd;
    VK(vkAllocateCommandBuffers(device, &alloc, &cmd));

    printf("[gfx-scene] mode=single start width=%d height=%d target_frames=%d\n",
           width, height, target_frames);
    uint64_t prev_sig = 0u;
    int distinct = 0;
    int64_t t0 = now_ms();
    VkPipelineStageFlags stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
    for (int f = 1; f <= target_frames; ++f) {
        uint8_t *px = (uint8_t *)mapped;
        uint8_t r0 = (uint8_t)((f * 37) & 0xFF);
        uint8_t g0 = (uint8_t)((f * 73) & 0xFF);
        uint8_t b0 = (uint8_t)((f * 131) & 0xFF);
        uint8_t r1 = (uint8_t)(255u - r0);
        uint8_t g1 = (uint8_t)((g0 + 96u) & 0xFF);
        uint8_t b1 = (uint8_t)(255u - b0);
        int stripe = (f * 8) % width;
        for (int y = 0; y < height; ++y) {
            uint8_t *row = px + (size_t)y * (size_t)width * 4u;
            for (int x = 0; x < width; ++x) {
                int alt = ((x + stripe) / 32 + y / 32) & 1;
                row[x * 4 + 0] = alt ? b1 : b0;
                row[x * 4 + 1] = alt ? g1 : g0;
                row[x * 4 + 2] = alt ? r1 : r0;
                row[x * 4 + 3] = 0xFFu;
            }
        }
        uint64_t sig = ((uint64_t)r0 << 24) | ((uint64_t)g0 << 16) |
                       ((uint64_t)b0 << 8) | (uint64_t)(stripe & 0xFF);
        if (f == 1 || sig != prev_sig) distinct++;
        prev_sig = sig;

        uint32_t idx = 0u;
        VK(vkAcquireNextImageKHR(device, chain, 5000000000ull, acquired, VK_NULL_HANDLE, &idx));
        VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        VK(vkBeginCommandBuffer(cmd, &begin));
        VkImageMemoryBarrier bar = {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .image = images[idx],
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                             VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &bar);
        VkBufferImageCopy region = {
            .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .imageExtent = {(uint32_t)width, (uint32_t)height, 1u},
        };
        vkCmdCopyBufferToImage(cmd, staging, images[idx],
                               VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
        bar.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        bar.dstAccessMask = 0;
        bar.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        bar.newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                             VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, NULL, 0, NULL, 1, &bar);
        VK(vkEndCommandBuffer(cmd));
        VkSubmitInfo submit = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .waitSemaphoreCount = 1, .pWaitSemaphores = &acquired, .pWaitDstStageMask = &stage,
            .commandBufferCount = 1, .pCommandBuffers = &cmd,
            .signalSemaphoreCount = 1, .pSignalSemaphores = &ready};
        VK(vkQueueSubmit(queue, 1, &submit, VK_NULL_HANDLE));
        VkPresentInfoKHR present = {.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
            .waitSemaphoreCount = 1, .pWaitSemaphores = &ready,
            .swapchainCount = 1, .pSwapchains = &chain, .pImageIndices = &idx};
        VK(vkQueuePresentKHR(queue, &present));
        VK(vkQueueWaitIdle(queue));
        if (f == 1 || f == 2 || (f % 20) == 0 || f == target_frames) {
            printf("[gfx-scene] mode=single frame=%d distinct=%d\n", f, distinct);
        }
    }
    int64_t elapsed = now_ms() - t0;
    vkUnmapMemory(device, staging_mem);
    vkDestroyCommandPool(device, pool, NULL);
    vkDestroySemaphore(device, ready, NULL);
    vkDestroySemaphore(device, acquired, NULL);
    vkDestroyBuffer(device, staging, NULL);
    vkFreeMemory(device, staging_mem, NULL);
    vkDestroySwapchainKHR(device, chain, NULL);
    vkDestroySurfaceKHR(instance, surface, NULL);
    vkDestroyDevice(device, NULL);
    vkDestroyInstance(instance, NULL);
    if (wl_destroy && wl) wl_destroy((struct wl_proxy *)wl);
    if (wl_disconnect && display) wl_disconnect(display);
    printf("[gfx-scene] mode=single frames=%d distinct=%d width=%d height=%d pattern=moving_bars elapsed_ms=%lld exit=ok\n",
           target_frames, distinct, width, height, (long long)elapsed);
    printf("GFX_SINGLE_OK %d\n", target_frames);
    return 0;
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    signal(SIGPIPE, SIG_IGN);
    if (argc >= 2 && strcmp(argv[1], "--single") == 0) {
        int frames = 300, width = 256, height = 192;
        for (int i = 2; i < argc; ++i) {
            if (strcmp(argv[i], "--frames") == 0 && i + 1 < argc) {
                frames = atoi(argv[++i]);
            } else if (strncmp(argv[i], "--frames=", 9) == 0) {
                frames = atoi(argv[i] + 9);
            } else if (strcmp(argv[i], "--width") == 0 && i + 1 < argc) {
                width = atoi(argv[++i]);
            } else if (strcmp(argv[i], "--height") == 0 && i + 1 < argc) {
                height = atoi(argv[++i]);
            } else {
                fail("single_args", i);
            }
        }
        return run_single_window(frames, width, height);
    }
    CHECK(argc == 3, "args");
    int width = atoi(argv[1]), height = atoi(argv[2]);
    CHECK(width >= 128 && height >= 72 && width <= 8192 && height <= 8192, "dimensions");
    struct wl_surface *wl[2];
    struct wl_display *display = create_surfaces(wl);
    void *lib = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    CHECK(lib, "vk_library");
#define LOAD(fn) PFN_##fn fn = dlsym(lib, #fn); CHECK(fn, #fn)
    LOAD(vkCreateInstance);
    LOAD(vkEnumeratePhysicalDevices);
    LOAD(vkGetPhysicalDeviceQueueFamilyProperties);
    LOAD(vkCreateWaylandSurfaceKHR);
    LOAD(vkCreateDevice);
    LOAD(vkGetDeviceQueue);
    LOAD(vkCreateSwapchainKHR);
    LOAD(vkGetSwapchainImagesKHR);
    LOAD(vkCreateSemaphore);
    LOAD(vkCreateCommandPool);
    LOAD(vkAllocateCommandBuffers);
    LOAD(vkAcquireNextImageKHR);
    LOAD(vkBeginCommandBuffer);
    LOAD(vkCmdPipelineBarrier);
    LOAD(vkCmdClearColorImage);
    LOAD(vkEndCommandBuffer);
    LOAD(vkQueueSubmit);
    LOAD(vkQueuePresentKHR);
    LOAD(vkQueueWaitIdle);
    LOAD(vkDestroyCommandPool);
    LOAD(vkDestroySemaphore);
    LOAD(vkDestroySwapchainKHR);
    LOAD(vkDestroySurfaceKHR);
    LOAD(vkDestroyDevice);
    LOAD(vkDestroyInstance);
#undef LOAD
    const char *ext[] = {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME};
    VkInstanceCreateInfo ci = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .enabledExtensionCount = 2, .ppEnabledExtensionNames = ext};
    VkInstance instance;
    VK(vkCreateInstance(&ci, NULL, &instance));
    uint32_t count = 1;
    VkPhysicalDevice gpu;
    VkResult vr = vkEnumeratePhysicalDevices(instance, &count, &gpu);
    CHECK((vr == VK_SUCCESS || vr == VK_INCOMPLETE) && count == 1, "gpu");
    VkQueueFamilyProperties props[32];
    count = 32;
    vkGetPhysicalDeviceQueueFamilyProperties(gpu, &count, props);
    uint32_t family = 0;
    while (family < count && !(props[family].queueFlags & VK_QUEUE_GRAPHICS_BIT)) ++family;
    CHECK(family < count, "queue_family");
    float priority = 1.f;
    VkDeviceQueueCreateInfo qci = {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = family, .queueCount = 1, .pQueuePriorities = &priority};
    const char *swapchain = VK_KHR_SWAPCHAIN_EXTENSION_NAME;
    VkDeviceCreateInfo dci = {.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
        .enabledExtensionCount = 1, .ppEnabledExtensionNames = &swapchain};
    VkDevice device;
    VK(vkCreateDevice(gpu, &dci, NULL, &device));
    VkQueue queue;
    vkGetDeviceQueue(device, family, 0, &queue);
    VkSurfaceKHR surfaces[2];
    VkSwapchainKHR chains[2];
    VkImage images[2][8];
    VkSemaphore acquired[2], ready;
    VkSemaphoreCreateInfo sem = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    VK(vkCreateSemaphore(device, &sem, NULL, &ready));
    for (int i = 0; i < 2; ++i) {
        VkWaylandSurfaceCreateInfoKHR wci = {.sType = VK_STRUCTURE_TYPE_WAYLAND_SURFACE_CREATE_INFO_KHR,
            .display = display, .surface = wl[i]};
        VK(vkCreateWaylandSurfaceKHR(instance, &wci, NULL, &surfaces[i]));
        VkSwapchainCreateInfoKHR sci = {.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
            .surface = surfaces[i], .minImageCount = 3, .imageFormat = VK_FORMAT_B8G8R8A8_UNORM,
            .imageColorSpace = VK_COLOR_SPACE_SRGB_NONLINEAR_KHR, .imageExtent = {256, 192},
            .imageArrayLayers = 1, .imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
            .preTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR, .compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
            .presentMode = VK_PRESENT_MODE_FIFO_KHR, .clipped = VK_TRUE};
        VK(vkCreateSwapchainKHR(device, &sci, NULL, &chains[i]));
        count = 8;
        VK(vkGetSwapchainImagesKHR(device, chains[i], &count, images[i]));
        VK(vkCreateSemaphore(device, &sem, NULL, &acquired[i]));
    }
    VkCommandPoolCreateInfo pool_info = {.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, .queueFamilyIndex = family};
    VkCommandPool pool;
    VK(vkCreateCommandPool(device, &pool_info, NULL, &pool));
    VkCommandBufferAllocateInfo alloc = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1};
    VkCommandBuffer cmd;
    VK(vkAllocateCommandBuffers(device, &alloc, &cmd));
    VkClearColorValue colors[2] = {{{1, 0, 0, 1}}, {{0, 0, 1, 1}}};
    VkPipelineStageFlags stages[2] = {VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT};
    int peer = open_layers();
    unsigned frames = 0;
    for (int step = 1; step <= 4; ++step) {
        publish(peer, step, width, height);
        int64_t end = now_ms() + 1800;
        do {
            uint32_t indices[2];
            VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
            VK(vkBeginCommandBuffer(cmd, &begin));
            for (int i = 0; i < 2; ++i) {
                VK(vkAcquireNextImageKHR(device, chains[i], UINT64_MAX, acquired[i], VK_NULL_HANDLE, &indices[i]));
                VkImageMemoryBarrier bar = {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
                    .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                    .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
                    .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .image = images[i][indices[i]],
                    .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                     0, 0, NULL, 0, NULL, 1, &bar);
                vkCmdClearColorImage(cmd, bar.image, bar.newLayout, &colors[i], 1, &bar.subresourceRange);
                bar.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
                bar.dstAccessMask = 0;
                bar.oldLayout = bar.newLayout;
                bar.newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                                     0, 0, NULL, 0, NULL, 1, &bar);
            }
            VK(vkEndCommandBuffer(cmd));
            VkSubmitInfo submit = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
                .waitSemaphoreCount = 2, .pWaitSemaphores = acquired, .pWaitDstStageMask = stages,
                .commandBufferCount = 1, .pCommandBuffers = &cmd,
                .signalSemaphoreCount = 1, .pSignalSemaphores = &ready};
            VK(vkQueueSubmit(queue, 1, &submit, VK_NULL_HANDLE));
            VkPresentInfoKHR present = {.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
                .waitSemaphoreCount = 1, .pWaitSemaphores = &ready,
                .swapchainCount = 2, .pSwapchains = chains, .pImageIndices = indices};
            VK(vkQueuePresentKHR(queue, &present));
            VK(vkQueueWaitIdle(queue));
            ++frames;
            usleep(25000);
        } while (now_ms() < end);
    }
    publish(peer, 5, width, height);
    usleep(1000000);
    close(peer);
    vkDestroyCommandPool(device, pool, NULL);
    vkDestroySemaphore(device, ready, NULL);
    for (int i = 0; i < 2; ++i) {
        vkDestroySemaphore(device, acquired[i], NULL);
        vkDestroySwapchainKHR(device, chains[i], NULL);
        vkDestroySurfaceKHR(instance, surfaces[i], NULL);
    }
    vkDestroyDevice(device, NULL);
    vkDestroyInstance(instance, NULL);
    printf("GFX_WAYLAND_OK %u\n", frames);
    return 0;
}
