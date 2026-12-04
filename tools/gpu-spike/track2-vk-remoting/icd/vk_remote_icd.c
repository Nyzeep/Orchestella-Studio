// Orchestella W04-06 Track 2 Prototype — Guest Linux ARM64 Vulkan ICD (libvulkan_orchestella_spike.so)
// Standard Khronos Vulkan Loader ICD v5. Connects over passt TCP (10.0.2.2) + optional hostfs bulk xfer.
// Handles persistent HOST_COHERENT shadow buffers via dirty-chunk diffing (zero dma-buf/ext_mem_host).
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
#include <vulkan/vk_icd.h>
#include <vulkan/vulkan.h>

#include "../common/vk_remoting_pnext.h"
#include "../common/vk_remoting_proto.h"

#define ICD_EXPORT __attribute__((visibility("default")))

static bool g_icd_debug = false;
static atomic_uint g_icd_hostfs_seq = 1;

typedef struct IcdInstance IcdInstance;
typedef struct IcdPhysDev IcdPhysDev;
typedef struct IcdDevice IcdDevice;
typedef struct IcdQueue IcdQueue;
typedef struct IcdCmdBuf IcdCmdBuf;

typedef struct IcdMem {
    uint64_t remote_id;
    uint64_t size;
    uint32_t mem_type;
    bool is_host_visible;
    bool is_host_coherent;
    bool mapped;
    uint64_t mapped_offset;
    uint64_t mapped_size;
    bool gpu_dirty;
    bool can_gpu_write;
    uint8_t *shadow;
    uint8_t *last_synced;
    struct IcdMem *next;
} IcdMem;

typedef struct IcdBufMeta {
    uint64_t remote_id;
    VkBufferUsageFlags usage;
    struct IcdBufMeta *next;
} IcdBufMeta;

typedef struct IcdDescTemplate {
    uint64_t id;
    VkDescriptorUpdateTemplateType templateType;
    VkPipelineBindPoint pipelineBindPoint;
    VkPipelineLayout pipelineLayout;
    uint32_t set;
    uint32_t entryCount;
    VkDescriptorUpdateTemplateEntry *entries;
    struct IcdDescTemplate *next;
} IcdDescTemplate;

struct IcdInstance {
    VK_LOADER_DATA loader_data;
    uint64_t remote_id;
    int fd;
    bool lost;
    bool host_supports_hostfs;
    char hostfs_dir[512];
    pthread_mutex_t lock;
    IcdPhysDev *phys_devs;
    uint32_t phys_dev_count;
};

struct IcdPhysDev {
    VK_LOADER_DATA loader_data;
    uint64_t remote_id;
    IcdInstance *inst;
    VkPhysicalDeviceMemoryProperties mem_props;
    bool has_mem_props;
};

struct IcdDevice {
    VK_LOADER_DATA loader_data;
    uint64_t remote_id;
    IcdInstance *inst;
    IcdPhysDev *phys;
    pthread_mutex_t mem_lock;
    IcdMem *mems;
    IcdBufMeta *bufs;
    IcdDescTemplate *templates;
    uint64_t next_template_id;
    IcdQueue *queues;
};

struct IcdQueue {
    VK_LOADER_DATA loader_data;
    uint64_t remote_id;
    IcdDevice *dev;
    uint32_t qf;
    uint32_t qi;
    struct IcdQueue *next;
};

struct IcdCmdBuf {
    VK_LOADER_DATA loader_data;
    uint64_t remote_id;
    IcdDevice *dev;
    VkCommandPool pool;
    RemBuf stream;
    VkCommandBufferUsageFlags begin_flags;
    bool has_inh;
    VkCommandBufferInheritanceInfo inh;
    bool recording;
};

static bool icd_hostfs_write(const char *path, const void *data, size_t len) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) return false;
    const uint8_t *p = (const uint8_t *)data;
    size_t off = 0;
    while (off < len) {
        ssize_t w = write(fd, p + off, len - off);
        if (w < 0) { if (errno == EINTR) continue; close(fd); return false; }
        off += (size_t)w;
    }
    close(fd);
    return true;
}

static bool icd_hostfs_read(const char *path, void *dst, size_t len) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return false;
    uint8_t *p = (uint8_t *)dst;
    size_t off = 0;
    while (off < len) {
        ssize_t n = read(fd, p + off, len - off);
        if (n < 0) { if (errno == EINTR) continue; close(fd); return false; }
        if (n == 0) { close(fd); return false; }
        off += (size_t)n;
    }
    close(fd);
    unlink(path);
    return true;
}

static bool icd_connect(IcdInstance *inst) {
    const char *host = getenv("ORCHESTELLA_VK_HOST");
    if (!host || !host[0]) host = "10.0.2.2";
    const char *port_s = getenv("ORCHESTELLA_VK_PORT");
    int port = port_s ? atoi(port_s) : 0;
    const char *tok_file = getenv("ORCHESTELLA_VK_TOKEN_FILE");
    const char *tok_env = getenv("ORCHESTELLA_VK_TOKEN");
    const char *hfs = getenv("ORCHESTELLA_VK_HOSTFS_DIR");
    const char *dbg = getenv("ORCHESTELLA_VK_DEBUG");
    if (dbg && dbg[0] == '1') g_icd_debug = true;
    if (hfs && hfs[0]) snprintf(inst->hostfs_dir, sizeof(inst->hostfs_dir), "%s", hfs);

    char token[VKREM_TOKEN_HEX_LEN];
    memset(token, 0, sizeof(token));
    if (tok_env && strlen(tok_env) >= VKREM_TOKEN_HEX_LEN) {
        memcpy(token, tok_env, VKREM_TOKEN_HEX_LEN);
    } else if (tok_file && tok_file[0]) {
        int tfd = open(tok_file, O_RDONLY);
        if (tfd < 0) return false;
        ssize_t n = read(tfd, token, VKREM_TOKEN_HEX_LEN);
        close(tfd);
        if (n < (ssize_t)VKREM_TOKEN_HEX_LEN) return false;
    } else {
        return false;
    }
    if (port <= 0) return false;

    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return false;
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    int bsz = 1 << 20;
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &bsz, sizeof(bsz));
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &bsz, sizeof(bsz));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    if (inet_pton(AF_INET, host, &addr.sin_addr) != 1) { close(fd); return false; }
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) { close(fd); return false; }

    VkRemAuthReq areq;
    areq.magic = VKREM_MAGIC;
    areq.version = VKREM_PROTO_VERSION;
    memcpy(areq.token, token, VKREM_TOKEN_HEX_LEN);
    if (!sock_send_all(fd, &areq, sizeof(areq))) { close(fd); return false; }
    VkRemAuthResp aresp;
    if (!sock_recv_all(fd, &aresp, sizeof(aresp)) ||
        aresp.magic != VKREM_MAGIC || aresp.status != VKREM_AUTH_OK) {
        close(fd);
        return false;
    }
    inst->fd = fd;
    inst->host_supports_hostfs = (aresp.flags & VKREM_FLAG_HOSTFS) != 0;
    return true;
}

static VkResult icd_rpc(IcdInstance *inst, uint32_t opcode, uint32_t flags,
                        const RemBuf *req, RemBuf *resp, uint32_t *out_flags) {
    if (!inst) return VK_ERROR_DEVICE_LOST;
    pthread_mutex_lock(&inst->lock);
    if (inst->lost || inst->fd < 0) {
        pthread_mutex_unlock(&inst->lock);
        return VK_ERROR_DEVICE_LOST;
    }
    VkRemReqHdr hdr = {
        .opcode = opcode,
        .flags = flags,
        .payload_len = req ? (uint32_t)req->len : 0u,
    };
    bool ok = sock_send_all(inst->fd, &hdr, sizeof(hdr));
    if (ok && req && req->len > 0) ok = sock_send_all(inst->fd, req->data, req->len);
    VkRemRespHdr rhdr;
    memset(&rhdr, 0, sizeof(rhdr));
    if (ok) ok = sock_recv_all(inst->fd, &rhdr, sizeof(rhdr));
    if (ok && rhdr.payload_len > 0) {
        rb_reset(resp);
        if (!rb_reserve(resp, rhdr.payload_len)) {
            ok = false;
        } else {
            ok = sock_recv_all(inst->fd, resp->data, rhdr.payload_len);
            if (ok) resp->len = rhdr.payload_len;
        }
    } else if (ok && resp) {
        rb_reset(resp);
    }
    if (!ok) {
        inst->lost = true;
        if (inst->fd >= 0) { close(inst->fd); inst->fd = -1; }
        pthread_mutex_unlock(&inst->lock);
        return VK_ERROR_DEVICE_LOST;
    }
    if (out_flags) *out_flags = rhdr.flags;
    pthread_mutex_unlock(&inst->lock);
    return (VkResult)rhdr.vk_result;
}

// ---------------------------------------------------------------------------
// Memory sync helpers (shadow buffer <-> Host via TCP or hostfs)
// ---------------------------------------------------------------------------
static IcdMem *dev_find_mem_locked(IcdDevice *dev, uint64_t mem_id) {
    for (IcdMem *m = dev->mems; m; m = m->next) {
        if (m->remote_id == mem_id) return m;
    }
    return NULL;
}

