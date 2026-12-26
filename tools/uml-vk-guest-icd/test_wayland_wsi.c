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

static void reset_mock_destroy_counters(MockHostState *mock) {
    atomic_store(&mock->seen_destroy_device, 0u);
    atomic_store(&mock->seen_destroy_fence, 0u);
    atomic_store(&mock->seen_free_cmd_bufs, 0u);
    atomic_store(&mock->seen_destroy_cmd_pool, 0u);
    atomic_store(&mock->seen_destroy_buf, 0u);
    atomic_store(&mock->seen_destroy_img, 0u);
    mock->seen_destroy_order_len = 0u;
}

static void init_busy_swapchain(IcdSwapchain *sc, IcdDevice *dev, uint64_t seed) {
    memset(sc, 0, sizeof(*sc));
    sc->dev = dev;
    sc->image_count = 1u;
    sc->width = 16u;
    sc->height = 16u;
    sc->cmd_pool = (VkCommandPool)(seed + 1u);
    IcdCmdBuf *cb = (IcdCmdBuf *)calloc(1u, sizeof(IcdCmdBuf));
    assert(cb);
    cb->dev = dev;
    cb->remote_id = seed + 2u;
    cb->pool = sc->cmd_pool;
    rb_init(&cb->stream, 64u);
    pthread_mutex_lock(&dev->mem_lock);
    cb->next = dev->cmd_bufs;
    dev->cmd_bufs = cb;
    pthread_mutex_unlock(&dev->mem_lock);
    sc->readback_cb = (VkCommandBuffer)cb;
    sc->readback_fence = (VkFence)(seed + 3u);
    sc->readback_in_flight = true;
    sc->readback_img_idx = 0u;
    sc->images[0].image = (VkImage)(seed + 4u);
    sc->images[0].image_mem = (VkDeviceMemory)(seed + 5u);
    sc->images[0].staging_buf = (VkBuffer)(seed + 6u);
    sc->images[0].staging_mem = (VkDeviceMemory)(seed + 7u);
    sc->images[0].shm_size = 64u;
    sc->images[0].shm_pixels = (uint8_t *)calloc(1u, 64u);
    assert(sc->images[0].shm_pixels);
    sc->images[0].shm_is_mmap = false;
    sc->images[0].gpu_busy = true;
    pthread_mutex_init(&sc->lock, NULL);
}

static void flush_batch(IcdDevice *dev) {
    (void)dev_batch_flush_and_call(dev, 0u, 0u, NULL, NULL, NULL, NULL);
}

