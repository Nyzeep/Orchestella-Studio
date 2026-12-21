/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Multi-surface triple-buffered AHB host compositor for libuml_vk_host.so.
 * Included directly by uml_vk_host.c.
 *
 * Zero -landroid / -lvulkan DT_NEEDED dependencies:
 *   libandroid.so is loaded strictly via dlopen("libandroid.so") + dlsym().
 */

#include <time.h>

#ifdef __ANDROID__
#include <android/hardware_buffer.h>
#include <sys/un.h>
#endif

typedef struct {
    uint32_t width;
    uint32_t height;
    VkFormat format;
    bool     bgra;
    bool     bound;
} CompImageMeta;

typedef enum {
    COMP_SLOT_FREE = 0,
    COMP_SLOT_RENDERING = 1,
    COMP_SLOT_PRESENTED_IN_FLIGHT = 2,
    COMP_SLOT_RETIRED = 3,
} CompSlotState;

typedef struct {
    void           *ahb;
    VkImage         vk_image;
    VkDeviceMemory  vk_mem;
    VkCommandPool   pool;
    VkCommandBuffer cmd;
    VkFence         blit_fence;
    uint32_t        pool_family;
    int             release_sync_fd;
    uint32_t        width;
    uint32_t        height;
    uint32_t        stride;
    uint32_t        format;
    uint64_t        generation;
    uint64_t        charged_bytes;
    atomic_int      state;
    bool            ahb_sent;
    bool            foreign_owned;
    bool            fence_pending;
} CompSlot;

typedef struct {
    bool     active;
    uint64_t surface_id;
    HostDevice *owner; /* Distinct even when per-connection handle numbers match. */
    uint64_t generation;
    uint32_t width;
    uint32_t height;
    uint32_t format;
    int32_t  z_order;
    int32_t  crop[4];
    int32_t  dst[4];
    uint32_t transform;
    uint32_t alpha_milli;
    uint32_t flags;
    uint32_t next_slot;
    uint32_t retired_mask_pending;
    uint32_t in_flight_presents;
    CompSlot slots[VKREM_COMP_SLOTS_PER_SURFACE];
} CompSurface;

typedef struct {
    pthread_mutex_t lock;
    pthread_cond_t  slot_drain_cond;
    int             sock_fd;
    uint64_t        sock_gen;
    uint32_t        sock_pollers;
    int             pending_close_fd;
    uint64_t        next_surface_gen;
    bool            connected;
    char            sock_path[128];
    void           *libandroid;
    int           (*pfn_ahb_alloc)(const void *desc, void **out_buf);
    void          (*pfn_ahb_release)(void *buf);
    void          (*pfn_ahb_describe)(const void *buf, void *out_desc);
    int           (*pfn_ahb_send)(const void *buf, int socket_fd);
    CompSurface     surfaces[VKREM_COMP_MAX_SURFACES];
} HostCompositeTable;

static HostCompositeTable g_comp_table = {
    .lock = PTHREAD_MUTEX_INITIALIZER,
    .slot_drain_cond = PTHREAD_COND_INITIALIZER,
    .sock_fd = -1,
    .pending_close_fd = -1,
    .next_surface_gen = 1u,
};