static VkResult mem_pull_range(IcdDevice *dev, IcdMem *m, uint64_t off, uint64_t sz) {
    if (sz == 0) return VK_SUCCESS;
    if (!m->shadow) return VK_ERROR_MEMORY_MAP_FAILED;
    bool use_hostfs = dev->inst->host_supports_hostfs && dev->inst->hostfs_dir[0] != '\0' && sz >= 16384;
    RemBuf req; rb_init(&req, 64);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, m->remote_id);
    rb_u64(&req, off);
    rb_u64(&req, sz);
    RemBuf resp; rb_init(&resp, use_hostfs ? 64 : (size_t)sz + 64);
    uint32_t rflags = 0;
    VkResult vr = icd_rpc(dev->inst, OP_MEM_READ, use_hostfs ? VKREM_FLAG_HOSTFS : 0u, &req, &resp, &rflags);
    if (vr == VK_SUCCESS) {
        if (rflags & VKREM_FLAG_HOSTFS) {
            RemReader rr; rr_init(&rr, resp.data, resp.len);
            uint32_t seq = rr_u32(&rr);
            uint64_t rsz = rr_u64(&rr);
            char path[600];
            snprintf(path, sizeof(path), "%s/xfer_r_%u.bin", dev->inst->hostfs_dir, seq);
            if (rsz != sz || !icd_hostfs_read(path, m->shadow + off, (size_t)sz)) {
                vr = VK_ERROR_MEMORY_MAP_FAILED;
            }
        } else {
            if (resp.len != sz) vr = VK_ERROR_MEMORY_MAP_FAILED;
            else memcpy(m->shadow + off, resp.data, (size_t)sz);
        }
        if (vr == VK_SUCCESS && m->last_synced) {
            memcpy(m->last_synced + off, m->shadow + off, (size_t)sz);
        }
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VkResult mem_push_range(IcdDevice *dev, IcdMem *m, uint64_t off, uint64_t sz) {
    if (sz == 0) return VK_SUCCESS;
    if (!m->shadow) return VK_ERROR_MEMORY_MAP_FAILED;
    bool use_hostfs = dev->inst->host_supports_hostfs && dev->inst->hostfs_dir[0] != '\0' && sz >= 16384;
    RemBuf req; rb_init(&req, use_hostfs ? 64 : (size_t)sz + 64);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, m->remote_id);
    rb_u64(&req, off);
    rb_u64(&req, sz);
    if (use_hostfs) {
        uint32_t seq = atomic_fetch_add(&g_icd_hostfs_seq, 1);
        char path[600];
        snprintf(path, sizeof(path), "%s/xfer_w_%u.bin", dev->inst->hostfs_dir, seq);
        if (!icd_hostfs_write(path, m->shadow + off, (size_t)sz)) {
            rb_free(&req);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        rb_u32(&req, seq);
    } else {
        rb_write(&req, m->shadow + off, (size_t)sz);
    }
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_MEM_WRITE, use_hostfs ? VKREM_FLAG_HOSTFS : 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS && m->last_synced) {
        memcpy(m->last_synced + off, m->shadow + off, (size_t)sz);
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

// Diffs shadow vs last_synced in 4 KB chunks and pushes only dirty contiguous spans.
static VkResult mem_push_dirty_chunks(IcdDevice *dev, IcdMem *m, uint64_t base, uint64_t len) {
    if (!m->shadow || !m->last_synced || len == 0) return VK_SUCCESS;
    const uint64_t CHUNK = 4096;
    uint64_t pos = base;
    uint64_t end = base + len;
    while (pos < end) {
        uint64_t step = (end - pos < CHUNK) ? (end - pos) : CHUNK;
        if (memcmp(m->shadow + pos, m->last_synced + pos, (size_t)step) != 0) {
            uint64_t span_start = pos;
            pos += step;
            while (pos < end) {
                uint64_t s2 = (end - pos < CHUNK) ? (end - pos) : CHUNK;
                if (memcmp(m->shadow + pos, m->last_synced + pos, (size_t)s2) == 0) break;
                pos += s2;
            }
            VkResult vr = mem_push_range(dev, m, span_start, pos - span_start);
            if (vr != VK_SUCCESS) return vr;
        } else {
            pos += step;
        }
    }
    return VK_SUCCESS;
}

static void dev_push_coherent_before_submit(IcdDevice *dev) {
    pthread_mutex_lock(&dev->mem_lock);
    for (IcdMem *m = dev->mems; m; m = m->next) {
        if (m->mapped && m->is_host_coherent && m->shadow && m->last_synced) {
            mem_push_dirty_chunks(dev, m, m->mapped_offset, m->mapped_size);
        }
    }
    pthread_mutex_unlock(&dev->mem_lock);
}

static void dev_mark_gpu_dirty(IcdDevice *dev) {
    pthread_mutex_lock(&dev->mem_lock);
    for (IcdMem *m = dev->mems; m; m = m->next) {
        if (m->is_host_visible && m->can_gpu_write) m->gpu_dirty = true;
    }
    pthread_mutex_unlock(&dev->mem_lock);
}

static void dev_pull_mapped_coherent_after_wait(IcdDevice *dev) {
    pthread_mutex_lock(&dev->mem_lock);
    for (IcdMem *m = dev->mems; m; m = m->next) {
        if (m->mapped && m->is_host_coherent && m->gpu_dirty && m->can_gpu_write) {
            if (mem_pull_range(dev, m, m->mapped_offset, m->mapped_size) == VK_SUCCESS) {
                m->gpu_dirty = false;
            }
        }
    }
    pthread_mutex_unlock(&dev->mem_lock);
}

#include "vk_remote_icd_cmd.inc"

// ---------------------------------------------------------------------------
// Instance & PhysicalDevice functions
// ---------------------------------------------------------------------------
static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumerateInstanceVersion(uint32_t *pApiVersion) {
    if (pApiVersion) *pApiVersion = VK_API_VERSION_1_3;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumerateInstanceExtensionProperties(
        const char *pLayerName, uint32_t *pPropertyCount, VkExtensionProperties *pProperties) {
    (void)pLayerName;
    static const VkExtensionProperties exts[] = {
        { VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME, 1 },
        { VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME, 1 },
        { VK_KHR_EXTERNAL_SEMAPHORE_CAPABILITIES_EXTENSION_NAME, 1 },
        { VK_KHR_EXTERNAL_FENCE_CAPABILITIES_EXTENSION_NAME, 1 },
        { VK_KHR_DEVICE_GROUP_CREATION_EXTENSION_NAME, 1 },
    };
    uint32_t n = (uint32_t)(sizeof(exts) / sizeof(exts[0]));
    if (!pProperties) { *pPropertyCount = n; return VK_SUCCESS; }
    uint32_t copy = (*pPropertyCount < n) ? *pPropertyCount : n;
    memcpy(pProperties, exts, copy * sizeof(VkExtensionProperties));
    *pPropertyCount = copy;
    return (copy < n) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateInstance(
        const VkInstanceCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkInstance *pInstance) {
    (void)pAllocator;
    signal(SIGPIPE, SIG_IGN);
    IcdInstance *inst = (IcdInstance *)calloc(1, sizeof(IcdInstance));
    if (!inst) return VK_ERROR_OUT_OF_HOST_MEMORY;
    set_loader_magic_value(inst);
    inst->fd = -1;
    pthread_mutex_init(&inst->lock, NULL);
    if (!icd_connect(inst)) {
        pthread_mutex_destroy(&inst->lock);
        free(inst);
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    RemBuf req; rb_init(&req, 256);
    uint32_t api_ver = (pCreateInfo && pCreateInfo->pApplicationInfo)
                           ? pCreateInfo->pApplicationInfo->apiVersion : VK_API_VERSION_1_1;
    rb_u32(&req, api_ver);
    uint32_t ecnt = pCreateInfo ? pCreateInfo->enabledExtensionCount : 0;
    rb_u32(&req, ecnt);
    for (uint32_t i = 0; i < ecnt; ++i) rb_str(&req, pCreateInfo->ppEnabledExtensionNames[i]);
    RemBuf resp; rb_init(&resp, 64);
    VkResult vr = icd_rpc(inst, OP_CREATE_INSTANCE, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        inst->remote_id = rr_u64(&rr);
        *pInstance = (VkInstance)inst;
    } else {
        if (inst->fd >= 0) close(inst->fd);
        pthread_mutex_destroy(&inst->lock);
        free(inst);
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyInstance(VkInstance instance, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    IcdInstance *inst = (IcdInstance *)instance;
    if (!inst) return;
    RemBuf req; rb_init(&req, 32);
    rb_u64(&req, inst->remote_id);
    RemBuf resp; rb_init(&resp, 32);
    icd_rpc(inst, OP_DESTROY_INSTANCE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    if (inst->fd >= 0) close(inst->fd);
    pthread_mutex_destroy(&inst->lock);
    free(inst->phys_devs);
    free(inst);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumeratePhysicalDevices(
        VkInstance instance, uint32_t *pPhysicalDeviceCount, VkPhysicalDevice *pPhysicalDevices) {
    IcdInstance *inst = (IcdInstance *)instance;
    if (!inst->phys_devs) {
        RemBuf req; rb_init(&req, 32); rb_u64(&req, inst->remote_id);
        RemBuf resp; rb_init(&resp, 128);
        VkResult vr = icd_rpc(inst, OP_ENUMERATE_PHYSICAL_DEVICES, 0, &req, &resp, NULL);
        if (vr == VK_SUCCESS) {
            RemReader rr; rr_init(&rr, resp.data, resp.len);
            uint32_t cnt = rr_u32(&rr);
            inst->phys_devs = (IcdPhysDev *)calloc(cnt ? cnt : 1, sizeof(IcdPhysDev));
            inst->phys_dev_count = cnt;
            for (uint32_t i = 0; i < cnt; ++i) {
                set_loader_magic_value(&inst->phys_devs[i]);
                inst->phys_devs[i].remote_id = rr_u64(&rr);
                inst->phys_devs[i].inst = inst;
            }
        }
        rb_free(&req); rb_free(&resp);
        if (vr != VK_SUCCESS) return vr;
    }
    if (!pPhysicalDevices) { *pPhysicalDeviceCount = inst->phys_dev_count; return VK_SUCCESS; }
    uint32_t c = (*pPhysicalDeviceCount < inst->phys_dev_count) ? *pPhysicalDeviceCount : inst->phys_dev_count;
    for (uint32_t i = 0; i < c; ++i) pPhysicalDevices[i] = (VkPhysicalDevice)&inst->phys_devs[i];
    *pPhysicalDeviceCount = c;
    return (c < inst->phys_dev_count) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumeratePhysicalDeviceGroups(
        VkInstance instance, uint32_t *pPhysicalDeviceGroupCount, VkPhysicalDeviceGroupProperties *pPhysicalDeviceGroupProperties) {
    uint32_t cnt = 0;
    VkResult vr = icd_EnumeratePhysicalDevices(instance, &cnt, NULL);
    if (vr != VK_SUCCESS) return vr;
    if (!pPhysicalDeviceGroupProperties) { *pPhysicalDeviceGroupCount = cnt; return VK_SUCCESS; }
    IcdInstance *inst = (IcdInstance *)instance;
    uint32_t c = (*pPhysicalDeviceGroupCount < cnt) ? *pPhysicalDeviceGroupCount : cnt;
    for (uint32_t i = 0; i < c; ++i) {
        pPhysicalDeviceGroupProperties[i].physicalDeviceCount = 1;
        pPhysicalDeviceGroupProperties[i].physicalDevices[0] = (VkPhysicalDevice)&inst->phys_devs[i];
        pPhysicalDeviceGroupProperties[i].subsetAllocation = VK_FALSE;
    }
    *pPhysicalDeviceGroupCount = c;
    return (c < cnt) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceProperties(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceProperties *pProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, pd->remote_id);
    RemBuf resp; rb_init(&resp, sizeof(*pProperties) + 64);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_PROPERTIES, 0, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pProperties)) {
        memcpy(pProperties, resp.data, sizeof(*pProperties));
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceProperties2(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceProperties2 *pProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    VkStructureType types[64];
    VkBaseOutStructure *ptrs[64];
    uint32_t cnt = 0;
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pProperties->pNext; p && cnt < 64; p = p->pNext) {
        if (vkrem_property_struct_size(p->sType) > 0) {
            types[cnt] = p->sType;
            ptrs[cnt] = p;
            cnt++;
        }
    }
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, cnt);
    for (uint32_t i = 0; i < cnt; ++i) rb_u32(&req, (uint32_t)types[i]);
    RemBuf resp; rb_init(&resp, 4096);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_PROPERTIES2, 0, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        rr_read(&rr, &pProperties->properties, sizeof(pProperties->properties));
        uint32_t rcnt = rr_u32(&rr);
        for (uint32_t i = 0; i < rcnt; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&rr);
            uint32_t sz = rr_u32(&rr);
            const uint8_t *raw = rr_view(&rr, sz);
            if (!raw) break;
            for (uint32_t j = 0; j < cnt; ++j) {
                if (ptrs[j]->sType == st && vkrem_property_struct_size(st) == sz) {
                    VkBaseOutStructure *saved_next = ptrs[j]->pNext;
                    memcpy(ptrs[j], raw, sz);
                    ptrs[j]->sType = st;
                    ptrs[j]->pNext = saved_next;
                }
            }
        }
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceFeatures(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceFeatures *pFeatures) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, pd->remote_id);
    RemBuf resp; rb_init(&resp, sizeof(*pFeatures) + 64);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_FEATURES, 0, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pFeatures)) {
        memcpy(pFeatures, resp.data, sizeof(*pFeatures));
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceFeatures2(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceFeatures2 *pFeatures) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    VkStructureType types[64];
    VkBaseOutStructure *ptrs[64];
    uint32_t cnt = 0;
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pFeatures->pNext; p && cnt < 64; p = p->pNext) {
        if (vkrem_feature_struct_size(p->sType) > 0) {
            types[cnt] = p->sType;
            ptrs[cnt] = p;
            cnt++;
        }
    }
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, cnt);
    for (uint32_t i = 0; i < cnt; ++i) rb_u32(&req, (uint32_t)types[i]);
    RemBuf resp; rb_init(&resp, 4096);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_FEATURES2, 0, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        rr_read(&rr, &pFeatures->features, sizeof(pFeatures->features));
        uint32_t rcnt = rr_u32(&rr);
        for (uint32_t i = 0; i < rcnt; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&rr);
            uint32_t sz = rr_u32(&rr);
            const uint8_t *raw = rr_view(&rr, sz);
            if (!raw) break;
            for (uint32_t j = 0; j < cnt; ++j) {
                if (ptrs[j]->sType == st && vkrem_feature_struct_size(st) == sz) {
                    VkBaseOutStructure *saved_next = ptrs[j]->pNext;
                    memcpy(ptrs[j], raw, sz);
                    ptrs[j]->sType = st;
                    ptrs[j]->pNext = saved_next;
                }
            }
        }
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceQueueFamilyProperties(
        VkPhysicalDevice physicalDevice, uint32_t *pQueueFamilyPropertyCount, VkQueueFamilyProperties *pQueueFamilyProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, pd->remote_id);
    RemBuf resp; rb_init(&resp, 512);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES, 0, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        uint32_t cnt = rr_u32(&rr);
        if (!pQueueFamilyProperties) {
            *pQueueFamilyPropertyCount = cnt;
        } else {
            uint32_t c = (*pQueueFamilyPropertyCount < cnt) ? *pQueueFamilyPropertyCount : cnt;
            rr_read(&rr, pQueueFamilyProperties, c * sizeof(VkQueueFamilyProperties));
            *pQueueFamilyPropertyCount = c;
        }
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceQueueFamilyProperties2(
        VkPhysicalDevice physicalDevice, uint32_t *pQueueFamilyPropertyCount, VkQueueFamilyProperties2 *pQueueFamilyProperties) {
    if (!pQueueFamilyProperties) {
        icd_GetPhysicalDeviceQueueFamilyProperties(physicalDevice, pQueueFamilyPropertyCount, NULL);
        return;
    }
    uint32_t cnt = *pQueueFamilyPropertyCount;
    if (cnt > 32) cnt = 32;
    VkQueueFamilyProperties tmp[32];
    icd_GetPhysicalDeviceQueueFamilyProperties(physicalDevice, &cnt, tmp);
    for (uint32_t i = 0; i < cnt; ++i) pQueueFamilyProperties[i].queueFamilyProperties = tmp[i];
    *pQueueFamilyPropertyCount = cnt;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceMemoryProperties(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceMemoryProperties *pMemoryProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    if (!pd->has_mem_props) {
        RemBuf req; rb_init(&req, 32); rb_u64(&req, pd->remote_id);
        RemBuf resp; rb_init(&resp, sizeof(*pMemoryProperties) + 64);
        if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_MEMORY_PROPERTIES, 0, &req, &resp, NULL) == VK_SUCCESS &&
            resp.len >= sizeof(*pMemoryProperties)) {
            memcpy(&pd->mem_props, resp.data, sizeof(pd->mem_props));
            pd->has_mem_props = true;
        }
        rb_free(&req); rb_free(&resp);
    }
    *pMemoryProperties = pd->mem_props;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceMemoryProperties2(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceMemoryProperties2 *pMemoryProperties) {
    icd_GetPhysicalDeviceMemoryProperties(physicalDevice, &pMemoryProperties->memoryProperties);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumerateDeviceExtensionProperties(
        VkPhysicalDevice physicalDevice, const char *pLayerName, uint32_t *pPropertyCount, VkExtensionProperties *pProperties) {
    if (pLayerName && pLayerName[0]) { *pPropertyCount = 0; return VK_SUCCESS; }
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, pd->remote_id);
    RemBuf resp; rb_init(&resp, 32768);
    VkResult vr = icd_rpc(pd->inst, OP_ENUMERATE_DEVICE_EXTENSION_PROPERTIES, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS || vr == VK_INCOMPLETE) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        uint32_t cnt = rr_u32(&rr);
        if (!pProperties) {
            *pPropertyCount = cnt;
            vr = VK_SUCCESS;
        } else {
            uint32_t c = (*pPropertyCount < cnt) ? *pPropertyCount : cnt;
            rr_read(&rr, pProperties, c * sizeof(VkExtensionProperties));
            *pPropertyCount = c;
            vr = (c < cnt) ? VK_INCOMPLETE : VK_SUCCESS;
        }
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceFormatProperties(
        VkPhysicalDevice physicalDevice, VkFormat format, VkFormatProperties *pFormatProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, pd->remote_id); rb_u32(&req, (uint32_t)format);
    RemBuf resp; rb_init(&resp, 64);
    memset(pFormatProperties, 0, sizeof(*pFormatProperties));
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_FORMAT_PROPERTIES, 0, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pFormatProperties)) {
        memcpy(pFormatProperties, resp.data, sizeof(*pFormatProperties));
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceFormatProperties2(
        VkPhysicalDevice physicalDevice, VkFormat format, VkFormatProperties2 *pFormatProperties) {
    icd_GetPhysicalDeviceFormatProperties(physicalDevice, format, &pFormatProperties->formatProperties);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceImageFormatProperties(
        VkPhysicalDevice physicalDevice, VkFormat format, VkImageType type, VkImageTiling tiling,
        VkImageUsageFlags usage, VkImageCreateFlags flags, VkImageFormatProperties *pImageFormatProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req; rb_init(&req, 64);
    rb_u64(&req, pd->remote_id); rb_u32(&req, (uint32_t)format); rb_u32(&req, (uint32_t)type);
    rb_u32(&req, (uint32_t)tiling); rb_u32(&req, usage); rb_u32(&req, flags);
    RemBuf resp; rb_init(&resp, 128);
    VkResult vr = icd_rpc(pd->inst, OP_GET_PHYS_DEV_IMAGE_FORMAT_PROPERTIES, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS && resp.len >= sizeof(*pImageFormatProperties)) {
        memcpy(pImageFormatProperties, resp.data, sizeof(*pImageFormatProperties));
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceImageFormatProperties2(
        VkPhysicalDevice physicalDevice, const VkPhysicalDeviceImageFormatInfo2 *pImageFormatInfo,
        VkImageFormatProperties2 *pImageFormatProperties) {
    VkResult vr = icd_GetPhysicalDeviceImageFormatProperties(
        physicalDevice, pImageFormatInfo->format, pImageFormatInfo->type,
        pImageFormatInfo->tiling, pImageFormatInfo->usage, pImageFormatInfo->flags,
        &pImageFormatProperties->imageFormatProperties);
    // Honestly report 0 external memory features over remoting boundary
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pImageFormatProperties->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES) {
            VkExternalImageFormatProperties *e = (VkExternalImageFormatProperties *)p;
            memset(&e->externalMemoryProperties, 0, sizeof(e->externalMemoryProperties));
        }
    }
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceSparseImageFormatProperties(
        VkPhysicalDevice physicalDevice, VkFormat format, VkImageType type, VkSampleCountFlagBits samples,
        VkImageUsageFlags usage, VkImageTiling tiling, uint32_t *pPropertyCount, VkSparseImageFormatProperties *pProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req; rb_init(&req, 64);
    rb_u64(&req, pd->remote_id); rb_u32(&req, (uint32_t)format); rb_u32(&req, (uint32_t)type);
    rb_u32(&req, (uint32_t)samples); rb_u32(&req, usage); rb_u32(&req, (uint32_t)tiling);
    RemBuf resp; rb_init(&resp, 1024);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_SPARSE_IMAGE_FORMAT_PROPERTIES, 0, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        uint32_t cnt = rr_u32(&rr);
        if (!pProperties) *pPropertyCount = cnt;
        else {
            uint32_t c = (*pPropertyCount < cnt) ? *pPropertyCount : cnt;
            rr_read(&rr, pProperties, c * sizeof(VkSparseImageFormatProperties));
            *pPropertyCount = c;
        }
    } else {
        *pPropertyCount = 0;
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceSparseImageFormatProperties2(
        VkPhysicalDevice physicalDevice, const VkPhysicalDeviceSparseImageFormatInfo2 *pFormatInfo,
        uint32_t *pPropertyCount, VkSparseImageFormatProperties2 *pProperties) {
    if (!pProperties) {
        icd_GetPhysicalDeviceSparseImageFormatProperties(
            physicalDevice, pFormatInfo->format, pFormatInfo->type, pFormatInfo->samples,
            pFormatInfo->usage, pFormatInfo->tiling, pPropertyCount, NULL);
        return;
    }
    uint32_t cnt = *pPropertyCount;
    if (cnt > 32) cnt = 32;
    VkSparseImageFormatProperties tmp[32];
    icd_GetPhysicalDeviceSparseImageFormatProperties(
        physicalDevice, pFormatInfo->format, pFormatInfo->type, pFormatInfo->samples,
        pFormatInfo->usage, pFormatInfo->tiling, &cnt, tmp);
    for (uint32_t i = 0; i < cnt; ++i) pProperties[i].properties = tmp[i];
    *pPropertyCount = cnt;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceExternalBufferProperties(
        VkPhysicalDevice pd, const VkPhysicalDeviceExternalBufferInfo *pInfo, VkExternalBufferProperties *pProps) {
    (void)pd; (void)pInfo;
    memset(&pProps->externalMemoryProperties, 0, sizeof(pProps->externalMemoryProperties));
}
static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceExternalFenceProperties(
        VkPhysicalDevice pd, const VkPhysicalDeviceExternalFenceInfo *pInfo, VkExternalFenceProperties *pProps) {
    (void)pd; (void)pInfo;
    pProps->exportFromImportedHandleTypes = 0; pProps->compatibleHandleTypes = 0; pProps->externalFenceFeatures = 0;
}
static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceExternalSemaphoreProperties(
        VkPhysicalDevice pd, const VkPhysicalDeviceExternalSemaphoreInfo *pInfo, VkExternalSemaphoreProperties *pProps) {
    (void)pd; (void)pInfo;
    pProps->exportFromImportedHandleTypes = 0; pProps->compatibleHandleTypes = 0; pProps->externalSemaphoreFeatures = 0;
}
static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceMultisamplePropertiesEXT(
        VkPhysicalDevice physicalDevice, VkSampleCountFlagBits samples, VkMultisamplePropertiesEXT *pMultisampleProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    pMultisampleProperties->maxSampleLocationGridSize.width = 0;
    pMultisampleProperties->maxSampleLocationGridSize.height = 0;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, pd->remote_id); rb_u32(&req, (uint32_t)samples);
    RemBuf resp; rb_init(&resp, 32);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_MULTISAMPLE_PROPERTIES, 0, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(VkExtent2D)) {
        memcpy(&pMultisampleProperties->maxSampleLocationGridSize, resp.data, sizeof(VkExtent2D));
    }
    rb_free(&req); rb_free(&resp);
}
static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceToolProperties(
        VkPhysicalDevice pd, uint32_t *pToolCount, VkPhysicalDeviceToolProperties *pToolProperties) {
    (void)pd; (void)pToolProperties;
    if (pToolCount) *pToolCount = 0;
    return VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceFragmentShadingRatesKHR(
        VkPhysicalDevice pd, uint32_t *pCount, VkPhysicalDeviceFragmentShadingRateKHR *pRates) {
    (void)pd; (void)pRates;
    if (pCount) *pCount = 0;
    return VK_SUCCESS;
}
static VKAPI_ATTR void VKAPI_CALL icd_TrimCommandPool(VkDevice d, VkCommandPool cp, VkCommandPoolTrimFlags f) {
    (void)d; (void)cp; (void)f;
}
static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceGroupPeerMemoryFeatures(
        VkDevice d, uint32_t heapIndex, uint32_t localIdx, uint32_t remoteIdx, VkPeerMemoryFeatureFlags *pFlags) {
    (void)d; (void)heapIndex; (void)localIdx; (void)remoteIdx;
    if (pFlags) *pFlags = 0;
}

// ---------------------------------------------------------------------------
// Device, Queue, Memory
// ---------------------------------------------------------------------------
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateDevice(
        VkPhysicalDevice physicalDevice, const VkDeviceCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkDevice *pDevice) {
    (void)pAllocator;
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    if (!pd->has_mem_props) {
        VkPhysicalDeviceMemoryProperties mp;
        icd_GetPhysicalDeviceMemoryProperties(physicalDevice, &mp);
    }
    RemBuf req; rb_init(&req, 2048);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, pCreateInfo->queueCreateInfoCount);
    for (uint32_t i = 0; i < pCreateInfo->queueCreateInfoCount; ++i) {
        const VkDeviceQueueCreateInfo *q = &pCreateInfo->pQueueCreateInfos[i];
        rb_u32(&req, q->flags); rb_u32(&req, q->queueFamilyIndex); rb_u32(&req, q->queueCount);
        rb_write(&req, q->pQueuePriorities, q->queueCount * sizeof(float));
    }
    rb_u32(&req, pCreateInfo->enabledExtensionCount);
    for (uint32_t i = 0; i < pCreateInfo->enabledExtensionCount; ++i) {
        rb_str(&req, pCreateInfo->ppEnabledExtensionNames[i]);
    }
    rb_u32(&req, pCreateInfo->pEnabledFeatures ? 1u : 0u);
    if (pCreateInfo->pEnabledFeatures) rb_write(&req, pCreateInfo->pEnabledFeatures, sizeof(VkPhysicalDeviceFeatures));

    // Count & serialize known pNext feature structs
    const VkBaseInStructure *nodes[64];
    size_t sizes[64];
    uint32_t pcnt = 0;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p && pcnt < 64; p = p->pNext) {
        size_t sz = (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                        ? sizeof(VkPhysicalDeviceFeatures2)
                        : vkrem_feature_struct_size(p->sType);
        if (sz > 0) { nodes[pcnt] = p; sizes[pcnt] = sz; pcnt++; }
    }
    rb_u32(&req, pcnt);
    for (uint32_t i = 0; i < pcnt; ++i) {
        rb_u32(&req, (uint32_t)nodes[i]->sType);
        rb_u32(&req, (uint32_t)sizes[i]);
        rb_write(&req, nodes[i], sizes[i]);
    }

    RemBuf resp; rb_init(&resp, 64);
    VkResult vr = icd_rpc(pd->inst, OP_CREATE_DEVICE, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        IcdDevice *dev = (IcdDevice *)calloc(1, sizeof(IcdDevice));
        set_loader_magic_value(dev);
        dev->remote_id = rr_u64(&rr);
        dev->inst = pd->inst;
        dev->phys = pd;
        dev->next_template_id = 1;
        pthread_mutex_init(&dev->mem_lock, NULL);
        *pDevice = (VkDevice)dev;
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyDevice(VkDevice device, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev) return;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id);
    RemBuf resp; rb_init(&resp, 32);
    icd_rpc(dev->inst, OP_DESTROY_DEVICE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    while (dev->mems) {
        IcdMem *m = dev->mems; dev->mems = m->next;
        free(m->shadow); free(m->last_synced); free(m);
    }
    while (dev->bufs) { IcdBufMeta *b = dev->bufs; dev->bufs = b->next; free(b); }
    while (dev->templates) { IcdDescTemplate *t = dev->templates; dev->templates = t->next; free(t->entries); free(t); }
    while (dev->queues) { IcdQueue *q = dev->queues; dev->queues = q->next; free(q); }
    pthread_mutex_destroy(&dev->mem_lock);
    free(dev);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceQueue(
        VkDevice device, uint32_t queueFamilyIndex, uint32_t queueIndex, VkQueue *pQueue) {
    IcdDevice *dev = (IcdDevice *)device;
    for (IcdQueue *q = dev->queues; q; q = q->next) {
        if (q->qf == queueFamilyIndex && q->qi == queueIndex) { *pQueue = (VkQueue)q; return; }
    }
    RemBuf req; rb_init(&req, 32);
    rb_u64(&req, dev->remote_id); rb_u32(&req, queueFamilyIndex); rb_u32(&req, queueIndex);
    RemBuf resp; rb_init(&resp, 32);
    if (icd_rpc(dev->inst, OP_GET_DEVICE_QUEUE, 0, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        IcdQueue *q = (IcdQueue *)calloc(1, sizeof(IcdQueue));
        set_loader_magic_value(q);
        q->remote_id = rr_u64(&rr);
        q->dev = dev; q->qf = queueFamilyIndex; q->qi = queueIndex;
        q->next = dev->queues; dev->queues = q;
        *pQueue = (VkQueue)q;
    } else {
        *pQueue = VK_NULL_HANDLE;
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceQueue2(
        VkDevice device, const VkDeviceQueueInfo2 *pQueueInfo, VkQueue *pQueue) {
    icd_GetDeviceQueue(device, pQueueInfo->queueFamilyIndex, pQueueInfo->queueIndex, pQueue);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_DeviceWaitIdle(VkDevice device) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_DEVICE_WAIT_IDLE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    if (vr == VK_SUCCESS) dev_pull_mapped_coherent_after_wait(dev);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_QueueWaitIdle(VkQueue queue) {
    IcdQueue *q = (IcdQueue *)queue;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, q->dev->remote_id); rb_u64(&req, q->remote_id);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(q->dev->inst, OP_QUEUE_WAIT_IDLE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    if (vr == VK_SUCCESS) dev_pull_mapped_coherent_after_wait(q->dev);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_AllocateMemory(
        VkDevice device, const VkMemoryAllocateInfo *pAllocateInfo,
        const VkAllocationCallbacks *pAllocator, VkDeviceMemory *pMemory) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    const VkMemoryDedicatedAllocateInfo *ded = NULL;
    const VkMemoryAllocateFlagsInfo *afi = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pAllocateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO) ded = (const VkMemoryDedicatedAllocateInfo *)p;
        if (p->sType == VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO) afi = (const VkMemoryAllocateFlagsInfo *)p;
    }
    RemBuf req; rb_init(&req, 128);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, pAllocateInfo->allocationSize);
    rb_u32(&req, pAllocateInfo->memoryTypeIndex);
    rb_u32(&req, ded ? 1u : 0u);
    rb_u64(&req, ded ? (uint64_t)ded->image : 0ULL);
    rb_u64(&req, ded ? (uint64_t)ded->buffer : 0ULL);
    rb_u32(&req, afi ? 1u : 0u);
    rb_u32(&req, afi ? afi->flags : 0u);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_ALLOCATE_MEMORY, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        uint64_t id = rr_u64(&rr);
        IcdMem *m = (IcdMem *)calloc(1, sizeof(IcdMem));
        m->remote_id = id;
        m->size = pAllocateInfo->allocationSize;
        m->mem_type = pAllocateInfo->memoryTypeIndex;
        if (m->mem_type < dev->phys->mem_props.memoryTypeCount) {
            VkMemoryPropertyFlags pf = dev->phys->mem_props.memoryTypes[m->mem_type].propertyFlags;
            m->is_host_visible = (pf & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0;
            m->is_host_coherent = (pf & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0;
        }
        pthread_mutex_lock(&dev->mem_lock);
        m->next = dev->mems; dev->mems = m;
        pthread_mutex_unlock(&dev->mem_lock);
        *pMemory = (VkDeviceMemory)id;
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_FreeMemory(
        VkDevice device, VkDeviceMemory memory, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (memory == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    uint64_t id = (uint64_t)memory;
    pthread_mutex_lock(&dev->mem_lock);
    IcdMem **pp = &dev->mems;
    while (*pp && (*pp)->remote_id != id) pp = &(*pp)->next;
    if (*pp) {
        IcdMem *m = *pp; *pp = m->next;
        free(m->shadow); free(m->last_synced); free(m);
    }
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, id);
    RemBuf resp; rb_init(&resp, 32);
    icd_rpc(dev->inst, OP_FREE_MEMORY, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_MapMemory(
        VkDevice device, VkDeviceMemory memory, VkDeviceSize offset, VkDeviceSize size,
        VkMemoryMapFlags flags, void **ppData) {
    (void)flags;
    IcdDevice *dev = (IcdDevice *)device;
    pthread_mutex_lock(&dev->mem_lock);
    IcdMem *m = dev_find_mem_locked(dev, (uint64_t)memory);
    if (!m || offset > m->size) {
        pthread_mutex_unlock(&dev->mem_lock);
        return VK_ERROR_MEMORY_MAP_FAILED;
    }
    uint64_t actual = (size == VK_WHOLE_SIZE) ? (m->size - offset) : size;
    if (offset + actual > m->size) actual = m->size - offset;
    if (!m->shadow) {
        if (posix_memalign((void **)&m->shadow, 64, (size_t)(m->size ? m->size : 64)) != 0 ||
            posix_memalign((void **)&m->last_synced, 64, (size_t)(m->size ? m->size : 64)) != 0) {
            pthread_mutex_unlock(&dev->mem_lock);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        memset(m->shadow, 0, (size_t)m->size);
        memset(m->last_synced, 0, (size_t)m->size);
    }
    VkResult vr = VK_SUCCESS;
    if (m->gpu_dirty) {
        vr = mem_pull_range(dev, m, offset, actual);
        if (vr == VK_SUCCESS) m->gpu_dirty = false;
    }
    if (vr == VK_SUCCESS) {
        m->mapped = true;
        m->mapped_offset = offset;
        m->mapped_size = actual;
        *ppData = m->shadow + offset;
    }
    pthread_mutex_unlock(&dev->mem_lock);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_UnmapMemory(VkDevice device, VkDeviceMemory memory) {
    IcdDevice *dev = (IcdDevice *)device;
    pthread_mutex_lock(&dev->mem_lock);
    IcdMem *m = dev_find_mem_locked(dev, (uint64_t)memory);
    if (m && m->mapped) {
        mem_push_dirty_chunks(dev, m, m->mapped_offset, m->mapped_size);
        m->mapped = false;
    }
    pthread_mutex_unlock(&dev->mem_lock);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_FlushMappedMemoryRanges(
        VkDevice device, uint32_t memoryRangeCount, const VkMappedMemoryRange *pMemoryRanges) {
    IcdDevice *dev = (IcdDevice *)device;
    VkResult vr = VK_SUCCESS;
    pthread_mutex_lock(&dev->mem_lock);
    for (uint32_t i = 0; i < memoryRangeCount; ++i) {
        IcdMem *m = dev_find_mem_locked(dev, (uint64_t)pMemoryRanges[i].memory);
        if (!m || !m->shadow) continue;
        uint64_t off = pMemoryRanges[i].offset;
        uint64_t sz = (pMemoryRanges[i].size == VK_WHOLE_SIZE) ? (m->size - off) : pMemoryRanges[i].size;
        if (off + sz > m->size) sz = m->size - off;
        vr = mem_push_dirty_chunks(dev, m, off, sz);
        if (vr != VK_SUCCESS) break;
    }
    pthread_mutex_unlock(&dev->mem_lock);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_InvalidateMappedMemoryRanges(
        VkDevice device, uint32_t memoryRangeCount, const VkMappedMemoryRange *pMemoryRanges) {
    IcdDevice *dev = (IcdDevice *)device;
    VkResult vr = VK_SUCCESS;
    pthread_mutex_lock(&dev->mem_lock);
    for (uint32_t i = 0; i < memoryRangeCount; ++i) {
        IcdMem *m = dev_find_mem_locked(dev, (uint64_t)pMemoryRanges[i].memory);
        if (!m || !m->shadow) continue;
        uint64_t off = pMemoryRanges[i].offset;
        uint64_t sz = (pMemoryRanges[i].size == VK_WHOLE_SIZE) ? (m->size - off) : pMemoryRanges[i].size;
        if (off + sz > m->size) sz = m->size - off;
        vr = mem_pull_range(dev, m, off, sz);
        if (vr != VK_SUCCESS) break;
        m->gpu_dirty = false;
    }
    pthread_mutex_unlock(&dev->mem_lock);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceMemoryCommitment(
        VkDevice device, VkDeviceMemory memory, VkDeviceSize *pCommittedMemoryInBytes) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)memory);
    RemBuf resp; rb_init(&resp, 32);
    *pCommittedMemoryInBytes = 0;
    if (icd_rpc(dev->inst, OP_GET_DEVICE_MEMORY_COMMITMENT, 0, &req, &resp, NULL) == VK_SUCCESS && resp.len >= 8) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        *pCommittedMemoryInBytes = rr_u64(&rr);
    }
    rb_free(&req); rb_free(&resp);
}

// ---------------------------------------------------------------------------
// Buffers, Images, Views, Samplers, Shaders
// ---------------------------------------------------------------------------
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateBuffer(
        VkDevice device, const VkBufferCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkBuffer *pBuffer) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 128);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags); rb_u64(&req, pCreateInfo->size);
    rb_u32(&req, pCreateInfo->usage); rb_u32(&req, (uint32_t)pCreateInfo->sharingMode);
    rb_u32(&req, pCreateInfo->queueFamilyIndexCount);
    if (pCreateInfo->queueFamilyIndexCount) {
        rb_write(&req, pCreateInfo->pQueueFamilyIndices, pCreateInfo->queueFamilyIndexCount * sizeof(uint32_t));
    }
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_BUFFER, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        uint64_t id = rr_u64(&rr);
        *pBuffer = (VkBuffer)id;
        IcdBufMeta *bm = (IcdBufMeta *)calloc(1, sizeof(IcdBufMeta));
        bm->remote_id = id; bm->usage = pCreateInfo->usage;
        pthread_mutex_lock(&dev->mem_lock);
        bm->next = dev->bufs; dev->bufs = bm;
        pthread_mutex_unlock(&dev->mem_lock);
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyBuffer(VkDevice device, VkBuffer buffer, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (buffer == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    uint64_t id = (uint64_t)buffer;
    pthread_mutex_lock(&dev->mem_lock);
    IcdBufMeta **pp = &dev->bufs;
    while (*pp && (*pp)->remote_id != id) pp = &(*pp)->next;
    if (*pp) { IcdBufMeta *b = *pp; *pp = b->next; free(b); }
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, id);
    RemBuf resp; rb_init(&resp, 32);
    icd_rpc(dev->inst, OP_DESTROY_BUFFER, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetBufferMemoryRequirements(
        VkDevice device, VkBuffer buffer, VkMemoryRequirements *pMemoryRequirements) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)buffer);
    RemBuf resp; rb_init(&resp, 64);
    memset(pMemoryRequirements, 0, sizeof(*pMemoryRequirements));
    if (icd_rpc(dev->inst, OP_GET_BUFFER_MEM_REQ, 0, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pMemoryRequirements)) {
        memcpy(pMemoryRequirements, resp.data, sizeof(*pMemoryRequirements));
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetBufferMemoryRequirements2(
        VkDevice device, const VkBufferMemoryRequirementsInfo2 *pInfo, VkMemoryRequirements2 *pMemoryRequirements) {
    icd_GetBufferMemoryRequirements(device, pInfo->buffer, &pMemoryRequirements->memoryRequirements);
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pMemoryRequirements->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS) {
            VkMemoryDedicatedRequirements *dr = (VkMemoryDedicatedRequirements *)p;
            dr->prefersDedicatedAllocation = VK_FALSE;
            dr->requiresDedicatedAllocation = VK_FALSE;
        }
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_BindBufferMemory(
        VkDevice device, VkBuffer buffer, VkDeviceMemory memory, VkDeviceSize memoryOffset) {
    IcdDevice *dev = (IcdDevice *)device;
    pthread_mutex_lock(&dev->mem_lock);
    IcdMem *m = dev_find_mem_locked(dev, (uint64_t)memory);
    if (m) {
        for (IcdBufMeta *b = dev->bufs; b; b = b->next) {
            if (b->remote_id == (uint64_t)buffer) {
                if (b->usage & (VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT |
                                VK_BUFFER_USAGE_TRANSFORM_FEEDBACK_BUFFER_BIT_EXT |
                                VK_BUFFER_USAGE_TRANSFORM_FEEDBACK_COUNTER_BUFFER_BIT_EXT)) {
                    m->can_gpu_write = true;
                }
                break;
            }
        }
    }
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf req; rb_init(&req, 64);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)buffer); rb_u64(&req, (uint64_t)memory); rb_u64(&req, memoryOffset);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_BIND_BUFFER_MEM, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_BindBufferMemory2(
        VkDevice device, uint32_t bindInfoCount, const VkBindBufferMemoryInfo *pBindInfos) {
    for (uint32_t i = 0; i < bindInfoCount; ++i) {
        VkResult vr = icd_BindBufferMemory(device, pBindInfos[i].buffer, pBindInfos[i].memory, pBindInfos[i].memoryOffset);
        if (vr != VK_SUCCESS) return vr;
    }
    return VK_SUCCESS;
}

static VKAPI_ATTR VkDeviceAddress VKAPI_CALL icd_GetBufferDeviceAddress(
        VkDevice device, const VkBufferDeviceAddressInfo *pInfo) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)pInfo->buffer);
    RemBuf resp; rb_init(&resp, 32);
    VkDeviceAddress addr = 0;
    if (icd_rpc(dev->inst, OP_GET_BUFFER_DEVICE_ADDRESS, 0, &req, &resp, NULL) == VK_SUCCESS && resp.len >= 8) {
        RemReader rr; rr_init(&rr, resp.data, resp.len); addr = rr_u64(&rr);
    }
    rb_free(&req); rb_free(&resp);
    return addr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateBufferView(
        VkDevice device, const VkBufferViewCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkBufferView *pView) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 64);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u64(&req, (uint64_t)pCreateInfo->buffer); rb_u32(&req, (uint32_t)pCreateInfo->format);
    rb_u64(&req, pCreateInfo->offset); rb_u64(&req, pCreateInfo->range);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_BUFFER_VIEW, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pView = (VkBufferView)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyBufferView(VkDevice device, VkBufferView bufferView, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (bufferView == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)bufferView);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_BUFFER_VIEW, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateImage(
        VkDevice device, const VkImageCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkImage *pImage) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags); rb_u32(&req, (uint32_t)pCreateInfo->imageType);
    rb_u32(&req, (uint32_t)pCreateInfo->format);
    rb_write(&req, &pCreateInfo->extent, sizeof(VkExtent3D));
    rb_u32(&req, pCreateInfo->mipLevels); rb_u32(&req, pCreateInfo->arrayLayers);
    rb_u32(&req, (uint32_t)pCreateInfo->samples); rb_u32(&req, (uint32_t)pCreateInfo->tiling);
    rb_u32(&req, pCreateInfo->usage); rb_u32(&req, (uint32_t)pCreateInfo->sharingMode);
    rb_u32(&req, pCreateInfo->queueFamilyIndexCount);
    if (pCreateInfo->queueFamilyIndexCount) {
        rb_write(&req, pCreateInfo->pQueueFamilyIndices, pCreateInfo->queueFamilyIndexCount * sizeof(uint32_t));
    }
    rb_u32(&req, (uint32_t)pCreateInfo->initialLayout);
    const VkImageFormatListCreateInfo *fl = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_IMAGE_FORMAT_LIST_CREATE_INFO) fl = (const VkImageFormatListCreateInfo *)p;
    }
    if (fl && fl->viewFormatCount) {
        rb_u32(&req, fl->viewFormatCount);
        rb_write(&req, fl->pViewFormats, fl->viewFormatCount * sizeof(VkFormat));
    } else {
        rb_u32(&req, 0);
    }
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_IMAGE, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pImage = (VkImage)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyImage(VkDevice device, VkImage image, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (image == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)image);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_IMAGE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetImageMemoryRequirements(
        VkDevice device, VkImage image, VkMemoryRequirements *pMemoryRequirements) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)image);
    RemBuf resp; rb_init(&resp, 64);
    memset(pMemoryRequirements, 0, sizeof(*pMemoryRequirements));
    if (icd_rpc(dev->inst, OP_GET_IMAGE_MEM_REQ, 0, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pMemoryRequirements)) {
        memcpy(pMemoryRequirements, resp.data, sizeof(*pMemoryRequirements));
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetImageMemoryRequirements2(
        VkDevice device, const VkImageMemoryRequirementsInfo2 *pInfo, VkMemoryRequirements2 *pMemoryRequirements) {
    icd_GetImageMemoryRequirements(device, pInfo->image, &pMemoryRequirements->memoryRequirements);
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pMemoryRequirements->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS) {
            VkMemoryDedicatedRequirements *dr = (VkMemoryDedicatedRequirements *)p;
            dr->prefersDedicatedAllocation = VK_FALSE;
            dr->requiresDedicatedAllocation = VK_FALSE;
        }
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_BindImageMemory(
        VkDevice device, VkImage image, VkDeviceMemory memory, VkDeviceSize memoryOffset) {
    IcdDevice *dev = (IcdDevice *)device;
    pthread_mutex_lock(&dev->mem_lock);
    IcdMem *m = dev_find_mem_locked(dev, (uint64_t)memory);
    if (m) m->can_gpu_write = true;
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf req; rb_init(&req, 64);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)image); rb_u64(&req, (uint64_t)memory); rb_u64(&req, memoryOffset);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_BIND_IMAGE_MEM, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_BindImageMemory2(
        VkDevice device, uint32_t bindInfoCount, const VkBindImageMemoryInfo *pBindInfos) {
    for (uint32_t i = 0; i < bindInfoCount; ++i) {
        VkResult vr = icd_BindImageMemory(device, pBindInfos[i].image, pBindInfos[i].memory, pBindInfos[i].memoryOffset);
        if (vr != VK_SUCCESS) return vr;
    }
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetImageSubresourceLayout(
        VkDevice device, VkImage image, const VkImageSubresource *pSubresource, VkSubresourceLayout *pLayout) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 64);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)image); rb_write(&req, pSubresource, sizeof(*pSubresource));
    RemBuf resp; rb_init(&resp, 64);
    memset(pLayout, 0, sizeof(*pLayout));
    if (icd_rpc(dev->inst, OP_GET_IMAGE_SUBRESOURCE_LAYOUT, 0, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pLayout)) {
        memcpy(pLayout, resp.data, sizeof(*pLayout));
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateImageView(
        VkDevice device, const VkImageViewCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkImageView *pView) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 128);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u64(&req, (uint64_t)pCreateInfo->image); rb_u32(&req, (uint32_t)pCreateInfo->viewType);
    rb_u32(&req, (uint32_t)pCreateInfo->format);
    rb_write(&req, &pCreateInfo->components, sizeof(VkComponentMapping));
    rb_write(&req, &pCreateInfo->subresourceRange, sizeof(VkImageSubresourceRange));
    const VkImageViewUsageCreateInfo *uci = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_IMAGE_VIEW_USAGE_CREATE_INFO) uci = (const VkImageViewUsageCreateInfo *)p;
    }
    rb_u32(&req, uci ? 1u : 0u);
    if (uci) rb_u32(&req, uci->usage);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_IMAGE_VIEW, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pView = (VkImageView)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyImageView(VkDevice device, VkImageView imageView, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (imageView == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)imageView);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_IMAGE_VIEW, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateSampler(
        VkDevice device, const VkSamplerCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkSampler *pSampler) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, dev->remote_id);
    rb_write(&req, pCreateInfo, sizeof(*pCreateInfo));
    const VkSamplerCustomBorderColorCreateInfoEXT *cbc = NULL;
    const VkSamplerReductionModeCreateInfo *red = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_SAMPLER_CUSTOM_BORDER_COLOR_CREATE_INFO_EXT) cbc = (const VkSamplerCustomBorderColorCreateInfoEXT *)p;
        if (p->sType == VK_STRUCTURE_TYPE_SAMPLER_REDUCTION_MODE_CREATE_INFO) red = (const VkSamplerReductionModeCreateInfo *)p;
    }
    rb_u32(&req, cbc ? 1u : 0u); if (cbc) rb_write(&req, cbc, sizeof(*cbc));
    rb_u32(&req, red ? 1u : 0u); if (red) rb_u32(&req, (uint32_t)red->reductionMode);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_SAMPLER, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pSampler = (VkSampler)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroySampler(VkDevice device, VkSampler sampler, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (sampler == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)sampler);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_SAMPLER, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateShaderModule(
        VkDevice device, const VkShaderModuleCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkShaderModule *pShaderModule) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, pCreateInfo->codeSize + 64);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, (uint32_t)pCreateInfo->codeSize);
    rb_write(&req, pCreateInfo->pCode, pCreateInfo->codeSize);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_SHADER_MODULE, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pShaderModule = (VkShaderModule)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyShaderModule(VkDevice device, VkShaderModule shaderModule, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (shaderModule == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)shaderModule);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_SHADER_MODULE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

