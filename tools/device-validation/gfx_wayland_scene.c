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

static struct wl_display *create_surfaces(struct wl_surface *surfaces[2]) {
    void *lib = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    CHECK(lib, "wl_library");
    struct wl_display *(*connect_display)(const char *) = dlsym(lib, "wl_display_connect");
    int (*roundtrip)(struct wl_display *) = dlsym(lib, "wl_display_roundtrip");
    int (*listen_proxy)(struct wl_proxy *, void (**)(void), void *) = dlsym(lib, "wl_proxy_add_listener");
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
    for (int i = 0; i < 2; ++i) {
        surfaces[i] = (struct wl_surface *)construct(compositor, 0, surface_if, NULL);
        CHECK(surfaces[i], "wl_surface");
    }
    CHECK(roundtrip(display) >= 0, "wl_roundtrip");
    return display;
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

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    signal(SIGPIPE, SIG_IGN);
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