static CompImageMeta *comp_create_image_meta(const VkImageCreateInfo *i) {
    if (!i) return NULL;
    bool bgra = (i->format == VK_FORMAT_B8G8R8A8_UNORM || i->format == VK_FORMAT_B8G8R8A8_SRGB);
    if (!bgra && i->format != VK_FORMAT_R8G8B8A8_UNORM && i->format != VK_FORMAT_R8G8B8A8_SRGB) {
        return NULL;
    }
    if (i->imageType != VK_IMAGE_TYPE_2D || i->mipLevels != 1u || i->arrayLayers != 1u ||
        i->samples != VK_SAMPLE_COUNT_1_BIT || i->extent.depth != 1u ||
        i->extent.width == 0u || i->extent.height == 0u ||
        i->extent.width > VKREM_COMP_MAX_EDGE || i->extent.height > VKREM_COMP_MAX_EDGE ||
        !(i->usage & VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) {
        return NULL;
    }
    CompImageMeta *m = (CompImageMeta *)calloc(1u, sizeof(CompImageMeta));
    if (m) {
        m->width = i->extent.width;
        m->height = i->extent.height;
        m->format = i->format;
        m->bgra = bgra;
        m->bound = false;
    }
    return m;
}

#ifdef __ANDROID__
static bool comp_load_libandroid_locked(HostCompositeTable *tbl) {
    if (tbl->libandroid) {
        return tbl->pfn_ahb_alloc && tbl->pfn_ahb_release && tbl->pfn_ahb_describe && tbl->pfn_ahb_send;
    }
    void *lib = dlopen("libandroid.so", RTLD_LOCAL | RTLD_NOW);
    if (!lib) return false;
    tbl->pfn_ahb_alloc = (int (*)(const void *, void **))dlsym(lib, "AHardwareBuffer_allocate");
    tbl->pfn_ahb_release = (void (*)(void *))dlsym(lib, "AHardwareBuffer_release");
    tbl->pfn_ahb_describe = (void (*)(const void *, void *))dlsym(lib, "AHardwareBuffer_describe");
    tbl->pfn_ahb_send = (int (*)(const void *, int))dlsym(lib, "AHardwareBuffer_sendHandleToUnixSocket");
    if (!tbl->pfn_ahb_alloc || !tbl->pfn_ahb_release || !tbl->pfn_ahb_describe || !tbl->pfn_ahb_send) {
        dlclose(lib);
        tbl->pfn_ahb_alloc = NULL;
        tbl->pfn_ahb_release = NULL;
        tbl->pfn_ahb_describe = NULL;
        tbl->pfn_ahb_send = NULL;
        return false;
    }
    tbl->libandroid = lib;
    return true;
}
#endif

static void comp_release_slot_resources(HostCompositeTable *tbl, HostDevice *hd, CompSlot *sl) {
    if (!sl) return;
    if (sl->fence_pending && hd && sl->blit_fence != VK_NULL_HANDLE && hd->fn.vkWaitForFences) {
        VkResult wvr = hd->fn.vkWaitForFences(hd->dev, 1u, &sl->blit_fence, VK_TRUE, 2000000000ull);
        if (wvr == VK_TIMEOUT) {
            /* GPU copy may still be executing on this slot's pool/image/mem/fence/AHB.
             * Detach handles instead of destroying them under an in-flight submission. */
            if (sl->release_sync_fd >= 0) {
                close(sl->release_sync_fd);
                sl->release_sync_fd = -1;
            }
            sl->pool = VK_NULL_HANDLE;
            sl->cmd = VK_NULL_HANDLE;
            sl->blit_fence = VK_NULL_HANDLE;
            sl->vk_image = VK_NULL_HANDLE;
            sl->vk_mem = VK_NULL_HANDLE;
            sl->ahb = NULL;
            sl->ahb_sent = false;
            sl->foreign_owned = false;
            sl->fence_pending = false;
            sl->width = 0u;
            sl->height = 0u;
            sl->stride = 0u;
            sl->format = 0u;
            atomic_store(&sl->state, COMP_SLOT_FREE);
            return;
        }
        sl->fence_pending = false;
    }
    if (sl->release_sync_fd >= 0) {
        close(sl->release_sync_fd);
        sl->release_sync_fd = -1;
    }
    if (hd) {
        if (sl->pool && hd->fn.vkDestroyCommandPool) {
            hd->fn.vkDestroyCommandPool(hd->dev, sl->pool, NULL);
        }
        if (sl->blit_fence && hd->fn.vkDestroyFence) {
            hd->fn.vkDestroyFence(hd->dev, sl->blit_fence, NULL);
        }
        if (sl->vk_image && hd->fn.vkDestroyImage) {
            hd->fn.vkDestroyImage(hd->dev, sl->vk_image, NULL);
        }
        if (sl->vk_mem && hd->fn.vkFreeMemory) {
            hd->fn.vkFreeMemory(hd->dev, sl->vk_mem, NULL);
        }
    }
    sl->pool = VK_NULL_HANDLE;
    sl->cmd = VK_NULL_HANDLE;
    sl->blit_fence = VK_NULL_HANDLE;
    sl->vk_image = VK_NULL_HANDLE;
    sl->vk_mem = VK_NULL_HANDLE;
    if (sl->charged_bytes > 0u) {
        uml_vk_quota_free(&g_quota, sl->charged_bytes);
        sl->charged_bytes = 0u;
    }
    if (sl->ahb && tbl && tbl->pfn_ahb_release) {
        tbl->pfn_ahb_release(sl->ahb);
    }
    sl->ahb = NULL;
    sl->ahb_sent = false;
    sl->foreign_owned = false;
    sl->fence_pending = false;
    sl->width = 0u;
    sl->height = 0u;
    sl->stride = 0u;
    sl->format = 0u;
    atomic_store(&sl->state, COMP_SLOT_FREE);
}

static void comp_wait_surface_presents_locked(HostCompositeTable *tbl, CompSurface *surf) {
    if (!tbl || !surf) return;
    while (surf->in_flight_presents > 0u) {
        pthread_cond_wait(&tbl->slot_drain_cond, &tbl->lock);
    }
}

static void comp_disconnect_locked(HostCompositeTable *tbl);

static void comp_notify_surface_destroyed_locked(HostCompositeTable *tbl, uint64_t surface_id,
                                                 uint64_t generation) {
    if (!tbl || !tbl->connected || tbl->sock_fd < 0 || surface_id == 0u) return;
    VkCompFrameMsg msg;
    memset(&msg, 0, sizeof(msg));
    msg.magic = VKREM_COMP_MAGIC;
    msg.version = VKREM_COMP_PROTO_VERSION;
    msg.surface_id = surface_id;
    msg.slot_idx = 0u;
    msg.flags = VKREM_COMP_FRAME_FLAG_DESTROY;
    msg.generation = generation;
    if (!sock_send_all(tbl->sock_fd, &msg, sizeof(msg))) {
        comp_disconnect_locked(tbl);
    }
}

static void comp_destroy_surface_slots(HostCompositeTable *tbl, HostDevice *hd, CompSurface *surf) {
    if (!surf) return;
    comp_wait_surface_presents_locked(tbl, surf);
    uint64_t destroyed_id = surf->active ? surf->surface_id : 0u;
    uint64_t destroyed_gen = surf->generation;
    for (uint32_t i = 0u; i < VKREM_COMP_SLOTS_PER_SURFACE; ++i) {
        comp_release_slot_resources(tbl, hd, &surf->slots[i]);
    }
    surf->active = false;
    surf->surface_id = 0u;
    surf->owner = NULL;
    surf->retired_mask_pending = 0u;
    if (destroyed_id != 0u) {
        comp_notify_surface_destroyed_locked(tbl, destroyed_id, destroyed_gen);
    }
}

static void comp_destroy_device_surfaces(HostCompositeTable *tbl, HostDevice *hd) {
    if (!tbl || !hd) return;
    pthread_mutex_lock(&tbl->lock);
    for (uint32_t i = 0u; i < VKREM_COMP_MAX_SURFACES; ++i) {
        if (tbl->surfaces[i].active && tbl->surfaces[i].owner == hd) {
            comp_destroy_surface_slots(tbl, hd, &tbl->surfaces[i]);
        }
    }
    pthread_mutex_unlock(&tbl->lock);
}

static bool comp_connect_socket(const char *sock_path) {
#ifdef __ANDROID__
    if (!sock_path || sock_path[0] == '\0') return false;
    size_t len = strlen(sock_path);
    if (len == 0u || len > 107u) return false;

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path, sock_path, len);
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + len + 1u);

    struct timeval tv = { .tv_sec = 3, .tv_usec = 0 };
    struct ucred cred;
    socklen_t clen = sizeof(cred);
    uint32_t ack = 0u;

    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) != 0 ||
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv)) != 0 ||
        connect(fd, (struct sockaddr *)&addr, alen) != 0 ||
        getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) != 0 ||
        cred.uid != getuid() ||
        !sock_send_all(fd, g_auth_token, VKREM_TOKEN_HEX_LEN) ||
        !sock_recv_all(fd, &ack, sizeof(ack)) ||
        ack != VKREM_COMP_MAGIC) {
        close(fd);
        return false;
    }

    struct timeval zero_tv = { .tv_sec = 0, .tv_usec = 0 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &zero_tv, sizeof(zero_tv));

    pthread_mutex_lock(&g_comp_table.lock);
    comp_disconnect_locked(&g_comp_table);
    while (g_comp_table.sock_pollers > 0u) {
        pthread_cond_wait(&g_comp_table.slot_drain_cond, &g_comp_table.lock);
    }
    g_comp_table.sock_fd = fd;
    g_comp_table.connected = true;
    snprintf(g_comp_table.sock_path, sizeof(g_comp_table.sock_path), "%s", sock_path);
    (void)comp_load_libandroid_locked(&g_comp_table);
    pthread_mutex_unlock(&g_comp_table.lock);
    return true;
#else
    (void)sock_path;
    return false;
#endif
}

static void comp_disconnect_locked(HostCompositeTable *tbl) {
    tbl->sock_gen++;
    if (tbl->sock_fd >= 0) {
        int fd = tbl->sock_fd;
        tbl->sock_fd = -1;
        (void)shutdown(fd, SHUT_RDWR);
        if (tbl->sock_pollers > 0u) {
            if (tbl->pending_close_fd >= 0 && tbl->pending_close_fd != fd) {
                close(tbl->pending_close_fd);
            }
            tbl->pending_close_fd = fd;
        } else {
            close(fd);
        }
    }
    tbl->connected = false;
    pthread_cond_broadcast(&tbl->slot_drain_cond);
}