static void test_wsi_fence_busy_lifecycle_and_perf2(void) {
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
    IcdDevice dev = {
        .inst = &inst,
        .remote_id = 1u,
        .batch_rpc_enabled = true,
        .trace_wayland = true,
        .perf_trace = true,
        .wsi_destroy_wait_ns = 15000000ull, /* 15ms bounded test wait */
        .batch_lock = PTHREAD_MUTEX_INITIALIZER,
        .mem_lock = PTHREAD_MUTEX_INITIALIZER,
        .diag_lock = PTHREAD_MUTEX_INITIALIZER,
    };
    rb_init(&dev.batch_buf, 256u);

    /* 1. Delayed completion: busy fence MUST retain all resources until signaled. */
    reset_mock_destroy_counters(&mock);
    atomic_store(&mock.fence_wait_timeout, true);
    IcdSwapchain sc1;
    init_busy_swapchain(&sc1, &dev, 100u);
    wsi_destroy_swapchain_resources(&sc1);
    flush_batch(&dev);
    assert(dev.retired_wsi_count == 1u);
    assert(atomic_load(&mock.seen_destroy_fence) == 0u);
    assert(atomic_load(&mock.seen_free_cmd_bufs) == 0u);
    assert(atomic_load(&mock.seen_destroy_cmd_pool) == 0u);
    assert(atomic_load(&mock.seen_destroy_buf) == 0u);
    assert(atomic_load(&mock.seen_destroy_img) == 0u);
    pthread_mutex_destroy(&sc1.lock);

    /* Fence still busy on non-blocking poll -> still retained. */
    wsi_reap_retired_resources(&dev, false);
    assert(dev.retired_wsi_count == 1u);
    assert(atomic_load(&mock.seen_destroy_fence) == 0u);

    /* Fence now completes -> reap frees in strict Vulkan valid-usage order. */
    atomic_store(&mock.fence_wait_timeout, false);
    wsi_reap_retired_resources(&dev, false);
    flush_batch(&dev);
    assert(dev.retired_wsi_count == 0u);
    assert(atomic_load(&mock.seen_destroy_fence) == 1u);
    assert(atomic_load(&mock.seen_free_cmd_bufs) == 1u);
    assert(atomic_load(&mock.seen_destroy_cmd_pool) == 1u);
    assert(atomic_load(&mock.seen_destroy_buf) == 1u);
    assert(atomic_load(&mock.seen_destroy_img) == 1u);
    assert(mock.seen_destroy_order_len >= 5u);
    assert(mock.seen_destroy_order[0] == OP_DESTROY_FENCE);
    assert(mock.seen_destroy_order[1] == OP_FREE_COMMAND_BUFFERS);
    assert(mock.seen_destroy_order[2] == OP_DESTROY_COMMAND_POOL);
    assert(mock.seen_destroy_order[3] == OP_DESTROY_BUFFER);
    assert(mock.seen_destroy_order[4] == OP_DESTROY_IMAGE);

    /* 2. Repeated resize x3 with delayed completion -> queue all 3, then reap all 3. */
    reset_mock_destroy_counters(&mock);
    atomic_store(&mock.fence_wait_timeout, true);
    for (uint64_t r = 0u; r < 3u; ++r) {
        IcdSwapchain sc;
        init_busy_swapchain(&sc, &dev, 200u + r * 20u);
        wsi_destroy_swapchain_resources(&sc);
        pthread_mutex_destroy(&sc.lock);
    }
    flush_batch(&dev);
    assert(dev.retired_wsi_count == 3u);
    assert(atomic_load(&mock.seen_destroy_fence) == 0u);
    atomic_store(&mock.fence_wait_timeout, false);
    wsi_reap_retired_resources(&dev, false);
    flush_batch(&dev);
    assert(dev.retired_wsi_count == 0u);
    assert(atomic_load(&mock.seen_destroy_fence) == 3u);
    assert(atomic_load(&mock.seen_destroy_img) == 3u);

    /* 3. Exit while retired fence is still busy: bounded wait, no illegal destroy RPCs. */
    reset_mock_destroy_counters(&mock);
    atomic_store(&mock.fence_wait_timeout, true);
    IcdSwapchain sc_exit;
    init_busy_swapchain(&sc_exit, &dev, 400u);
    wsi_destroy_swapchain_resources(&sc_exit);
    pthread_mutex_destroy(&sc_exit.lock);
    assert(dev.retired_wsi_count == 1u);
    wsi_teardown_device_retired_wsi(&dev);
    flush_batch(&dev);
    assert(dev.retired_wsi_count == 0u);
    assert(atomic_load(&mock.seen_destroy_fence) == 0u);
    assert(atomic_load(&mock.seen_free_cmd_bufs) == 0u);
    assert(atomic_load(&mock.seen_destroy_img) == 0u);
    assert(!inst.lost);

    /* 4. Windowed perf2 counters: delta only across swapchain 2, direct_sampled=0. */
    atomic_store(&dev.perf_rpc_count, 500ull);
    atomic_store(&dev.perf_mem_write_bytes, 100000ull);
    atomic_store(&dev.perf_mem_read_bytes, 50000ull);
    IcdSwapchain sc_perf = { .dev = &dev, .comp_present = false };
    wsi_perf_reset_window(&sc_perf);
    atomic_fetch_add(&dev.perf_rpc_count, 6ull);
    atomic_fetch_add(&dev.perf_mem_read_bytes, 4096ull);
    wsi_record_frame_perf(&sc_perf, NULL, wait_now_ns() - 1000000ull, false);
    wsi_record_frame_perf(&sc_perf, NULL, wait_now_ns() - 2000000ull, false);
    int saved_stderr = dup(STDERR_FILENO);
    int cap_pipe[2];
    assert(pipe(cap_pipe) == 0);
    fflush(stderr);
    assert(dup2(cap_pipe[1], STDERR_FILENO) >= 0);
    close(cap_pipe[1]);
    wsi_emit_perf(&sc_perf);
    fflush(stderr);
    assert(dup2(saved_stderr, STDERR_FILENO) >= 0);
    close(saved_stderr);
    char perf_buf[1024];
    ssize_t pn = read(cap_pipe[0], perf_buf, sizeof(perf_buf) - 1u);
    close(cap_pipe[0]);
    assert(pn > 0);
    perf_buf[pn] = '\0';
    assert(strstr(perf_buf, "[uml-vk] perf2 win_frames=2 win_rpcs=6 win_bytes=4096 cum_rpcs=506 cum_bytes=154096 direct_sampled=0 ") != NULL);
    assert(strstr(perf_buf, "qp_n=2 ") != NULL);
    assert(strstr(perf_buf, "disp_n=0 ") != NULL);
    assert(strstr(perf_buf, "[uml-vk] wsi_stats submitted=2 wl_released=0 readback=2 slow_presents=0 ") != NULL);

    /* 5. Device-lost during wait: mark lost, skip illegal destroy RPCs, free local memory. */
    reset_mock_destroy_counters(&mock);
    atomic_store(&mock.fence_wait_timeout, false);
    atomic_store(&mock.fence_wait_device_lost, true);
    IcdSwapchain sc_lost;
    init_busy_swapchain(&sc_lost, &dev, 600u);
    wsi_destroy_swapchain_resources(&sc_lost);
    pthread_mutex_destroy(&sc_lost.lock);
    assert(inst.lost);
    assert(dev.retired_wsi_count == 0u);
    assert(atomic_load(&mock.seen_destroy_fence) == 0u);
    assert(atomic_load(&mock.seen_free_cmd_bufs) == 0u);

    /* Cleanup any remaining local cmd_buf nodes created by skipped-destroy tests 3 & 5. */
    while (dev.cmd_bufs) {
        IcdCmdBuf *cb = dev.cmd_bufs;
        dev.cmd_bufs = cb->next;
        rb_free(&cb->stream);
        free(cb);
    }
    rb_free(&dev.batch_buf);
    pthread_mutex_destroy(&dev.batch_lock);
    pthread_mutex_destroy(&dev.mem_lock);
    pthread_mutex_destroy(&dev.diag_lock);
    close(inst.fd);
    pthread_mutex_destroy(&inst.lock);
    mock_host_stop(&mock);
    puts("PASS test_wsi_fence_busy_lifecycle_and_perf2");
}

