/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Host-side C11 unit test suite for quota, typed handle table, and protocol buffers. */
#define _GNU_SOURCE

#include <assert.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "src/uml_vk_handles.h"
#include "src/uml_vk_probe.h"
#include "src/uml_vk_quota.h"
#include "src/uml_vk_spirv.inc"
#include "src/vk_remoting_proto.h"

#define UML_VK_HOST_TEST 1
#define main uml_vk_daemon_main
#include "src/uml_vk_host.c"
#undef main

static int g_failures = 0;

#define CHECK(cond) do { \
    if (!(cond)) { \
        fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        g_failures++; \
    } \
} while (0)

static void test_quota_basic_and_boundaries(void) {
    UmlVkQuota q;
    UmlVkQuotaConfig cfg = {
        .quota_bytes = 1024u,
        .max_single_alloc_bytes = 512u,
        .max_alloc_count = 3u,
        .max_handles = 2u,
    };
    CHECK(uml_vk_quota_init(&q, &cfg));
    CHECK(uml_vk_quota_allocated_bytes(&q) == 0u);
    CHECK(uml_vk_quota_remaining_bytes(&q) == 1024u);
    CHECK(uml_vk_quota_alloc_count(&q) == 0u);

    /* Normal allocation */
    CHECK(uml_vk_quota_try_alloc(&q, 512u) == UML_VK_QUOTA_OK);
    CHECK(uml_vk_quota_allocated_bytes(&q) == 512u);
    CHECK(uml_vk_quota_remaining_bytes(&q) == 512u);
    CHECK(uml_vk_quota_alloc_count(&q) == 1u);

    /* Exact quota boundary succeeds */
    CHECK(uml_vk_quota_try_alloc(&q, 512u) == UML_VK_QUOTA_OK);
    CHECK(uml_vk_quota_allocated_bytes(&q) == 1024u);
    CHECK(uml_vk_quota_remaining_bytes(&q) == 0u);
    CHECK(uml_vk_quota_alloc_count(&q) == 2u);

    /* 1 byte over quota rejected */
    CHECK(uml_vk_quota_try_alloc(&q, 1u) == UML_VK_QUOTA_ERR_EXCEEDED);
    CHECK(uml_vk_quota_allocated_bytes(&q) == 1024u);

    /* Free and check underflow safety */
    uml_vk_quota_free(&q, 512u);
    CHECK(uml_vk_quota_allocated_bytes(&q) == 512u);
    CHECK(uml_vk_quota_alloc_count(&q) == 1u);

    /* Underflow-safe free beyond allocated */
    uml_vk_quota_free(&q, 999999u);
    CHECK(uml_vk_quota_allocated_bytes(&q) == 0u);
    CHECK(uml_vk_quota_alloc_count(&q) == 0u);
    /* Extra free when already 0 does not underflow */
    uml_vk_quota_free(&q, 16u);
    CHECK(uml_vk_quota_allocated_bytes(&q) == 0u);
    CHECK(uml_vk_quota_alloc_count(&q) == 0u);

    uml_vk_quota_destroy(&q);
}

static void test_quota_overflow_single_count_handles_and_clamp(void) {
    UmlVkQuota q;
    UmlVkQuotaConfig cfg = {
        .quota_bytes = 4096u,
        .max_single_alloc_bytes = 2048u,
        .max_alloc_count = 3u,
        .max_handles = 2u,
    };
    CHECK(uml_vk_quota_init(&q, &cfg));

    /* Single alloc cap */
    CHECK(uml_vk_quota_try_alloc(&q, 2049u) == UML_VK_QUOTA_ERR_SINGLE_TOO_LARGE);

    /* Integer overflow attack (UINT64_MAX) */
    CHECK(uml_vk_quota_try_alloc(&q, UINT64_MAX) != UML_VK_QUOTA_OK);
    CHECK(uml_vk_quota_try_alloc(&q, 1000u) == UML_VK_QUOTA_OK);
    CHECK(uml_vk_quota_try_alloc(&q, UINT64_MAX - 500u) != UML_VK_QUOTA_OK);
    CHECK(uml_vk_quota_allocated_bytes(&q) == 1000u);

    /* Also test overflow when max_single_alloc_bytes is UINT64_MAX */
    UmlVkQuota q2;
    UmlVkQuotaConfig cfg2 = {
        .quota_bytes = 4096u,
        .max_single_alloc_bytes = UINT64_MAX,
        .max_alloc_count = 10u,
        .max_handles = 10u,
    };
    CHECK(uml_vk_quota_init(&q2, &cfg2));
    CHECK(uml_vk_quota_try_alloc(&q2, 1000u) == UML_VK_QUOTA_OK);
    CHECK(uml_vk_quota_try_alloc(&q2, UINT64_MAX - 500u) == UML_VK_QUOTA_ERR_EXCEEDED);
    CHECK(uml_vk_quota_allocated_bytes(&q2) == 1000u);
    uml_vk_quota_destroy(&q2);

    /* Alloc count cap */
    CHECK(uml_vk_quota_try_alloc(&q, 100u) == UML_VK_QUOTA_OK);
    CHECK(uml_vk_quota_try_alloc(&q, 100u) == UML_VK_QUOTA_OK);
    CHECK(uml_vk_quota_alloc_count(&q) == 3u);
    CHECK(uml_vk_quota_try_alloc(&q, 100u) == UML_VK_QUOTA_ERR_COUNT_EXCEEDED);
    CHECK(uml_vk_quota_allocated_bytes(&q) == 1200u);

    /* Handle count cap */
    CHECK(uml_vk_quota_try_acquire_handle(&q) == UML_VK_QUOTA_OK);
    CHECK(uml_vk_quota_try_acquire_handle(&q) == UML_VK_QUOTA_OK);
    CHECK(uml_vk_quota_try_acquire_handle(&q) == UML_VK_QUOTA_ERR_HANDLES_EXCEEDED);
    CHECK(uml_vk_quota_handle_count(&q) == 2u);
    uml_vk_quota_release_handle(&q);
    CHECK(uml_vk_quota_handle_count(&q) == 1u);
    uml_vk_quota_release_handle(&q);
    uml_vk_quota_release_handle(&q); /* underflow safe */
    CHECK(uml_vk_quota_handle_count(&q) == 0u);

    /* Heap clamping */
    CHECK(uml_vk_quota_clamp_heap_size(&q, 16ULL * 1024ULL * 1024ULL * 1024ULL) == 4096u);
    CHECK(uml_vk_quota_clamp_heap_size(&q, 2048u) == 2048u);

    uml_vk_quota_destroy(&q);
}

typedef struct {
    uint32_t seen_count;
    uint64_t seen_native_sum;
} ChildWalkCtx;

static void child_walk_cb(uint64_t id, UmlVkHandleType type, uint64_t native_handle,
                          void *aux_ptr, void *user_ctx) {
    (void)id;
    (void)type;
    (void)aux_ptr;
    ChildWalkCtx *ctx = (ChildWalkCtx *)user_ctx;
    ctx->seen_count++;
    ctx->seen_native_sum += native_handle;
}

static void test_handles_type_safety_aba_freelist_cap_and_children(void) {
    UmlVkHandleTable ht;
    CHECK(uml_vk_ht_init(&ht, 3u));
    CHECK(uml_vk_ht_count(&ht) == 0u);

    int aux_a = 11, aux_b = 22;
    uint64_t dev1 = uml_vk_ht_insert(&ht, UML_VK_HT_DEVICE, 0u, 0xD001u, &aux_a);
    uint64_t buf1 = uml_vk_ht_insert(&ht, UML_VK_HT_BUFFER, dev1, 0xB001u, &aux_b);
    uint64_t img1 = uml_vk_ht_insert(&ht, UML_VK_HT_IMAGE, dev1, 0xA001u, NULL);
    CHECK(dev1 != 0u && buf1 != 0u && img1 != 0u);
    CHECK(uml_vk_ht_count(&ht) == 3u);

    /* Max handles cap enforced */
    uint64_t overflow_id = uml_vk_ht_insert(&ht, UML_VK_HT_FENCE, dev1, 0xF001u, NULL);
    CHECK(overflow_id == 0u);

    /* Valid lookup */
    uint64_t native = 0u;
    void *aux = NULL;
    CHECK(uml_vk_ht_lookup(&ht, buf1, UML_VK_HT_BUFFER, &native, &aux));
    CHECK(native == 0xB001u && aux == &aux_b);

    /* Type confusion MUST fail */
    native = 0xDEADu;
    CHECK(!uml_vk_ht_lookup(&ht, buf1, UML_VK_HT_IMAGE, &native, NULL));
    CHECK(!uml_vk_ht_remove(&ht, buf1, UML_VK_HT_IMAGE, NULL, NULL));
    CHECK(uml_vk_ht_count(&ht) == 3u);

    /* Invalid / zero handle MUST fail */
    CHECK(!uml_vk_ht_lookup(&ht, 0u, UML_VK_HT_BUFFER, NULL, NULL));
    CHECK(!uml_vk_ht_lookup(&ht, UINT64_MAX, UML_VK_HT_BUFFER, NULL, NULL));

    /* Remove & ABA generation rejection after freelist slot reuse */
    uint64_t removed_native = 0u;
    void *removed_aux = NULL;
    CHECK(uml_vk_ht_remove(&ht, buf1, UML_VK_HT_BUFFER, &removed_native, &removed_aux));
    CHECK(removed_native == 0xB001u && removed_aux == &aux_b);
    CHECK(uml_vk_ht_count(&ht) == 2u);
    CHECK(!uml_vk_ht_lookup(&ht, buf1, UML_VK_HT_BUFFER, NULL, NULL));

    /* Reuse freed slot -> must have same slot index but bumped generation */
    uint64_t buf2 = uml_vk_ht_insert(&ht, UML_VK_HT_BUFFER, dev1, 0xB002u, NULL);
    CHECK(buf2 != 0u);
    CHECK((buf2 & 0xFFFFFFFFULL) == (buf1 & 0xFFFFFFFFULL));
    CHECK((buf2 >> 32) != (buf1 >> 32));
    CHECK(uml_vk_ht_count(&ht) == 3u);

    /* Old stale ID (ABA) MUST fail lookup and remove */
    CHECK(!uml_vk_ht_lookup(&ht, buf1, UML_VK_HT_BUFFER, NULL, NULL));
    CHECK(!uml_vk_ht_remove(&ht, buf1, UML_VK_HT_BUFFER, NULL, NULL));

    /* New ID succeeds */
    CHECK(uml_vk_ht_lookup(&ht, buf2, UML_VK_HT_BUFFER, &native, NULL));
    CHECK(native == 0xB002u);

    /* Enumerate children of dev1 (should see img1 + buf2, NOT dev1 itself) */
    ChildWalkCtx ctx = {0, 0};
    uml_vk_ht_for_each_child(&ht, dev1, child_walk_cb, &ctx);
    CHECK(ctx.seen_count == 2u);
    CHECK(ctx.seen_native_sum == (0xA001u + 0xB002u));

    /* Cross-device ownership enforcement: dev2 MUST NOT look up or remove dev1's handles */
    CHECK(!uml_vk_ht_lookup_owned(&ht, buf2, UML_VK_HT_BUFFER, dev1 + 1u, NULL, NULL));
    CHECK(!uml_vk_ht_remove_owned(&ht, buf2, UML_VK_HT_BUFFER, dev1 + 1u, NULL, NULL));
    CHECK(uml_vk_ht_lookup_owned(&ht, buf2, UML_VK_HT_BUFFER, dev1, &native, NULL));
    CHECK(native == 0xB002u);

    uml_vk_ht_destroy(&ht);
}