static CompSurface *comp_find_or_alloc_surface_locked(HostCompositeTable *tbl, uint64_t surface_id,
                                                      HostDevice *owner, bool create_if_missing) {
    CompSurface *free_slot = NULL;
    for (uint32_t i = 0u; i < VKREM_COMP_MAX_SURFACES; ++i) {
        if (tbl->surfaces[i].active && tbl->surfaces[i].surface_id == surface_id) {
            return &tbl->surfaces[i];
        }
        if (!tbl->surfaces[i].active && !free_slot) {
            free_slot = &tbl->surfaces[i];
        }
    }
    if (!create_if_missing || !free_slot) return NULL;
    memset(free_slot, 0, sizeof(*free_slot));
    free_slot->active = true;
    free_slot->surface_id = surface_id;
    free_slot->owner = owner;
    uint64_t gen = tbl->next_surface_gen++;
    if (gen == 0u) {
        gen = tbl->next_surface_gen++;
    }
    free_slot->generation = gen;
    free_slot->alpha_milli = 1000u;
    free_slot->z_order = 1;
    for (uint32_t s = 0u; s < VKREM_COMP_SLOTS_PER_SURFACE; ++s) {
        free_slot->slots[s].release_sync_fd = -1;
        atomic_init(&free_slot->slots[s].state, COMP_SLOT_FREE);
    }
    return free_slot;
}

static void comp_poll_retire_acks_locked(HostCompositeTable *tbl) {
    if (tbl->sock_fd < 0) return;
    for (;;) {
        VkCompRetireMsg msg;
        struct iovec iov = { &msg, sizeof(msg) };
        uint8_t ctrl[CMSG_SPACE(sizeof(int))];
        memset(ctrl, 0, sizeof(ctrl));
        struct msghdr mh;
        memset(&mh, 0, sizeof(mh));
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        mh.msg_control = ctrl;
        mh.msg_controllen = sizeof(ctrl);

        ssize_t n = recvmsg(tbl->sock_fd, &mh, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            comp_disconnect_locked(tbl);
            break;
        }
        if (n == 0) {
            comp_disconnect_locked(tbl);
            break;
        }
        int retire_fd = -1;
        for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&mh); cmsg; cmsg = CMSG_NXTHDR(&mh, cmsg)) {
            if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
                size_t dlen = cmsg->cmsg_len >= CMSG_LEN(0) ? (cmsg->cmsg_len - CMSG_LEN(0)) : 0u;
                size_t fdc = dlen / sizeof(int);
                const int *fds = (const int *)CMSG_DATA(cmsg);
                for (size_t k = 0u; k < fdc; ++k) {
                    if (retire_fd < 0) retire_fd = fds[k];
                    else if (fds[k] >= 0) close(fds[k]);
                }
            }
        }

        if ((size_t)n < sizeof(msg)) {
            uint8_t *tail = ((uint8_t *)&msg) + (size_t)n;
            if (!sock_recv_all(tbl->sock_fd, tail, sizeof(msg) - (size_t)n)) {
                if (retire_fd >= 0) close(retire_fd);
                comp_disconnect_locked(tbl);
                break;
            }
        }
        if ((mh.msg_flags & MSG_CTRUNC) ||
            msg.has_retire_fd != (retire_fd >= 0 ? 1u : 0u) ||
            msg.magic != VKREM_COMP_RETIRE_MAGIC ||
            msg.version != VKREM_COMP_PROTO_VERSION ||
            msg.slot_idx >= VKREM_COMP_SLOTS_PER_SURFACE) {
            if (retire_fd >= 0) close(retire_fd);
            continue;
        }

        CompSurface *surf = comp_find_or_alloc_surface_locked(tbl, msg.surface_id, NULL, false);
        if (!surf || msg.generation != surf->generation) {
            if (retire_fd >= 0) close(retire_fd);
            continue;
        }
        CompSlot *sl = &surf->slots[msg.slot_idx];
        if (sl->generation == msg.generation &&
            atomic_load(&sl->state) == COMP_SLOT_PRESENTED_IN_FLIGHT) {
            sl->release_sync_fd = retire_fd;
            atomic_store(&sl->state, COMP_SLOT_RETIRED);
            surf->retired_mask_pending |= (1u << msg.slot_idx);
        } else if (retire_fd >= 0) {
            close(retire_fd);
        }
    }
}

/* An ACK transfers the fence, not permission to overwrite an in-use buffer. Check all
 * slots non-blockingly first, then loop within a 50ms CLOCK_MONOTONIC deadline until a
 * slot fence signals, a matching retire ACK arrives, or the peer disconnects. */
static int64_t comp_monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000L);
}

static void comp_reclaim_pending_fences_locked(HostDevice *hd, CompSurface *surf) {
    if (!hd || !surf || !hd->fn.vkGetFenceStatus) return;
    for (uint32_t k = 0u; k < VKREM_COMP_SLOTS_PER_SURFACE; ++k) {
        CompSlot *sl = &surf->slots[k];
        if (sl->fence_pending && atomic_load(&sl->state) == COMP_SLOT_RENDERING &&
            sl->blit_fence != VK_NULL_HANDLE) {
            if (hd->fn.vkGetFenceStatus(hd->dev, sl->blit_fence) == VK_SUCCESS) {
                sl->fence_pending = false;
                atomic_store(&sl->state, COMP_SLOT_FREE);
            }
        }
    }
}

static uint32_t comp_ready_slot_locked(CompSurface *surf) {
    for (uint32_t pass = 0u; pass < 2u; ++pass) {
        for (uint32_t k = 0u; k < VKREM_COMP_SLOTS_PER_SURFACE; ++k) {
            uint32_t idx = (surf->next_slot + k) % VKREM_COMP_SLOTS_PER_SURFACE;
            int st = atomic_load(&surf->slots[idx].state);
            if ((pass == 0u && st == COMP_SLOT_FREE) ||
                (pass == 1u && st == COMP_SLOT_RETIRED)) {
                CompSlot *sl = &surf->slots[idx];
                if (sl->release_sync_fd >= 0) {
                    struct pollfd fence = { .fd = sl->release_sync_fd, .events = POLLIN, .revents = 0 };
                    int pr;
                    do {
                        pr = poll(&fence, 1u, 0);
                    } while (pr < 0 && errno == EINTR);
                    if (pr == 1 && (fence.revents & (POLLIN | POLLERR | POLLNVAL))) {
                        /* On Linux sync_file: POLLIN = signaled, POLLERR = signaled with
                         * error/reset/timeout, POLLNVAL = invalid/already-closed fd (skip
                         * close() on POLLNVAL to avoid double-close/fdsan abort). */
                        if (!(fence.revents & POLLNVAL)) {
                            close(sl->release_sync_fd);
                        }
                        sl->release_sync_fd = -1;
                    } else {
                        continue;
                    }
                }
                surf->next_slot = (idx + 1u) % VKREM_COMP_SLOTS_PER_SURFACE;
                return idx;
            }
        }
    }
    return UINT32_MAX;
}