// ---------------------------------------------------------------------------
// Descriptors, Templates, RenderPass, Framebuffer, Pipelines
// ---------------------------------------------------------------------------
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateDescriptorSetLayout(
        VkDevice device, const VkDescriptorSetLayoutCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkDescriptorSetLayout *pSetLayout) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 512);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags); rb_u32(&req, pCreateInfo->bindingCount);
    for (uint32_t i = 0; i < pCreateInfo->bindingCount; ++i) {
        const VkDescriptorSetLayoutBinding *b = &pCreateInfo->pBindings[i];
        rb_u32(&req, b->binding); rb_u32(&req, (uint32_t)b->descriptorType);
        rb_u32(&req, b->descriptorCount); rb_u32(&req, b->stageFlags);
        bool imm = (b->pImmutableSamplers != NULL && b->descriptorCount > 0);
        rb_u32(&req, imm ? 1u : 0u);
        if (imm) for (uint32_t j = 0; j < b->descriptorCount; ++j) rb_u64(&req, (uint64_t)b->pImmutableSamplers[j]);
    }
    const VkDescriptorSetLayoutBindingFlagsCreateInfo *bf = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO)
            bf = (const VkDescriptorSetLayoutBindingFlagsCreateInfo *)p;
    }
    rb_u32(&req, (bf && bf->bindingCount) ? 1u : 0u);
    if (bf && bf->bindingCount) {
        rb_u32(&req, bf->bindingCount);
        rb_write(&req, bf->pBindingFlags, bf->bindingCount * sizeof(VkDescriptorBindingFlags));
    }
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_DESC_SET_LAYOUT, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pSetLayout = (VkDescriptorSetLayout)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyDescriptorSetLayout(VkDevice device, VkDescriptorSetLayout descriptorSetLayout, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (descriptorSetLayout == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)descriptorSetLayout);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_DESC_SET_LAYOUT, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDescriptorSetLayoutSupport(
        VkDevice device, const VkDescriptorSetLayoutCreateInfo *pCreateInfo, VkDescriptorSetLayoutSupport *pSupport) {
    (void)device; (void)pCreateInfo;
    if (pSupport) pSupport->supported = VK_TRUE;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreatePipelineLayout(
        VkDevice device, const VkPipelineLayoutCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkPipelineLayout *pPipelineLayout) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, pCreateInfo->setLayoutCount); rb_u32(&req, pCreateInfo->pushConstantRangeCount);
    for (uint32_t i = 0; i < pCreateInfo->setLayoutCount; ++i) rb_u64(&req, (uint64_t)pCreateInfo->pSetLayouts[i]);
    if (pCreateInfo->pushConstantRangeCount) {
        rb_write(&req, pCreateInfo->pPushConstantRanges, pCreateInfo->pushConstantRangeCount * sizeof(VkPushConstantRange));
    }
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_PIPELINE_LAYOUT, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pPipelineLayout = (VkPipelineLayout)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyPipelineLayout(VkDevice device, VkPipelineLayout pipelineLayout, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (pipelineLayout == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)pipelineLayout);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_PIPELINE_LAYOUT, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateDescriptorPool(
        VkDevice device, const VkDescriptorPoolCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkDescriptorPool *pDescriptorPool) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, pCreateInfo->maxSets); rb_u32(&req, pCreateInfo->poolSizeCount);
    if (pCreateInfo->poolSizeCount) rb_write(&req, pCreateInfo->pPoolSizes, pCreateInfo->poolSizeCount * sizeof(VkDescriptorPoolSize));
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_DESC_POOL, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pDescriptorPool = (VkDescriptorPool)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyDescriptorPool(VkDevice device, VkDescriptorPool descriptorPool, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (descriptorPool == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)descriptorPool);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_DESC_POOL, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_ResetDescriptorPool(VkDevice device, VkDescriptorPool descriptorPool, VkDescriptorPoolResetFlags flags) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)descriptorPool); rb_u32(&req, flags);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_RESET_DESC_POOL, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_AllocateDescriptorSets(
        VkDevice device, const VkDescriptorSetAllocateInfo *pAllocateInfo, VkDescriptorSet *pDescriptorSets) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)pAllocateInfo->descriptorPool);
    rb_u32(&req, pAllocateInfo->descriptorSetCount);
    for (uint32_t i = 0; i < pAllocateInfo->descriptorSetCount; ++i) rb_u64(&req, (uint64_t)pAllocateInfo->pSetLayouts[i]);
    const VkDescriptorSetVariableDescriptorCountAllocateInfo *va = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pAllocateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_DESCRIPTOR_SET_VARIABLE_DESCRIPTOR_COUNT_ALLOCATE_INFO)
            va = (const VkDescriptorSetVariableDescriptorCountAllocateInfo *)p;
    }
    rb_u32(&req, (va && va->descriptorSetCount) ? 1u : 0u);
    if (va && va->descriptorSetCount) {
        rb_u32(&req, va->descriptorSetCount);
        rb_write(&req, va->pDescriptorCounts, va->descriptorSetCount * sizeof(uint32_t));
    }
    RemBuf resp; rb_init(&resp, 256);
    VkResult vr = icd_rpc(dev->inst, OP_ALLOC_DESC_SETS, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        for (uint32_t i = 0; i < pAllocateInfo->descriptorSetCount; ++i) pDescriptorSets[i] = (VkDescriptorSet)rr_u64(&rr);
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_FreeDescriptorSets(
        VkDevice device, VkDescriptorPool descriptorPool, uint32_t descriptorSetCount, const VkDescriptorSet *pDescriptorSets) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)descriptorPool); rb_u32(&req, descriptorSetCount);
    for (uint32_t i = 0; i < descriptorSetCount; ++i) rb_u64(&req, (uint64_t)pDescriptorSets[i]);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_FREE_DESC_SETS, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_UpdateDescriptorSets(
        VkDevice device, uint32_t descriptorWriteCount, const VkWriteDescriptorSet *pDescriptorWrites,
        uint32_t descriptorCopyCount, const VkCopyDescriptorSet *pDescriptorCopies) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 1024);
    rb_u64(&req, dev->remote_id); rb_u32(&req, descriptorWriteCount); rb_u32(&req, descriptorCopyCount);
    for (uint32_t i = 0; i < descriptorWriteCount; ++i) serialize_desc_write(&req, &pDescriptorWrites[i], true);
    for (uint32_t i = 0; i < descriptorCopyCount; ++i) {
        rb_u64(&req, (uint64_t)pDescriptorCopies[i].srcSet);
        rb_u32(&req, pDescriptorCopies[i].srcBinding); rb_u32(&req, pDescriptorCopies[i].srcArrayElement);
        rb_u64(&req, (uint64_t)pDescriptorCopies[i].dstSet);
        rb_u32(&req, pDescriptorCopies[i].dstBinding); rb_u32(&req, pDescriptorCopies[i].dstArrayElement);
        rb_u32(&req, pDescriptorCopies[i].descriptorCount);
    }
    RemBuf resp; rb_init(&resp, 32);
    icd_rpc(dev->inst, OP_UPDATE_DESC_SETS, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

// Client-side DescriptorUpdateTemplate unpacking (essential for Mesa Zink!)
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateDescriptorUpdateTemplate(
        VkDevice device, const VkDescriptorUpdateTemplateCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkDescriptorUpdateTemplate *pDescriptorUpdateTemplate) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    IcdDescTemplate *t = (IcdDescTemplate *)calloc(1, sizeof(*t));
    t->templateType = pCreateInfo->templateType;
    t->pipelineBindPoint = pCreateInfo->pipelineBindPoint;
    t->pipelineLayout = pCreateInfo->pipelineLayout;
    t->set = pCreateInfo->set;
    t->entryCount = pCreateInfo->descriptorUpdateEntryCount;
    t->entries = (VkDescriptorUpdateTemplateEntry *)malloc(t->entryCount * sizeof(*t->entries));
    memcpy(t->entries, pCreateInfo->pDescriptorUpdateEntries, t->entryCount * sizeof(*t->entries));
    pthread_mutex_lock(&dev->mem_lock);
    t->id = dev->next_template_id++;
    t->next = dev->templates; dev->templates = t;
    pthread_mutex_unlock(&dev->mem_lock);
    *pDescriptorUpdateTemplate = (VkDescriptorUpdateTemplate)t->id;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyDescriptorUpdateTemplate(
        VkDevice device, VkDescriptorUpdateTemplate descriptorUpdateTemplate, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    uint64_t id = (uint64_t)descriptorUpdateTemplate;
    pthread_mutex_lock(&dev->mem_lock);
    IcdDescTemplate **pp = &dev->templates;
    while (*pp && (*pp)->id != id) pp = &(*pp)->next;
    if (*pp) { IcdDescTemplate *t = *pp; *pp = t->next; free(t->entries); free(t); }
    pthread_mutex_unlock(&dev->mem_lock);
}

static void unpack_template_writes(IcdDescTemplate *t, VkDescriptorSet dstSet, const void *pData,
                                   VkWriteDescriptorSet *writes, VkDescriptorImageInfo *imgs,
                                   VkDescriptorBufferInfo *bufs, VkBufferView *texs) {
    uint32_t iu = 0, bu = 0, tu = 0;
    const uint8_t *base = (const uint8_t *)pData;
    for (uint32_t i = 0; i < t->entryCount; ++i) {
        const VkDescriptorUpdateTemplateEntry *e = &t->entries[i];
        memset(&writes[i], 0, sizeof(writes[i]));
        writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstSet = dstSet;
        writes[i].dstBinding = e->dstBinding;
        writes[i].dstArrayElement = e->dstArrayElement;
        writes[i].descriptorCount = e->descriptorCount;
        writes[i].descriptorType = e->descriptorType;
        uint32_t kind = desc_write_kind(e->descriptorType);
        if (kind == 1) {
            writes[i].pImageInfo = &imgs[iu];
            for (uint32_t j = 0; j < e->descriptorCount; ++j) {
                memcpy(&imgs[iu++], base + e->offset + j * e->stride, sizeof(VkDescriptorImageInfo));
            }
        } else if (kind == 2) {
            writes[i].pBufferInfo = &bufs[bu];
            for (uint32_t j = 0; j < e->descriptorCount; ++j) {
                memcpy(&bufs[bu++], base + e->offset + j * e->stride, sizeof(VkDescriptorBufferInfo));
            }
        } else {
            writes[i].pTexelBufferView = &texs[tu];
            for (uint32_t j = 0; j < e->descriptorCount; ++j) {
                memcpy(&texs[tu++], base + e->offset + j * e->stride, sizeof(VkBufferView));
            }
        }
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_UpdateDescriptorSetWithTemplate(
        VkDevice device, VkDescriptorSet descriptorSet, VkDescriptorUpdateTemplate descriptorUpdateTemplate, const void *pData) {
    IcdDevice *dev = (IcdDevice *)device;
    IcdDescTemplate *t = NULL;
    pthread_mutex_lock(&dev->mem_lock);
    for (IcdDescTemplate *it = dev->templates; it; it = it->next) {
        if (it->id == (uint64_t)descriptorUpdateTemplate) { t = it; break; }
    }
    pthread_mutex_unlock(&dev->mem_lock);
    if (!t || t->entryCount == 0) return;
    VkWriteDescriptorSet *writes = calloc(t->entryCount, sizeof(*writes));
    VkDescriptorImageInfo *imgs = calloc(1024, sizeof(*imgs));
    VkDescriptorBufferInfo *bufs = calloc(1024, sizeof(*bufs));
    VkBufferView *texs = calloc(1024, sizeof(*texs));
    unpack_template_writes(t, descriptorSet, pData, writes, imgs, bufs, texs);
    icd_UpdateDescriptorSets(device, t->entryCount, writes, 0, NULL);
    free(writes); free(imgs); free(bufs); free(texs);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdPushDescriptorSetWithTemplateKHR(
        VkCommandBuffer commandBuffer, VkDescriptorUpdateTemplate descriptorUpdateTemplate,
        VkPipelineLayout layout, uint32_t set, const void *pData) {
    IcdCmdBuf *cb = (IcdCmdBuf *)commandBuffer;
    IcdDevice *dev = cb->dev;
    IcdDescTemplate *t = NULL;
    pthread_mutex_lock(&dev->mem_lock);
    for (IcdDescTemplate *it = dev->templates; it; it = it->next) {
        if (it->id == (uint64_t)descriptorUpdateTemplate) { t = it; break; }
    }
    pthread_mutex_unlock(&dev->mem_lock);
    if (!t || t->entryCount == 0) return;
    VkWriteDescriptorSet *writes = calloc(t->entryCount, sizeof(*writes));
    VkDescriptorImageInfo *imgs = calloc(1024, sizeof(*imgs));
    VkDescriptorBufferInfo *bufs = calloc(1024, sizeof(*bufs));
    VkBufferView *texs = calloc(1024, sizeof(*texs));
    unpack_template_writes(t, VK_NULL_HANDLE, pData, writes, imgs, bufs, texs);
    icd_CmdPushDescriptorSetKHR(commandBuffer, t->pipelineBindPoint, layout, set, t->entryCount, writes);
    free(writes); free(imgs); free(bufs); free(texs);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateRenderPass(
        VkDevice device, const VkRenderPassCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkRenderPass *pRenderPass) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 1024);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, pCreateInfo->attachmentCount); rb_u32(&req, pCreateInfo->subpassCount); rb_u32(&req, pCreateInfo->dependencyCount);
    if (pCreateInfo->attachmentCount) rb_write(&req, pCreateInfo->pAttachments, pCreateInfo->attachmentCount * sizeof(VkAttachmentDescription));
    for (uint32_t i = 0; i < pCreateInfo->subpassCount; ++i) {
        const VkSubpassDescription *sd = &pCreateInfo->pSubpasses[i];
        rb_u32(&req, sd->flags); rb_u32(&req, (uint32_t)sd->pipelineBindPoint);
        rb_u32(&req, sd->inputAttachmentCount); rb_u32(&req, sd->colorAttachmentCount);
        rb_u32(&req, sd->pResolveAttachments ? 1u : 0u);
        rb_u32(&req, sd->pDepthStencilAttachment ? 1u : 0u);
        rb_u32(&req, sd->preserveAttachmentCount);
        if (sd->inputAttachmentCount) rb_write(&req, sd->pInputAttachments, sd->inputAttachmentCount * sizeof(VkAttachmentReference));
        if (sd->colorAttachmentCount) rb_write(&req, sd->pColorAttachments, sd->colorAttachmentCount * sizeof(VkAttachmentReference));
        if (sd->pResolveAttachments && sd->colorAttachmentCount) rb_write(&req, sd->pResolveAttachments, sd->colorAttachmentCount * sizeof(VkAttachmentReference));
        if (sd->pDepthStencilAttachment) rb_write(&req, sd->pDepthStencilAttachment, sizeof(VkAttachmentReference));
        if (sd->preserveAttachmentCount) rb_write(&req, sd->pPreserveAttachments, sd->preserveAttachmentCount * sizeof(uint32_t));
    }
    if (pCreateInfo->dependencyCount) rb_write(&req, pCreateInfo->pDependencies, pCreateInfo->dependencyCount * sizeof(VkSubpassDependency));
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_RENDER_PASS, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pRenderPass = (VkRenderPass)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateRenderPass2(
        VkDevice device, const VkRenderPassCreateInfo2 *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkRenderPass *pRenderPass) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 1024);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, pCreateInfo->attachmentCount); rb_u32(&req, pCreateInfo->subpassCount);
    rb_u32(&req, pCreateInfo->dependencyCount); rb_u32(&req, pCreateInfo->correlatedViewMaskCount);
    if (pCreateInfo->attachmentCount) rb_write(&req, pCreateInfo->pAttachments, pCreateInfo->attachmentCount * sizeof(VkAttachmentDescription2));
    for (uint32_t i = 0; i < pCreateInfo->subpassCount; ++i) {
        const VkSubpassDescription2 *sd = &pCreateInfo->pSubpasses[i];
        rb_u32(&req, sd->flags); rb_u32(&req, (uint32_t)sd->pipelineBindPoint); rb_u32(&req, sd->viewMask);
        rb_u32(&req, sd->inputAttachmentCount); rb_u32(&req, sd->colorAttachmentCount);
        rb_u32(&req, sd->pResolveAttachments ? 1u : 0u);
        rb_u32(&req, sd->pDepthStencilAttachment ? 1u : 0u);
        rb_u32(&req, sd->preserveAttachmentCount);
        if (sd->inputAttachmentCount) rb_write(&req, sd->pInputAttachments, sd->inputAttachmentCount * sizeof(VkAttachmentReference2));
        if (sd->colorAttachmentCount) rb_write(&req, sd->pColorAttachments, sd->colorAttachmentCount * sizeof(VkAttachmentReference2));
        if (sd->pResolveAttachments && sd->colorAttachmentCount) rb_write(&req, sd->pResolveAttachments, sd->colorAttachmentCount * sizeof(VkAttachmentReference2));
        if (sd->pDepthStencilAttachment) rb_write(&req, sd->pDepthStencilAttachment, sizeof(VkAttachmentReference2));
        if (sd->preserveAttachmentCount) rb_write(&req, sd->pPreserveAttachments, sd->preserveAttachmentCount * sizeof(uint32_t));
    }
    if (pCreateInfo->dependencyCount) rb_write(&req, pCreateInfo->pDependencies, pCreateInfo->dependencyCount * sizeof(VkSubpassDependency2));
    if (pCreateInfo->correlatedViewMaskCount) rb_write(&req, pCreateInfo->pCorrelatedViewMasks, pCreateInfo->correlatedViewMaskCount * sizeof(uint32_t));
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_RENDER_PASS2, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pRenderPass = (VkRenderPass)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyRenderPass(VkDevice device, VkRenderPass renderPass, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (renderPass == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)renderPass);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_RENDER_PASS, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetRenderAreaGranularity(VkDevice device, VkRenderPass renderPass, VkExtent2D *pGranularity) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)renderPass);
    RemBuf resp; rb_init(&resp, 32);
    pGranularity->width = 1; pGranularity->height = 1;
    if (icd_rpc(dev->inst, OP_GET_RENDER_AREA_GRANULARITY, 0, &req, &resp, NULL) == VK_SUCCESS && resp.len >= sizeof(*pGranularity)) {
        memcpy(pGranularity, resp.data, sizeof(*pGranularity));
    }
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateFramebuffer(
        VkDevice device, const VkFramebufferCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkFramebuffer *pFramebuffer) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    const VkFramebufferAttachmentsCreateInfo *faci = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_FRAMEBUFFER_ATTACHMENTS_CREATE_INFO)
            faci = (const VkFramebufferAttachmentsCreateInfo *)p;
    }
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u64(&req, (uint64_t)pCreateInfo->renderPass);
    rb_u32(&req, pCreateInfo->attachmentCount);
    rb_u32(&req, pCreateInfo->width); rb_u32(&req, pCreateInfo->height); rb_u32(&req, pCreateInfo->layers);
    for (uint32_t i = 0; i < pCreateInfo->attachmentCount; ++i) {
        rb_u64(&req, pCreateInfo->pAttachments ? (uint64_t)pCreateInfo->pAttachments[i] : 0ULL);
    }
    rb_u32(&req, faci ? faci->attachmentImageInfoCount : 0u);
    if (faci) {
        for (uint32_t i = 0; i < faci->attachmentImageInfoCount; ++i) {
            const VkFramebufferAttachmentImageInfo *ai = &faci->pAttachmentImageInfos[i];
            rb_u32(&req, ai->flags); rb_u32(&req, ai->usage);
            rb_u32(&req, ai->width); rb_u32(&req, ai->height); rb_u32(&req, ai->layerCount);
            rb_u32(&req, ai->viewFormatCount);
            rb_write(&req, ai->pViewFormats, ai->viewFormatCount * sizeof(VkFormat));
        }
    }
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_FRAMEBUFFER, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pFramebuffer = (VkFramebuffer)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyFramebuffer(VkDevice device, VkFramebuffer framebuffer, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (framebuffer == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)framebuffer);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_FRAMEBUFFER, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreatePipelineCache(
        VkDevice device, const VkPipelineCacheCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkPipelineCache *pPipelineCache) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, pCreateInfo->initialDataSize + 64);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, (uint32_t)pCreateInfo->initialDataSize);
    if (pCreateInfo->initialDataSize) rb_write(&req, pCreateInfo->pInitialData, pCreateInfo->initialDataSize);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_PIPELINE_CACHE, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pPipelineCache = (VkPipelineCache)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyPipelineCache(VkDevice device, VkPipelineCache pipelineCache, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (pipelineCache == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)pipelineCache);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_PIPELINE_CACHE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPipelineCacheData(
        VkDevice device, VkPipelineCache pipelineCache, size_t *pDataSize, void *pData) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)pipelineCache);
    RemBuf resp; rb_init(&resp, 4096);
    VkResult vr = icd_rpc(dev->inst, OP_GET_PIPELINE_CACHE_DATA, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        uint32_t sz = rr_u32(&rr);
        if (!pData) { *pDataSize = sz; }
        else {
            size_t c = (*pDataSize < sz) ? *pDataSize : sz;
            rr_read(&rr, pData, c);
            *pDataSize = c;
            if (c < sz) vr = VK_INCOMPLETE;
        }
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_MergePipelineCaches(
        VkDevice device, VkPipelineCache dstCache, uint32_t srcCacheCount, const VkPipelineCache *pSrcCaches) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 128);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)dstCache); rb_u32(&req, srcCacheCount);
    for (uint32_t i = 0; i < srcCacheCount; ++i) rb_u64(&req, (uint64_t)pSrcCaches[i]);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_MERGE_PIPELINE_CACHES, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateGraphicsPipelines(
        VkDevice device, VkPipelineCache pipelineCache, uint32_t createInfoCount,
        const VkGraphicsPipelineCreateInfo *pCreateInfos, const VkAllocationCallbacks *pAllocator, VkPipeline *pPipelines) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 4096);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)pipelineCache); rb_u32(&req, createInfoCount);
    for (uint32_t i = 0; i < createInfoCount; ++i) {
        const VkGraphicsPipelineCreateInfo *g = &pCreateInfos[i];
        rb_u32(&req, g->flags);
        rb_u32(&req, g->stageCount);
        for (uint32_t j = 0; j < g->stageCount; ++j) {
            const VkPipelineShaderStageCreateInfo *st = &g->pStages[j];
            rb_u32(&req, st->flags); rb_u32(&req, (uint32_t)st->stage);
            rb_u64(&req, (uint64_t)st->module); rb_str(&req, st->pName);
            rb_u32(&req, st->pSpecializationInfo ? 1u : 0u);
            if (st->pSpecializationInfo) {
                rb_u32(&req, st->pSpecializationInfo->mapEntryCount);
                rb_u32(&req, (uint32_t)st->pSpecializationInfo->dataSize);
                rb_write(&req, st->pSpecializationInfo->pMapEntries, st->pSpecializationInfo->mapEntryCount * sizeof(VkSpecializationMapEntry));
                rb_write(&req, st->pSpecializationInfo->pData, st->pSpecializationInfo->dataSize);
            }
        }
        rb_u32(&req, g->pVertexInputState ? 1u : 0u);
        if (g->pVertexInputState) {
            const VkPipelineVertexInputStateCreateInfo *vi = g->pVertexInputState;
            rb_u32(&req, vi->flags);
            rb_u32(&req, vi->vertexBindingDescriptionCount); rb_u32(&req, vi->vertexAttributeDescriptionCount);
            if (vi->vertexBindingDescriptionCount) rb_write(&req, vi->pVertexBindingDescriptions, vi->vertexBindingDescriptionCount * sizeof(VkVertexInputBindingDescription));
            if (vi->vertexAttributeDescriptionCount) rb_write(&req, vi->pVertexAttributeDescriptions, vi->vertexAttributeDescriptionCount * sizeof(VkVertexInputAttributeDescription));
            const VkPipelineVertexInputDivisorStateCreateInfoEXT *dv = NULL;
            for (const VkBaseInStructure *p = (const VkBaseInStructure *)vi->pNext; p; p = p->pNext) {
                if (p->sType == VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT)
                    dv = (const VkPipelineVertexInputDivisorStateCreateInfoEXT *)p;
            }
            rb_u32(&req, (dv && dv->vertexBindingDivisorCount) ? 1u : 0u);
            if (dv && dv->vertexBindingDivisorCount) {
                rb_u32(&req, dv->vertexBindingDivisorCount);
                rb_write(&req, dv->pVertexBindingDivisors, dv->vertexBindingDivisorCount * sizeof(VkVertexInputBindingDivisorDescriptionEXT));
            }
        }
        rb_u32(&req, g->pInputAssemblyState ? 1u : 0u);
        if (g->pInputAssemblyState) rb_write(&req, g->pInputAssemblyState, sizeof(*g->pInputAssemblyState));
        rb_u32(&req, g->pTessellationState ? 1u : 0u);
        if (g->pTessellationState) rb_write(&req, g->pTessellationState, sizeof(*g->pTessellationState));
        rb_u32(&req, g->pViewportState ? 1u : 0u);
        if (g->pViewportState) {
            const VkPipelineViewportStateCreateInfo *vp = g->pViewportState;
            rb_u32(&req, vp->flags); rb_u32(&req, vp->viewportCount);
            rb_u32(&req, vp->pViewports ? 1u : 0u);
            if (vp->pViewports && vp->viewportCount) rb_write(&req, vp->pViewports, vp->viewportCount * sizeof(VkViewport));
            rb_u32(&req, vp->scissorCount);
            rb_u32(&req, vp->pScissors ? 1u : 0u);
            if (vp->pScissors && vp->scissorCount) rb_write(&req, vp->pScissors, vp->scissorCount * sizeof(VkRect2D));
        }
        rb_u32(&req, g->pRasterizationState ? 1u : 0u);
        if (g->pRasterizationState) {
            rb_write(&req, g->pRasterizationState, sizeof(*g->pRasterizationState));
            const VkPipelineRasterizationProvokingVertexStateCreateInfoEXT *pv = NULL;
            const VkPipelineRasterizationLineStateCreateInfoEXT *lr = NULL;
            for (const VkBaseInStructure *p = (const VkBaseInStructure *)g->pRasterizationState->pNext; p; p = p->pNext) {
                if (p->sType == VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_PROVOKING_VERTEX_STATE_CREATE_INFO_EXT)
                    pv = (const VkPipelineRasterizationProvokingVertexStateCreateInfoEXT *)p;
                if (p->sType == VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_LINE_STATE_CREATE_INFO_EXT)
                    lr = (const VkPipelineRasterizationLineStateCreateInfoEXT *)p;
            }
            rb_u32(&req, pv ? 1u : 0u); if (pv) rb_u32(&req, (uint32_t)pv->provokingVertexMode);
            rb_u32(&req, lr ? 1u : 0u); if (lr) rb_write(&req, lr, sizeof(*lr));
        }
        rb_u32(&req, g->pMultisampleState ? 1u : 0u);
        if (g->pMultisampleState) {
            rb_write(&req, g->pMultisampleState, sizeof(*g->pMultisampleState));
            rb_u32(&req, g->pMultisampleState->pSampleMask ? 1u : 0u);
            if (g->pMultisampleState->pSampleMask) rb_write(&req, g->pMultisampleState->pSampleMask, 2 * sizeof(VkSampleMask));
        }
        rb_u32(&req, g->pDepthStencilState ? 1u : 0u);
        if (g->pDepthStencilState) rb_write(&req, g->pDepthStencilState, sizeof(*g->pDepthStencilState));
        rb_u32(&req, g->pColorBlendState ? 1u : 0u);
        if (g->pColorBlendState) {
            rb_write(&req, g->pColorBlendState, sizeof(*g->pColorBlendState));
            if (g->pColorBlendState->attachmentCount) {
                rb_write(&req, g->pColorBlendState->pAttachments, g->pColorBlendState->attachmentCount * sizeof(VkPipelineColorBlendAttachmentState));
            }
        }
        rb_u32(&req, g->pDynamicState ? 1u : 0u);
        if (g->pDynamicState) {
            rb_u32(&req, g->pDynamicState->flags); rb_u32(&req, g->pDynamicState->dynamicStateCount);
            if (g->pDynamicState->dynamicStateCount) {
                rb_write(&req, g->pDynamicState->pDynamicStates, g->pDynamicState->dynamicStateCount * sizeof(VkDynamicState));
            }
        }
        rb_u64(&req, (uint64_t)g->layout); rb_u64(&req, (uint64_t)g->renderPass);
        rb_u32(&req, g->subpass); rb_u64(&req, (uint64_t)g->basePipelineHandle); rb_i32(&req, g->basePipelineIndex);
    }
    RemBuf resp; rb_init(&resp, 128);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_GRAPHICS_PIPELINES, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        for (uint32_t i = 0; i < createInfoCount; ++i) pPipelines[i] = (VkPipeline)rr_u64(&rr);
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateComputePipelines(
        VkDevice device, VkPipelineCache pipelineCache, uint32_t createInfoCount,
        const VkComputePipelineCreateInfo *pCreateInfos, const VkAllocationCallbacks *pAllocator, VkPipeline *pPipelines) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 512);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)pipelineCache); rb_u32(&req, createInfoCount);
    for (uint32_t i = 0; i < createInfoCount; ++i) {
        const VkComputePipelineCreateInfo *c = &pCreateInfos[i];
        rb_u32(&req, c->flags);
        rb_u32(&req, c->stage.flags); rb_u32(&req, (uint32_t)c->stage.stage);
        rb_u64(&req, (uint64_t)c->stage.module); rb_str(&req, c->stage.pName);
        rb_u32(&req, c->stage.pSpecializationInfo ? 1u : 0u);
        if (c->stage.pSpecializationInfo) {
            rb_u32(&req, c->stage.pSpecializationInfo->mapEntryCount);
            rb_u32(&req, (uint32_t)c->stage.pSpecializationInfo->dataSize);
            rb_write(&req, c->stage.pSpecializationInfo->pMapEntries, c->stage.pSpecializationInfo->mapEntryCount * sizeof(VkSpecializationMapEntry));
            rb_write(&req, c->stage.pSpecializationInfo->pData, c->stage.pSpecializationInfo->dataSize);
        }
        rb_u64(&req, (uint64_t)c->layout); rb_u64(&req, (uint64_t)c->basePipelineHandle); rb_i32(&req, c->basePipelineIndex);
    }
    RemBuf resp; rb_init(&resp, 128);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_COMPUTE_PIPELINES, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        for (uint32_t i = 0; i < createInfoCount; ++i) pPipelines[i] = (VkPipeline)rr_u64(&rr);
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyPipeline(VkDevice device, VkPipeline pipeline, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (pipeline == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)pipeline);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_PIPELINE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