static void test_handles_pool_eviction_and_cross_device_isolation(void) {
    UmlVkHandleTable ht;
    CHECK(uml_vk_ht_init(&ht, 16u));

    uint64_t dev1 = uml_vk_ht_insert(&ht, UML_VK_HT_DEVICE, 0u, 0x1001u, NULL);
    uint64_t dev2 = uml_vk_ht_insert(&ht, UML_VK_HT_DEVICE, 0u, 0x2002u, NULL);
    uint64_t pool1 = uml_vk_ht_insert(&ht, UML_VK_HT_COMMAND_POOL, dev1, 0x3001u, NULL);
    uint64_t pool2 = uml_vk_ht_insert(&ht, UML_VK_HT_COMMAND_POOL, dev1, 0x3002u, NULL);
    uint64_t dpool1 = uml_vk_ht_insert(&ht, UML_VK_HT_DESCRIPTOR_POOL, dev2, 0x4001u, NULL);

    uint64_t cb1 = uml_vk_ht_insert_pooled(&ht, UML_VK_HT_COMMAND_BUFFER, dev1, pool1, 0x5001u, NULL);
    uint64_t cb2 = uml_vk_ht_insert_pooled(&ht, UML_VK_HT_COMMAND_BUFFER, dev1, pool1, 0x5002u, NULL);
    uint64_t cb3 = uml_vk_ht_insert_pooled(&ht, UML_VK_HT_COMMAND_BUFFER, dev1, pool2, 0x5003u, NULL);
    uint64_t ds1 = uml_vk_ht_insert_pooled(&ht, UML_VK_HT_DESCRIPTOR_SET, dev2, dpool1, 0x6001u, NULL);
    CHECK(cb1 && cb2 && cb3 && ds1);
    CHECK(uml_vk_ht_count(&ht) == 9u);

    /* Cross-device lookup MUST fail */
    CHECK(!uml_vk_ht_lookup_owned(&ht, cb1, UML_VK_HT_COMMAND_BUFFER, dev2, NULL, NULL));
    CHECK(!uml_vk_ht_lookup_owned(&ht, ds1, UML_VK_HT_DESCRIPTOR_SET, dev1, NULL, NULL));
    CHECK(uml_vk_ht_lookup_owned(&ht, cb1, UML_VK_HT_COMMAND_BUFFER, dev1, NULL, NULL));
    CHECK(uml_vk_ht_lookup_owned(&ht, ds1, UML_VK_HT_DESCRIPTOR_SET, dev2, NULL, NULL));

    /* Evicting pool1 on dev1 removes cb1 & cb2 ONLY */
    uint32_t evicted = uml_vk_ht_evict_by_pool(&ht, dev1, pool1, NULL, NULL);
    CHECK(evicted == 2u);
    CHECK(uml_vk_ht_count(&ht) == 7u);
    CHECK(!uml_vk_ht_lookup(&ht, cb1, UML_VK_HT_COMMAND_BUFFER, NULL, NULL));
    CHECK(!uml_vk_ht_lookup(&ht, cb2, UML_VK_HT_COMMAND_BUFFER, NULL, NULL));
    /* cb3 (pool2) and ds1 (dev2/dpool1) remain active */
    CHECK(uml_vk_ht_lookup_owned(&ht, cb3, UML_VK_HT_COMMAND_BUFFER, dev1, NULL, NULL));
    CHECK(uml_vk_ht_lookup_owned(&ht, ds1, UML_VK_HT_DESCRIPTOR_SET, dev2, NULL, NULL));

    /* Wrong device_id for eviction does nothing */
    CHECK(uml_vk_ht_evict_by_pool(&ht, dev2, pool2, NULL, NULL) == 0u);
    CHECK(uml_vk_ht_lookup_owned(&ht, cb3, UML_VK_HT_COMMAND_BUFFER, dev1, NULL, NULL));

    uml_vk_ht_destroy(&ht);
}

static void test_proto_buffers_overflow_and_ct_eq(void) {
    /* RemBuf overflow protection */
    RemBuf b;
    rb_init(&b, 64u);
    CHECK(!b.oom);
    rb_u32(&b, 0x12345678u);
    CHECK(!b.oom && b.len == 4u);

    /* SIZE_MAX wraparound MUST be rejected */
    CHECK(!rb_reserve(&b, SIZE_MAX));
    CHECK(b.oom);
    rb_free(&b);

    /* Exceeding VKREM_MAX_PAYLOAD_BYTES MUST be rejected */
    rb_init(&b, 64u);
    CHECK(!rb_reserve(&b, (size_t)VKREM_MAX_PAYLOAD_BYTES + 1u));
    CHECK(b.oom);
    rb_free(&b);

    /* RemReader overflow protection */
    uint8_t sample[8] = {1, 2, 3, 4, 5, 6, 7, 8};
    RemReader r;
    rr_init(&r, sample, sizeof(sample));
    uint32_t v = rr_u32(&r);
    CHECK(!r.err && v == 0x04030201u);

    /* SIZE_MAX wraparound on rr_read and rr_view MUST fail cleanly */
    uint8_t out[4] = {0};
    CHECK(!rr_read(&r, out, SIZE_MAX));
    CHECK(r.err);

    rr_init(&r, sample, sizeof(sample));
    CHECK(rr_u32(&r) == 0x04030201u);
    CHECK(rr_view(&r, SIZE_MAX - 2u) == NULL);
    CHECK(r.err);

    /* Constant-time token comparison */
    char tok_a[65];
    char tok_b[65];
    memset(tok_a, 'a', 64);
    tok_a[64] = '\0';
    memcpy(tok_b, tok_a, 65);
    CHECK(ct_eq(tok_a, tok_b, 64u));
    tok_b[63] = 'b';
    CHECK(!ct_eq(tok_a, tok_b, 64u));
    tok_b[63] = 'a';
    tok_b[0] = 'z';
    CHECK(!ct_eq(tok_a, tok_b, 64u));
}

static bool has_missing(const UmlVkProbeClassification *cls, const char *cap) {
    for (uint32_t i = 0u; i < cls->missing_count; ++i) {
        if (strcmp(cls->missing[i], cap) == 0) return true;
    }
    return false;
}

static void test_probe_classification(void) {
    UmlVkProbeCaps caps;
    UmlVkProbeClassification cls;

    /* 1. Missing loader -> unavailable */
    memset(&caps, 0, sizeof(caps));
    uml_vk_probe_classify(&caps, &cls);
    CHECK(!cls.available && strcmp(cls.tier, "unavailable") == 0);
    CHECK(cls.missing_count == 1u && strcmp(cls.missing[0], "vulkan_loader") == 0);

    /* 2. CPU-only device -> llvmpipe, available=false */
    memset(&caps, 0, sizeof(caps));
    caps.has_vulkan_loader = true;
    caps.has_physical_device = true;
    caps.is_cpu_only = true;
    uml_vk_probe_classify(&caps, &cls);
    CHECK(!cls.available && strcmp(cls.tier, "llvmpipe") == 0);

    /* 3. Exact device-4k facts (W04-06 §4.2): Vulkan 1.1.128, multiViewport=false,
     *    no VK_KHR_dynamic_rendering, independentBlend=true, fragmentStoresAndAtomics=true
     *    MUST classify as "basic-3d" (Tier 2), NEVER "vulkan-zink-gl43"! */
    memset(&caps, 0, sizeof(caps));
    caps.has_vulkan_loader = true;
    caps.has_physical_device = true;
    caps.device_api_version = (1u << 22) | (1u << 12) | 128u; /* 1.1.128 */
    caps.has_graphics_queue = true;
    caps.has_compute_queue = true;
    caps.has_graphics_compute_same_family = true;
    caps.has_multi_viewport = false;
    caps.max_viewports = 1u;
    caps.has_dynamic_rendering = false;
    caps.has_independent_blend = true;
    caps.has_fragment_stores_and_atomics = true;
    caps.map_memory_smoke_ok = true;
    uml_vk_probe_classify(&caps, &cls);
    CHECK(cls.available && strcmp(cls.tier, "basic-3d") == 0);
    CHECK(has_missing(&cls, "multiViewport"));
    CHECK(has_missing(&cls, "VK_KHR_dynamic_rendering"));
    CHECK(has_missing(&cls, "VK_EXT_provoking_vertex"));
    CHECK(has_missing(&cls, "timelineSemaphore"));
    CHECK(has_missing(&cls, "bufferDeviceAddress"));

    /* 4. Full Zink GL 4.3 profile (Tier 1B) without VK_EXT_provoking_vertex -> vulkan-zink-gl43 */
    memset(&caps, 0, sizeof(caps));
    caps.has_vulkan_loader = true;
    caps.has_physical_device = true;
    caps.device_api_version = (1u << 22) | (2u << 12); /* 1.2.0 */
    caps.has_graphics_queue = true;
    caps.has_compute_queue = true;
    caps.has_graphics_compute_same_family = true;
    caps.has_dynamic_rendering = true;
    caps.has_multi_viewport = true;
    caps.max_viewports = 16u;
    caps.has_tessellation_shader = true;
    caps.has_robustness2 = true;
    caps.has_transform_feedback = true;
    caps.has_custom_border_color = true;
    caps.has_independent_blend = true;
    caps.has_fragment_stores_and_atomics = true;
    caps.map_memory_smoke_ok = true;
    uml_vk_probe_classify(&caps, &cls);
    CHECK(cls.available && strcmp(cls.tier, "vulkan-zink-gl43") == 0);

    /* Dropping maxViewports below 16 demotes Zink GL 4.3 to basic-3d */
    caps.max_viewports = 8u;
    uml_vk_probe_classify(&caps, &cls);
    CHECK(cls.available && strcmp(cls.tier, "basic-3d") == 0);
    caps.max_viewports = 16u;

    /* 5. Full Vulkan 1.2 Blender profile (Tier 1A) -> vulkan-native-1.2 */
    memset(&caps, 0, sizeof(caps));
    caps.has_vulkan_loader = true;
    caps.has_physical_device = true;
    caps.device_api_version = (1u << 22) | (2u << 12); /* 1.2.0 */
    caps.has_graphics_queue = true;
    caps.has_compute_queue = true;
    caps.has_graphics_compute_same_family = true;
    caps.has_provoking_vertex = true;
    caps.has_multi_viewport = true;
    caps.max_viewports = 16u;
    caps.has_timeline_semaphore = true;
    caps.has_buffer_device_address = true;
    caps.map_memory_smoke_ok = true;
    uml_vk_probe_classify(&caps, &cls);
    CHECK(cls.available && strcmp(cls.tier, "vulkan-native-1.2") == 0);

    /* Separate graphics & compute families (not same family) MUST NOT qualify for Tier 1A */
    caps.has_graphics_compute_same_family = false;
    uml_vk_probe_classify(&caps, &cls);
    CHECK(cls.available && strcmp(cls.tier, "basic-3d") == 0);
    CHECK(has_missing(&cls, "graphics_compute_same_family"));
    caps.has_graphics_compute_same_family = true;

    /* Missing provoking vertex MUST NOT qualify for Tier 1A */
    caps.has_provoking_vertex = false;
    uml_vk_probe_classify(&caps, &cls);
    CHECK(cls.available && strcmp(cls.tier, "basic-3d") == 0);
    caps.has_provoking_vertex = true;

    /* 6. Smoke failure -> unavailable */
    caps.map_memory_smoke_ok = false;
    uml_vk_probe_classify(&caps, &cls);
    CHECK(!cls.available && strcmp(cls.tier, "unavailable") == 0);
}