static uint32_t comp_pick_slot_ex_locked(HostCompositeTable *tbl, HostSession *s, HostDevice *hd,
                                         CompSurface *surf, bool *out_dropped_lock) {
    const int64_t budget_ms = 50;
    int64_t deadline_ms = 0;
    uint64_t expected_sid = surf->surface_id;
    HostDevice *expected_owner = surf->owner;
    uint64_t expected_surf_gen = surf->generation;
    if (out_dropped_lock) *out_dropped_lock = false;

    for (;;) {
        if ((hd && hd->destroying) ||
            !surf->active || surf->surface_id != expected_sid ||
            surf->owner != expected_owner || surf->generation != expected_surf_gen) {
            return UINT32_MAX;
        }
        comp_poll_retire_acks_locked(tbl);
        if (tbl->sock_fd < 0 || !tbl->connected) return UINT32_MAX;
        comp_reclaim_pending_fences_locked(hd, surf);
        uint32_t ready = comp_ready_slot_locked(surf);
        if (ready != UINT32_MAX) return ready;

        int64_t now_ms = comp_monotonic_ms();
        if (deadline_ms == 0) {
            deadline_ms = now_ms + budget_ms;
        }
        int64_t rem_ms = deadline_ms - now_ms;
        if (rem_ms <= 0) return UINT32_MAX;

        bool poll_sock = (tbl->sock_pollers == 0u && tbl->sock_fd >= 0);
        uint64_t expected_sock_gen = tbl->sock_gen;
        int sock_fd = poll_sock ? tbl->sock_fd : -1;
        if (poll_sock) {
            tbl->sock_pollers++;
        }

        struct pollfd fds[1u + VKREM_COMP_SLOTS_PER_SURFACE];
        int dup_fds[VKREM_COMP_SLOTS_PER_SURFACE];
        uint32_t slot_of_fd[1u + VKREM_COMP_SLOTS_PER_SURFACE];
        for (uint32_t k = 0u; k < VKREM_COMP_SLOTS_PER_SURFACE; ++k) dup_fds[k] = -1;
        nfds_t n = 0u;
        if (poll_sock) {
            slot_of_fd[n] = UINT32_MAX;
            fds[n++] = (struct pollfd){ .fd = sock_fd, .events = POLLIN, .revents = 0 };
        }
        bool any_bad_dup = false;
        for (uint32_t k = 0u; k < VKREM_COMP_SLOTS_PER_SURFACE; ++k) {
            CompSlot *sl = &surf->slots[k];
            if (sl->release_sync_fd >= 0 && atomic_load(&sl->state) == COMP_SLOT_RETIRED) {
                int dfd = fcntl(sl->release_sync_fd, F_DUPFD_CLOEXEC, 0);
                if (dfd >= 0) {
                    dup_fds[k] = dfd;
                    slot_of_fd[n] = k;
                    fds[n++] = (struct pollfd){ .fd = dfd, .events = POLLIN, .revents = 0 };
                } else if (errno == EBADF) {
                    sl->release_sync_fd = -1;
                    any_bad_dup = true;
                }
            }
        }
        if (any_bad_dup) {
            for (uint32_t k = 0u; k < VKREM_COMP_SLOTS_PER_SURFACE; ++k) {
                if (dup_fds[k] >= 0) close(dup_fds[k]);
            }
            if (poll_sock) {
                tbl->sock_pollers--;
                if (tbl->sock_pollers == 0u) {
                    if (tbl->pending_close_fd >= 0) {
                        close(tbl->pending_close_fd);
                        tbl->pending_close_fd = -1;
                    }
                    pthread_cond_broadcast(&tbl->slot_drain_cond);
                }
            }
            continue;
        }

        bool has_pending_fence = false;
        for (uint32_t k = 0u; k < VKREM_COMP_SLOTS_PER_SURFACE; ++k) {
            if (surf->slots[k].fence_pending &&
                atomic_load(&surf->slots[k].state) == COMP_SLOT_RENDERING) {
                has_pending_fence = true;
                break;
            }
        }
        int poll_timeout_ms = (has_pending_fence && rem_ms > 5) ? 5 : (int)rem_ms;

        surf->in_flight_presents++;
        if (s && hd) hd->in_flight_ops++;
        if (out_dropped_lock) *out_dropped_lock = true;
        pthread_mutex_unlock(&tbl->lock);
        if (s) pthread_mutex_unlock(&s->lock);

        int pr;
        int poll_errno = 0;
        if (n > 0u) {
            pr = poll(fds, n, poll_timeout_ms);
            if (pr < 0) poll_errno = errno;
        } else {
            int sleep_ms = (poll_timeout_ms > 5) ? 5 : poll_timeout_ms;
            pr = poll(NULL, 0u, sleep_ms);
            if (pr < 0) poll_errno = errno;
        }
        for (uint32_t k = 0u; k < VKREM_COMP_SLOTS_PER_SURFACE; ++k) {
            if (dup_fds[k] >= 0) close(dup_fds[k]);
        }

        /* Re-acquire tbl->lock as a leaf first so surf->in_flight_presents and
         * tbl->sock_pollers drop cleanly without deadlocking against s->lock -> tbl->lock. */
        pthread_mutex_lock(&tbl->lock);
        if (poll_sock) {
            tbl->sock_pollers--;
            if (tbl->sock_pollers == 0u) {
                if (tbl->pending_close_fd >= 0) {
                    close(tbl->pending_close_fd);
                    tbl->pending_close_fd = -1;
                }
                pthread_cond_broadcast(&tbl->slot_drain_cond);
            }
            if (tbl->sock_gen == expected_sock_gen && tbl->sock_fd >= 0 && tbl->connected) {
                comp_poll_retire_acks_locked(tbl);
            }
        }
        if (surf->in_flight_presents > 0u) {
            surf->in_flight_presents--;
            if (surf->in_flight_presents == 0u) {
                pthread_cond_broadcast(&tbl->slot_drain_cond);
            }
        }
        pthread_mutex_unlock(&tbl->lock);

        if (s) {
            pthread_mutex_lock(&s->lock);
            if (hd && --hd->in_flight_ops == 0u && hd->destroying) {
                pthread_cond_broadcast(&hd->drain_cond);
            }
        }
        pthread_mutex_lock(&tbl->lock);

        if ((hd && hd->destroying) ||
            !surf->active || surf->surface_id != expected_sid ||
            surf->owner != expected_owner || surf->generation != expected_surf_gen ||
            !tbl->connected || tbl->sock_fd < 0) {
            return UINT32_MAX;
        }
        if (n > 0u) {
            if (pr < 0) {
                if (poll_errno == EINTR) continue;
                return UINT32_MAX;
            }
            if (pr == 0) {
                if (comp_monotonic_ms() >= deadline_ms) return UINT32_MAX;
                continue;
            }
            bool sock_woke = (poll_sock && fds[0].revents != 0);
            if (!sock_woke) {
                bool any_progress = false;
                for (nfds_t i = 0u; i < n; ++i) {
                    if (slot_of_fd[i] != UINT32_MAX &&
                        (fds[i].revents & (POLLIN | POLLERR | POLLNVAL))) {
                        any_progress = true;
                    }
                }
                if (!any_progress) return UINT32_MAX;
            }
        }
    }
}

#ifdef UML_VK_HOST_TEST
static uint32_t comp_pick_slot_locked(HostCompositeTable *tbl, CompSurface *surf) {
    return comp_pick_slot_ex_locked(tbl, NULL, NULL, surf, NULL);
}
#endif