static void test_full_chain_unresponsive_host_resize_exit_and_device_lost(void) {
    MockHostState mock;
    mock_host_start(&mock, false, NULL);
    mock.enable_batch_rpc = true;
    char port[16];
    snprintf(port, sizeof(port), "%d", mock.port);
    clear_vk_env();
    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", port, 1);
    setenv("ORCHESTELLA_VK_TOKEN", TEST_TOKEN, 1);

    /* A missing FIRST fence reply blocks before device teardown starts. Exercise
     * both a lone tail operation and a real queued mutation + wait batch. */
    for (unsigned batched = 0; batched < 2; ++batched) {
        IcdInstance inst = {.fd = -1, .lock = PTHREAD_MUTEX_INITIALIZER};
        assert(icd_connect(&inst));
        inst.rpc_timeout_ms = 120u;
        IcdDevice *dev = calloc(1, sizeof(*dev));
        assert(dev);
        dev->inst = &inst;
        dev->remote_id = 10u;
        dev->batch_rpc_enabled = true;
        pthread_mutex_init(&dev->batch_lock, NULL);
        pthread_mutex_init(&dev->mem_lock, NULL);
        pthread_mutex_init(&dev->diag_lock, NULL);
        rb_init(&dev->batch_buf, 256u);
        reset_mock_destroy_counters(&mock);
        IcdSwapchain sc;
        init_busy_swapchain(&sc, dev, 650u);
        if (batched) {
            VkFence other = (VkFence)9u;
            assert(icd_ResetFences((VkDevice)dev, 1u, &other) == VK_SUCCESS);
            assert(dev->batch_count == 1u);
        }
        atomic_store(&mock.hang_all_rpcs, true);
        uint64_t t0 = wait_now_ns();
        assert(wsi_wait_readback_fence_bounded(&sc, 8000000ull) == VK_ERROR_DEVICE_LOST);
        assert(inst.lost && inst.fd == -1 && !dev->in_teardown);
        assert(!pthread_mutex_trylock(&dev->batch_lock));
        pthread_mutex_unlock(&dev->batch_lock);
        wsi_destroy_swapchain_resources(&sc);
        pthread_mutex_destroy(&sc.lock);
        icd_DestroyDevice((VkDevice)dev, NULL);
        uint64_t elapsed_ms = (wait_now_ns() - t0) / 1000000ull;
        assert(elapsed_ms >= 80u && elapsed_ms < 800u);
        assert(!atomic_load(&mock.seen_destroy_device) && !atomic_load(&mock.seen_destroy_fence));
        assert(!atomic_load(&mock.seen_destroy_img) && !atomic_load(&mock.seen_free_cmd_bufs));
        atomic_store(&mock.hang_all_rpcs, false);
        pthread_mutex_destroy(&inst.lock);
        printf("PASS first_fence_no_reply batch=%u elapsed_ms=%llu\n", batched, (unsigned long long)elapsed_ms);
    }

    /* Case A: Unresponsive host during icd_DestroyDevice (with retired busy swapchain).
     * Must return within bounded teardown timeout, mark inst.lost=true, never send
     * illegal destroy RPCs, and free all local guest memory with zero leaks. */
    {
        IcdInstance inst = {.fd = -1, .lock = PTHREAD_MUTEX_INITIALIZER};
        assert(icd_connect(&inst));
        inst.rpc_timeout_ms = 120u;
        inst.teardown_rpc_timeout_ms = 100u;

        IcdDevice *dev = (IcdDevice *)calloc(1u, sizeof(IcdDevice));
        assert(dev);
        dev->inst = &inst;
        dev->remote_id = 11u;
        dev->batch_rpc_enabled = true;
        dev->trace_wayland = true;
        dev->wsi_destroy_wait_ns = 15000000ull;
        dev->wsi_teardown_budget_ns = 30000000ull;
        pthread_mutex_init(&dev->batch_lock, NULL);
        pthread_mutex_init(&dev->mem_lock, NULL);
        pthread_mutex_init(&dev->diag_lock, NULL);
        rb_init(&dev->batch_buf, 256u);

        reset_mock_destroy_counters(&mock);
        atomic_store(&mock.fence_wait_timeout, true);
        IcdSwapchain sc;
        init_busy_swapchain(&sc, dev, 700u);
        wsi_destroy_swapchain_resources(&sc);
        pthread_mutex_destroy(&sc.lock);
        assert(dev->retired_wsi_count == 1u);

        /* Host stops responding completely before icd_DestroyDevice runs. */
        atomic_store(&mock.hang_all_rpcs, true);
        uint64_t t0 = wait_now_ns();
        icd_DestroyDevice((VkDevice)dev, NULL);
        uint64_t elapsed_ms = (wait_now_ns() - t0) / 1000000ull;
        assert(elapsed_ms < 800u);
        assert(inst.lost);
        assert(atomic_load(&mock.seen_destroy_fence) == 0u);
        assert(atomic_load(&mock.seen_free_cmd_bufs) == 0u);
        assert(atomic_load(&mock.seen_destroy_img) == 0u);
        atomic_store(&mock.hang_all_rpcs, false);
        if (inst.fd >= 0) close(inst.fd);
        pthread_mutex_destroy(&inst.lock);
    }

    /* Case B: Exit during resize (3 busy swapchains + hung OP_DESTROY_DEVICE).
     * Must discard queued batch, bound OP_DESTROY_DEVICE, mark inst.lost=true,
     * and issue zero premature destroy RPCs. */
    {
        IcdInstance inst = {.fd = -1, .lock = PTHREAD_MUTEX_INITIALIZER};
        assert(icd_connect(&inst));
        inst.rpc_timeout_ms = 200u;
        inst.teardown_rpc_timeout_ms = 100u;

        IcdDevice *dev = (IcdDevice *)calloc(1u, sizeof(IcdDevice));
        assert(dev);
        dev->inst = &inst;
        dev->remote_id = 12u;
        dev->batch_rpc_enabled = true;
        dev->trace_wayland = true;
        dev->wsi_destroy_wait_ns = 10000000ull;
        dev->wsi_teardown_budget_ns = 25000000ull;
        pthread_mutex_init(&dev->batch_lock, NULL);
        pthread_mutex_init(&dev->mem_lock, NULL);
        pthread_mutex_init(&dev->diag_lock, NULL);
        rb_init(&dev->batch_buf, 256u);

        reset_mock_destroy_counters(&mock);
        atomic_store(&mock.fence_wait_timeout, true);
        atomic_store(&mock.hang_destroy_device, true);
        for (uint64_t r = 0u; r < 3u; ++r) {
            IcdSwapchain sc;
            init_busy_swapchain(&sc, dev, 800u + r * 20u);
            wsi_destroy_swapchain_resources(&sc);
            pthread_mutex_destroy(&sc.lock);
        }
        assert(dev->retired_wsi_count == 3u);

        uint64_t t0 = wait_now_ns();
        icd_DestroyDevice((VkDevice)dev, NULL);
        uint64_t elapsed_ms = (wait_now_ns() - t0) / 1000000ull;
        assert(elapsed_ms < 800u);
        assert(inst.lost);
        assert(atomic_load(&mock.seen_destroy_device) == 1u);
        assert(atomic_load(&mock.seen_destroy_fence) == 0u);
        assert(atomic_load(&mock.seen_free_cmd_bufs) == 0u);
        assert(atomic_load(&mock.seen_destroy_img) == 0u);
        atomic_store(&mock.hang_destroy_device, false);
        if (inst.fd >= 0) close(inst.fd);
        pthread_mutex_destroy(&inst.lock);
    }

    /* Case C: Device lost full-chain teardown via icd_DestroyDevice -> zero illegal destroy RPCs. */
    {
        IcdInstance inst = {.fd = -1, .lock = PTHREAD_MUTEX_INITIALIZER};
        assert(icd_connect(&inst));
        inst.rpc_timeout_ms = 200u;
        inst.teardown_rpc_timeout_ms = 100u;

        IcdDevice *dev = (IcdDevice *)calloc(1u, sizeof(IcdDevice));
        assert(dev);
        dev->inst = &inst;
        dev->remote_id = 13u;
        dev->batch_rpc_enabled = true;
        dev->wsi_destroy_wait_ns = 10000000ull;
        dev->wsi_teardown_budget_ns = 25000000ull;
        pthread_mutex_init(&dev->batch_lock, NULL);
        pthread_mutex_init(&dev->mem_lock, NULL);
        pthread_mutex_init(&dev->diag_lock, NULL);
        rb_init(&dev->batch_buf, 256u);

        reset_mock_destroy_counters(&mock);
        atomic_store(&mock.fence_wait_timeout, false);
        atomic_store(&mock.fence_wait_device_lost, true);
        IcdSwapchain sc;
        init_busy_swapchain(&sc, dev, 900u);
        wsi_destroy_swapchain_resources(&sc);
        pthread_mutex_destroy(&sc.lock);
        assert(inst.lost);
        icd_DestroyDevice((VkDevice)dev, NULL);
        assert(atomic_load(&mock.seen_destroy_fence) == 0u);
        assert(atomic_load(&mock.seen_free_cmd_bufs) == 0u);
        assert(atomic_load(&mock.seen_destroy_device) == 0u);
        atomic_store(&mock.fence_wait_device_lost, false);
        if (inst.fd >= 0) close(inst.fd);
        pthread_mutex_destroy(&inst.lock);
    }

    mock_host_stop(&mock);
    puts("PASS test_full_chain_unresponsive_host_resize_exit_and_device_lost");
}