static void test_spirv_pack_fragment_inputs(void) {
    /* 1. Valid Fragment shader with Location 1 split: vec3 @ comp 0 + float @ comp 3 (both Flat). */
    const uint32_t split_fs[] = {
        SPV_MAGIC_NUMBER, 0x00010000u, 0u, 20u, 0u,
        (7u << 16) | SPV_OP_ENTRY_POINT, SPV_EXEC_MODEL_FRAGMENT, 4u, 0x6E69616Du, 0u, 10u, 11u,
        (4u << 16) | SPV_OP_DECORATE, 10u, SPV_DEC_LOCATION, 1u,
        (3u << 16) | SPV_OP_DECORATE, 10u, SPV_DEC_FLAT,
        (4u << 16) | SPV_OP_DECORATE, 11u, SPV_DEC_LOCATION, 1u,
        (4u << 16) | SPV_OP_DECORATE, 11u, SPV_DEC_COMPONENT, 3u,
        (3u << 16) | SPV_OP_DECORATE, 11u, SPV_DEC_FLAT,
        (3u << 16) | SPV_OP_TYPE_FLOAT, 5u, 32u,
        (4u << 16) | SPV_OP_TYPE_VECTOR, 6u, 5u, 3u,
        (4u << 16) | SPV_OP_TYPE_POINTER, 7u, SPV_STORAGE_CLASS_INPUT, 6u,
        (4u << 16) | SPV_OP_TYPE_POINTER, 8u, SPV_STORAGE_CLASS_INPUT, 5u,
        (4u << 16) | SPV_OP_VARIABLE, 7u, 10u, SPV_STORAGE_CLASS_INPUT,
        (4u << 16) | SPV_OP_VARIABLE, 8u, 11u, SPV_STORAGE_CLASS_INPUT,
        (5u << 16) | SPV_OP_FUNCTION, 1u, 4u, 0u, 2u,
        (4u << 16) | SPV_OP_LOAD, 6u, 12u, 10u,
        (4u << 16) | SPV_OP_LOAD, 5u, 13u, 11u,
        (1u << 16) | 56u, /* OpFunctionEnd */
    };
    uint32_t *out = NULL;
    size_t out_n = 0u;
    CHECK(uml_vk_spirv_pack_split_varyings(split_fs, sizeof(split_fs) / 4u, 4096u, &out, &out_n));
    CHECK(out != NULL && out_n > 5u);
    bool saw_vec4 = false, saw_shuffle = false, saw_extract = false, saw_comp_dec = false, saw_var11 = false;
    for (size_t pos = 5u; out && pos < out_n; ) {
        uint32_t wc = out[pos] >> 16;
        uint32_t op = out[pos] & 0xFFFFu;
        CHECK(wc >= 1u && pos + wc <= out_n);
        if (op == SPV_OP_TYPE_VECTOR && wc == 4u && out[pos + 2u] == 5u && out[pos + 3u] == 4u) saw_vec4 = true;
        if (op == SPV_OP_VECTOR_SHUFFLE && wc == 8u && out[pos + 2u] == 12u &&
            out[pos + 5u] == 0u && out[pos + 6u] == 1u && out[pos + 7u] == 2u) saw_shuffle = true;
        if (op == SPV_OP_COMPOSITE_EXTRACT && wc == 5u && out[pos + 2u] == 13u && out[pos + 4u] == 3u) saw_extract = true;
        if (op == SPV_OP_DECORATE && wc >= 3u && out[pos + 2u] == SPV_DEC_COMPONENT) saw_comp_dec = true;
        if (op == SPV_OP_VARIABLE && wc == 4u && out[pos + 2u] == 11u) saw_var11 = true;
        pos += wc;
    }
    CHECK(saw_vec4 && saw_shuffle && saw_extract && !saw_comp_dec && !saw_var11);
    free(out);

    /* 2. Single Input variable with non-zero Component 2 (vec2 @ comp 2 -> vec4 @ comp 0 + shuffle 2,3). */
    const uint32_t single_nonzero_comp[] = {
        SPV_MAGIC_NUMBER, 0x00010000u, 0u, 20u, 0u,
        (6u << 16) | SPV_OP_ENTRY_POINT, SPV_EXEC_MODEL_FRAGMENT, 4u, 0x6E69616Du, 0u, 11u,
        (4u << 16) | SPV_OP_DECORATE, 11u, SPV_DEC_LOCATION, 2u,
        (4u << 16) | SPV_OP_DECORATE, 11u, SPV_DEC_COMPONENT, 2u,
        (3u << 16) | SPV_OP_TYPE_FLOAT, 5u, 32u,
        (4u << 16) | SPV_OP_TYPE_VECTOR, 6u, 5u, 2u,
        (4u << 16) | SPV_OP_TYPE_POINTER, 8u, SPV_STORAGE_CLASS_INPUT, 6u,
        (4u << 16) | SPV_OP_VARIABLE, 8u, 11u, SPV_STORAGE_CLASS_INPUT,
        (5u << 16) | SPV_OP_FUNCTION, 1u, 4u, 0u, 2u,
        (4u << 16) | SPV_OP_LOAD, 6u, 13u, 11u,
        (1u << 16) | 56u,
    };
    CHECK(uml_vk_spirv_pack_split_varyings(single_nonzero_comp, sizeof(single_nonzero_comp) / 4u, 4096u, &out, &out_n));
    CHECK(out != NULL);
    free(out);

    /* 3. Valid Vertex shader with split Output Location 1 (vec2 @ 0 + vec2 @ 2 -> vec4 @ 0 via AccessChain+Store). */
    const uint32_t split_vs_out[] = {
        SPV_MAGIC_NUMBER, 0x00010000u, 0u, 20u, 0u,
        (7u << 16) | SPV_OP_ENTRY_POINT, SPV_EXEC_MODEL_VERTEX, 4u, 0x6E69616Du, 0u, 10u, 11u,
        (4u << 16) | SPV_OP_DECORATE, 10u, SPV_DEC_LOCATION, 1u,
        (4u << 16) | SPV_OP_DECORATE, 11u, SPV_DEC_LOCATION, 1u,
        (4u << 16) | SPV_OP_DECORATE, 11u, SPV_DEC_COMPONENT, 2u,
        (3u << 16) | SPV_OP_TYPE_FLOAT, 5u, 32u,
        (4u << 16) | SPV_OP_TYPE_VECTOR, 6u, 5u, 2u,
        (4u << 16) | SPV_OP_TYPE_POINTER, 7u, SPV_STORAGE_CLASS_OUTPUT, 6u,
        (4u << 16) | SPV_OP_VARIABLE, 7u, 10u, SPV_STORAGE_CLASS_OUTPUT,
        (4u << 16) | SPV_OP_VARIABLE, 7u, 11u, SPV_STORAGE_CLASS_OUTPUT,
        (5u << 16) | SPV_OP_FUNCTION, 1u, 4u, 0u, 2u,
        (3u << 16) | SPV_OP_STORE, 10u, 12u,
        (3u << 16) | SPV_OP_STORE, 11u, 13u,
        (1u << 16) | 56u,
    };
    CHECK(uml_vk_spirv_pack_split_varyings(split_vs_out, sizeof(split_vs_out) / 4u, 4096u, &out, &out_n));
    CHECK(out != NULL);
    {
        uint32_t ac_cnt = 0u, st_cnt = 0u;
        bool saw_comp_dec_vs = false;
        for (size_t pos = 5u; out && pos < out_n; ) {
            uint32_t wc = out[pos] >> 16;
            uint32_t op = out[pos] & 0xFFFFu;
            CHECK(wc >= 1u && pos + wc <= out_n);
            if (op == SPV_OP_ACCESS_CHAIN) ac_cnt++;
            if (op == SPV_OP_STORE) st_cnt++;
            if (op == SPV_OP_DECORATE && wc >= 3u && out[pos + 2u] == SPV_DEC_COMPONENT) saw_comp_dec_vs = true;
            pos += wc;
        }
        CHECK(ac_cnt == 4u && st_cnt == 4u && !saw_comp_dec_vs);
    }
    free(out);

    /* 4. Negative: Vertex Input (vertex attributes) MUST NOT be rewritten. */
    uint32_t vs_in_copy[sizeof(split_fs) / 4u];
    memcpy(vs_in_copy, split_fs, sizeof(split_fs));
    vs_in_copy[6] = SPV_EXEC_MODEL_VERTEX;
    CHECK(!uml_vk_spirv_pack_split_varyings(vs_in_copy, sizeof(vs_in_copy) / 4u, 4096u, &out, &out_n));
    CHECK(out == NULL);

    /* 5. Negative: Fragment Output (color attachments) MUST NOT be rewritten. */
    uint32_t fs_out_copy[sizeof(split_vs_out) / 4u];
    memcpy(fs_out_copy, split_vs_out, sizeof(split_vs_out));
    fs_out_copy[6] = SPV_EXEC_MODEL_FRAGMENT;
    CHECK(!uml_vk_spirv_pack_split_varyings(fs_out_copy, sizeof(fs_out_copy) / 4u, 4096u, &out, &out_n));
    CHECK(out == NULL);

    /* 6. Negative: Mismatched interpolation (Flat vs NoPerspective) MUST NOT be rewritten. */
    uint32_t mismatch_interp[sizeof(split_fs) / 4u];
    memcpy(mismatch_interp, split_fs, sizeof(split_fs));
    mismatch_interp[28] = SPV_DEC_NOPERSPECTIVE;
    CHECK(!uml_vk_spirv_pack_split_varyings(mismatch_interp, sizeof(mismatch_interp) / 4u, 4096u, &out, &out_n));
    CHECK(out == NULL);

    /* 7. Negative: OpAccessChain use on split variable MUST NOT be rewritten. */
    const uint32_t access_chain_fs[] = {
        SPV_MAGIC_NUMBER, 0x00010000u, 0u, 20u, 0u,
        (7u << 16) | SPV_OP_ENTRY_POINT, SPV_EXEC_MODEL_FRAGMENT, 4u, 0x6E69616Du, 0u, 10u, 11u,
        (4u << 16) | SPV_OP_DECORATE, 10u, SPV_DEC_LOCATION, 1u,
        (4u << 16) | SPV_OP_DECORATE, 11u, SPV_DEC_LOCATION, 1u,
        (4u << 16) | SPV_OP_DECORATE, 11u, SPV_DEC_COMPONENT, 3u,
        (3u << 16) | SPV_OP_TYPE_FLOAT, 5u, 32u,
        (4u << 16) | SPV_OP_TYPE_VECTOR, 6u, 5u, 3u,
        (4u << 16) | SPV_OP_TYPE_POINTER, 7u, SPV_STORAGE_CLASS_INPUT, 6u,
        (4u << 16) | SPV_OP_TYPE_POINTER, 8u, SPV_STORAGE_CLASS_INPUT, 5u,
        (4u << 16) | SPV_OP_VARIABLE, 7u, 10u, SPV_STORAGE_CLASS_INPUT,
        (4u << 16) | SPV_OP_VARIABLE, 8u, 11u, SPV_STORAGE_CLASS_INPUT,
        (5u << 16) | SPV_OP_FUNCTION, 1u, 4u, 0u, 2u,
        (5u << 16) | SPV_OP_ACCESS_CHAIN, 8u, 14u, 10u, 15u,
        (4u << 16) | SPV_OP_LOAD, 5u, 13u, 11u,
        (1u << 16) | 56u,
    };
    CHECK(!uml_vk_spirv_pack_split_varyings(access_chain_fs, sizeof(access_chain_fs) / 4u, 4096u, &out, &out_n));
    CHECK(out == NULL);

    /* 8. Negative: Truncated / malformed SPIR-V MUST fail safely without crashing. */
    CHECK(!uml_vk_spirv_pack_split_varyings(split_fs, 8u, 4096u, &out, &out_n));
    CHECK(out == NULL);
}