static bool comp_alloc_slot_ahb(HostCompositeTable *tbl, HostSession *s, HostDevice *hd,
                                CompSlot *sl, uint32_t family, uint32_t width, uint32_t height,
                                uint64_t generation) {
#ifdef __ANDROID__
    if (!comp_load_libandroid_locked(tbl)) return false;
    if (!s->ifn.vkGetPhysicalDeviceImageFormatProperties2 || !hd->fn.vkCreateImage ||
        !hd->fn.vkAllocateMemory || !hd->fn.vkBindImageMemory ||
        !hd->fn.vkCreateCommandPool || !hd->fn.vkAllocateCommandBuffers ||
        !hd->fn.vkCreateFence) {
        return false;
    }

    PFN_vkGetAndroidHardwareBufferPropertiesANDROID pfn_ahb_props =
        (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)s->ifn.vkGetDeviceProcAddr(
            hd->dev, "vkGetAndroidHardwareBufferPropertiesANDROID");
    if (!pfn_ahb_props) return false;

    VkExternalMemoryHandleTypeFlagBits htype =
        VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
    VkPhysicalDeviceExternalImageFormatInfo ext_info = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO,
        .handleType = htype,
    };
    VkPhysicalDeviceImageFormatInfo2 fmt_info = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2,
        .pNext = &ext_info,
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .type = VK_IMAGE_TYPE_2D,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
    };
    VkAndroidHardwareBufferUsageANDROID ahb_usage = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_USAGE_ANDROID,
    };
    VkExternalImageFormatProperties ext_props = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES,
        .pNext = &ahb_usage,
    };
    VkImageFormatProperties2 fmt_props = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2,
        .pNext = &ext_props,
    };
    if (s->ifn.vkGetPhysicalDeviceImageFormatProperties2(hd->phys, &fmt_info, &fmt_props) != VK_SUCCESS ||
        !(ext_props.externalMemoryProperties.externalMemoryFeatures & VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) ||
        fmt_props.imageFormatProperties.maxExtent.width < width ||
        fmt_props.imageFormatProperties.maxExtent.height < height) {
        return false;
    }

    AHardwareBuffer_Desc desc;
    memset(&desc, 0, sizeof(desc));
    desc.width = width;
    desc.height = height;
    desc.layers = 1u;
    desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    desc.usage = ahb_usage.androidHardwareBufferUsage | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
    AHardwareBuffer *ahb = NULL;
    if (tbl->pfn_ahb_alloc(&desc, (void **)&ahb) != 0 || !ahb) {
        return false;
    }
    AHardwareBuffer_Desc actual_desc;
    memset(&actual_desc, 0, sizeof(actual_desc));
    tbl->pfn_ahb_describe(ahb, &actual_desc);

    VkAndroidHardwareBufferFormatPropertiesANDROID ahb_fmt = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID,
    };
    VkAndroidHardwareBufferPropertiesANDROID ahb_props = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID,
        .pNext = &ahb_fmt,
    };
    if (pfn_ahb_props(hd->dev, ahb, &ahb_props) != VK_SUCCESS ||
        !ahb_props.memoryTypeBits ||
        ahb_fmt.format != VK_FORMAT_R8G8B8A8_UNORM ||
        uml_vk_quota_try_alloc(&g_quota, ahb_props.allocationSize) != UML_VK_QUOTA_OK) {
        tbl->pfn_ahb_release(ahb);
        return false;
    }
    sl->charged_bytes = ahb_props.allocationSize;

    VkExternalMemoryImageCreateInfo emi = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO,
        .handleTypes = htype,
    };
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .pNext = &emi,
        .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .extent = { width, height, 1u },
        .mipLevels = 1u,
        .arrayLayers = 1u,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
    };
    if (hd->fn.vkCreateImage(hd->dev, &ici, NULL, &sl->vk_image) != VK_SUCCESS) goto fail;

    VkMemoryDedicatedAllocateInfo ded = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
        .image = sl->vk_image,
    };
    VkImportAndroidHardwareBufferInfoANDROID imp = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID,
        .pNext = &ded,
        .buffer = ahb,
    };
    VkMemoryAllocateInfo mai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .pNext = &imp,
        .allocationSize = ahb_props.allocationSize,
        .memoryTypeIndex = (uint32_t)__builtin_ctz(ahb_props.memoryTypeBits),
    };
    if (hd->fn.vkAllocateMemory(hd->dev, &mai, NULL, &sl->vk_mem) != VK_SUCCESS ||
        hd->fn.vkBindImageMemory(hd->dev, sl->vk_image, sl->vk_mem, 0u) != VK_SUCCESS) {
        goto fail;
    }

    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
        .queueFamilyIndex = family,
    };
    if (hd->fn.vkCreateCommandPool(hd->dev, &cpci, NULL, &sl->pool) != VK_SUCCESS) goto fail;
    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = sl->pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1u,
    };
    if (hd->fn.vkAllocateCommandBuffers(hd->dev, &cbai, &sl->cmd) != VK_SUCCESS) goto fail;

    VkExportFenceCreateInfo efci = {
        .sType = VK_STRUCTURE_TYPE_EXPORT_FENCE_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
    };
    VkFenceCreateInfo fci = {
        .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
        .pNext = hd->has_external_fence_fd ? &efci : NULL,
    };
    if (hd->fn.vkCreateFence(hd->dev, &fci, NULL, &sl->blit_fence) != VK_SUCCESS) goto fail;

    sl->ahb = ahb;
    sl->pool_family = family;
    sl->width = width;
    sl->height = height;
    sl->stride = actual_desc.stride ? actual_desc.stride : width;
    sl->format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    sl->generation = generation;
    sl->ahb_sent = false;
    sl->foreign_owned = false;
    sl->fence_pending = false;
    return true;

fail:
    sl->ahb = ahb;
    comp_release_slot_resources(tbl, hd, sl);
    return false;
#else
    (void)tbl; (void)s; (void)hd; (void)sl; (void)family;
    (void)width; (void)height; (void)generation;
    return false;
#endif
}

static bool comp_send_sync_fd_packet(int sock_fd, int sync_fd) {
    uint8_t tag = 'S';
    struct iovec iov = { &tag, 1u };
    uint8_t ctrl[CMSG_SPACE(sizeof(int))];
    memset(ctrl, 0, sizeof(ctrl));
    struct msghdr mh;
    memset(&mh, 0, sizeof(mh));
    mh.msg_iov = &iov;
    mh.msg_iovlen = 1;
    mh.msg_control = ctrl;
    mh.msg_controllen = sizeof(ctrl);
    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&mh);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cmsg), &sync_fd, sizeof(int));
    ssize_t n = -1;
    do {
        n = sendmsg(sock_fd, &mh, MSG_NOSIGNAL);
    } while (n < 0 && errno == EINTR);
    return n == 1;
}