// ---------------------------------------------------------------------------
// Command Pools, Buffers, Fences, Semaphores, Events, Queries, Submit
// ---------------------------------------------------------------------------
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateCommandPool(
        VkDevice device, const VkCommandPoolCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkCommandPool *pCommandPool) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags); rb_u32(&req, pCreateInfo->queueFamilyIndex);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_COMMAND_POOL, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pCommandPool = (VkCommandPool)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyCommandPool(VkDevice device, VkCommandPool commandPool, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (commandPool == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)commandPool);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_COMMAND_POOL, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_ResetCommandPool(VkDevice device, VkCommandPool commandPool, VkCommandPoolResetFlags flags) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)commandPool); rb_u32(&req, flags);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_RESET_COMMAND_POOL, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_AllocateCommandBuffers(
        VkDevice device, const VkCommandBufferAllocateInfo *pAllocateInfo, VkCommandBuffer *pCommandBuffers) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 64);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)pAllocateInfo->commandPool);
    rb_u32(&req, (uint32_t)pAllocateInfo->level); rb_u32(&req, pAllocateInfo->commandBufferCount);
    RemBuf resp; rb_init(&resp, 256);
    VkResult vr = icd_rpc(dev->inst, OP_ALLOC_COMMAND_BUFFERS, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr; rr_init(&rr, resp.data, resp.len);
        for (uint32_t i = 0; i < pAllocateInfo->commandBufferCount; ++i) {
            IcdCmdBuf *cb = (IcdCmdBuf *)calloc(1, sizeof(IcdCmdBuf));
            set_loader_magic_value(cb);
            cb->remote_id = rr_u64(&rr);
            cb->dev = dev; cb->pool = pAllocateInfo->commandPool;
            rb_init(&cb->stream, 4096);
            pCommandBuffers[i] = (VkCommandBuffer)cb;
        }
    }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_FreeCommandBuffers(
        VkDevice device, VkCommandPool commandPool, uint32_t commandBufferCount, const VkCommandBuffer *pCommandBuffers) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)commandPool); rb_u32(&req, commandBufferCount);
    for (uint32_t i = 0; i < commandBufferCount; ++i) {
        IcdCmdBuf *cb = (IcdCmdBuf *)pCommandBuffers[i];
        rb_u64(&req, cb ? cb->remote_id : 0ULL);
        if (cb) { rb_free(&cb->stream); free(cb); }
    }
    RemBuf resp; rb_init(&resp, 32);
    icd_rpc(dev->inst, OP_FREE_COMMAND_BUFFERS, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateFence(
        VkDevice device, const VkFenceCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkFence *pFence) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_FENCE, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pFence = (VkFence)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyFence(VkDevice device, VkFence fence, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (fence == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)fence);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_FENCE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_WaitForFences(
        VkDevice device, uint32_t fenceCount, const VkFence *pFences, VkBool32 waitAll, uint64_t timeout) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 128);
    rb_u64(&req, dev->remote_id); rb_u32(&req, fenceCount); rb_u32(&req, waitAll); rb_u64(&req, timeout);
    for (uint32_t i = 0; i < fenceCount; ++i) rb_u64(&req, (uint64_t)pFences[i]);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_WAIT_FOR_FENCES, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    if (vr == VK_SUCCESS) dev_pull_mapped_coherent_after_wait(dev);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_ResetFences(VkDevice device, uint32_t fenceCount, const VkFence *pFences) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 128);
    rb_u64(&req, dev->remote_id); rb_u32(&req, fenceCount);
    for (uint32_t i = 0; i < fenceCount; ++i) rb_u64(&req, (uint64_t)pFences[i]);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_RESET_FENCES, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetFenceStatus(VkDevice device, VkFence fence) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)fence);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_GET_FENCE_STATUS, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    if (vr == VK_SUCCESS) dev_pull_mapped_coherent_after_wait(dev);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateSemaphore(
        VkDevice device, const VkSemaphoreCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkSemaphore *pSemaphore) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    const VkSemaphoreTypeCreateInfo *st = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO) st = (const VkSemaphoreTypeCreateInfo *)p;
    }
    bool is_tl = (st && st->semaphoreType == VK_SEMAPHORE_TYPE_TIMELINE);
    RemBuf req; rb_init(&req, 32);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, is_tl ? 1u : 0u); rb_u64(&req, is_tl ? st->initialValue : 0ULL);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_SEMAPHORE, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pSemaphore = (VkSemaphore)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroySemaphore(VkDevice device, VkSemaphore semaphore, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (semaphore == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)semaphore);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_SEMAPHORE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetSemaphoreCounterValue(VkDevice device, VkSemaphore semaphore, uint64_t *pValue) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)semaphore);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_GET_SEMAPHORE_COUNTER_VALUE, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS && resp.len >= 8) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pValue = rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_WaitSemaphores(VkDevice device, const VkSemaphoreWaitInfo *pWaitInfo, uint64_t timeout) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 256);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pWaitInfo->flags); rb_u32(&req, pWaitInfo->semaphoreCount); rb_u64(&req, timeout);
    for (uint32_t i = 0; i < pWaitInfo->semaphoreCount; ++i) {
        rb_u64(&req, (uint64_t)pWaitInfo->pSemaphores[i]); rb_u64(&req, pWaitInfo->pValues[i]);
    }
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_WAIT_SEMAPHORES, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    if (vr == VK_SUCCESS) dev_pull_mapped_coherent_after_wait(dev);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_SignalSemaphore(VkDevice device, const VkSemaphoreSignalInfo *pSignalInfo) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)pSignalInfo->semaphore); rb_u64(&req, pSignalInfo->value);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_SIGNAL_SEMAPHORE, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateEvent(VkDevice device, const VkEventCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkEvent *pEvent) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_EVENT, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pEvent = (VkEvent)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp);
    return vr;
}
static VKAPI_ATTR void VKAPI_CALL icd_DestroyEvent(VkDevice device, VkEvent event, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (event == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)event);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_EVENT, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}
static VKAPI_ATTR VkResult VKAPI_CALL icd_GetEventStatus(VkDevice device, VkEvent event) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)event);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_GET_EVENT_STATUS, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp); return vr;
}
static VKAPI_ATTR VkResult VKAPI_CALL icd_SetEvent(VkDevice device, VkEvent event) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)event);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_SET_EVENT, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp); return vr;
}
static VKAPI_ATTR VkResult VKAPI_CALL icd_ResetEvent(VkDevice device, VkEvent event) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)event);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_RESET_EVENT, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp); return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateQueryPool(
        VkDevice device, const VkQueryPoolCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator, VkQueryPool *pQueryPool) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32);
    rb_u64(&req, dev->remote_id); rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, (uint32_t)pCreateInfo->queryType); rb_u32(&req, pCreateInfo->queryCount); rb_u32(&req, pCreateInfo->pipelineStatistics);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(dev->inst, OP_CREATE_QUERY_POOL, 0, &req, &resp, NULL);
    if (vr == VK_SUCCESS) { RemReader rr; rr_init(&rr, resp.data, resp.len); *pQueryPool = (VkQueryPool)rr_u64(&rr); }
    rb_free(&req); rb_free(&resp); return vr;
}
static VKAPI_ATTR void VKAPI_CALL icd_DestroyQueryPool(VkDevice device, VkQueryPool queryPool, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator; if (queryPool == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)queryPool);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_DESTROY_QUERY_POOL, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}
static VKAPI_ATTR VkResult VKAPI_CALL icd_GetQueryPoolResults(
        VkDevice device, VkQueryPool queryPool, uint32_t firstQuery, uint32_t queryCount,
        size_t dataSize, void *pData, VkDeviceSize stride, VkQueryResultFlags flags) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 64);
    rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)queryPool);
    rb_u32(&req, firstQuery); rb_u32(&req, queryCount);
    rb_u64(&req, dataSize); rb_u64(&req, stride); rb_u32(&req, flags);
    RemBuf resp; rb_init(&resp, dataSize + 32);
    VkResult vr = icd_rpc(dev->inst, OP_GET_QUERY_POOL_RESULTS, 0, &req, &resp, NULL);
    if ((vr == VK_SUCCESS || vr == VK_NOT_READY) && pData && resp.len >= dataSize) {
        memcpy(pData, resp.data, dataSize);
    }
    rb_free(&req); rb_free(&resp); return vr;
}
static VKAPI_ATTR void VKAPI_CALL icd_ResetQueryPool(VkDevice device, VkQueryPool queryPool, uint32_t firstQuery, uint32_t queryCount) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req; rb_init(&req, 32); rb_u64(&req, dev->remote_id); rb_u64(&req, (uint64_t)queryPool);
    rb_u32(&req, firstQuery); rb_u32(&req, queryCount);
    RemBuf resp; rb_init(&resp, 32); icd_rpc(dev->inst, OP_RESET_QUERY_POOL, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_QueueSubmit(
        VkQueue queue, uint32_t submitCount, const VkSubmitInfo *pSubmits, VkFence fence) {
    IcdQueue *q = (IcdQueue *)queue;
    dev_push_coherent_before_submit(q->dev);
    RemBuf req; rb_init(&req, 512);
    rb_u64(&req, q->dev->remote_id); rb_u64(&req, q->remote_id);
    rb_u32(&req, submitCount); rb_u64(&req, (uint64_t)fence);
    for (uint32_t i = 0; i < submitCount; ++i) {
        const VkSubmitInfo *si = &pSubmits[i];
        const VkTimelineSemaphoreSubmitInfo *tsi = NULL;
        for (const VkBaseInStructure *p = (const VkBaseInStructure *)si->pNext; p; p = p->pNext) {
            if (p->sType == VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO)
                tsi = (const VkTimelineSemaphoreSubmitInfo *)p;
        }
        rb_u32(&req, si->waitSemaphoreCount); rb_u32(&req, si->commandBufferCount);
        rb_u32(&req, si->signalSemaphoreCount); rb_u32(&req, tsi ? 1u : 0u);
        for (uint32_t j = 0; j < si->waitSemaphoreCount; ++j) {
            rb_u64(&req, (uint64_t)si->pWaitSemaphores[j]);
            rb_u32(&req, si->pWaitDstStageMask ? si->pWaitDstStageMask[j] : 0u);
        }
        for (uint32_t j = 0; j < si->commandBufferCount; ++j) {
            rb_u64(&req, ((IcdCmdBuf *)si->pCommandBuffers[j])->remote_id);
        }
        for (uint32_t j = 0; j < si->signalSemaphoreCount; ++j) {
            rb_u64(&req, (uint64_t)si->pSignalSemaphores[j]);
        }
        if (tsi) {
            rb_u32(&req, tsi->waitSemaphoreValueCount); rb_u32(&req, tsi->signalSemaphoreValueCount);
            for (uint32_t j = 0; j < tsi->waitSemaphoreValueCount; ++j) rb_u64(&req, tsi->pWaitSemaphoreValues[j]);
            for (uint32_t j = 0; j < tsi->signalSemaphoreValueCount; ++j) rb_u64(&req, tsi->pSignalSemaphoreValues[j]);
        }
    }
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(q->dev->inst, OP_QUEUE_SUBMIT, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    if (vr == VK_SUCCESS) dev_mark_gpu_dirty(q->dev);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_QueueSubmit2(
        VkQueue queue, uint32_t submitCount, const VkSubmitInfo2 *pSubmits, VkFence fence) {
    IcdQueue *q = (IcdQueue *)queue;
    dev_push_coherent_before_submit(q->dev);
    RemBuf req; rb_init(&req, 512);
    rb_u64(&req, q->dev->remote_id); rb_u64(&req, q->remote_id);
    rb_u32(&req, submitCount); rb_u64(&req, (uint64_t)fence);
    for (uint32_t i = 0; i < submitCount; ++i) {
        const VkSubmitInfo2 *si = &pSubmits[i];
        rb_u32(&req, si->flags);
        rb_u32(&req, si->waitSemaphoreInfoCount); rb_u32(&req, si->commandBufferInfoCount); rb_u32(&req, si->signalSemaphoreInfoCount);
        for (uint32_t j = 0; j < si->waitSemaphoreInfoCount; ++j) {
            rb_u64(&req, (uint64_t)si->pWaitSemaphoreInfos[j].semaphore);
            rb_u64(&req, si->pWaitSemaphoreInfos[j].value);
            rb_u64(&req, si->pWaitSemaphoreInfos[j].stageMask);
            rb_u32(&req, si->pWaitSemaphoreInfos[j].deviceIndex);
        }
        for (uint32_t j = 0; j < si->commandBufferInfoCount; ++j) {
            rb_u64(&req, ((IcdCmdBuf *)si->pCommandBufferInfos[j].commandBuffer)->remote_id);
            rb_u32(&req, si->pCommandBufferInfos[j].deviceMask);
        }
        for (uint32_t j = 0; j < si->signalSemaphoreInfoCount; ++j) {
            rb_u64(&req, (uint64_t)si->pSignalSemaphoreInfos[j].semaphore);
            rb_u64(&req, si->pSignalSemaphoreInfos[j].value);
            rb_u64(&req, si->pSignalSemaphoreInfos[j].stageMask);
            rb_u32(&req, si->pSignalSemaphoreInfos[j].deviceIndex);
        }
    }
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(q->dev->inst, OP_QUEUE_SUBMIT2, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    if (vr == VK_SUCCESS) dev_mark_gpu_dirty(q->dev);
    return vr;
}

// Local private data slot stubs (VK_EXT_private_data)
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreatePrivateDataSlot(
        VkDevice d, const VkPrivateDataSlotCreateInfo *ci, const VkAllocationCallbacks *a, VkPrivateDataSlot *slot) {
    (void)d; (void)ci; (void)a; *slot = (VkPrivateDataSlot)1; return VK_SUCCESS;
}
static VKAPI_ATTR void VKAPI_CALL icd_DestroyPrivateDataSlot(VkDevice d, VkPrivateDataSlot s, const VkAllocationCallbacks *a) {
    (void)d; (void)s; (void)a;
}
static VKAPI_ATTR VkResult VKAPI_CALL icd_SetPrivateData(VkDevice d, VkObjectType t, uint64_t h, VkPrivateDataSlot s, uint64_t v) {
    (void)d; (void)t; (void)h; (void)s; (void)v; return VK_SUCCESS;
}
static VKAPI_ATTR void VKAPI_CALL icd_GetPrivateData(VkDevice d, VkObjectType t, uint64_t h, VkPrivateDataSlot s, uint64_t *v) {
    (void)d; (void)t; (void)h; (void)s; if (v) *v = 0;
}

// ---------------------------------------------------------------------------
// Dispatch tables & Khronos Loader ICD v5 exports
// ---------------------------------------------------------------------------
static PFN_vkVoidFunction lookup_device_fn(const char *pName) {
#define FN(n, impl) if (strcmp(pName, #n) == 0) return (PFN_vkVoidFunction)impl
    FN(vkDestroyDevice, icd_DestroyDevice);
    FN(vkGetDeviceQueue, icd_GetDeviceQueue);
    FN(vkGetDeviceQueue2, icd_GetDeviceQueue2);
    FN(vkDeviceWaitIdle, icd_DeviceWaitIdle);
    FN(vkQueueWaitIdle, icd_QueueWaitIdle);
    FN(vkAllocateMemory, icd_AllocateMemory);
    FN(vkFreeMemory, icd_FreeMemory);
    FN(vkMapMemory, icd_MapMemory);
    FN(vkUnmapMemory, icd_UnmapMemory);
    FN(vkFlushMappedMemoryRanges, icd_FlushMappedMemoryRanges);
    FN(vkInvalidateMappedMemoryRanges, icd_InvalidateMappedMemoryRanges);
    FN(vkGetDeviceMemoryCommitment, icd_GetDeviceMemoryCommitment);
    FN(vkCreateBuffer, icd_CreateBuffer);
    FN(vkDestroyBuffer, icd_DestroyBuffer);
    FN(vkGetBufferMemoryRequirements, icd_GetBufferMemoryRequirements);
    FN(vkGetBufferMemoryRequirements2, icd_GetBufferMemoryRequirements2);
    FN(vkGetBufferMemoryRequirements2KHR, icd_GetBufferMemoryRequirements2);
    FN(vkBindBufferMemory, icd_BindBufferMemory);
    FN(vkBindBufferMemory2, icd_BindBufferMemory2);
    FN(vkBindBufferMemory2KHR, icd_BindBufferMemory2);
    FN(vkGetBufferDeviceAddress, icd_GetBufferDeviceAddress);
    FN(vkGetBufferDeviceAddressKHR, icd_GetBufferDeviceAddress);
    FN(vkCreateBufferView, icd_CreateBufferView);
    FN(vkDestroyBufferView, icd_DestroyBufferView);
    FN(vkCreateImage, icd_CreateImage);
    FN(vkDestroyImage, icd_DestroyImage);
    FN(vkGetImageMemoryRequirements, icd_GetImageMemoryRequirements);
    FN(vkGetImageMemoryRequirements2, icd_GetImageMemoryRequirements2);
    FN(vkGetImageMemoryRequirements2KHR, icd_GetImageMemoryRequirements2);
    FN(vkBindImageMemory, icd_BindImageMemory);
    FN(vkBindImageMemory2, icd_BindImageMemory2);
    FN(vkBindImageMemory2KHR, icd_BindImageMemory2);
    FN(vkGetImageSubresourceLayout, icd_GetImageSubresourceLayout);
    FN(vkCreateImageView, icd_CreateImageView);
    FN(vkDestroyImageView, icd_DestroyImageView);
    FN(vkCreateSampler, icd_CreateSampler);
    FN(vkDestroySampler, icd_DestroySampler);
    FN(vkCreateShaderModule, icd_CreateShaderModule);
    FN(vkDestroyShaderModule, icd_DestroyShaderModule);
    FN(vkCreateDescriptorSetLayout, icd_CreateDescriptorSetLayout);
    FN(vkDestroyDescriptorSetLayout, icd_DestroyDescriptorSetLayout);
    FN(vkGetDescriptorSetLayoutSupport, icd_GetDescriptorSetLayoutSupport);
    FN(vkGetDescriptorSetLayoutSupportKHR, icd_GetDescriptorSetLayoutSupport);
    FN(vkCreatePipelineLayout, icd_CreatePipelineLayout);
    FN(vkDestroyPipelineLayout, icd_DestroyPipelineLayout);
    FN(vkCreateDescriptorPool, icd_CreateDescriptorPool);
    FN(vkDestroyDescriptorPool, icd_DestroyDescriptorPool);
    FN(vkResetDescriptorPool, icd_ResetDescriptorPool);
    FN(vkAllocateDescriptorSets, icd_AllocateDescriptorSets);
    FN(vkFreeDescriptorSets, icd_FreeDescriptorSets);
    FN(vkUpdateDescriptorSets, icd_UpdateDescriptorSets);
    FN(vkCreateDescriptorUpdateTemplate, icd_CreateDescriptorUpdateTemplate);
    FN(vkCreateDescriptorUpdateTemplateKHR, icd_CreateDescriptorUpdateTemplate);
    FN(vkDestroyDescriptorUpdateTemplate, icd_DestroyDescriptorUpdateTemplate);
    FN(vkDestroyDescriptorUpdateTemplateKHR, icd_DestroyDescriptorUpdateTemplate);
    FN(vkUpdateDescriptorSetWithTemplate, icd_UpdateDescriptorSetWithTemplate);
    FN(vkUpdateDescriptorSetWithTemplateKHR, icd_UpdateDescriptorSetWithTemplate);
    FN(vkCmdPushDescriptorSetKHR, icd_CmdPushDescriptorSetKHR);
    FN(vkCmdPushDescriptorSetWithTemplateKHR, icd_CmdPushDescriptorSetWithTemplateKHR);
    FN(vkCreateRenderPass, icd_CreateRenderPass);
    FN(vkCreateRenderPass2, icd_CreateRenderPass2);
    FN(vkCreateRenderPass2KHR, icd_CreateRenderPass2);
    FN(vkDestroyRenderPass, icd_DestroyRenderPass);
    FN(vkGetRenderAreaGranularity, icd_GetRenderAreaGranularity);
    FN(vkCreateFramebuffer, icd_CreateFramebuffer);
    FN(vkDestroyFramebuffer, icd_DestroyFramebuffer);
    FN(vkCreatePipelineCache, icd_CreatePipelineCache);
    FN(vkDestroyPipelineCache, icd_DestroyPipelineCache);
    FN(vkGetPipelineCacheData, icd_GetPipelineCacheData);
    FN(vkMergePipelineCaches, icd_MergePipelineCaches);
    FN(vkCreateGraphicsPipelines, icd_CreateGraphicsPipelines);
    FN(vkCreateComputePipelines, icd_CreateComputePipelines);
    FN(vkDestroyPipeline, icd_DestroyPipeline);
    FN(vkCreateCommandPool, icd_CreateCommandPool);
    FN(vkDestroyCommandPool, icd_DestroyCommandPool);
    FN(vkResetCommandPool, icd_ResetCommandPool);
    FN(vkTrimCommandPool, icd_TrimCommandPool);
    FN(vkTrimCommandPoolKHR, icd_TrimCommandPool);
    FN(vkGetDeviceGroupPeerMemoryFeatures, icd_GetDeviceGroupPeerMemoryFeatures);
    FN(vkGetDeviceGroupPeerMemoryFeaturesKHR, icd_GetDeviceGroupPeerMemoryFeatures);
    FN(vkAllocateCommandBuffers, icd_AllocateCommandBuffers);
    FN(vkFreeCommandBuffers, icd_FreeCommandBuffers);
    FN(vkBeginCommandBuffer, icd_BeginCommandBuffer);
    FN(vkEndCommandBuffer, icd_EndCommandBuffer);
    FN(vkResetCommandBuffer, icd_ResetCommandBuffer);
    FN(vkCreateFence, icd_CreateFence);
    FN(vkDestroyFence, icd_DestroyFence);
    FN(vkWaitForFences, icd_WaitForFences);
    FN(vkResetFences, icd_ResetFences);
    FN(vkGetFenceStatus, icd_GetFenceStatus);
    FN(vkCreateSemaphore, icd_CreateSemaphore);
    FN(vkDestroySemaphore, icd_DestroySemaphore);
    FN(vkGetSemaphoreCounterValue, icd_GetSemaphoreCounterValue);
    FN(vkGetSemaphoreCounterValueKHR, icd_GetSemaphoreCounterValue);
    FN(vkWaitSemaphores, icd_WaitSemaphores);
    FN(vkWaitSemaphoresKHR, icd_WaitSemaphores);
    FN(vkSignalSemaphore, icd_SignalSemaphore);
    FN(vkSignalSemaphoreKHR, icd_SignalSemaphore);
    FN(vkCreateEvent, icd_CreateEvent);
    FN(vkDestroyEvent, icd_DestroyEvent);
    FN(vkGetEventStatus, icd_GetEventStatus);
    FN(vkSetEvent, icd_SetEvent);
    FN(vkResetEvent, icd_ResetEvent);
    FN(vkCreateQueryPool, icd_CreateQueryPool);
    FN(vkDestroyQueryPool, icd_DestroyQueryPool);
    FN(vkGetQueryPoolResults, icd_GetQueryPoolResults);
    FN(vkResetQueryPool, icd_ResetQueryPool);
    FN(vkResetQueryPoolEXT, icd_ResetQueryPool);
    FN(vkQueueSubmit, icd_QueueSubmit);
    FN(vkQueueSubmit2, icd_QueueSubmit2);
    FN(vkQueueSubmit2KHR, icd_QueueSubmit2);
    FN(vkCreatePrivateDataSlot, icd_CreatePrivateDataSlot);
    FN(vkCreatePrivateDataSlotEXT, icd_CreatePrivateDataSlot);
    FN(vkDestroyPrivateDataSlot, icd_DestroyPrivateDataSlot);
    FN(vkDestroyPrivateDataSlotEXT, icd_DestroyPrivateDataSlot);
    FN(vkSetPrivateData, icd_SetPrivateData);
    FN(vkSetPrivateDataEXT, icd_SetPrivateData);
    FN(vkGetPrivateData, icd_GetPrivateData);
    FN(vkGetPrivateDataEXT, icd_GetPrivateData);
    // Command buffer recording
    FN(vkCmdBeginRenderPass, icd_CmdBeginRenderPass);
    FN(vkCmdBeginRenderPass2, icd_CmdBeginRenderPass2);
    FN(vkCmdBeginRenderPass2KHR, icd_CmdBeginRenderPass2);
    FN(vkCmdNextSubpass, icd_CmdNextSubpass);
    FN(vkCmdNextSubpass2, icd_CmdNextSubpass2);
    FN(vkCmdNextSubpass2KHR, icd_CmdNextSubpass2);
    FN(vkCmdEndRenderPass, icd_CmdEndRenderPass);
    FN(vkCmdEndRenderPass2, icd_CmdEndRenderPass2);
    FN(vkCmdEndRenderPass2KHR, icd_CmdEndRenderPass2);
    FN(vkCmdBindPipeline, icd_CmdBindPipeline);
    FN(vkCmdBindVertexBuffers, icd_CmdBindVertexBuffers);
    FN(vkCmdBindVertexBuffers2, icd_CmdBindVertexBuffers2);
    FN(vkCmdBindVertexBuffers2EXT, icd_CmdBindVertexBuffers2);
    FN(vkCmdBindIndexBuffer, icd_CmdBindIndexBuffer);
    FN(vkCmdBindDescriptorSets, icd_CmdBindDescriptorSets);
    FN(vkCmdPushConstants, icd_CmdPushConstants);
    FN(vkCmdSetViewport, icd_CmdSetViewport);
    FN(vkCmdSetScissor, icd_CmdSetScissor);
    FN(vkCmdSetLineWidth, icd_CmdSetLineWidth);
    FN(vkCmdSetDepthBias, icd_CmdSetDepthBias);
    FN(vkCmdSetBlendConstants, icd_CmdSetBlendConstants);
    FN(vkCmdSetDepthBounds, icd_CmdSetDepthBounds);
    FN(vkCmdSetStencilCompareMask, icd_CmdSetStencilCompareMask);
    FN(vkCmdSetStencilWriteMask, icd_CmdSetStencilWriteMask);
    FN(vkCmdSetStencilReference, icd_CmdSetStencilReference);
    FN(vkCmdSetCullMode, icd_CmdSetCullMode);
    FN(vkCmdSetCullModeEXT, icd_CmdSetCullMode);
    FN(vkCmdSetFrontFace, icd_CmdSetFrontFace);
    FN(vkCmdSetFrontFaceEXT, icd_CmdSetFrontFace);
    FN(vkCmdSetPrimitiveTopology, icd_CmdSetPrimitiveTopology);
    FN(vkCmdSetPrimitiveTopologyEXT, icd_CmdSetPrimitiveTopology);
    FN(vkCmdSetViewportWithCount, icd_CmdSetViewportWithCount);
    FN(vkCmdSetViewportWithCountEXT, icd_CmdSetViewportWithCount);
    FN(vkCmdSetScissorWithCount, icd_CmdSetScissorWithCount);
    FN(vkCmdSetScissorWithCountEXT, icd_CmdSetScissorWithCount);
    FN(vkCmdSetDepthTestEnable, icd_CmdSetDepthTestEnable);
    FN(vkCmdSetDepthTestEnableEXT, icd_CmdSetDepthTestEnable);
    FN(vkCmdSetDepthWriteEnable, icd_CmdSetDepthWriteEnable);
    FN(vkCmdSetDepthWriteEnableEXT, icd_CmdSetDepthWriteEnable);
    FN(vkCmdSetDepthCompareOp, icd_CmdSetDepthCompareOp);
    FN(vkCmdSetDepthCompareOpEXT, icd_CmdSetDepthCompareOp);
    FN(vkCmdSetDepthBoundsTestEnable, icd_CmdSetDepthBoundsTestEnable);
    FN(vkCmdSetDepthBoundsTestEnableEXT, icd_CmdSetDepthBoundsTestEnable);
    FN(vkCmdSetStencilTestEnable, icd_CmdSetStencilTestEnable);
    FN(vkCmdSetStencilTestEnableEXT, icd_CmdSetStencilTestEnable);
    FN(vkCmdSetStencilOp, icd_CmdSetStencilOp);
    FN(vkCmdSetStencilOpEXT, icd_CmdSetStencilOp);
    FN(vkCmdSetLineStippleEXT, icd_CmdSetLineStipple);
    FN(vkCmdSetSampleLocationsEXT, icd_CmdSetSampleLocationsEXT);
    FN(vkCmdSetDeviceMask, icd_CmdSetDeviceMask);
    FN(vkCmdSetDeviceMaskKHR, icd_CmdSetDeviceMask);
    FN(vkCmdSetFragmentShadingRateKHR, icd_CmdSetFragmentShadingRateKHR);
    FN(vkCmdWriteTimestamp2, icd_CmdWriteTimestamp2);
    FN(vkCmdWriteTimestamp2KHR, icd_CmdWriteTimestamp2);
    FN(vkCmdDraw, icd_CmdDraw);
    FN(vkCmdDrawIndexed, icd_CmdDrawIndexed);
    FN(vkCmdDrawIndirect, icd_CmdDrawIndirect);
    FN(vkCmdDrawIndexedIndirect, icd_CmdDrawIndexedIndirect);
    FN(vkCmdDrawIndirectCount, icd_CmdDrawIndirectCount);
    FN(vkCmdDrawIndirectCountKHR, icd_CmdDrawIndirectCount);
    FN(vkCmdDrawIndexedIndirectCount, icd_CmdDrawIndexedIndirectCount);
    FN(vkCmdDrawIndexedIndirectCountKHR, icd_CmdDrawIndexedIndirectCount);
    FN(vkCmdDispatch, icd_CmdDispatch);
    FN(vkCmdDispatchBase, icd_CmdDispatchBase);
    FN(vkCmdDispatchBaseKHR, icd_CmdDispatchBase);
    FN(vkCmdDispatchIndirect, icd_CmdDispatchIndirect);
    FN(vkCmdCopyBuffer, icd_CmdCopyBuffer);
    FN(vkCmdCopyBuffer2, icd_CmdCopyBuffer2);
    FN(vkCmdCopyBuffer2KHR, icd_CmdCopyBuffer2);
    FN(vkCmdCopyImage, icd_CmdCopyImage);
    FN(vkCmdCopyImage2, icd_CmdCopyImage2);
    FN(vkCmdCopyImage2KHR, icd_CmdCopyImage2);
    FN(vkCmdBlitImage, icd_CmdBlitImage);
    FN(vkCmdBlitImage2, icd_CmdBlitImage2);
    FN(vkCmdBlitImage2KHR, icd_CmdBlitImage2);
    FN(vkCmdCopyBufferToImage, icd_CmdCopyBufferToImage);
    FN(vkCmdCopyBufferToImage2, icd_CmdCopyBufferToImage2);
    FN(vkCmdCopyBufferToImage2KHR, icd_CmdCopyBufferToImage2);
    FN(vkCmdCopyImageToBuffer, icd_CmdCopyImageToBuffer);
    FN(vkCmdCopyImageToBuffer2, icd_CmdCopyImageToBuffer2);
    FN(vkCmdCopyImageToBuffer2KHR, icd_CmdCopyImageToBuffer2);
    FN(vkCmdResolveImage, icd_CmdResolveImage);
    FN(vkCmdResolveImage2, icd_CmdResolveImage2);
    FN(vkCmdResolveImage2KHR, icd_CmdResolveImage2);
    FN(vkCmdClearColorImage, icd_CmdClearColorImage);
    FN(vkCmdClearDepthStencilImage, icd_CmdClearDepthStencilImage);
    FN(vkCmdClearAttachments, icd_CmdClearAttachments);
    FN(vkCmdFillBuffer, icd_CmdFillBuffer);
    FN(vkCmdUpdateBuffer, icd_CmdUpdateBuffer);
    FN(vkCmdPipelineBarrier, icd_CmdPipelineBarrier);
    FN(vkCmdPipelineBarrier2, icd_CmdPipelineBarrier2);
    FN(vkCmdPipelineBarrier2KHR, icd_CmdPipelineBarrier2);
    FN(vkCmdSetEvent, icd_CmdSetEvent);
    FN(vkCmdResetEvent, icd_CmdResetEvent);
    FN(vkCmdBeginQuery, icd_CmdBeginQuery);
    FN(vkCmdEndQuery, icd_CmdEndQuery);
    FN(vkCmdResetQueryPool, icd_CmdResetQueryPool);
    FN(vkCmdWriteTimestamp, icd_CmdWriteTimestamp);
    FN(vkCmdCopyQueryPoolResults, icd_CmdCopyQueryPoolResults);
    FN(vkCmdExecuteCommands, icd_CmdExecuteCommands);
    FN(vkCmdBindTransformFeedbackBuffersEXT, icd_CmdBindTransformFeedbackBuffersEXT);
    FN(vkCmdBeginTransformFeedbackEXT, icd_CmdBeginTransformFeedbackEXT);
    FN(vkCmdEndTransformFeedbackEXT, icd_CmdEndTransformFeedbackEXT);
    FN(vkCmdBeginQueryIndexedEXT, icd_CmdBeginQueryIndexedEXT);
    FN(vkCmdEndQueryIndexedEXT, icd_CmdEndQueryIndexedEXT);
    FN(vkCmdDrawIndirectByteCountEXT, icd_CmdDrawIndirectByteCountEXT);
#undef FN
    return NULL;
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL icd_GetDeviceProcAddr(VkDevice device, const char *pName) {
    (void)device;
    if (!pName) return NULL;
    if (strcmp(pName, "vkGetDeviceProcAddr") == 0) return (PFN_vkVoidFunction)icd_GetDeviceProcAddr;
    PFN_vkVoidFunction fn = lookup_device_fn(pName);
    if (!fn && g_icd_debug) fprintf(stderr, "[orchestella-vk-icd] unimplemented device proc: %s\n", pName);
    return fn;
}

ICD_EXPORT VKAPI_ATTR VkResult VKAPI_CALL vk_icdNegotiateLoaderICDInterfaceVersion(uint32_t *pSupportedVersion) {
    if (*pSupportedVersion > 5) *pSupportedVersion = 5;
    return VK_SUCCESS;
}

ICD_EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetPhysicalDeviceProcAddr(VkInstance instance, const char *pName) {
    (void)instance;
    if (!pName) return NULL;
#define FN(n, impl) if (strcmp(pName, #n) == 0) return (PFN_vkVoidFunction)impl
    FN(vkGetPhysicalDeviceProperties, icd_GetPhysicalDeviceProperties);
    FN(vkGetPhysicalDeviceProperties2, icd_GetPhysicalDeviceProperties2);
    FN(vkGetPhysicalDeviceProperties2KHR, icd_GetPhysicalDeviceProperties2);
    FN(vkGetPhysicalDeviceFeatures, icd_GetPhysicalDeviceFeatures);
    FN(vkGetPhysicalDeviceFeatures2, icd_GetPhysicalDeviceFeatures2);
    FN(vkGetPhysicalDeviceFeatures2KHR, icd_GetPhysicalDeviceFeatures2);
    FN(vkGetPhysicalDeviceQueueFamilyProperties, icd_GetPhysicalDeviceQueueFamilyProperties);
    FN(vkGetPhysicalDeviceQueueFamilyProperties2, icd_GetPhysicalDeviceQueueFamilyProperties2);
    FN(vkGetPhysicalDeviceQueueFamilyProperties2KHR, icd_GetPhysicalDeviceQueueFamilyProperties2);
    FN(vkGetPhysicalDeviceMemoryProperties, icd_GetPhysicalDeviceMemoryProperties);
    FN(vkGetPhysicalDeviceMemoryProperties2, icd_GetPhysicalDeviceMemoryProperties2);
    FN(vkGetPhysicalDeviceMemoryProperties2KHR, icd_GetPhysicalDeviceMemoryProperties2);
    FN(vkEnumerateDeviceExtensionProperties, icd_EnumerateDeviceExtensionProperties);
    FN(vkGetPhysicalDeviceFormatProperties, icd_GetPhysicalDeviceFormatProperties);
    FN(vkGetPhysicalDeviceFormatProperties2, icd_GetPhysicalDeviceFormatProperties2);
    FN(vkGetPhysicalDeviceFormatProperties2KHR, icd_GetPhysicalDeviceFormatProperties2);
    FN(vkGetPhysicalDeviceImageFormatProperties, icd_GetPhysicalDeviceImageFormatProperties);
    FN(vkGetPhysicalDeviceImageFormatProperties2, icd_GetPhysicalDeviceImageFormatProperties2);
    FN(vkGetPhysicalDeviceImageFormatProperties2KHR, icd_GetPhysicalDeviceImageFormatProperties2);
    FN(vkGetPhysicalDeviceSparseImageFormatProperties, icd_GetPhysicalDeviceSparseImageFormatProperties);
    FN(vkGetPhysicalDeviceSparseImageFormatProperties2, icd_GetPhysicalDeviceSparseImageFormatProperties2);
    FN(vkGetPhysicalDeviceSparseImageFormatProperties2KHR, icd_GetPhysicalDeviceSparseImageFormatProperties2);
    FN(vkGetPhysicalDeviceExternalBufferProperties, icd_GetPhysicalDeviceExternalBufferProperties);
    FN(vkGetPhysicalDeviceExternalBufferPropertiesKHR, icd_GetPhysicalDeviceExternalBufferProperties);
    FN(vkGetPhysicalDeviceExternalFenceProperties, icd_GetPhysicalDeviceExternalFenceProperties);
    FN(vkGetPhysicalDeviceExternalFencePropertiesKHR, icd_GetPhysicalDeviceExternalFenceProperties);
    FN(vkGetPhysicalDeviceExternalSemaphoreProperties, icd_GetPhysicalDeviceExternalSemaphoreProperties);
    FN(vkGetPhysicalDeviceExternalSemaphorePropertiesKHR, icd_GetPhysicalDeviceExternalSemaphoreProperties);
    FN(vkGetPhysicalDeviceMultisamplePropertiesEXT, icd_GetPhysicalDeviceMultisamplePropertiesEXT);
    FN(vkGetPhysicalDeviceToolProperties, icd_GetPhysicalDeviceToolProperties);
    FN(vkGetPhysicalDeviceToolPropertiesEXT, icd_GetPhysicalDeviceToolProperties);
    FN(vkGetPhysicalDeviceFragmentShadingRatesKHR, icd_GetPhysicalDeviceFragmentShadingRatesKHR);
    FN(vkCreateDevice, icd_CreateDevice);
#undef FN
    if (g_icd_debug) fprintf(stderr, "[orchestella-vk-icd] unimplemented physdev proc: %s\n", pName);
    return NULL;
}

ICD_EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetInstanceProcAddr(VkInstance instance, const char *pName) {
    if (!pName) return NULL;
#define FN(n, impl) if (strcmp(pName, #n) == 0) return (PFN_vkVoidFunction)impl
    FN(vkGetInstanceProcAddr, vk_icdGetInstanceProcAddr);
    FN(vkEnumerateInstanceVersion, icd_EnumerateInstanceVersion);
    FN(vkEnumerateInstanceExtensionProperties, icd_EnumerateInstanceExtensionProperties);
    FN(vkCreateInstance, icd_CreateInstance);
    if (!instance) return NULL;
    FN(vkDestroyInstance, icd_DestroyInstance);
    FN(vkEnumeratePhysicalDevices, icd_EnumeratePhysicalDevices);
    FN(vkEnumeratePhysicalDeviceGroups, icd_EnumeratePhysicalDeviceGroups);
    FN(vkEnumeratePhysicalDeviceGroupsKHR, icd_EnumeratePhysicalDeviceGroups);
    FN(vkGetDeviceProcAddr, icd_GetDeviceProcAddr);
#undef FN
    PFN_vkVoidFunction pd_fn = vk_icdGetPhysicalDeviceProcAddr(instance, pName);
    if (pd_fn) return pd_fn;
    PFN_vkVoidFunction dev_fn = lookup_device_fn(pName);
    if (dev_fn) return dev_fn;
    if (g_icd_debug) fprintf(stderr, "[orchestella-vk-icd] unimplemented instance proc: %s\n", pName);
    return NULL;
}