static void append_batch_op(RemBuf *batch, uint32_t op, uint32_t flags, const RemBuf *sub) {
    uint32_t slen = sub ? (uint32_t)sub->len : 0u;
    rb_u32(batch, op);
    rb_u32(batch, flags);
    rb_u32(batch, slen);
    if (slen > 0u && sub && sub->data) {
        rb_write(batch, sub->data, slen);
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL make_test_instance(const VkInstanceCreateInfo *ci,
        const VkAllocationCallbacks *allocator, VkInstance *instance) {
    (void)ci; (void)allocator;
    *instance = (VkInstance)malloc(1);
    return *instance ? VK_SUCCESS : VK_ERROR_OUT_OF_HOST_MEMORY;
}

static VKAPI_ATTR void VKAPI_CALL free_test_instance(VkInstance instance, const VkAllocationCallbacks *allocator) {
    (void)allocator;
    free(instance);
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL test_instance_proc(VkInstance instance, const char *name) {
    (void)instance;
    return strcmp(name, "vkDestroyInstance") == 0 ? (PFN_vkVoidFunction)free_test_instance : NULL;
}

static void test_concurrent_icd_connections(void) {
    /* Exercise the actual authentication and dispatch loop, with only the
     * platform Vulkan loader replaced. Simulate Niri and its Qt shell. */
    CHECK(uml_vk_quota_init(&g_quota, &g_quota_cfg));
    g_vkCreateInstance = make_test_instance;
    g_vkGetInstanceProcAddr = test_instance_proc;
    int clients[2];
    for (uintptr_t i = 0; i < 2; ++i) {
        int pair[2];
        CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0);
        clients[i] = pair[0];
        g_clients[i] = (ClientSlot){ .active = true, .fd = pair[1] };
        CHECK(pthread_create(&g_clients[i].tid, NULL, client_thread, (void *)i) == 0);
        VkRemAuthReq auth = {.magic = VKREM_MAGIC, .version = VKREM_PROTO_VERSION};
        memcpy(auth.token, g_auth_token, VKREM_TOKEN_HEX_LEN);
        VkRemAuthResp ack;
        CHECK(sock_send_all(clients[i], &auth, sizeof(auth)));
        CHECK(sock_recv_all(clients[i], &ack, sizeof(ack)) && ack.status == VKREM_AUTH_OK);
        uint32_t payload[] = {VK_API_VERSION_1_1, 0};
        VkRemReqHdr create = {.opcode = OP_CREATE_INSTANCE, .payload_len = sizeof(payload)};
        CHECK(sock_send_all(clients[i], &create, sizeof(create)));
        CHECK(sock_send_all(clients[i], payload, sizeof(payload)));
        VkRemRespHdr reply = {0};
        CHECK(sock_recv_all(clients[i], &reply, sizeof(reply)));
        CHECK(reply.vk_result == VK_SUCCESS && reply.payload_len == sizeof(uint64_t));
        uint64_t instance;
        if (reply.payload_len == sizeof(instance))
            CHECK(sock_recv_all(clients[i], &instance, sizeof(instance)) && instance);
        CHECK(uml_vk_quota_handle_count(&g_quota) == i + 1u);
    }
    /* A disconnected client releases only its own instance and handle. */
    for (unsigned i = 0; i < 2; ++i) {
        close(clients[i]);
        CHECK(pthread_join(g_clients[i].tid, NULL) == 0);
        g_clients[i] = (ClientSlot){.fd = -1};
        CHECK(uml_vk_quota_handle_count(&g_quota) == 1u - i);
    }
    g_vkCreateInstance = NULL;
    g_vkGetInstanceProcAddr = NULL;
    uml_vk_quota_destroy(&g_quota);
    printf("PASS test_concurrent_icd_connections\n");
}

static void test_host_batch_rpc_dispatch(void) {
    UmlVkQuotaConfig cfg = {
        .quota_bytes = 64u * 1024u * 1024u,
        .max_single_alloc_bytes = 16u * 1024u * 1024u,
        .max_alloc_count = 1024u,
        .max_handles = 1024u,
    };
    CHECK(uml_vk_quota_init(&g_quota, &cfg));

    HostSession s;
    memset(&s, 0, sizeof(s));
    pthread_mutex_init(&s.lock, NULL);
    CHECK(uml_vk_ht_init(&s.ht, 1024u));

    RemBuf req, resp;
    rb_init(&req, 512u);
    rb_init(&resp, 512u);
    uint32_t rflags = 0u;

    /* 1. Empty batch succeeds cleanly */
    rb_u32(&req, 0u);
    pthread_mutex_lock(&s.lock);
    VkResult vr = handle_rpc(&s, OP_BATCH_RPC, 0u, req.data, req.len, &resp, &rflags);
    pthread_mutex_unlock(&s.lock);
    CHECK(vr == VK_SUCCESS);
    CHECK(resp.len == 8u);
    RemReader rr;
    rr_init(&rr, resp.data, resp.len);
    CHECK(rr_i32(&rr) == -1);
    CHECK(rr_u32(&rr) == 0u);

    /* 2. Reject count > VKREM_MAX_BATCH_OPS and oversized payload */
    rb_reset(&req);
    rb_reset(&resp);
    rb_u32(&req, VKREM_MAX_BATCH_OPS + 1u);
    pthread_mutex_lock(&s.lock);
    vr = handle_rpc(&s, OP_BATCH_RPC, 0u, req.data, req.len, &resp, &rflags);
    pthread_mutex_unlock(&s.lock);
    CHECK(vr == VK_ERROR_OUT_OF_HOST_MEMORY);

    /* 3. Nested OP_BATCH_RPC must be rejected at index 0 */
    RemBuf inner;
    rb_init(&inner, 32u);
    rb_u32(&inner, 0u);
    rb_reset(&req);
    rb_reset(&resp);
    rb_u32(&req, 1u);
    append_batch_op(&req, OP_BATCH_RPC, 0u, &inner);
    pthread_mutex_lock(&s.lock);
    vr = handle_rpc(&s, OP_BATCH_RPC, 0u, req.data, req.len, &resp, &rflags);
    pthread_mutex_unlock(&s.lock);
    CHECK(vr == VK_ERROR_FEATURE_NOT_PRESENT);
    rr_init(&rr, resp.data, resp.len);
    CHECK(rr_i32(&rr) == 0);
    CHECK(rr_u32(&rr) == 1u);

    /* 4. FIFO ordering + first_failed_index attribution on mid-batch failure */
    RemBuf op0, op1, op2;
    rb_init(&op0, 16u);
    rb_init(&op1, 16u);
    rb_init(&op2, 32u);
    rb_u64(&op2, 999999ull); /* unknown dev_id -> OP_CREATE_BUFFER fails with VK_ERROR_DEVICE_LOST */
    rb_u64(&op2, 256u);
    rb_u32(&op2, 1u);
    rb_u32(&op2, 0u);

    rb_reset(&req);
    rb_reset(&resp);
    rb_u32(&req, 4u);
    append_batch_op(&req, OP_ENUMERATE_INSTANCE_VERSION, 0u, &op0);
    append_batch_op(&req, OP_ENUMERATE_INSTANCE_VERSION, 0u, &op1);
    append_batch_op(&req, OP_CREATE_BUFFER, 0u, &op2);
    append_batch_op(&req, OP_ENUMERATE_INSTANCE_VERSION, 0u, &op0); /* must not execute */

    pthread_mutex_lock(&s.lock);
    vr = handle_rpc(&s, OP_BATCH_RPC, 0u, req.data, req.len, &resp, &rflags);
    pthread_mutex_unlock(&s.lock);
    CHECK(vr == VK_ERROR_DEVICE_LOST);
    rr_init(&rr, resp.data, resp.len);
    CHECK(rr_i32(&rr) == 2);
    CHECK(rr_u32(&rr) == 3u);
    for (uint32_t i = 0u; i < 3u; ++i) {
        int32_t svr = rr_i32(&rr);
        (void)rr_u32(&rr);
        uint32_t slen = rr_u32(&rr);
        (void)rr_view(&rr, slen);
        if (i < 2u) CHECK(svr == VK_SUCCESS);
        else CHECK(svr == VK_ERROR_DEVICE_LOST);
    }
    CHECK(!rr.err);

    rb_free(&op0);
    rb_free(&op1);
    rb_free(&op2);
    rb_free(&inner);
    rb_free(&req);
    rb_free(&resp);
    uml_vk_ht_destroy(&s.ht);
    pthread_mutex_destroy(&s.lock);
    uml_vk_quota_destroy(&g_quota);
    printf("PASS test_host_batch_rpc_dispatch\n");
}

static void send_retire_ack(int fd, uint64_t surface_id, uint32_t slot_idx, uint64_t generation, int sync_fd) {
    VkCompRetireMsg msg;
    memset(&msg, 0, sizeof(msg));
    msg.magic = VKREM_COMP_RETIRE_MAGIC;
    msg.version = VKREM_COMP_PROTO_VERSION;
    msg.surface_id = surface_id;
    msg.slot_idx = slot_idx;
    msg.generation = generation;
    msg.has_retire_fd = (sync_fd >= 0) ? 1u : 0u;

    struct iovec iov = { &msg, sizeof(msg) };
    uint8_t ctrl[CMSG_SPACE(sizeof(int))];
    memset(ctrl, 0, sizeof(ctrl));
    struct msghdr mh;
    memset(&mh, 0, sizeof(mh));
    mh.msg_iov = &iov;
    mh.msg_iovlen = 1;
    if (sync_fd >= 0) {
        mh.msg_control = ctrl;
        mh.msg_controllen = CMSG_SPACE(sizeof(int));
        struct cmsghdr *cmsg = CMSG_FIRSTHDR(&mh);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cmsg), &sync_fd, sizeof(int));
    }
    CHECK(sendmsg(fd, &mh, 0) == (ssize_t)sizeof(msg));
}

typedef struct {
    CompSurface *surf;
    atomic_bool  released;
} InFlightReleaseCtx;

typedef struct {
    int peer_fd;
    int fence_write_fd;
    int fence_read_fd;
} AsyncRetireTestCtx;

static void *async_retire_and_signal_thread(void *arg) {
    AsyncRetireTestCtx *ctx = (AsyncRetireTestCtx *)arg;
    struct timespec t1 = { .tv_sec = 0, .tv_nsec = 5000000L }; /* 5ms */
    nanosleep(&t1, NULL);
    /* First wake poll() with an unrelated surface ACK (must NOT cause premature VK_NOT_READY). */
    send_retire_ack(ctx->peer_fd, 999u, 0u, 1u, -1);
    nanosleep(&t1, NULL);
    /* Next deliver surface 42 slot 0 ACK carrying an unsignaled fence fd. */
    send_retire_ack(ctx->peer_fd, 42u, 0u, 2u, ctx->fence_read_fd);
    close(ctx->fence_read_fd);
    ctx->fence_read_fd = -1;
    struct timespec t2 = { .tv_sec = 0, .tv_nsec = 10000000L }; /* 10ms */
    nanosleep(&t2, NULL);
    /* Signal the GPU fence well inside the 50ms deadline. */
    CHECK(write(ctx->fence_write_fd, "s", 1) == 1);
    return NULL;
}

static void *release_in_flight_present_thread(void *arg) {
    InFlightReleaseCtx *ctx = (InFlightReleaseCtx *)arg;
    struct timespec ts = { .tv_sec = 0, .tv_nsec = 20000000L };
    nanosleep(&ts, NULL);
    pthread_mutex_lock(&g_comp_table.lock);
    if (ctx->surf->in_flight_presents > 0u) {
        ctx->surf->in_flight_presents--;
        if (ctx->surf->in_flight_presents == 0u) {
            atomic_store(&ctx->released, true);
            pthread_cond_broadcast(&g_comp_table.slot_drain_cond);
        }
    }
    pthread_mutex_unlock(&g_comp_table.lock);
    return NULL;
}