static bool comp_probe_device_extensions(HostSession *s, VkPhysicalDevice pd,
                                         bool *out_ahb_foreign, bool *out_ext_fence_fd) {
    *out_ahb_foreign = false;
    *out_ext_fence_fd = false;
#ifdef __ANDROID__
    if (!s || !s->ifn.vkGetPhysicalDeviceProperties ||
        !s->ifn.vkGetPhysicalDeviceImageFormatProperties2 ||
        !s->ifn.vkEnumerateDeviceExtensionProperties) {
        return false;
    }
    VkPhysicalDeviceProperties props;
    memset(&props, 0, sizeof(props));
    s->ifn.vkGetPhysicalDeviceProperties(pd, &props);
    if (props.apiVersion < VK_API_VERSION_1_1 || props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) {
        return false;
    }
    uint32_t count = 0u;
    if (s->ifn.vkEnumerateDeviceExtensionProperties(pd, NULL, &count, NULL) != VK_SUCCESS || count == 0u) {
        return false;
    }
    if (count > 2048u) count = 2048u;
    VkExtensionProperties *ext = (VkExtensionProperties *)calloc(count, sizeof(VkExtensionProperties));
    if (!ext) return false;
    bool ahb = false, foreign = false, fence_fd = false;
    if (s->ifn.vkEnumerateDeviceExtensionProperties(pd, NULL, &count, ext) == VK_SUCCESS) {
        for (uint32_t i = 0u; i < count; ++i) {
            if (strcmp(ext[i].extensionName, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME) == 0) {
                ahb = true;
            } else if (strcmp(ext[i].extensionName, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME) == 0) {
                foreign = true;
            } else if (strcmp(ext[i].extensionName, VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME) == 0) {
                fence_fd = true;
            }
        }
    }
    free(ext);
    *out_ahb_foreign = (ahb && foreign);
    *out_ext_fence_fd = fence_fd;
    return *out_ahb_foreign;
#else
    (void)s; (void)pd;
    return false;
#endif
}

static VkResult comp_handle_surface_ctrl(HostSession *s, RemReader *r, RemBuf *resp) {
    HostDevice *hd = lookup_dev(s, rr_u64(r));
    uint64_t surface_id = rr_u64(r);
    uint32_t ctrl_op = rr_u32(r);
    uint32_t width = rr_u32(r);
    uint32_t height = rr_u32(r);
    uint32_t format = rr_u32(r);
    int32_t  z_order = rr_i32(r);
    int32_t  crop[4], dst[4];
    for (int k = 0; k < 4; ++k) crop[k] = rr_i32(r);
    for (int k = 0; k < 4; ++k) dst[k] = rr_i32(r);
    uint32_t transform = rr_u32(r);
    uint32_t alpha_milli = rr_u32(r);
    if (r->err || !hd || surface_id == 0u) return VK_ERROR_UNKNOWN;

    pthread_mutex_lock(&g_comp_table.lock);
    if (ctrl_op == VKREM_COMP_CTRL_DESTROY) {
        CompSurface *surf = comp_find_or_alloc_surface_locked(&g_comp_table, surface_id, hd, false);
        if (surf && surf->owner == hd) {
            comp_destroy_surface_slots(&g_comp_table, hd, surf);
        }
        pthread_mutex_unlock(&g_comp_table.lock);
        return VK_SUCCESS;
    }

    if (width == 0u || height == 0u || width > VKREM_COMP_MAX_EDGE || height > VKREM_COMP_MAX_EDGE) {
        pthread_mutex_unlock(&g_comp_table.lock);
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    CompSurface *surf = comp_find_or_alloc_surface_locked(&g_comp_table, surface_id, hd, true);
    if (!surf) {
        pthread_mutex_unlock(&g_comp_table.lock);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    if (surf->owner != hd) {
        pthread_mutex_unlock(&g_comp_table.lock);
        return VK_ERROR_UNKNOWN;
    }
    if (surf->width != width || surf->height != height || surf->format != format) {
        if (surf->width != 0u || surf->height != 0u || surf->format != 0u) {
            comp_wait_surface_presents_locked(&g_comp_table, surf);
            if (!surf->active || surf->surface_id != surface_id || surf->owner != hd) {
                pthread_mutex_unlock(&g_comp_table.lock);
                return VK_ERROR_UNKNOWN;
            }
            surf->generation++;
            for (uint32_t i = 0u; i < VKREM_COMP_SLOTS_PER_SURFACE; ++i) {
                comp_release_slot_resources(&g_comp_table, hd, &surf->slots[i]);
            }
        }
        surf->width = width;
        surf->height = height;
        surf->format = format;
        surf->retired_mask_pending = 0u;
    }
    surf->z_order = z_order;
    memcpy(surf->crop, crop, sizeof(surf->crop));
    memcpy(surf->dst, dst, sizeof(surf->dst));
    surf->transform = transform;
    surf->alpha_milli = (alpha_milli > 1000u) ? 1000u : alpha_milli;
    uint64_t gen = surf->generation;
    pthread_mutex_unlock(&g_comp_table.lock);

    rb_u64(resp, gen);
    return VK_SUCCESS;
}

static VkResult comp_record_and_copy(HostDevice *hd, CompSlot *sl, uint32_t family,
                                     VkImage src_image, uint32_t width, uint32_t height) {
    HostDevFns *f = &hd->fn;
    if (!f->vkResetFences || !f->vkResetCommandBuffer || !f->vkBeginCommandBuffer ||
        !f->vkCmdPipelineBarrier || !f->vkCmdCopyImage || !f->vkEndCommandBuffer) {
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }
    VkResult vr = f->vkResetFences(hd->dev, 1u, &sl->blit_fence);
    if (vr == VK_SUCCESS) vr = f->vkResetCommandBuffer(sl->cmd, 0u);
    VkCommandBufferBeginInfo begin = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    if (vr == VK_SUCCESS) vr = f->vkBeginCommandBuffer(sl->cmd, &begin);
    if (vr != VK_SUCCESS) return vr;

    VkImageMemoryBarrier src_barrier = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT |
                         VK_ACCESS_TRANSFER_WRITE_BIT |
                         VK_ACCESS_SHADER_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = src_image,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u, 0u, 1u },
    };
    f->vkCmdPipelineBarrier(
        sl->cmd,
        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
            VK_PIPELINE_STAGE_TRANSFER_BIT |
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT |
            VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT,
        0u, 0u, NULL, 0u, NULL, 1u, &src_barrier);

    VkImageMemoryBarrier dst_acquire_barrier = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = 0u,
        .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = sl->foreign_owned ? VK_QUEUE_FAMILY_FOREIGN_EXT : VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = sl->foreign_owned ? family : VK_QUEUE_FAMILY_IGNORED,
        .image = sl->vk_image,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u, 0u, 1u },
    };
    f->vkCmdPipelineBarrier(
        sl->cmd,
        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT,
        0u, 0u, NULL, 0u, NULL, 1u, &dst_acquire_barrier);

    VkImageCopy region = {
        .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 0u, 1u },
        .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 0u, 1u },
        .extent = { width, height, 1u },
    };
    f->vkCmdCopyImage(sl->cmd, src_image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                      sl->vk_image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1u, &region);

    VkImageMemoryBarrier release_barrier = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .dstAccessMask = 0u,
        .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = family,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT,
        .image = sl->vk_image,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u, 0u, 1u },
    };
    f->vkCmdPipelineBarrier(sl->cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0u, 0u, NULL, 0u, NULL, 1u, &release_barrier);
    /* Caller sets sl->foreign_owned = true strictly after vkEndCommandBuffer AND vkQueueSubmit succeed. */
    return f->vkEndCommandBuffer(sl->cmd);
}

