/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Native Linux test. Real libwayland, xdg-shell, guest ICD and RPC transport.
 * Reuse the protocol-v2 loopback host, which counts RPCs but has no GPU. */
#define main icd_unit_main
#include "test_guest_icd_unit.c"
#undef main
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"

static struct wl_compositor *compositor;
static struct xdg_wm_base *shell;
static bool configured;
/* A zero-size initial configure delegates the size to the client. */
static int width = 1280, height = 720;

static void global(void *data, struct wl_registry *registry, uint32_t name,
                   const char *interface, uint32_t version) {
    if (!strcmp(interface, "wl_compositor"))
        compositor = wl_registry_bind(registry, name, &wl_compositor_interface, 1);
    if (!strcmp(interface, "xdg_wm_base"))
        shell = wl_registry_bind(registry, name, &xdg_wm_base_interface, 1);
}

static void removed(void *data, struct wl_registry *registry, uint32_t id) {}
static void ping(void *data, struct xdg_wm_base *wm, uint32_t serial) {
    xdg_wm_base_pong(wm, serial);
}
static void resize(void *data, struct xdg_toplevel *top, int w, int h, struct wl_array *states) {
    if (w && h) { width = w; height = h; }
}
static void closed(void *data, struct xdg_toplevel *top) { exit(1); }
static void configure(void *data, struct xdg_surface *xdg, uint32_t serial) {
    xdg_surface_ack_configure(xdg, serial);
    configured = true;
}

int main(void) {
    static const struct wl_registry_listener registry_listener = {global, removed};
    static const struct xdg_wm_base_listener shell_listener = {ping};
    static const struct xdg_surface_listener surface_listener = {configure};
    static const struct xdg_toplevel_listener top_listener = {.configure = resize, .close = closed};
    struct wl_display *display = wl_display_connect(NULL);
    assert(display);
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &registry_listener, NULL);
    assert(wl_display_roundtrip(display) >= 0 && compositor && shell);
    xdg_wm_base_add_listener(shell, &shell_listener, NULL);
    struct wl_surface *surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *xdg = xdg_wm_base_get_xdg_surface(shell, surface);
    xdg_surface_add_listener(xdg, &surface_listener, NULL);
    struct xdg_toplevel *top = xdg_surface_get_toplevel(xdg);
    xdg_toplevel_add_listener(top, &top_listener, NULL);
    wl_surface_commit(surface);
    while (!configured) assert(wl_display_dispatch(display) >= 0);
    assert(width > 0 && height > 0);

    MockHostState mock;
    mock_host_start(&mock, false, NULL);
    mock.enable_batch_rpc = mock.enable_host_composite = mock.auto_retire_on_present = true;
    char port[16];
    snprintf(port, sizeof(port), "%d", mock.port);
    clear_vk_env();
    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", port, 1);
    setenv("ORCHESTELLA_VK_TOKEN", TEST_TOKEN, 1);
    VkInstance inst = VK_NULL_HANDLE;
#define FN(name) ((PFN_##name)vk_icdGetInstanceProcAddr(inst, #name))
    VkInstanceCreateInfo ici = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    assert(FN(vkCreateInstance)(&ici, NULL, &inst) == VK_SUCCESS);
    VkPhysicalDevice pd;
    uint32_t count = 1;
    assert(FN(vkEnumeratePhysicalDevices)(inst, &count, &pd) == VK_SUCCESS);
    float priority = 1.f;
    VkDeviceQueueCreateInfo qi = {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueCount = 1, .pQueuePriorities = &priority};
    VkDeviceCreateInfo di = {.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qi};
    VkDevice dev;
    assert(FN(vkCreateDevice)(pd, &di, NULL, &dev) == VK_SUCCESS);
    VkQueue queue;
    FN(vkGetDeviceQueue)(dev, 0, 0, &queue);
    VkIcdSurfaceWayland loader_surface = {{VK_ICD_WSI_PLATFORM_WAYLAND}, display, surface};
    VkSwapchainCreateInfoKHR sci = {.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
        .surface = (VkSurfaceKHR)(uintptr_t)&loader_surface, .minImageCount = 3,
        .imageFormat = VK_FORMAT_B8G8R8A8_UNORM, .imageExtent = {width, height},
        .imageArrayLayers = 1, .imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
        .compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR};
    VkSwapchainKHR chain;
    assert(FN(vkCreateSwapchainKHR)(dev, &sci, NULL, &chain) == VK_SUCCESS);
    VkSemaphoreCreateInfo sem_info = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    VkSemaphore acquired;
    assert(FN(vkCreateSemaphore)(dev, &sem_info, NULL, &acquired) == VK_SUCCESS);
    unsigned initial_reads = 0, first_direct = 0;
    unsigned resize_at = 0;
    unsigned last_destroy = 0;
    bool reported = false;
    for (int i = 0; i < 1500; ++i) {
        assert(wl_display_dispatch_pending(display) >= 0);
        if (sci.imageExtent.width != (unsigned)width || sci.imageExtent.height != (unsigned)height) {
            assert(FN(vkDeviceWaitIdle)(dev) == VK_SUCCESS);
            sci.oldSwapchain = chain;
            sci.imageExtent = (VkExtent2D){width, height};
            xdg_surface_set_window_geometry(xdg, 0, 0, width, height);
            assert(FN(vkCreateSwapchainKHR)(dev, &sci, NULL, &chain) == VK_SUCCESS);
            FN(vkDestroySwapchainKHR)(dev, sci.oldSwapchain, NULL);
            resize_at = mock.seen_queue_present_composite;
        }
        uint32_t index;
        assert(FN(vkAcquireNextImageKHR)(dev, chain, UINT64_MAX, acquired,
                                       VK_NULL_HANDLE, &index) == VK_SUCCESS);
        VkPresentInfoKHR pi = {.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
            .waitSemaphoreCount = 1, .pWaitSemaphores = &acquired,
            .swapchainCount = 1, .pSwapchains = &chain, .pImageIndices = &index};
        assert(FN(vkQueuePresentKHR)(queue, &pi) == VK_SUCCESS);
        if (mock.seen_queue_present_composite && !initial_reads) {
            initial_reads = mock.seen_inline_read;
            assert(initial_reads > 0);
        }
        if (mock.seen_compositor_surface_destroy && !first_direct)
            first_direct = mock.seen_queue_present_composite;
        if (!reported && first_direct && mock.seen_queue_present_composite >= first_direct + 4) {
            assert(mock.seen_inline_read >= initial_reads + 4);
            int fd = open("rpc-recovered", O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
            assert(fd >= 0);
            close(fd);
            reported = true;
        }
        if (resize_at && mock.seen_queue_present_composite >= resize_at + 4) {
            int fd = open("rpc-resized", O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
            assert(fd >= 0);
            close(fd);
            resize_at = 0;
        }
        if (last_destroy != mock.seen_compositor_surface_destroy) {
            last_destroy = mock.seen_compositor_surface_destroy;
            if (access("watch-retire", F_OK) == 0) {
                int fd = open("rpc-retired", O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
                assert(fd >= 0);
                close(fd);
            }
        }
        usleep(15000);
    }
    return 1; /* the launcher should have stopped us after the recovery ack */
}