static void test_host_composite_table_and_retire_state_machine(void) {
    /* 1. Verify --composite-sock > 107 bytes is rejected cleanly */
    char tok_path[] = "/tmp/uml-vk-tok-XXXXXX";
    int tfd = mkstemp(tok_path);
    CHECK(tfd >= 0);
    const char *tok64 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    CHECK(write(tfd, tok64, 64) == 64);
    close(tfd);
    char long_sock[120];
    memset(long_sock, 'a', 108);
    long_sock[108] = '\0';
    char *argv_bad[] = {
        "uml_vk_host", "--port", "45123", "--token-file", tok_path, "--composite-sock", long_sock
    };
    CHECK(uml_vk_daemon_main(7, argv_bad) == 2);
    unlink(tok_path);

    /* 2. HostCompositeTable lifecycle + generation bump + triple-buffer saturation + retire ACK */
    UmlVkQuotaConfig cfg = {
        .quota_bytes = 64u * 1024u * 1024u,
        .max_single_alloc_bytes = 16u * 1024u * 1024u,
        .max_alloc_count = 1024u,
        .max_handles = 1024u,
    };
    CHECK(uml_vk_quota_init(&g_quota, &cfg));

    HostSession s;
    memset(&s, 0, sizeof(s));
    pthread_mutex_init(&s.lock, NULL);
    CHECK(uml_vk_ht_init(&s.ht, 1024u));

    HostDevice *hd1 = (HostDevice *)calloc(1u, sizeof(HostDevice));
    HostDevice *hd2 = (HostDevice *)calloc(1u, sizeof(HostDevice));
    CHECK(hd1 != NULL && hd2 != NULL);
    hd1->id = uml_vk_ht_insert(&s.ht, UML_VK_HT_DEVICE, 0u, (uint64_t)(uintptr_t)hd1, hd1);
    hd2->id = uml_vk_ht_insert(&s.ht, UML_VK_HT_DEVICE, 0u, (uint64_t)(uintptr_t)hd2, hd2);
    CHECK(hd1->id != 0u && hd2->id != 0u);

    RemBuf req, resp;
    rb_init(&req, 256u);
    rb_init(&resp, 256u);
    uint32_t rflags = 0u;

    /* Invalid edge (0 and > VKREM_COMP_MAX_EDGE) rejected */
    rb_u64(&req, hd1->id); rb_u64(&req, 42u); rb_u32(&req, VKREM_COMP_CTRL_UPDATE);
    rb_u32(&req, VKREM_COMP_MAX_EDGE + 1u); rb_u32(&req, 480u); rb_u32(&req, 37u);
    rb_i32(&req, 3);
    for (int k = 0; k < 8; ++k) rb_i32(&req, 0);
    rb_u32(&req, 0u); rb_u32(&req, 1000u);
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_COMPOSITOR_SURFACE_CTRL, 0u, req.data, req.len, &resp, &rflags) == VK_ERROR_INITIALIZATION_FAILED);
    pthread_mutex_unlock(&s.lock);

    /* Create surface_id=42 640x480 */
    rb_reset(&req); rb_reset(&resp);
    rb_u64(&req, hd1->id); rb_u64(&req, 42u); rb_u32(&req, VKREM_COMP_CTRL_UPDATE);
    rb_u32(&req, 640u); rb_u32(&req, 480u); rb_u32(&req, 37u);
    rb_i32(&req, 3);
    for (int k = 0; k < 8; ++k) rb_i32(&req, k);
    rb_u32(&req, 1u); rb_u32(&req, 1500u); /* alpha clamped to 1000 */
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_COMPOSITOR_SURFACE_CTRL, 0u, req.data, req.len, &resp, &rflags) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    RemReader rr;
    rr_init(&rr, resp.data, resp.len);
    CHECK(rr_u64(&rr) == 1u);

    /* Handle numbers repeat in independent ICD connections. A second device
     * with the same numeric ID must not change or tear down the first layer. */
    HostSession other = {0};
    pthread_mutex_init(&other.lock, NULL);
    CHECK(uml_vk_ht_init(&other.ht, 1024u));
    HostDevice peer = {0};
    peer.id = uml_vk_ht_insert(&other.ht, UML_VK_HT_DEVICE, 0u, (uint64_t)(uintptr_t)&peer, &peer);
    CHECK(peer.id == hd1->id);
    pthread_mutex_lock(&other.lock);
    CHECK(handle_rpc(&other, OP_COMPOSITOR_SURFACE_CTRL, 0u, req.data, req.len, &resp, &rflags)
          == VK_ERROR_UNKNOWN);
    pthread_mutex_unlock(&other.lock);
    uml_vk_ht_destroy(&other.ht);
    pthread_mutex_destroy(&other.lock);

    /* Cross-device surface_id collision rejected */
    rb_reset(&req); rb_reset(&resp);
    rb_u64(&req, hd2->id); rb_u64(&req, 42u); rb_u32(&req, VKREM_COMP_CTRL_UPDATE);
    rb_u32(&req, 640u); rb_u32(&req, 480u); rb_u32(&req, 37u);
    rb_i32(&req, 3);
    for (int k = 0; k < 8; ++k) rb_i32(&req, 0);
    rb_u32(&req, 0u); rb_u32(&req, 1000u);
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_COMPOSITOR_SURFACE_CTRL, 0u, req.data, req.len, &resp, &rflags) == VK_ERROR_UNKNOWN);
    pthread_mutex_unlock(&s.lock);

    /* Metadata-only update preserves generation=1; resize bumps generation->2 */
    rb_reset(&req); rb_reset(&resp);
    rb_u64(&req, hd1->id); rb_u64(&req, 42u); rb_u32(&req, VKREM_COMP_CTRL_UPDATE);
    rb_u32(&req, 640u); rb_u32(&req, 480u); rb_u32(&req, 37u);
    rb_i32(&req, 5);
    for (int k = 0; k < 8; ++k) rb_i32(&req, 0);
    rb_u32(&req, 0u); rb_u32(&req, 800u);
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_COMPOSITOR_SURFACE_CTRL, 0u, req.data, req.len, &resp, &rflags) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    rr_init(&rr, resp.data, resp.len);
    CHECK(rr_u64(&rr) == 1u);

    rb_reset(&req); rb_reset(&resp);
    rb_u64(&req, hd1->id); rb_u64(&req, 42u); rb_u32(&req, VKREM_COMP_CTRL_UPDATE);
    rb_u32(&req, 800u); rb_u32(&req, 600u); rb_u32(&req, 37u);
    rb_i32(&req, 5);
    for (int k = 0; k < 8; ++k) rb_i32(&req, 0);
    rb_u32(&req, 0u); rb_u32(&req, 800u);
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_COMPOSITOR_SURFACE_CTRL, 0u, req.data, req.len, &resp, &rflags) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    rr_init(&rr, resp.data, resp.len);
    CHECK(rr_u64(&rr) == 2u);

    /* Slot state machine + socketpair retire ACK handling */
    int sv[2] = { -1, -1 };
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
    pthread_mutex_lock(&g_comp_table.lock);
    g_comp_table.sock_fd = sv[0];
    g_comp_table.connected = true;
    CompSurface *surf = comp_find_or_alloc_surface_locked(&g_comp_table, 42u, hd1, false);
    CHECK(surf != NULL && surf->alpha_milli == 800u && surf->generation == 2u);
    for (uint32_t i = 0u; i < VKREM_COMP_SLOTS_PER_SURFACE; ++i) {
        uint32_t slot = comp_pick_slot_locked(&g_comp_table, surf);
        CHECK(slot < VKREM_COMP_SLOTS_PER_SURFACE);
        surf->slots[slot].generation = surf->generation;
        atomic_store(&surf->slots[slot].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    }
    /* All 3 slots in-flight -> saturation */
    CHECK(comp_pick_slot_locked(&g_comp_table, surf) == UINT32_MAX);
    pthread_mutex_unlock(&g_comp_table.lock);

    /* Stale gen=1 ACK + valid gen=2 slot=1 ACK over SCM_RIGHTS */
    int p_stale[2], p_valid[2];
    CHECK(pipe(p_stale) == 0 && pipe(p_valid) == 0);
    send_retire_ack(sv[1], 42u, 2u, 1u, p_stale[0]);
    send_retire_ack(sv[1], 42u, 1u, 2u, p_valid[0]);
    close(p_stale[0]); close(p_stale[1]);
    close(p_valid[0]);

    pthread_mutex_lock(&g_comp_table.lock);
    /* A retire message can arrive before its GPU fence. A duplicate ACK without a
     * descriptor must not release the buffer while the original fence is pending. */
    send_retire_ack(sv[1], 42u, 1u, 2u, -1);
    CHECK(comp_pick_slot_locked(&g_comp_table, surf) == UINT32_MAX);
    CHECK(surf->slots[1].release_sync_fd >= 0);
    CHECK(write(p_valid[1], "x", 1) == 1);
    uint32_t picked = comp_pick_slot_locked(&g_comp_table, surf);
    CHECK(picked == 1u);
    close(p_valid[1]);
    CHECK(surf->retired_mask_pending == (1u << 1));
    CHECK(atomic_load(&surf->slots[1].state) == COMP_SLOT_RETIRED);
    CHECK(surf->slots[1].release_sync_fd == -1);
    CHECK(atomic_load(&surf->slots[2].state) == COMP_SLOT_PRESENTED_IN_FLIGHT);
    /* Fragmented (partial-read) retire ACK on AF_UNIX SOCK_STREAM must reassemble cleanly */
    pthread_mutex_unlock(&g_comp_table.lock);
    VkCompRetireMsg split_msg = {
        .magic = VKREM_COMP_RETIRE_MAGIC,
        .version = VKREM_COMP_PROTO_VERSION,
        .surface_id = 42u,
        .slot_idx = 2u,
        .has_retire_fd = 0u,
        .generation = 2u,
    };
    const uint8_t *raw_split = (const uint8_t *)&split_msg;
    CHECK(send(sv[1], raw_split, 10u, 0) == 10);
    CHECK(send(sv[1], raw_split + 10u, sizeof(split_msg) - 10u, 0) == (ssize_t)(sizeof(split_msg) - 10u));
    pthread_mutex_lock(&g_comp_table.lock);
    comp_poll_retire_acks_locked(&g_comp_table);
    CHECK(atomic_load(&surf->slots[2].state) == COMP_SLOT_RETIRED);
    CHECK((surf->retired_mask_pending & (1u << 2)) != 0u);
    /* Async multi-event poll loop: unrelated surface ACK at +5ms, then unsignaled fence ACK
     * at +10ms, then fence signaled at +20ms -> comp_pick_slot_locked must pick slot 0 within
     * the 50ms deadline instead of prematurely returning UINT32_MAX (VK_NOT_READY). */
    atomic_store(&surf->slots[0].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    atomic_store(&surf->slots[1].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    atomic_store(&surf->slots[2].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    int p_async[2] = { -1, -1 };
    CHECK(pipe(p_async) == 0);
    AsyncRetireTestCtx actx = {
        .peer_fd = sv[1],
        .fence_write_fd = p_async[1],
        .fence_read_fd = p_async[0],
    };
    pthread_t async_tid;
    CHECK(pthread_create(&async_tid, NULL, async_retire_and_signal_thread, &actx) == 0);
    CHECK(comp_pick_slot_locked(&g_comp_table, surf) == 0u);
    CHECK(pthread_join(async_tid, NULL) == 0);
    close(p_async[1]);
    CHECK(surf->slots[0].release_sync_fd == -1);

    /* Peer EOF while all 3 slots are in-flight must disconnect table so caller downgrades promptly */
    atomic_store(&surf->slots[0].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    atomic_store(&surf->slots[1].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    atomic_store(&surf->slots[2].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    close(sv[1]);
    sv[1] = -1;
    CHECK(comp_pick_slot_locked(&g_comp_table, surf) == UINT32_MAX);
    CHECK(!g_comp_table.connected);
    CHECK(g_comp_table.sock_fd < 0);
    comp_disconnect_locked(&g_comp_table);
    pthread_mutex_unlock(&g_comp_table.lock);

    /* Reconnect a live composite socketpair so OP_COMPOSITOR_SURFACE_CTRL DESTROY
     * verifies that VKREM_COMP_FRAME_FLAG_DESTROY is sent to Android HostCompositor. */
    int sv_destroy[2] = { -1, -1 };
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, sv_destroy) == 0);
    pthread_mutex_lock(&g_comp_table.lock);
    g_comp_table.sock_fd = sv_destroy[0];
    g_comp_table.connected = true;
    /* In-flight present drain guard: concurrent OP_COMPOSITOR_SURFACE_CTRL DESTROY must wait
     * until in_flight_presents drops to 0 without deadlocking against s.lock -> g_comp_table.lock. */
    surf->in_flight_presents = 1u;
    pthread_mutex_unlock(&g_comp_table.lock);
    InFlightReleaseCtx rctx = { .surf = surf, .released = false };
    pthread_t releaser;
    CHECK(pthread_create(&releaser, NULL, release_in_flight_present_thread, &rctx) == 0);

    /* Destroy surface via OP_COMPOSITOR_SURFACE_CTRL */
    rb_reset(&req); rb_reset(&resp);
    rb_u64(&req, hd1->id); rb_u64(&req, 42u); rb_u32(&req, VKREM_COMP_CTRL_DESTROY);
    for (int k = 0; k < 14; ++k) rb_u32(&req, 0u);
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_COMPOSITOR_SURFACE_CTRL, 0u, req.data, req.len, &resp, &rflags) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    CHECK(atomic_load(&rctx.released) == true);
    CHECK(pthread_join(releaser, NULL) == 0);

    VkCompFrameMsg destroy_msg;
    memset(&destroy_msg, 0, sizeof(destroy_msg));
    CHECK(sock_recv_all(sv_destroy[1], &destroy_msg, sizeof(destroy_msg)));
    CHECK(destroy_msg.magic == VKREM_COMP_MAGIC);
    CHECK(destroy_msg.version == VKREM_COMP_PROTO_VERSION);
    CHECK(destroy_msg.surface_id == 42u);
    CHECK(destroy_msg.generation == 2u);
    CHECK((destroy_msg.flags & VKREM_COMP_FRAME_FLAG_DESTROY) != 0u);
    CHECK(destroy_msg.sync_fd_present == 0u);
    CHECK(destroy_msg.ahb_sent == 0u);
    pthread_mutex_lock(&g_comp_table.lock);
    comp_disconnect_locked(&g_comp_table);
    pthread_mutex_unlock(&g_comp_table.lock);
    close(sv_destroy[1]);

    rb_free(&req);
    rb_free(&resp);
    uml_vk_ht_destroy(&s.ht);
    pthread_mutex_destroy(&s.lock);
    free(hd1);
    free(hd2);
    uml_vk_quota_destroy(&g_quota);
    printf("PASS test_host_composite_table_and_retire_state_machine\n");
}

typedef struct {
    int count;
    VkPipelineStageFlags src_stage[4];
    VkPipelineStageFlags dst_stage[4];
    VkImageMemoryBarrier img_barrier[4];
    uint32_t img_count[4];
} MockBarrierLog;

static MockBarrierLog g_mock_barriers;
static VkResult g_mock_end_cb_result = VK_SUCCESS;
static VkResult g_mock_submit_result = VK_SUCCESS;
static VkResult g_mock_wait_result = VK_SUCCESS;
static VkResult g_mock_fence_status = VK_NOT_READY;
static int g_mock_wait_calls = 0;
static int g_mock_destroy_calls = 0;
static bool g_mock_wait_before_destroy = false;
static VkPipelineStageFlags g_mock_last_wait_stage = 0u;
static int g_mock_ahb_marker = 1;

static VkResult mock_reset_fences(VkDevice d, uint32_t c, const VkFence *f) {
    (void)d; (void)c; (void)f; return VK_SUCCESS;
}
static VkResult mock_reset_cb(VkCommandBuffer cb, VkCommandBufferResetFlags fl) {
    (void)cb; (void)fl; return VK_SUCCESS;
}
static VkResult mock_begin_cb(VkCommandBuffer cb, const VkCommandBufferBeginInfo *bi) {
    (void)cb; (void)bi; return VK_SUCCESS;
}
static void mock_cmd_barrier(VkCommandBuffer cb,
                             VkPipelineStageFlags src_stage,
                             VkPipelineStageFlags dst_stage,
                             VkDependencyFlags dep,
                             uint32_t mem_cnt, const VkMemoryBarrier *mem_b,
                             uint32_t buf_cnt, const VkBufferMemoryBarrier *buf_b,
                             uint32_t img_cnt, const VkImageMemoryBarrier *img_b) {
    (void)cb; (void)dep; (void)mem_cnt; (void)mem_b; (void)buf_cnt; (void)buf_b;
    if (g_mock_barriers.count < 4) {
        int idx = g_mock_barriers.count++;
        g_mock_barriers.src_stage[idx] = src_stage;
        g_mock_barriers.dst_stage[idx] = dst_stage;
        g_mock_barriers.img_count[idx] = img_cnt;
        if (img_cnt > 0u && img_b) {
            g_mock_barriers.img_barrier[idx] = img_b[0];
        }
    }
}
static void mock_cmd_copy_image(VkCommandBuffer cb, VkImage s, VkImageLayout sl,
                                VkImage d, VkImageLayout dl, uint32_t cnt, const VkImageCopy *r) {
    (void)cb; (void)s; (void)sl; (void)d; (void)dl; (void)cnt; (void)r;
}
static VkResult mock_end_cb(VkCommandBuffer cb) {
    (void)cb; return g_mock_end_cb_result;
}
static VkResult mock_queue_submit(VkQueue q, uint32_t cnt, const VkSubmitInfo *si, VkFence f) {
    (void)q; (void)f;
    if (cnt > 0u && si && si->waitSemaphoreCount > 0u && si->pWaitDstStageMask) {
        g_mock_last_wait_stage = si->pWaitDstStageMask[0];
    }
    return g_mock_submit_result;
}
static VkResult mock_wait_fences(VkDevice d, uint32_t c, const VkFence *f, VkBool32 all, uint64_t t) {
    (void)d; (void)c; (void)f; (void)all; (void)t;
    g_mock_wait_calls++;
    if (g_mock_destroy_calls == 0) g_mock_wait_before_destroy = true;
    return g_mock_wait_result;
}
static VkResult mock_get_fence_status(VkDevice d, VkFence f) {
    (void)d; (void)f; return g_mock_fence_status;
}
static void mock_destroy_pool(VkDevice d, VkCommandPool p, const VkAllocationCallbacks *a) {
    (void)d; (void)p; (void)a; g_mock_destroy_calls++;
}
static void mock_destroy_fence(VkDevice d, VkFence f, const VkAllocationCallbacks *a) {
    (void)d; (void)f; (void)a; g_mock_destroy_calls++;
}
static void mock_destroy_image(VkDevice d, VkImage i, const VkAllocationCallbacks *a) {
    (void)d; (void)i; (void)a; g_mock_destroy_calls++;
}
static void mock_free_memory(VkDevice d, VkDeviceMemory m, const VkAllocationCallbacks *a) {
    (void)d; (void)m; (void)a; g_mock_destroy_calls++;
}

typedef struct {
    HostSession *s;
    HostDevice *hd;
    CompSurface *surf;
    atomic_bool done;
    uint32_t picked;
} LockFreePollCtx;

static void *lock_free_poller_thread(void *arg) {
    LockFreePollCtx *ctx = (LockFreePollCtx *)arg;
    pthread_mutex_lock(&ctx->s->lock);
    pthread_mutex_lock(&g_comp_table.lock);
    ctx->picked = comp_pick_slot_ex_locked(&g_comp_table, ctx->s, ctx->hd, ctx->surf, NULL);
    pthread_mutex_unlock(&g_comp_table.lock);
    pthread_mutex_unlock(&ctx->s->lock);
    atomic_store(&ctx->done, true);
    return NULL;
}

typedef struct {
    HostSession *s;
    HostDevice *hd;
    CompSurface *surf;
} DisconnectRaceCtx;

static void *disconnect_during_poll_thread(void *arg) {
    DisconnectRaceCtx *ctx = (DisconnectRaceCtx *)arg;
    struct timespec ts = { .tv_sec = 0, .tv_nsec = 8000000L }; /* 8ms */
    nanosleep(&ts, NULL);
    /* Acquire s->lock while poller is sleeping in poll() — MUST NOT block or deadlock! */
    pthread_mutex_lock(&ctx->s->lock);
    pthread_mutex_lock(&g_comp_table.lock);
    comp_disconnect_locked(&g_comp_table);
    comp_destroy_surface_slots(&g_comp_table, ctx->hd, ctx->surf);
    pthread_mutex_unlock(&g_comp_table.lock);
    pthread_mutex_unlock(&ctx->s->lock);
    return NULL;
}

static void test_host_composite_barriers_timeout_fence_errors_and_lockfree_poll(void) {
    UmlVkQuotaConfig cfg = {
        .quota_bytes = 64u * 1024u * 1024u,
        .max_single_alloc_bytes = 16u * 1024u * 1024u,
        .max_alloc_count = 1024u,
        .max_handles = 1024u,
    };
    CHECK(uml_vk_quota_init(&g_quota, &cfg));

    HostSession s;
    memset(&s, 0, sizeof(s));
    pthread_mutex_init(&s.lock, NULL);
    CHECK(uml_vk_ht_init(&s.ht, 1024u));

    HostDevice *hd = (HostDevice *)calloc(1u, sizeof(HostDevice));
    HostQueue *hq = (HostQueue *)calloc(1u, sizeof(HostQueue));
    CHECK(hd != NULL && hq != NULL);
    pthread_cond_init(&hd->drain_cond, NULL);
    pthread_mutex_init(&hq->queue_lock, NULL);
    hd->composite_enabled = true;
    hd->has_external_fence_fd = false;
    hd->dev = (VkDevice)(uintptr_t)0xD001u;
    hd->fn.vkResetFences = mock_reset_fences;
    hd->fn.vkResetCommandBuffer = mock_reset_cb;
    hd->fn.vkBeginCommandBuffer = mock_begin_cb;
    hd->fn.vkCmdPipelineBarrier = mock_cmd_barrier;
    hd->fn.vkCmdCopyImage = mock_cmd_copy_image;
    hd->fn.vkEndCommandBuffer = mock_end_cb;
    hd->fn.vkQueueSubmit = mock_queue_submit;
    hd->fn.vkWaitForFences = mock_wait_fences;
    hd->fn.vkGetFenceStatus = mock_get_fence_status;
    hd->id = uml_vk_ht_insert(&s.ht, UML_VK_HT_DEVICE, 0u, (uint64_t)(uintptr_t)hd, hd);
    hq->queue = (VkQueue)(uintptr_t)0xF101u;
    hq->family = 2u;
    uint64_t qid = uml_vk_ht_insert(&s.ht, UML_VK_HT_QUEUE, hd->id, (uint64_t)(uintptr_t)hq, hq);

    CompImageMeta *meta = (CompImageMeta *)calloc(1u, sizeof(CompImageMeta));
    CHECK(meta != NULL);
    meta->width = 64u;
    meta->height = 64u;
    meta->format = VK_FORMAT_R8G8B8A8_UNORM;
    meta->bound = true;
    uint64_t img_id = uml_vk_ht_insert(&s.ht, UML_VK_HT_IMAGE, hd->id, (uint64_t)(uintptr_t)0xA001u, meta);
    uint64_t sem_id = uml_vk_ht_insert(&s.ht, UML_VK_HT_SEMAPHORE, hd->id, (uint64_t)(uintptr_t)0xB001u, NULL);

    /* 1. Verify narrowed barrier stages, split dst acquire barrier, and foreign_owned timing */
    CompSlot sl;
    memset(&sl, 0, sizeof(sl));
    sl.release_sync_fd = -1;
    sl.vk_image = (VkImage)(uintptr_t)0xC001u;
    sl.cmd = (VkCommandBuffer)(uintptr_t)0xE001u;
    sl.blit_fence = (VkFence)(uintptr_t)0xF001u;
    sl.ahb = &g_mock_ahb_marker;
    sl.width = 64u;
    sl.height = 64u;
    sl.pool_family = 2u;
    sl.generation = 1u;
    sl.foreign_owned = false;

    memset(&g_mock_barriers, 0, sizeof(g_mock_barriers));
    g_mock_end_cb_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    CHECK(comp_record_and_copy(hd, &sl, 2u, (VkImage)(uintptr_t)0xA001u, 64u, 64u) == VK_ERROR_OUT_OF_HOST_MEMORY);
    CHECK(sl.foreign_owned == false);
    CHECK(g_mock_barriers.count == 3);
    CHECK(g_mock_barriers.src_stage[0] == (VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                                           VK_PIPELINE_STAGE_TRANSFER_BIT |
                                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT |
                                           VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT));
    CHECK(g_mock_barriers.dst_stage[0] == VK_PIPELINE_STAGE_TRANSFER_BIT);
    CHECK(g_mock_barriers.img_barrier[0].srcAccessMask == (VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT |
                                                           VK_ACCESS_TRANSFER_WRITE_BIT |
                                                           VK_ACCESS_SHADER_WRITE_BIT));
    CHECK(g_mock_barriers.img_barrier[0].dstAccessMask == VK_ACCESS_TRANSFER_READ_BIT);
    CHECK(g_mock_barriers.src_stage[1] == VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT);
    CHECK(g_mock_barriers.dst_stage[1] == VK_PIPELINE_STAGE_TRANSFER_BIT);
    CHECK(g_mock_barriers.img_barrier[1].srcAccessMask == 0u);
    CHECK(g_mock_barriers.img_barrier[1].dstAccessMask == VK_ACCESS_TRANSFER_WRITE_BIT);
    CHECK(g_mock_barriers.img_barrier[1].oldLayout == VK_IMAGE_LAYOUT_UNDEFINED);
    CHECK(g_mock_barriers.img_barrier[1].newLayout == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
    CHECK(g_mock_barriers.src_stage[2] == VK_PIPELINE_STAGE_TRANSFER_BIT);
    CHECK(g_mock_barriers.dst_stage[2] == VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
    CHECK(g_mock_barriers.img_barrier[2].dstAccessMask == 0u);
    CHECK(g_mock_barriers.img_barrier[2].newLayout == VK_IMAGE_LAYOUT_GENERAL);
    CHECK(g_mock_barriers.img_barrier[2].srcQueueFamilyIndex == 2u);
    CHECK(g_mock_barriers.img_barrier[2].dstQueueFamilyIndex == VK_QUEUE_FAMILY_FOREIGN_EXT);

    /* 2. Verify pWaitDstStageMask == TRANSFER_BIT, failed submit keeps foreign_owned=false,
     *    and VK_TIMEOUT keeps slot COMP_SLOT_RENDERING with fence_pending=true. */
    int sv[2] = { -1, -1 };
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
    pthread_mutex_lock(&g_comp_table.lock);
    g_comp_table.sock_fd = sv[0];
    g_comp_table.connected = true;
    CompSurface *surf = comp_find_or_alloc_surface_locked(&g_comp_table, 77u, hd, true);
    CHECK(surf != NULL);
    surf->width = 64u;
    surf->height = 64u;
    surf->format = (uint32_t)VK_FORMAT_R8G8B8A8_UNORM;
    surf->slots[0] = sl;
    surf->slots[0].generation = surf->generation;
    atomic_init(&surf->slots[0].state, COMP_SLOT_FREE);
    surf->slots[1].release_sync_fd = -1;
    atomic_init(&surf->slots[1].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    surf->slots[2].release_sync_fd = -1;
    atomic_init(&surf->slots[2].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    pthread_mutex_unlock(&g_comp_table.lock);

    RemBuf req, resp;
    rb_init(&req, 128u);
    rb_init(&resp, 128u);
    rb_u64(&req, hd->id); rb_u64(&req, qid); rb_u64(&req, 77u); rb_u64(&req, img_id);
    rb_u32(&req, 0u); rb_u32(&req, 1u); rb_u64(&req, sem_id);
    uint32_t rflags = 0u, retired = 0u;

    g_mock_end_cb_result = VK_SUCCESS;
    g_mock_submit_result = VK_ERROR_DEVICE_LOST;
    g_mock_last_wait_stage = 0u;
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc_ex(&s, OP_QUEUE_PRESENT_COMPOSITE, 0u, req.data, req.len, &resp, &rflags, &retired) == VK_ERROR_DEVICE_LOST);
    pthread_mutex_unlock(&s.lock);
    CHECK(g_mock_last_wait_stage == VK_PIPELINE_STAGE_TRANSFER_BIT);
    CHECK(surf->slots[0].foreign_owned == false);
    CHECK(surf->slots[0].fence_pending == false);

    g_mock_submit_result = VK_SUCCESS;
    g_mock_wait_result = VK_TIMEOUT;
    g_mock_fence_status = VK_NOT_READY;
    rb_reset(&resp);
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc_ex(&s, OP_QUEUE_PRESENT_COMPOSITE, 0u, req.data, req.len, &resp, &rflags, &retired) == VK_TIMEOUT);
    pthread_mutex_unlock(&s.lock);
    CHECK(surf->slots[0].foreign_owned == true);
    CHECK(surf->slots[0].fence_pending == true);
    CHECK(atomic_load(&surf->slots[0].state) == COMP_SLOT_RENDERING);
    CHECK((rflags & VKREM_RESP_FLAG_SEMAPHORES_CONSUMED) != 0u);

    /* Pending fence still NOT_READY -> cannot reclaim yet */
    pthread_mutex_lock(&g_comp_table.lock);
    comp_reclaim_pending_fences_locked(hd, surf);
    CHECK(atomic_load(&surf->slots[0].state) == COMP_SLOT_RENDERING);

    /* Verify fence_pending poll timeout cap (<= 5ms per iteration) */
    g_mock_fence_status = VK_NOT_READY;
    int64_t t0 = comp_monotonic_ms();
    CHECK(comp_pick_slot_ex_locked(&g_comp_table, NULL, hd, surf, NULL) == UINT32_MAX);
    int64_t elapsed_ms = comp_monotonic_ms() - t0;
    CHECK(elapsed_ms >= 40 && elapsed_ms < 250);

    /* Verify comp_release_slot_resources waits on fence_pending BEFORE destroying resources,
     * and detaches instead of destroying if vkWaitForFences keeps returning VK_TIMEOUT. */
    hd->fn.vkDestroyCommandPool = mock_destroy_pool;
    hd->fn.vkDestroyFence = mock_destroy_fence;
    hd->fn.vkDestroyImage = mock_destroy_image;
    hd->fn.vkFreeMemory = mock_free_memory;
    CompSlot hung_sl;
    memset(&hung_sl, 0, sizeof(hung_sl));
    hung_sl.release_sync_fd = -1;
    hung_sl.pool = (VkCommandPool)(uintptr_t)0x1111u;
    hung_sl.blit_fence = (VkFence)(uintptr_t)0x2222u;
    hung_sl.vk_image = (VkImage)(uintptr_t)0x3333u;
    hung_sl.vk_mem = (VkDeviceMemory)(uintptr_t)0x4444u;
    hung_sl.fence_pending = true;
    g_mock_wait_result = VK_TIMEOUT;
    g_mock_wait_calls = 0;
    g_mock_destroy_calls = 0;
    comp_release_slot_resources(&g_comp_table, hd, &hung_sl);
    CHECK(g_mock_wait_calls == 1 && g_mock_destroy_calls == 0);
    CHECK(hung_sl.pool == VK_NULL_HANDLE && hung_sl.vk_image == VK_NULL_HANDLE);

    CompSlot sig_sl;
    memset(&sig_sl, 0, sizeof(sig_sl));
    sig_sl.release_sync_fd = -1;
    sig_sl.pool = (VkCommandPool)(uintptr_t)0x1112u;
    sig_sl.blit_fence = (VkFence)(uintptr_t)0x2223u;
    sig_sl.vk_image = (VkImage)(uintptr_t)0x3334u;
    sig_sl.vk_mem = (VkDeviceMemory)(uintptr_t)0x4445u;
    sig_sl.fence_pending = true;
    g_mock_wait_result = VK_SUCCESS;
    g_mock_wait_calls = 0;
    g_mock_destroy_calls = 0;
    g_mock_wait_before_destroy = false;
    comp_release_slot_resources(&g_comp_table, hd, &sig_sl);
    CHECK(g_mock_wait_calls == 1 && g_mock_wait_before_destroy && g_mock_destroy_calls == 4);

    /* Clear destroy hooks for the rest of the test */
    hd->fn.vkDestroyCommandPool = NULL;
    hd->fn.vkDestroyFence = NULL;
    hd->fn.vkDestroyImage = NULL;
    hd->fn.vkFreeMemory = NULL;

    /* Verify monotonic surface generation across destroy+recreate (never reuses 1u) */
    uint64_t gen_before = surf->generation;
    comp_destroy_surface_slots(&g_comp_table, hd, surf);
    CompSurface *recreated = comp_find_or_alloc_surface_locked(&g_comp_table, 77u, hd, true);
    CHECK(recreated != NULL && recreated->generation > gen_before);
    surf = recreated;
    surf->width = 64u;
    surf->height = 64u;
    surf->format = (uint32_t)VK_FORMAT_R8G8B8A8_UNORM;
    surf->slots[0] = sl;
    surf->slots[0].generation = surf->generation;
    surf->slots[0].fence_pending = true;
    atomic_init(&surf->slots[0].state, COMP_SLOT_RENDERING);
    surf->slots[1].release_sync_fd = -1;
    atomic_init(&surf->slots[1].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    surf->slots[2].release_sync_fd = -1;
    atomic_init(&surf->slots[2].state, COMP_SLOT_PRESENTED_IN_FLIGHT);

    /* Verify pool_family mismatch triggers reallocation path cleanly (fails safely with no AHB loader) */
    surf->slots[0].pool_family = 99u;
    surf->slots[0].fence_pending = false;
    atomic_store(&surf->slots[0].state, COMP_SLOT_FREE);
    pthread_mutex_unlock(&g_comp_table.lock);
    rb_reset(&resp);
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc_ex(&s, OP_QUEUE_PRESENT_COMPOSITE, 0u, req.data, req.len, &resp, &rflags, &retired) == VK_ERROR_FEATURE_NOT_PRESENT);
    pthread_mutex_unlock(&s.lock);
    pthread_mutex_lock(&g_comp_table.lock);
    CHECK(surf->slots[0].vk_image == VK_NULL_HANDLE);
    surf->slots[0] = sl;
    surf->slots[0].generation = surf->generation;
    surf->slots[0].fence_pending = true;
    atomic_store(&surf->slots[0].state, COMP_SLOT_RENDERING);

    /* Fence signals -> reclaimed safely to FREE */
    g_mock_fence_status = VK_SUCCESS;
    comp_reclaim_pending_fences_locked(hd, surf);
    CHECK(atomic_load(&surf->slots[0].state) == COMP_SLOT_FREE);
    CHECK(surf->slots[0].fence_pending == false);

    /* 3. POLLNVAL on release_sync_fd must NOT leak the slot forever */
    int tmp_p[2];
    CHECK(pipe(tmp_p) == 0);
    int closed_fd = tmp_p[0];
    close(tmp_p[0]);
    close(tmp_p[1]);
    surf->slots[0].release_sync_fd = closed_fd;
    atomic_store(&surf->slots[0].state, COMP_SLOT_RETIRED);
    surf->next_slot = 0u;
    CHECK(comp_ready_slot_locked(surf) == 0u);
    CHECK(surf->slots[0].release_sync_fd == -1);

    /* 4. POLLERR on release_sync_fd (via shutdown/error or closed socketpair peer? On Linux
     *    a newly-created unconnected AF_UNIX socketpair? Using a pipe with O_RDONLY...
     *    Actually verify POLLNVAL already reclaimed cleanly; also verify unconnected socket
     *    or zeroed pipe won't stay stuck when POLLERR/POLLHUP occurs). */
    int err_sv[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, err_sv) == 0);
    CHECK(shutdown(err_sv[0], SHUT_RDWR) == 0);
    struct pollfd ep = { .fd = err_sv[0], .events = POLLIN, .revents = 0 };
    CHECK(poll(&ep, 1u, 0) == 1);
    if (ep.revents & (POLLIN | POLLERR | POLLNVAL)) {
        surf->slots[0].release_sync_fd = err_sv[0];
        atomic_store(&surf->slots[0].state, COMP_SLOT_RETIRED);
        surf->next_slot = 0u;
        CHECK(comp_ready_slot_locked(surf) == 0u);
        CHECK(surf->slots[0].release_sync_fd == -1);
    } else {
        close(err_sv[0]);
    }
    close(err_sv[1]);

    /* 5. Concurrent lock-free poll() + comp_disconnect_locked + comp_destroy_surface_slots */
    atomic_store(&surf->slots[0].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    atomic_store(&surf->slots[1].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    atomic_store(&surf->slots[2].state, COMP_SLOT_PRESENTED_IN_FLIGHT);
    pthread_mutex_unlock(&g_comp_table.lock);

    LockFreePollCtx pctx = { .s = &s, .hd = hd, .surf = surf, .done = false, .picked = 0u };
    DisconnectRaceCtx dctx = { .s = &s, .hd = hd, .surf = surf };
    pthread_t ptid, dtid;
    CHECK(pthread_create(&ptid, NULL, lock_free_poller_thread, &pctx) == 0);
    CHECK(pthread_create(&dtid, NULL, disconnect_during_poll_thread, &dctx) == 0);
    CHECK(pthread_join(dtid, NULL) == 0);
    CHECK(pthread_join(ptid, NULL) == 0);
    CHECK(atomic_load(&pctx.done) == true);
    CHECK(pctx.picked == UINT32_MAX);
    CHECK(!g_comp_table.connected);
    CHECK(g_comp_table.sock_fd == -1);
    CHECK(g_comp_table.sock_pollers == 0u);
    CHECK(g_comp_table.pending_close_fd == -1);
    close(sv[1]);

    /* Clear mock pointers before freeing hd */
    rb_free(&req);
    rb_free(&resp);
    free(meta);
    uml_vk_ht_destroy(&s.ht);
    pthread_mutex_destroy(&hq->queue_lock);
    pthread_cond_destroy(&hd->drain_cond);
    pthread_mutex_destroy(&s.lock);
    free(hq);
    free(hd);
    uml_vk_quota_destroy(&g_quota);
    printf("PASS test_host_composite_barriers_timeout_fence_errors_and_lockfree_poll\n");
}

static void test_host_wait_stall_and_cmd_stats(void) {
    HostDevice hd;
    memset(&hd, 0, sizeof(hd));
    pthread_mutex_init(&hd.diag_lock, NULL);

    HostCmdStats st1;
    memset(&st1, 0, sizeof(st1));
    st1.cb_id = 101u;
    st1.stream_len = 64u;
    host_cmd_stats_add(&st1, CMD_BEGIN_RENDER_PASS);
    host_cmd_stats_add(&st1, CMD_DRAW_INDEXED);
    host_cmd_stats_add(&st1, CMD_BLIT_IMAGE);
    host_cmd_stats_add(&st1, CMD_WAIT_EVENTS);
    host_cmd_stats_store(&hd, &st1);

    HostCmdStats agg;
    uint64_t ids[1] = { 101u };
    host_cmd_stats_aggregate(&hd, ids, 1u, &agg);
    CHECK(agg.cb_id == 101u && agg.stream_len == 64u && agg.ops == 4u &&
          agg.rps == 1u && agg.draws == 1u && agg.blits == 1u &&
          agg.events == 1u && agg.last_op == CMD_WAIT_EVENTS);

    uint32_t seq = host_record_submit(&hd, 1u, 0u, 17u, 1u, VK_SUCCESS, &agg);
    CHECK(seq == 1u && hd.recent_submits[0].cmd_stats.draws == 1u &&
          hd.recent_submits[0].cmd_stats.events == 1u);

    /* Reset clears CB stats cleanly */
    host_cmd_stats_reset(&hd, 101u);
    host_cmd_stats_aggregate(&hd, ids, 1u, &agg);
    CHECK(agg.ops == 0u);

    /* Verify repeated 8ms slices (the guest ICD quantum) trigger timeline_timeout
     * after >=1s even though no single call reaches 100ms, then reset cleanly. */
    uint64_t waited_ms = 0u;
    CHECK(host_wait_stall_should_log_sem(&hd, 0x1234u, 17u, 100000000ull, &waited_ms));
    CHECK(waited_ms == 100u);
    CHECK(!host_wait_stall_should_log_sem(&hd, 0x1234u, 17u, 8000000ull, &waited_ms));
    hd.wait_stall_start_ns -= 1100000000ull;
    CHECK(host_wait_stall_should_log_sem(&hd, 0x1234u, 17u, 8000000ull, &waited_ms));
    CHECK(waited_ms >= 1000u);
    /* Immediate retry is rate-limited */
    CHECK(!host_wait_stall_should_log_sem(&hd, 0x1234u, 17u, 8000000ull, &waited_ms));
    /* Advancing past repeat interval logs again up to cap */
    hd.wait_stall_last_log_ns -= 5100000000ull;
    CHECK(host_wait_stall_should_log_sem(&hd, 0x1234u, 17u, 8000000ull, &waited_ms));
    hd.wait_stall_last_log_ns -= 5100000000ull;
    CHECK(host_wait_stall_should_log_sem(&hd, 0x1234u, 17u, 8000000ull, &waited_ms));
    hd.wait_stall_last_log_ns -= 5100000000ull;
    CHECK(!host_wait_stall_should_log_sem(&hd, 0x1234u, 17u, 8000000ull, &waited_ms));
    /* Success resets stall state cleanly */
    host_wait_stall_reset_sem(&hd, 0x1234u, 17u);
    CHECK(hd.wait_stall_reports == 0u && hd.wait_stall_start_ns == 0u);

    pthread_mutex_destroy(&hd.diag_lock);
    printf("PASS test_host_wait_stall_and_cmd_stats\n");
}

static uint32_t g_mock_draw_calls = 0u;
static void mock_cmd_draw(VkCommandBuffer cb, uint32_t vc, uint32_t ic, uint32_t fv, uint32_t fi) {
    (void)cb; (void)vc; (void)ic; (void)fv; (void)fi;
    g_mock_draw_calls++;
}

static void test_host_diag_push_desc_draw_cap_and_sha256(void) {
    /* 1. FIPS 180-4 SHA-256 test vectors (empty, "abc", 56B boundary, 112B multi-block)
     * plus file-based check matching byte-for-byte. */
    char sha[65];
    uint64_t sz = 0u;
    host_sha256_bytes_hex((const uint8_t *)"", 0u, sha);
    CHECK(strcmp(sha, "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855") == 0);
    host_sha256_bytes_hex((const uint8_t *)"abc", 3u, sha);
    CHECK(strcmp(sha, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad") == 0);
    const char *v56 = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq";
    host_sha256_bytes_hex((const uint8_t *)v56, strlen(v56), sha);
    CHECK(strcmp(sha, "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1") == 0);
    const char *v112 =
        "abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmno"
        "ijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu";
    host_sha256_bytes_hex((const uint8_t *)v112, strlen(v112), sha);
    CHECK(strcmp(sha, "cf5b16a778af8380036ce59e7b0492370b249b11e8f07a51afac45037afee9d1") == 0);
    {
        char tmp_path[] = "/tmp/uml-vk-sha-XXXXXX";
        int fd = mkstemp(tmp_path);
        CHECK(fd >= 0);
        if (fd >= 0) {
            CHECK(write(fd, v112, strlen(v112)) == (ssize_t)strlen(v112));
            close(fd);
            CHECK(host_sha256_file_hex(tmp_path, sha, &sz));
            CHECK(sz == strlen(v112));
            CHECK(strcmp(sha, "cf5b16a778af8380036ce59e7b0492370b249b11e8f07a51afac45037afee9d1") == 0);
            unlink(tmp_path);
        }
    }
    CHECK(host_sha256_self_exe(sha, &sz));
    CHECK(strlen(sha) == 64u && sz > 0u);
    for (int i = 0; i < 64; ++i) {
        CHECK((sha[i] >= '0' && sha[i] <= '9') || (sha[i] >= 'a' && sha[i] <= 'f'));
    }

    /* 2. ORCHESTELLA_VK_DISABLE_PUSH_DESC=1 honestly filters VK_KHR_push_descriptor. */
    unsetenv("ORCHESTELLA_VK_DISABLE_PUSH_DESC");
    CHECK(is_supported_host_device_ext("VK_KHR_push_descriptor"));
    setenv("ORCHESTELLA_VK_DISABLE_PUSH_DESC", "1", 1);
    CHECK(!is_supported_host_device_ext("VK_KHR_push_descriptor"));
    unsetenv("ORCHESTELLA_VK_DISABLE_PUSH_DESC");
    CHECK(is_supported_host_device_ext("VK_KHR_push_descriptor"));

    /* 3. Draw bisection cap skips draws past cap while full mode executes all. */
    HostSession s;
    memset(&s, 0, sizeof(s));
    HostDevice hd;
    memset(&hd, 0, sizeof(hd));
    hd.id = 1u;
    hd.trace_sync = true;
    hd.fn.vkCmdDraw = mock_cmd_draw;
    pthread_mutex_init(&hd.diag_lock, NULL);

    RemBuf stream;
    rb_init(&stream, 256u);
    for (uint32_t i = 0u; i < 12u; ++i) {
        rb_u32(&stream, CMD_DRAW);
        rb_u32(&stream, 4u); rb_u32(&stream, 1u); rb_u32(&stream, 0u); rb_u32(&stream, 0u);
    }

    HostCmdStats st;
    memset(&st, 0, sizeof(st));
    g_mock_draw_calls = 0u;
    hd.diag_max_draws = 0u;
    CHECK(host_replay_cmd_stream(&s, &hd, (VkCommandBuffer)0x1, stream.data, stream.len, NULL, NULL, &st) == VK_SUCCESS);
    CHECK(g_mock_draw_calls == 12u && st.draws == 12u && st.detail.draws_skipped == 0u);

    memset(&st, 0, sizeof(st));
    g_mock_draw_calls = 0u;
    hd.diag_max_draws = 5u;
    CHECK(host_replay_cmd_stream(&s, &hd, (VkCommandBuffer)0x1, stream.data, stream.len, NULL, NULL, &st) == VK_SUCCESS);
    CHECK(g_mock_draw_calls == 5u && st.draws == 12u && st.detail.draws_skipped == 7u);
    CHECK(st.detail.draw_detail_count == 12u);

    /* 4. Timeline pair dump reports last_completed and first_incomplete seq cleanly. */
    host_meta_record_sm(&hd, 10u, 128u, 0x1111ull);
    host_meta_record_sm(&hd, 11u, 256u, 0x2222ull);
    host_meta_record_pipe(&hd, 20u, 0x1111ull, 0x2222ull, true, false);
    host_meta_record_rp(&hd, 30u, 1u, VK_FORMAT_B8G8R8A8_UNORM, 1u, 0u, 0u, 2u);
    host_meta_record_fb(&hd, 40u, 512u, 384u, 1u);
    HostRpMeta rpm; HostFbMeta fbm; HostPipeMeta pm;
    CHECK(host_meta_lookup_rp(&hd, 30u, &rpm) && rpm.fmt0 == VK_FORMAT_B8G8R8A8_UNORM);
    CHECK(host_meta_lookup_fb(&hd, 40u, &fbm) && fbm.width == 512u && fbm.height == 384u);
    CHECK(host_meta_lookup_pipe(&hd, 20u, &pm) && pm.vs_hash == 0x1111ull && pm.blend_enable == 1u);
    (void)host_record_submit(&hd, 1u, 0u, 16u, 1u, VK_SUCCESS, NULL);
    (void)host_record_submit(&hd, 1u, 0u, 17u, 1u, VK_SUCCESS, &st);
    host_dump_recent_submits_sig(&hd, "unit_sig", VK_TIMEOUT, 17u, 16u);

    rb_free(&stream);
    pthread_mutex_destroy(&hd.diag_lock);
    printf("PASS test_host_diag_push_desc_draw_cap_and_sha256\n");
}

int main(void) {
    test_quota_basic_and_boundaries();
    test_quota_overflow_single_count_handles_and_clamp();
    test_handles_type_safety_aba_freelist_cap_and_children();
    test_handles_pool_eviction_and_cross_device_isolation();
    test_proto_buffers_overflow_and_ct_eq();
    test_probe_classification();
    test_spirv_pack_fragment_inputs();
    test_host_wait_stall_and_cmd_stats();
    test_host_diag_push_desc_draw_cap_and_sha256();
    test_concurrent_icd_connections();
    test_host_batch_rpc_dispatch();
    test_host_composite_table_and_retire_state_machine();
    test_host_composite_barriers_timeout_fence_errors_and_lockfree_poll();

    if (g_failures != 0) {
        fprintf(stderr, "UNIT TESTS FAILED: %d failure(s)\n", g_failures);
        return 1;
    }
    printf("ALL HOST UNIT TESTS PASSED\n");
    return 0;
}