static VkResult comp_handle_queue_present(HostSession *s, RemReader *r, RemBuf *resp,
                                          uint32_t *out_resp_flags,
                                          uint32_t *out_retired_mask) {
    if (out_resp_flags) *out_resp_flags = 0u;
    if (out_retired_mask) *out_retired_mask = 0u;
    uint64_t dev_id = rr_u64(r);
    uint64_t queue_id = rr_u64(r);
    HostDevice *hd = lookup_dev(s, dev_id);
    HostQueue *hq = hd ? lookup_queue(s, hd->id, queue_id) : NULL;
    uint64_t surface_id = rr_u64(r);
    uint64_t img_id = rr_u64(r);
    uint32_t frame_flags = rr_u32(r);
    uint32_t wcnt = rr_u32(r);
    if (r->err || !hd || !hd->composite_enabled || !hq || !hq->queue ||
        surface_id == 0u || wcnt > VKREM_MAX_SEMAPHORES) {
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }

    uint64_t img_raw = 0u;
    void *img_meta_ptr = NULL;
    if (!uml_vk_ht_lookup_owned(&s->ht, img_id, UML_VK_HT_IMAGE, hd->id, &img_raw, &img_meta_ptr) ||
        !img_meta_ptr || !((CompImageMeta *)img_meta_ptr)->bound) {
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }
    CompImageMeta meta = *(CompImageMeta *)img_meta_ptr;

    uint64_t wait_ids[VKREM_MAX_SEMAPHORES];
    VkSemaphore waits[VKREM_MAX_SEMAPHORES];
    VkPipelineStageFlags stages[VKREM_MAX_SEMAPHORES];
    for (uint32_t i = 0u; i < wcnt; ++i) {
        uint64_t sem_id = rr_u64(r);
        uint64_t sem_raw = 0u;
        if (!uml_vk_ht_lookup_owned(&s->ht, sem_id, UML_VK_HT_SEMAPHORE, hd->id, &sem_raw, NULL)) {
            return VK_ERROR_UNKNOWN;
        }
        wait_ids[i] = sem_id;
        waits[i] = (VkSemaphore)sem_raw;
        stages[i] = VK_PIPELINE_STAGE_TRANSFER_BIT;
    }
    if (r->err) return VK_ERROR_UNKNOWN;

    pthread_mutex_lock(&g_comp_table.lock);
    if (!g_comp_table.connected || g_comp_table.sock_fd < 0) {
        pthread_mutex_unlock(&g_comp_table.lock);
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }
    CompSurface *surf = comp_find_or_alloc_surface_locked(&g_comp_table, surface_id, hd, true);
    if (!surf || surf->owner != hd) {
        pthread_mutex_unlock(&g_comp_table.lock);
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }
    if (surf->width != meta.width || surf->height != meta.height || surf->format != (uint32_t)meta.format) {
        comp_wait_surface_presents_locked(&g_comp_table, surf);
        if (!surf->active || surf->surface_id != surface_id || surf->owner != hd) {
            pthread_mutex_unlock(&g_comp_table.lock);
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
        surf->generation++;
        for (uint32_t i = 0u; i < VKREM_COMP_SLOTS_PER_SURFACE; ++i) {
            comp_release_slot_resources(&g_comp_table, hd, &surf->slots[i]);
        }
        surf->width = meta.width;
        surf->height = meta.height;
        surf->format = (uint32_t)meta.format;
        surf->retired_mask_pending = 0u;
    }

    uint64_t expected_gen = surf->generation;
    bool dropped_lock = false;
    uint32_t slot_idx = comp_pick_slot_ex_locked(&g_comp_table, s, hd, surf, &dropped_lock);
    if (slot_idx >= VKREM_COMP_SLOTS_PER_SURFACE ||
        hd->destroying ||
        !surf->active || surf->surface_id != surface_id ||
        surf->owner != hd || surf->generation != expected_gen) {
        bool still_connected = g_comp_table.connected && g_comp_table.sock_fd >= 0;
        pthread_mutex_unlock(&g_comp_table.lock);
        return (still_connected && !hd->destroying) ? VK_NOT_READY : VK_ERROR_FEATURE_NOT_PRESENT;
    }
    if (dropped_lock) {
        HostDevice *hd2 = lookup_dev(s, dev_id);
        HostQueue *hq2 = hd2 ? lookup_queue(s, hd2->id, queue_id) : NULL;
        if (!hd2 || hd2 != hd || hd2->destroying || !hq2 || hq2 != hq || !hq2->queue) {
            pthread_mutex_unlock(&g_comp_table.lock);
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
        void *img_meta2 = NULL;
        if (!uml_vk_ht_lookup_owned(&s->ht, img_id, UML_VK_HT_IMAGE, hd->id, &img_raw, &img_meta2) ||
            !img_meta2 || !((CompImageMeta *)img_meta2)->bound) {
            pthread_mutex_unlock(&g_comp_table.lock);
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
        CompImageMeta meta2 = *(CompImageMeta *)img_meta2;
        if (meta2.width != meta.width || meta2.height != meta.height || meta2.format != meta.format) {
            pthread_mutex_unlock(&g_comp_table.lock);
            return VK_NOT_READY;
        }
        meta = meta2;
        for (uint32_t i = 0u; i < wcnt; ++i) {
            uint64_t sem_raw = 0u;
            if (!uml_vk_ht_lookup_owned(&s->ht, wait_ids[i], UML_VK_HT_SEMAPHORE, hd->id, &sem_raw, NULL)) {
                pthread_mutex_unlock(&g_comp_table.lock);
                return VK_ERROR_UNKNOWN;
            }
            waits[i] = (VkSemaphore)sem_raw;
        }
    }
    CompSlot *sl = &surf->slots[slot_idx];
    atomic_store(&sl->state, COMP_SLOT_RENDERING);
    if (!sl->vk_image || sl->generation != surf->generation ||
        sl->width != meta.width || sl->height != meta.height ||
        sl->pool_family != hq->family) {
        comp_release_slot_resources(&g_comp_table, hd, sl);
        atomic_store(&sl->state, COMP_SLOT_RENDERING);
        if (!comp_alloc_slot_ahb(&g_comp_table, s, hd, sl, hq->family,
                                 meta.width, meta.height, surf->generation)) {
            atomic_store(&sl->state, COMP_SLOT_FREE);
            pthread_mutex_unlock(&g_comp_table.lock);
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
    }

    VkResult vr = comp_record_and_copy(hd, sl, hq->family, (VkImage)img_raw, meta.width, meta.height);
    if (vr != VK_SUCCESS) {
        atomic_store(&sl->state, COMP_SLOT_RETIRED);
        pthread_mutex_unlock(&g_comp_table.lock);
        return vr;
    }

    VkSubmitInfo si = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .waitSemaphoreCount = wcnt,
        .pWaitSemaphores = wcnt ? waits : NULL,
        .pWaitDstStageMask = wcnt ? stages : NULL,
        .commandBufferCount = 1u,
        .pCommandBuffers = &sl->cmd,
    };
    hd->in_flight_ops++;
    surf->in_flight_presents++;
    pthread_mutex_unlock(&g_comp_table.lock);
    pthread_mutex_unlock(&s->lock);

    pthread_mutex_lock(&hq->queue_lock);
    vr = hd->fn.vkQueueSubmit(hq->queue, 1u, &si, sl->blit_fence);
    pthread_mutex_unlock(&hq->queue_lock);

    bool submit_ok = (vr == VK_SUCCESS);
    bool semaphores_consumed = (submit_ok && wcnt > 0u);
    int acquire_sync_fd = -1;
    bool exported_sync_ok = false;
    if (submit_ok) {
        if (hd->has_external_fence_fd && hd->fn.vkGetFenceFdKHR) {
            VkFenceGetFdInfoKHR fgi = {
                .sType = VK_STRUCTURE_TYPE_FENCE_GET_FD_INFO_KHR,
                .fence = sl->blit_fence,
                .handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
            };
            if (hd->fn.vkGetFenceFdKHR(hd->dev, &fgi, &acquire_sync_fd) == VK_SUCCESS) {
                exported_sync_ok = true;
            } else {
                acquire_sync_fd = -1;
            }
        }
        if (!exported_sync_ok && hd->fn.vkWaitForFences) {
            vr = hd->fn.vkWaitForFences(hd->dev, 1u, &sl->blit_fence, VK_TRUE, 2000000000ull);
        }
    }

    /* Release in_flight_presents under leaf g_comp_table.lock BEFORE acquiring s->lock so
     * concurrent OP_COMPOSITOR_SURFACE_CTRL (which holds s->lock -> g_comp_table.lock)
     * can never deadlock waiting on slot_drain_cond. */
    pthread_mutex_lock(&g_comp_table.lock);
    if (submit_ok && surf->active && surf->surface_id == surface_id &&
        surf->owner == hd && surf->generation == expected_gen) {
        sl->foreign_owned = true;
    }
    if (surf->in_flight_presents > 0u) {
        surf->in_flight_presents--;
        if (surf->in_flight_presents == 0u) {
            pthread_cond_broadcast(&g_comp_table.slot_drain_cond);
        }
    }
    pthread_mutex_unlock(&g_comp_table.lock);

    pthread_mutex_lock(&s->lock);
    if (--hd->in_flight_ops == 0u && hd->destroying) {
        pthread_cond_broadcast(&hd->drain_cond);
    }

    pthread_mutex_lock(&g_comp_table.lock);
    bool slot_valid = (surf->active && surf->surface_id == surface_id &&
                       surf->owner == hd && surf->generation == expected_gen &&
                       sl->ahb != NULL);
    if (vr != VK_SUCCESS || !slot_valid || !g_comp_table.connected || g_comp_table.sock_fd < 0) {
        if (slot_valid) {
            if (submit_ok && !exported_sync_ok && vr == VK_TIMEOUT) {
                /* Do NOT mark COMP_SLOT_RETIRED while the GPU copy may still be running. */
                if (acquire_sync_fd >= 0) close(acquire_sync_fd);
                sl->fence_pending = true;
                atomic_store(&sl->state, COMP_SLOT_RENDERING);
            } else {
                if (acquire_sync_fd >= 0) {
                    if (sl->release_sync_fd >= 0) close(sl->release_sync_fd);
                    sl->release_sync_fd = acquire_sync_fd;
                    acquire_sync_fd = -1;
                }
                atomic_store(&sl->state, COMP_SLOT_RETIRED);
            }
        } else if (acquire_sync_fd >= 0) {
            close(acquire_sync_fd);
        }
        if (semaphores_consumed && out_resp_flags) {
            *out_resp_flags |= VKREM_RESP_FLAG_SEMAPHORES_CONSUMED;
        }
        pthread_mutex_unlock(&g_comp_table.lock);
        return (vr != VK_SUCCESS) ? vr : VK_ERROR_FEATURE_NOT_PRESENT;
    }

    bool need_ahb = !sl->ahb_sent;
    VkCompFrameMsg msg;
    memset(&msg, 0, sizeof(msg));
    msg.magic = VKREM_COMP_MAGIC;
    msg.version = VKREM_COMP_PROTO_VERSION;
    msg.surface_id = surf->surface_id;
    msg.slot_idx = slot_idx;
    msg.width = sl->width;
    msg.height = sl->height;
    msg.stride = sl->stride;
    msg.format = sl->format;
    uint32_t safe_frame_flags = frame_flags & (VKREM_COMP_FRAME_FLAG_OPAQUE | VKREM_COMP_FRAME_FLAG_PREMULT);
    msg.flags = safe_frame_flags | (meta.bgra ? VKREM_COMP_FRAME_FLAG_BGRA : 0u);
    msg.generation = surf->generation;
    memcpy(msg.crop, surf->crop, sizeof(msg.crop));
    memcpy(msg.dst, surf->dst, sizeof(msg.dst));
    msg.z_order = surf->z_order;
    msg.transform = surf->transform;
    msg.alpha_milli = surf->alpha_milli;
    msg.sync_fd_present = (acquire_sync_fd >= 0) ? 1u : 0u;
    msg.ahb_sent = need_ahb ? 1u : 0u;

    bool sent_ok = sock_send_all(g_comp_table.sock_fd, &msg, sizeof(msg));
    if (sent_ok && acquire_sync_fd >= 0) {
        sent_ok = comp_send_sync_fd_packet(g_comp_table.sock_fd, acquire_sync_fd);
    }
    if (sent_ok && need_ahb) {
        sent_ok = (g_comp_table.pfn_ahb_send &&
                   g_comp_table.pfn_ahb_send(sl->ahb, g_comp_table.sock_fd) == 0);
        if (sent_ok) sl->ahb_sent = true;
    }

    if (!sent_ok) {
        comp_disconnect_locked(&g_comp_table);
        if (acquire_sync_fd >= 0) {
            if (sl->release_sync_fd >= 0) close(sl->release_sync_fd);
            sl->release_sync_fd = acquire_sync_fd;
            acquire_sync_fd = -1;
        }
        atomic_store(&sl->state, COMP_SLOT_RETIRED);
        if (semaphores_consumed && out_resp_flags) {
            *out_resp_flags |= VKREM_RESP_FLAG_SEMAPHORES_CONSUMED;
        }
        pthread_mutex_unlock(&g_comp_table.lock);
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }
    if (acquire_sync_fd >= 0) {
        close(acquire_sync_fd);
        acquire_sync_fd = -1;
    }

    atomic_store(&sl->state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    /* Any earlier retirement of slot_idx is implied by returning slot_idx in resp;
     * only a retirement received AFTER this frame was sent keeps bit slot_idx set. */
    surf->retired_mask_pending &= ~(1u << slot_idx);
    comp_poll_retire_acks_locked(&g_comp_table);
    if (out_retired_mask) {
        *out_retired_mask = surf->retired_mask_pending;
        surf->retired_mask_pending = 0u;
    }
    if (resp) {
        rb_u32(resp, slot_idx);
    }
    pthread_mutex_unlock(&g_comp_table.lock);
    return VK_SUCCESS;
}