int main(void) {
    alarm(10);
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
    chain.images[1].trace_seq = 42u;
    chain.images[1].trace_commit_ns = wait_now_ns();
    release_buffer(pair[1], &chain.images[1]);
    info.timeout = 0;
    mock.reject_signal_submit = true;
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    assert(idx == UINT32_MAX && chain.next_acquire_idx == 0 && mock.seen_empty_signal_submit == 0);
    mock.reject_signal_submit = false;
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_SUCCESS);
    assert(idx == 1 && mock.seen_empty_signal_submit == 1 && chain.images[0].wl_busy);
    assert(chain.images[1].trace_seq == 0u);
    assert(app.wl_busy && wl_display_dispatch_pending(display) > 0 && !app.wl_busy);
    g_wl.proxy_destroy(other);
    info.semaphore = (VkSemaphore)2;
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_NOT_READY);
    release_buffer(pair[1], &chain.images[0]);
    info.timeout = UINT64_MAX;
    assert(icd_AcquireNextImage2KHR((VkDevice)&dev, &info, &idx) == VK_SUCCESS);
    assert(idx == 0 && mock.seen_empty_signal_submit == 2);
    assert(chain.images[0].wl_release_count == 1u && chain.images[1].wl_release_count == 1u);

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
    test_wsi_fence_busy_lifecycle_and_perf2();
    test_full_chain_unresponsive_host_resize_exit_and_device_lost();
    puts("PASS test_wayland_wsi");
    return 0;
}
