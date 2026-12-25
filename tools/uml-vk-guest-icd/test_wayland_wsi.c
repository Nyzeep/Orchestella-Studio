/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Linux, real libwayland-client over a private socket pair. No desktop or GPU.
 * Link this file with src/uml_vk_config.c -l:libwayland-client.so.0 -ldl -pthread
 * and the same Vulkan/host include paths as test_guest_icd_unit.c. */
#include "src/uml_vk_guest_icd.c"
#define main icd_unit_main
#include "test_guest_icd_unit.c"
#undef main

extern struct wl_display *wl_display_connect_to_fd(int);
extern void wl_display_disconnect(struct wl_display *);
extern int wl_display_dispatch_pending(struct wl_display *);
extern struct wl_proxy *wl_proxy_create(struct wl_proxy *, const struct wl_interface *);
extern uint32_t wl_proxy_get_id(struct wl_proxy *);

static void release_buffer(int fd, const IcdSwapchainImage *image) {
    /* wl_buffer.release has opcode zero and no arguments. */
    uint32_t event[] = {wl_proxy_get_id((struct wl_proxy *)image->wl_buffer), 8u << 16};
    assert(write(fd, event, sizeof(event)) == (ssize_t)sizeof(event));
}

int main(void) {
    alarm(5);
    assert(wl_api_ensure_loaded());
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0);
    struct wl_display *display = wl_display_connect_to_fd(pair[0]);
    assert(display);
    MockHostState mock;
    mock_host_start(&mock, false, NULL);
    mock.enable_batch_rpc = true;
    char port[16];
    snprintf(port, sizeof(port), "%d", mock.port);
    clear_vk_env();
    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", port, 1);
    setenv("ORCHESTELLA_VK_TOKEN", TEST_TOKEN, 1);
    IcdInstance inst = {.fd = -1, .lock = PTHREAD_MUTEX_INITIALIZER};
    assert(icd_connect(&inst));
    IcdDevice dev = {.inst = &inst, .batch_rpc_enabled = true,
                     .batch_lock = PTHREAD_MUTEX_INITIALIZER, .mem_lock = PTHREAD_MUTEX_INITIALIZER,
                     .diag_lock = PTHREAD_MUTEX_INITIALIZER};
    IcdQueue queue = {.dev = &dev, .remote_id = 1};
    dev.queues = &queue;
    rb_init(&dev.batch_buf, 256);
    IcdSwapchain chain = {.dev = &dev, .wl_active = true, .image_count = 2,
                          .lock = PTHREAD_MUTEX_INITIALIZER};
    chain.wl.display = display;
    chain.wl.wl_queue = g_wl.display_create_queue(display);
    assert(chain.wl.wl_queue);
    for (uint32_t i = 0; i < chain.image_count; ++i) {
        struct wl_proxy *buf = wl_proxy_create((struct wl_proxy *)display, g_wl.buffer_interface);
        assert(buf);
        g_wl.proxy_set_queue(buf, chain.wl.wl_queue);
        assert(g_wl.proxy_add_listener(buf, (void (**)(void))&g_wsi_buffer_listener, &chain.images[i]) == 0);
        chain.images[i].wl_buffer = (struct wl_buffer *)buf;
        chain.images[i].wl_busy = true;
    }
    VkAcquireNextImageInfoKHR info = {.sType = VK_STRUCTURE_TYPE_ACQUIRE_NEXT_IMAGE_INFO_KHR,
        .swapchain = (VkSwapchainKHR)(uintptr_t)&chain, .semaphore = (VkSemaphore)1, .deviceMask = 1};
    uint32_t idx = UINT32_MAX;
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_NOT_READY);
    info.timeout = 2000000;
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_TIMEOUT);
    assert(idx == UINT32_MAX && chain.next_acquire_idx == 0 && dev.batch_count == 0);
    assert(mock.seen_empty_signal_submit == 0);

    /* A release on the application queue must stay pending, even when a
     * release on the WSI queue travels in the same socket read. */
    struct wl_proxy *other = wl_proxy_create((struct wl_proxy *)display, g_wl.buffer_interface);
    assert(other);
    IcdSwapchainImage app = {.wl_buffer = (struct wl_buffer *)other, .wl_busy = true};
    assert(g_wl.proxy_add_listener(other, (void (**)(void))&g_wsi_buffer_listener, &app) == 0);
    release_buffer(pair[1], &app);
    release_buffer(pair[1], &chain.images[1]);
    info.timeout = 0;
    mock.reject_signal_submit = true;
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    assert(idx == UINT32_MAX && chain.next_acquire_idx == 0 && mock.seen_empty_signal_submit == 0);
    mock.reject_signal_submit = false;
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_SUCCESS);
    assert(idx == 1 && mock.seen_empty_signal_submit == 1 && chain.images[0].wl_busy);
    assert(app.wl_busy && wl_display_dispatch_pending(display) > 0 && !app.wl_busy);
    g_wl.proxy_destroy(other);
    info.semaphore = (VkSemaphore)2;
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_NOT_READY);
    release_buffer(pair[1], &chain.images[0]);
    info.timeout = UINT64_MAX;
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_SUCCESS);
    assert(idx == 0 && mock.seen_empty_signal_submit == 2);

    /* Simulate the next two commits, then lose the compositor during acquire. */
    for (uint32_t i = 0; i < chain.image_count; ++i) {
        chain.images[i].acquired = false;
        chain.images[i].wl_busy = true;
    }
    VkResult result = VK_SUCCESS;
    VkPresentInfoKHR pi = {.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, .swapchainCount = 1,
        .pSwapchains = &info.swapchain, .pImageIndices = &idx, .pResults = &result};
    assert(icd_QueuePresentKHR((VkQueue)&queue, &pi) == VK_ERROR_OUT_OF_DATE_KHR);
    assert(result == VK_ERROR_OUT_OF_DATE_KHR && mock.seen_empty_signal_submit == 2);
    close(pair[1]);
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_ERROR_SURFACE_LOST_KHR);
    assert(mock.seen_empty_signal_submit == 2 && dev.batch_count == 0);
    wsi_destroy_swapchain_resources(&chain);
    wl_display_disconnect(display);
    rb_free(&dev.batch_buf);
    pthread_mutex_destroy(&chain.lock);
    pthread_mutex_destroy(&dev.batch_lock);
    pthread_mutex_destroy(&dev.mem_lock);
    pthread_mutex_destroy(&dev.diag_lock);
    close(inst.fd);
    pthread_mutex_destroy(&inst.lock);
    mock_host_stop(&mock);
    puts("PASS test_wayland_wsi");
    return 0;
}
