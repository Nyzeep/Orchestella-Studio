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

static void test_spirv_normalize_bitcast_pos_zero(void) {
    /* 1. Positive: exact +0.0f (0x00000000u) with existing %uint_0 -> in-place 4-word rewrite. */
    const uint32_t pos0_with_u0[] = {
        SPV_MAGIC_NUMBER, 0x00010300u, 0u, 20u, 0u,
        (6u << 16) | SPV_OP_ENTRY_POINT, SPV_EXEC_MODEL_FRAGMENT, 4u, 0x6E69616Du, 0u, 10u,
        (4u << 16) | SPV_OP_TYPE_INT, 5u, 32u, 0u,
        (3u << 16) | SPV_OP_TYPE_FLOAT, 6u, 32u,
        (4u << 16) | SPV_OP_CONSTANT, 5u, 7u, 0u,
        (4u << 16) | SPV_OP_CONSTANT, 6u, 8u, 0x00000000u,
        (5u << 16) | SPV_OP_FUNCTION, 1u, 4u, 0u, 2u,
        (4u << 16) | SPV_OP_BITCAST, 5u, 12u, 8u,
        (4u << 16) | SPV_OP_BITCAST, 5u, 13u, 8u,
        (1u << 16) | 56u, /* OpFunctionEnd */
    };
    uint32_t *out = NULL;
    size_t out_n = 0u, hits = 0u;
    CHECK(uml_vk_spirv_normalize_bitcast_pos_zero(
            pos0_with_u0, sizeof(pos0_with_u0) / 4u, 4096u, &out, &out_n, &hits));
    CHECK(out != NULL && out_n == sizeof(pos0_with_u0) / 4u && hits == 2u);
    CHECK(out && out[3] == 20u); /* bound unchanged when %uint_0 already exists */
    uint32_t copy_hits = 0u, bitcast_hits = 0u;
    for (size_t pos = 5u; out && pos < out_n; ) {
        uint32_t wc = out[pos] >> 16;
        uint32_t op = out[pos] & 0xFFFFu;
        if (op == SPV_OP_COPY_OBJECT && wc == 4u && out[pos + 1u] == 5u && out[pos + 3u] == 7u) copy_hits++;
        if (op == SPV_OP_BITCAST) bitcast_hits++;
        pos += wc;
    }
    CHECK(copy_hits == 2u && bitcast_hits == 0u);
    free(out); out = NULL;

    /* 2. Negative: IEEE-754 -0.0f (0x80000000u) MUST be excluded. */
    uint32_t neg0[sizeof(pos0_with_u0) / 4u];
    memcpy(neg0, pos0_with_u0, sizeof(pos0_with_u0));
    neg0[25] = 0x80000000u;
    CHECK(!uml_vk_spirv_normalize_bitcast_pos_zero(neg0, sizeof(neg0) / 4u, 4096u, &out, &out_n, &hits));
    CHECK(out == NULL && hits == 0u);

    /* 3. Negative: non-zero float (1.0f and smallest subnormal) MUST be excluded. */
    neg0[25] = 0x3F800000u;
    CHECK(!uml_vk_spirv_normalize_bitcast_pos_zero(neg0, sizeof(neg0) / 4u, 4096u, &out, &out_n, &hits));
    CHECK(out == NULL && hits == 0u);
    neg0[25] = 0x00000001u;
    CHECK(!uml_vk_spirv_normalize_bitcast_pos_zero(neg0, sizeof(neg0) / 4u, 4096u, &out, &out_n, &hits));
    CHECK(out == NULL && hits == 0u);

    /* 4. Negative: dynamic operand, OpSpecConstant +0.0f, and reverse %float bitcast excluded. */
    const uint32_t dynamic_and_spec[] = {
        SPV_MAGIC_NUMBER, 0x00010300u, 0u, 20u, 0u,
        (6u << 16) | SPV_OP_ENTRY_POINT, SPV_EXEC_MODEL_FRAGMENT, 4u, 0x6E69616Du, 0u, 10u,
        (4u << 16) | SPV_OP_TYPE_INT, 5u, 32u, 0u,
        (3u << 16) | SPV_OP_TYPE_FLOAT, 6u, 32u,
        (4u << 16) | SPV_OP_CONSTANT, 5u, 7u, 0u,
        (4u << 16) | 50u /* OpSpecConstant */, 6u, 8u, 0x00000000u,
        (5u << 16) | SPV_OP_FUNCTION, 1u, 4u, 0u, 2u,
        (4u << 16) | SPV_OP_BITCAST, 5u, 12u, 11u, /* dynamic */
        (4u << 16) | SPV_OP_BITCAST, 5u, 13u, 8u,  /* spec constant */
        (4u << 16) | SPV_OP_BITCAST, 6u, 14u, 7u,  /* %uint -> %float */
        (1u << 16) | 56u,
    };
    CHECK(!uml_vk_spirv_normalize_bitcast_pos_zero(
            dynamic_and_spec, sizeof(dynamic_and_spec) / 4u, 4096u, &out, &out_n, &hits));
    CHECK(out == NULL && hits == 0u);

    /* 5. Positive: missing %uint_0 safely inserts OpConstant %uint 0 right after OpTypeInt 32 0
     *    and bumps header Bound. */
    const uint32_t missing_u0[] = {
        SPV_MAGIC_NUMBER, 0x00010300u, 0u, 20u, 0u,
        (6u << 16) | SPV_OP_ENTRY_POINT, SPV_EXEC_MODEL_FRAGMENT, 4u, 0x6E69616Du, 0u, 10u,
        (4u << 16) | SPV_OP_TYPE_INT, 5u, 32u, 0u,
        (3u << 16) | SPV_OP_TYPE_FLOAT, 6u, 32u,
        (4u << 16) | SPV_OP_CONSTANT, 6u, 8u, 0x00000000u,
        (5u << 16) | SPV_OP_FUNCTION, 1u, 4u, 0u, 2u,
        (4u << 16) | SPV_OP_BITCAST, 5u, 12u, 8u,
        (1u << 16) | 56u,
    };
    CHECK(uml_vk_spirv_normalize_bitcast_pos_zero(
            missing_u0, sizeof(missing_u0) / 4u, 4096u, &out, &out_n, &hits));
    CHECK(out != NULL && out_n == (sizeof(missing_u0) / 4u) + 4u && hits == 1u);
    CHECK(out && out[3] == 21u);
    /* Inserted constant must sit right after OpTypeInt 32 0 (words 11..14) at words 15..18. */
    CHECK(out && out[15] == ((4u << 16) | SPV_OP_CONSTANT) && out[16] == 5u && out[17] == 20u && out[18] == 0u);
    CHECK(out && out[31] == ((4u << 16) | SPV_OP_COPY_OBJECT) && out[32] == 5u && out[33] == 12u && out[34] == 20u);
    free(out); out = NULL;

    /* 5b. Negative: max_output_words too tight for missing %uint_0 insertion fails safely. */
    CHECK(!uml_vk_spirv_normalize_bitcast_pos_zero(
            missing_u0, sizeof(missing_u0) / 4u, (sizeof(missing_u0) / 4u) + 3u, &out, &out_n, &hits));
    CHECK(out == NULL);

    /* 6. Vendor gate: only Qualcomm (0x5143) enabled; NVIDIA/Intel/SwiftShader skipped. */
    const char *orig_env = getenv("ORCHESTELLA_VK_DISABLE_SPIRV_BITCAST_ZERO");
    char saved_env[64] = {0};
    bool had_env = (orig_env != NULL);
    if (had_env) snprintf(saved_env, sizeof(saved_env), "%s", orig_env);
    unsetenv("ORCHESTELLA_VK_DISABLE_SPIRV_BITCAST_ZERO");
    CHECK(uml_vk_spirv_bitcast_zero_enabled(0x5143u));
    CHECK(!uml_vk_spirv_bitcast_zero_enabled(0x10DEu));
    CHECK(!uml_vk_spirv_bitcast_zero_enabled(0x8086u));
    CHECK(!uml_vk_spirv_bitcast_zero_enabled(0x1AE0u));

    /* 7. Env switch: ORCHESTELLA_VK_DISABLE_SPIRV_BITCAST_ZERO=1 disables even on Qualcomm. */
    setenv("ORCHESTELLA_VK_DISABLE_SPIRV_BITCAST_ZERO", "1", 1);
    CHECK(!uml_vk_spirv_bitcast_zero_enabled(0x5143u));
    setenv("ORCHESTELLA_VK_DISABLE_SPIRV_BITCAST_ZERO", "0", 1);
    CHECK(uml_vk_spirv_bitcast_zero_enabled(0x5143u));
    if (had_env) setenv("ORCHESTELLA_VK_DISABLE_SPIRV_BITCAST_ZERO", saved_env, 1);
    else unsetenv("ORCHESTELLA_VK_DISABLE_SPIRV_BITCAST_ZERO");
    printf("PASS test_spirv_normalize_bitcast_pos_zero\n");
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

static void test_concurrent_icd_connections(bool isolate) {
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
    if (isolate) {
        /* Neither idle client will send another request. The service must
         * stop accepting, wake its own streams and leave other FDs alone. */
        int unrelated[2];
        CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, unrelated) == 0);
        CHECK(host_accepting());
        atomic_store(&g_quarantine_seen, true);
        CHECK(!host_accepting());
        uint64_t start = host_monotonic_ns();
        CHECK(drain_owned_clients() == 0);
        CHECK(host_monotonic_ns() - start < 2500000000ull);
        char byte;
        for (unsigned i = 0; i < 2; ++i) {
            CHECK(recv(clients[i], &byte, 1, MSG_DONTWAIT) == 0);
            close(clients[i]);
        }
        CHECK(send(unrelated[0], "x", 1, MSG_NOSIGNAL) == 1);
        CHECK(recv(unrelated[1], &byte, 1, MSG_DONTWAIT) == 1 && byte == 'x');
        close(unrelated[0]);
        close(unrelated[1]);
        CHECK(uml_vk_quota_handle_count(&g_quota) == 0);
        atomic_store(&g_quarantine_seen, false);
        puts("PASS quarantine_with_idle_clients");
    } else for (unsigned i = 0; i < 2; ++i) {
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
    hd.trace_sync = true;
    HostSubmitMeta first = {0}, next = {0};
    host_capture_recordings(&hd, &first, ids, 1);
    CHECK(first.cb_recordings[0] != 0u);
    host_cmd_stats_store(&hd, &st1);
    host_capture_recordings(&hd, &next, ids, 1);
    CHECK(next.cb_ids[0] == first.cb_ids[0] && next.cb_recordings[0] > first.cb_recordings[0]);
    host_cmd_stats_reset(&hd, 101u);
    host_capture_recordings(&hd, &next, ids, 1);
    CHECK(next.cb_recordings[0] == 0u && first.cb_recordings[0] != 0u);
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
            struct stat id = {0};
            CHECK(!lstat(tmp_path, &id));
            CHECK(qa_match_turnip(tmp_path, sha, &id));
            CHECK(!qa_match_turnip(tmp_path, "wrong", &id));
            id.st_mode |= S_IWGRP;
            CHECK(!qa_match_turnip(tmp_path, sha, &id));
            id.st_mode &= ~S_IWGRP;
            id.st_nlink = 2;
            CHECK(!qa_match_turnip(tmp_path, sha, &id));
            unlink(tmp_path);
        }
    }
    const char *qa = "/data/app/~~abc/io.github.nyzeep.orchestella.qa.s2r06g1-xyz/lib/arm64/libuml_vk_host_turnip.so";
    char sibling[256];
    CHECK(qa_turnip_path(qa, sibling, sizeof(sibling)));
    CHECK(!strcmp(sibling, "/data/app/~~abc/io.github.nyzeep.orchestella.qa.s2r06g1-xyz/lib/arm64/libvulkan_freedreno.so"));
    CHECK(!qa_turnip_path(qa, sibling, strlen(sibling)));
    CHECK(!qa_turnip_path("/data/app/unrelated-user/lib/arm64/libuml_vk_host_turnip.so", sibling, sizeof(sibling)));
    CHECK(!qa_turnip_path("/data/local/tmp/libuml_vk_host_turnip.so", sibling, sizeof(sibling)));
    CHECK(!qa_turnip_path("/data/app/io.github.nyzeep.orchestella.qa.s2r06g1-x/lib/arm64/libuml_vk_host.so",
                          sibling, sizeof(sibling)));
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
    host_meta_record_pipe(&hd, 20u, 0x1111ull, 0x2222ull, true, false, true);
    host_meta_record_rp(&hd, 30u, 1u, VK_FORMAT_B8G8R8A8_UNORM, 1u, 0u, 0u, 2u);
    host_meta_record_fb(&hd, 40u, 512u, 384u, 1u, 0u, NULL);
    HostRpMeta rpm; HostFbMeta fbm; HostPipeMeta pm;
    CHECK(host_meta_lookup_rp(&hd, 30u, &rpm) && rpm.fmt0 == VK_FORMAT_B8G8R8A8_UNORM);
    CHECK(host_meta_lookup_fb(&hd, 40u, &fbm) && fbm.width == 512u && fbm.height == 384u);
    CHECK(host_meta_lookup_pipe(&hd, 20u, &pm) && pm.vs_hash == 0x1111ull && pm.blend_enable == 1u);
    HostSubmitMeta signal = {.sig_sem_id = 9u, .sig_sem_count = 1u};
    HostSubmitMeta mixed = {.sig_sem_id = 8u, .sig_sem_count = 2u};
    trace_signal_slot(&mixed, 8u, 0u);
    trace_signal_slot(&mixed, 9u, 17u);
    CHECK(mixed.valued_signals == 1 && mixed.valued_sem_id == 9u);
    trace_signal_slot(&mixed, 10u, 3u);
    CHECK(mixed.valued_signals == 2);
    (void)host_record_submit_ex(&hd, 1u, 0u, 16u, 1u, VK_SUCCESS, NULL, &signal);
    (void)host_record_submit_ex(&hd, 1u, 0u, 17u, 1u, VK_SUCCESS, &st, &signal);
    HostSubmitTrace candidate = hd.recent_submits[1];
    CHECK(host_matches_wait(&candidate, 9u) && !host_matches_wait(&candidate, 10u));
    candidate.meta.sig_sem_count = 2u;
    CHECK(!host_matches_wait(&candidate, 9u));
    candidate.meta = signal;
    candidate.result = VK_ERROR_DEVICE_LOST;
    CHECK(!host_matches_wait(&candidate, 9u));
    host_dump_recent_submits_sig(&hd, "unit_sig", VK_TIMEOUT, 17u, 16u, 9u);

    rb_free(&stream);
    pthread_mutex_destroy(&hd.diag_lock);
    printf("PASS test_host_diag_push_desc_draw_cap_and_sha256\n");
}

static pthread_mutex_t g_test_wait_idle_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_test_wait_idle_cond = PTHREAD_COND_INITIALIZER;
static bool            g_test_wait_idle_release = false;
static bool            g_test_wait_idle_exited = false;
static uint32_t        g_test_destroy_dev_calls = 0u;
static uint32_t        g_test_destroy_buf_calls = 0u;
static uint32_t        g_test_queue_wait_idle_calls = 0u;
static uint32_t        g_test_barrier_calls = 0u;
static uint32_t        g_test_barrier2_calls = 0u;
static VkResult        g_test_wait_idle_return = VK_SUCCESS;

static VKAPI_ATTR VkResult VKAPI_CALL mock_dev_wait_idle_immediate(VkDevice d) {
    (void)d;
    return g_test_wait_idle_return;
}

static VKAPI_ATTR VkResult VKAPI_CALL mock_dev_wait_idle_hung(VkDevice d) {
    (void)d;
    pthread_mutex_lock(&g_test_wait_idle_lock);
    while (!g_test_wait_idle_release) {
        pthread_cond_wait(&g_test_wait_idle_cond, &g_test_wait_idle_lock);
    }
    g_test_wait_idle_exited = true;
    pthread_cond_broadcast(&g_test_wait_idle_cond);
    pthread_mutex_unlock(&g_test_wait_idle_lock);
    return VK_ERROR_DEVICE_LOST;
}

static VKAPI_ATTR void VKAPI_CALL mock_destroy_device_count(
        VkDevice d, const VkAllocationCallbacks *a) {
    (void)d; (void)a;
    g_test_destroy_dev_calls++;
}

static VKAPI_ATTR void VKAPI_CALL mock_destroy_buffer_count(
        VkDevice d, VkBuffer b, const VkAllocationCallbacks *a) {
    (void)d; (void)b; (void)a;
    g_test_destroy_buf_calls++;
}

static VKAPI_ATTR VkResult VKAPI_CALL mock_queue_wait_idle_count(VkQueue q) {
    (void)q;
    g_test_queue_wait_idle_calls++;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL mock_queue_submit_ok(
        VkQueue q, uint32_t cnt, const VkSubmitInfo *si, VkFence f) {
    (void)q; (void)cnt; (void)si; (void)f;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL mock_cmd_begin_rp(
        VkCommandBuffer cb, const VkRenderPassBeginInfo *bi, VkSubpassContents c) {
    (void)cb; (void)bi; (void)c;
}

static VKAPI_ATTR void VKAPI_CALL mock_cmd_end_rp(VkCommandBuffer cb) {
    (void)cb;
}

static VKAPI_ATTR void VKAPI_CALL mock_push_desc(VkCommandBuffer cb, VkPipelineBindPoint bp,
        VkPipelineLayout layout, uint32_t index, uint32_t count, const VkWriteDescriptorSet *writes) {
    (void)cb; (void)bp; (void)layout; (void)index;
    CHECK(count == 1 && writes[0].pImageInfo != NULL);
}

static VKAPI_ATTR void VKAPI_CALL unexpected_instance_destroy(VkInstance inst, const VkAllocationCallbacks *alloc) {
    (void)inst; (void)alloc;
    CHECK(false);
}

static VKAPI_ATTR void VKAPI_CALL mock_cmd_begin_rendering(
        VkCommandBuffer cb, const VkRenderingInfo *ri) {
    (void)cb; (void)ri;
}

static VKAPI_ATTR void VKAPI_CALL mock_cmd_end_rendering(VkCommandBuffer cb) {
    (void)cb;
}

static VKAPI_ATTR void VKAPI_CALL mock_cmd_bind_pipe(
        VkCommandBuffer cb, VkPipelineBindPoint bp, VkPipeline p) {
    (void)cb; (void)bp; (void)p;
}

static VKAPI_ATTR void VKAPI_CALL mock_cmd_bind_desc(
        VkCommandBuffer cb, VkPipelineBindPoint bp, VkPipelineLayout pl,
        uint32_t first, uint32_t cnt, const VkDescriptorSet *sets,
        uint32_t dcnt, const uint32_t *dyns) {
    (void)cb; (void)bp; (void)pl; (void)first; (void)cnt; (void)sets; (void)dcnt; (void)dyns;
}

static VKAPI_ATTR void VKAPI_CALL mock_cmd_barrier_count(
        VkCommandBuffer cb, VkPipelineStageFlags s, VkPipelineStageFlags d,
        VkDependencyFlags dep, uint32_t mc, const VkMemoryBarrier *mb,
        uint32_t bc, const VkBufferMemoryBarrier *bb,
        uint32_t ic, const VkImageMemoryBarrier *ib) {
    (void)cb; (void)s; (void)d; (void)dep; (void)mc; (void)mb; (void)bc; (void)bb; (void)ic; (void)ib;
    g_test_barrier_calls++;
}

static VKAPI_ATTR void VKAPI_CALL mock_cmd_barrier2_count(
        VkCommandBuffer cb, const VkDependencyInfo *di) {
    (void)cb; (void)di;
    g_test_barrier2_calls++;
}

static HostDevice *alloc_test_host_device(HostSession *s, PFN_vkDeviceWaitIdle wait_fn) {
    HostDevice *hd = (HostDevice *)calloc(1u, sizeof(HostDevice));
    CHECK(hd != NULL);
    hd->dev = (VkDevice)(uintptr_t)0xCAFEu;
    hd->fn.vkDeviceWaitIdle = wait_fn;
    hd->fn.vkDestroyDevice = mock_destroy_device_count;
    hd->fn.vkDestroyBuffer = mock_destroy_buffer_count;
    hd->destroy_drain_timeout_ms = 60u;
    hd->destroy_wait_idle_timeout_ms = 60u;
    pthread_mutex_init(&hd->diag_lock, NULL);
    host_init_monotonic_cond(&hd->drain_cond);
    hd->id = session_ht_insert(s, UML_VK_HT_DEVICE, 0u, (uint64_t)(uintptr_t)hd->dev, hd);
    CHECK(hd->id != 0u);
    CHECK(session_ht_insert(s, UML_VK_HT_BUFFER, hd->id, (uint64_t)(uintptr_t)0xBEEFu, NULL) != 0u);
    hd->next = s->devs;
    s->devs = hd;
    return hd;
}

static void free_test_quarantined_devs(HostSession *s) {
    while (s->quarantined_devs) {
        HostDevice *q = s->quarantined_devs;
        s->quarantined_devs = q->next;
        pthread_cond_destroy(&q->drain_cond);
        pthread_mutex_destroy(&q->diag_lock);
        free(q);
    }
}

static void test_host_bounded_destroy_device_and_quarantine(void) {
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

    /* 1. Normal VK_SUCCESS teardown destroys child buffer & VkDevice cleanly. */
    g_test_wait_idle_return = VK_SUCCESS;
    g_test_destroy_dev_calls = 0u;
    g_test_destroy_buf_calls = 0u;
    HostDevice *hd1 = alloc_test_host_device(&s, mock_dev_wait_idle_immediate);
    pthread_mutex_lock(&s.lock);
    CHECK(destroy_host_device_locked(&s, hd1) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    CHECK(g_test_destroy_buf_calls == 1u && g_test_destroy_dev_calls == 1u);
    CHECK(s.devs == NULL && s.quarantined_devs == NULL);

    /* 2. VK_ERROR_DEVICE_LOST from vkDeviceWaitIdle still destroys children & device cleanly. */
    g_test_wait_idle_return = VK_ERROR_DEVICE_LOST;
    g_test_destroy_dev_calls = 0u;
    g_test_destroy_buf_calls = 0u;
    HostDevice *hd2 = alloc_test_host_device(&s, mock_dev_wait_idle_immediate);
    pthread_mutex_lock(&s.lock);
    CHECK(destroy_host_device_locked(&s, hd2) == VK_ERROR_DEVICE_LOST);
    pthread_mutex_unlock(&s.lock);
    CHECK(g_test_destroy_buf_calls == 1u && g_test_destroy_dev_calls == 1u);
    CHECK(s.devs == NULL && s.quarantined_devs == NULL);

    /* 3. Stuck in_flight_ops times out within budget & quarantines without destroying resources. */
    g_test_destroy_dev_calls = 0u;
    g_test_destroy_buf_calls = 0u;
    HostDevice *hd3 = alloc_test_host_device(&s, mock_dev_wait_idle_immediate);
    hd3->in_flight_ops = 1u;
    uint64_t t0 = host_monotonic_ns();
    pthread_mutex_lock(&s.lock);
    CHECK(destroy_host_device_locked(&s, hd3) == VK_ERROR_DEVICE_LOST);
    pthread_mutex_unlock(&s.lock);
    uint64_t dt_ms = (host_monotonic_ns() - t0) / 1000000ull;
    CHECK(dt_ms >= 40u && dt_ms < 1000u);
    CHECK(g_test_destroy_buf_calls == 0u && g_test_destroy_dev_calls == 0u);
    CHECK(s.devs == NULL && s.quarantined_devs == hd3 && hd3->quarantined);
    CHECK(lookup_dev(&s, hd3->id) == NULL);

    /* 4. Hung vkDeviceWaitIdle times out within budget & quarantines without destroying resources. */
    g_test_destroy_dev_calls = 0u;
    g_test_destroy_buf_calls = 0u;
    pthread_mutex_lock(&g_test_wait_idle_lock);
    g_test_wait_idle_release = false;
    g_test_wait_idle_exited = false;
    pthread_mutex_unlock(&g_test_wait_idle_lock);
    HostDevice *hd4 = alloc_test_host_device(&s, mock_dev_wait_idle_hung);
    t0 = host_monotonic_ns();
    pthread_mutex_lock(&s.lock);
    CHECK(destroy_host_device_locked(&s, hd4) == VK_ERROR_DEVICE_LOST);
    pthread_mutex_unlock(&s.lock);
    dt_ms = (host_monotonic_ns() - t0) / 1000000ull;
    CHECK(dt_ms >= 40u && dt_ms < 1000u);
    CHECK(g_test_destroy_buf_calls == 0u && g_test_destroy_dev_calls == 0u);
    CHECK(s.devs == NULL && s.quarantined_devs == hd4 && hd4->quarantined);

    /* A guest may send OP_DESTROY_INSTANCE while the detached driver wait
     * is still in progress. The parent of a quarantined device must survive. */
    s.inst = (VkInstance)(uintptr_t)0x1u;
    s.ifn.vkDestroyInstance = unexpected_instance_destroy;
    uint64_t iid = session_ht_insert(&s, UML_VK_HT_INSTANCE, 0u, (uint64_t)(uintptr_t)s.inst, NULL);
    uint32_t flags = 0u;
    RemBuf resp;
    rb_init(&resp, 32);
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_DESTROY_INSTANCE, 0u, (const uint8_t *)&iid, sizeof(iid), &resp, &flags)
          == VK_ERROR_DEVICE_LOST);
    CHECK(s.inst != VK_NULL_HANDLE);
    g_test_wait_idle_return = VK_ERROR_OUT_OF_HOST_MEMORY;
    HostDevice *oom = alloc_test_host_device(&s, mock_dev_wait_idle_immediate);
    CHECK(destroy_host_device_locked(&s, oom) != VK_SUCCESS);
    CHECK(s.quarantined_devs == oom && g_test_destroy_dev_calls == 0 && g_test_destroy_buf_calls == 0);
    pthread_mutex_unlock(&s.lock);
    rb_free(&resp);

    /* Unblock detached wait-idle thread before process exit so ASan/LSan reports 0 leaks. */
    pthread_mutex_lock(&g_test_wait_idle_lock);
    g_test_wait_idle_release = true;
    pthread_cond_broadcast(&g_test_wait_idle_cond);
    while (!g_test_wait_idle_exited) {
        pthread_cond_wait(&g_test_wait_idle_cond, &g_test_wait_idle_lock);
    }
    pthread_mutex_unlock(&g_test_wait_idle_lock);
    usleep(10000);

    pthread_mutex_lock(&s.lock);
    destroy_session_locked(&s);
    free_test_quarantined_devs(&s);
    pthread_mutex_unlock(&s.lock);
    pthread_mutex_destroy(&s.lock);
    uml_vk_quota_destroy(&g_quota);
    printf("PASS test_host_bounded_destroy_device_and_quarantine\n");
}

static void test_uniform_window(void) {
    CHECK(host_uniform_window(4096, 256, 384, 256, 512) == 384);
    CHECK(host_uniform_window(4096, 3840, VK_WHOLE_SIZE, 256, 512) == 256);
    CHECK(!host_uniform_window(4096, 128, 256, 256, 512));
    CHECK(!host_uniform_window(4096, 4096, VK_WHOLE_SIZE, 256, 512));
    CHECK(!host_uniform_window(4096, 3840, 257, 256, 512));
    CHECK(!host_uniform_window(4096, 0, VK_WHOLE_SIZE, 256, 512));
    CHECK(!host_uniform_window(UINT64_MAX, UINT64_MAX - 255, 256, 256, 512));
    CHECK(!host_uniform_window(4096, 0, 256, 0, 512));
    CHECK(!host_uniform_window(4096, 0, 0, 256, 512));
    printf("PASS test_uniform_window\n");
}

static unsigned boundary_step;
static void check_color_begin(VkCommandBuffer cb, const VkRenderingInfo *ri) {
    (void)cb;
    CHECK(boundary_step % 4 == 0);
    CHECK(ri->renderArea.extent.width == 1278 && ri->renderArea.extent.height == 692);
    CHECK(ri->colorAttachmentCount == 1 && ri->pColorAttachments->imageView == (VkImageView)0x102u);
    CHECK(ri->pColorAttachments->loadOp == VK_ATTACHMENT_LOAD_OP_LOAD &&
          ri->pColorAttachments->storeOp == VK_ATTACHMENT_STORE_OP_STORE);
    ++boundary_step;
}

static void check_color_end(VkCommandBuffer cb) {
    (void)cb;
    CHECK(boundary_step % 4 == 2 || boundary_step == 8 || boundary_step == 11 || boundary_step == 23);
    ++boundary_step;
}

static void check_color_draw(VkCommandBuffer cb, uint32_t vc, uint32_t ic, uint32_t fv, uint32_t fi) {
    (void)cb;
    CHECK(vc == 4 && ic == (boundary_step == 1 ? 4u : 1u) && !fv && !fi);
    ++boundary_step;
}

static void check_color_barrier(VkCommandBuffer cb, VkPipelineStageFlags src, VkPipelineStageFlags dst,
        VkDependencyFlags flags, uint32_t mc, const VkMemoryBarrier *mb, uint32_t bc,
        const VkBufferMemoryBarrier *bb, uint32_t ic, const VkImageMemoryBarrier *ib) {
    (void)cb;
    CHECK(boundary_step % 4 == 3 && !flags && !bc && !bb && !ic && !ib);
    CHECK(src == VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT && src == dst);
    CHECK(mc == 1 && mb->srcAccessMask == VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT &&
          mb->dstAccessMask == (VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT));
    ++boundary_step;
}

static void check_color_rp(VkCommandBuffer cb, const VkRenderPassBeginInfo *rp, VkSubpassContents c) {
    (void)cb;
    const VkRenderPassAttachmentBeginInfo *views = rp->pNext;
    CHECK(c == VK_SUBPASS_CONTENTS_INLINE && rp->framebuffer == (VkFramebuffer)0x104u);
    CHECK(views && views->attachmentCount == 1 && views->pAttachments[0] == (VkImageView)0x102u);
    CHECK(!rp->clearValueCount && !rp->pClearValues && boundary_step % 4 == 0);
    ++boundary_step;
}

static void check_overview_boundary(HostSession *s, HostDevice *hd, uint64_t view, uint64_t opaque,
                                    uint64_t over) {
    HostDevFns saved = hd->fn;
    hd->fn.vkCmdBeginRenderingKHR = check_color_begin;
    hd->fn.vkCmdEndRenderingKHR = check_color_end;
    hd->fn.vkCmdBeginRenderPass = check_color_rp;
    hd->fn.vkCmdEndRenderPass = check_color_end;
    hd->fn.vkCmdDraw = check_color_draw;
    hd->fn.vkCmdPipelineBarrier = check_color_barrier;
    RemBuf stream;
    rb_init(&stream, 512);
    VkRect2D area = {{0, 0}, {1278, 692}};
    VkClearValue clear = {0};
    rb_u32(&stream, CMD_BEGIN_RENDERING); rb_u32(&stream, 0);
    rb_write(&stream, &area, sizeof(area));
    rb_u32(&stream, 1); rb_u32(&stream, 0); rb_u32(&stream, 1);
    rb_u32(&stream, 0); rb_u32(&stream, 0);
    rb_u64(&stream, view); rb_u32(&stream, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
    rb_u32(&stream, 0); rb_u64(&stream, 0); rb_u32(&stream, 0);
    rb_u32(&stream, VK_ATTACHMENT_LOAD_OP_LOAD); rb_u32(&stream, VK_ATTACHMENT_STORE_OP_STORE);
    rb_write(&stream, &clear, sizeof(clear));
    size_t draw_start = stream.len;
    for (unsigned i = 0; i < 7; ++i) {
        rb_u32(&stream, CMD_BIND_PIPELINE); rb_u32(&stream, VK_PIPELINE_BIND_POINT_GRAPHICS);
        rb_u64(&stream, (0x5eu & (1u << i)) ? over : opaque);
        rb_u32(&stream, CMD_DRAW); rb_u32(&stream, 4); rb_u32(&stream, i ? 1 : 4);
        rb_u32(&stream, 0); rb_u32(&stream, 0);
    }
    rb_u32(&stream, CMD_END_RENDERING);
    for (unsigned on = 0; on < 3; ++on) {
        boundary_step = 0;
        HostCmdStats st = {0};
        g_isolated_diagnostics = on;
        setenv("ORCHESTELLA_VK_DIAG_COLOR_BOUNDARY", on == 2 ? "each" : "1", 1);
        CHECK(host_replay_cmd_stream(s, hd, (VkCommandBuffer)0x1, stream.data, stream.len,
                                     NULL, NULL, &st) == VK_SUCCESS);
        CHECK(st.draws == 7 && !st.detail.draws_skipped && st.detail.draw_over_mask == 0x5eu);
        unsigned count = on == 2 ? 5 : on;
        CHECK(boundary_step == 9 + count * 3 && st.detail.color_restarts == count);
        unsetenv("ORCHESTELLA_VK_DIAG_COLOR_BOUNDARY");
        g_isolated_diagnostics = false;
    }
    /* The legacy imageless attachment lives only inside the begin decoder.
     * A restart must own its copy and never re-run a CLEAR. */
    uint64_t rp = session_ht_insert(s, UML_VK_HT_RENDER_PASS, hd->id, 0x1031u, NULL);
    uint64_t fb = session_ht_insert(s, UML_VK_HT_FRAMEBUFFER, hd->id, 0x104u, NULL);
    host_meta_record_fb(hd, fb, 1278, 692, 1, 0, NULL);
    RemBuf legacy;
    rb_init(&legacy, 512);
    rb_u32(&legacy, CMD_BEGIN_RENDER_PASS); rb_u64(&legacy, rp); rb_u64(&legacy, fb);
    rb_write(&legacy, &area, sizeof(area));
    rb_u32(&legacy, 0); rb_u32(&legacy, 0); rb_u32(&legacy, 1);
    rb_u32(&legacy, 1); rb_u64(&legacy, view);
    rb_write(&legacy, stream.data + draw_start, stream.len - draw_start - sizeof(uint32_t));
    rb_u32(&legacy, CMD_END_RENDER_PASS);
    g_isolated_diagnostics = true;
    setenv("ORCHESTELLA_VK_DIAG_COLOR_BOUNDARY", "each", 1);
    for (unsigned i = 0; i < 2; ++i) {
        uint64_t pass = i ? session_ht_insert(s, UML_VK_HT_RENDER_PASS, hd->id, 0x1032u, NULL) : rp;
        memcpy(legacy.data + 4, &pass, sizeof(pass));
        host_meta_record_rp(hd, pass, 1, VK_FORMAT_R8G8B8A8_UNORM,
                            i ? VK_ATTACHMENT_LOAD_OP_LOAD : VK_ATTACHMENT_LOAD_OP_DONT_CARE,
                            VK_ATTACHMENT_STORE_OP_STORE, 2, 2);
        boundary_step = 0;
        HostCmdStats st = {0};
        CHECK(host_replay_cmd_stream(s, hd, (VkCommandBuffer)0x1, legacy.data, legacy.len,
                                     NULL, NULL, &st) == VK_SUCCESS);
        CHECK(boundary_step == (i ? 24u : 9u) && st.detail.color_restarts == i * 5);
    }
    unsetenv("ORCHESTELLA_VK_DIAG_COLOR_BOUNDARY");
    g_isolated_diagnostics = false;
    rb_free(&legacy);
    rb_free(&stream);
    hd->fn = saved;
}

static void test_host_b2_diagnostics_aggregate_barriers_and_switches(void) {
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
    CHECK(hd != NULL);
    hd->dev = (VkDevice)(uintptr_t)0xD00Du;
    hd->trace_sync = true;
    hd->fn.vkCmdBeginRenderPass = mock_cmd_begin_rp;
    hd->fn.vkCmdEndRenderPass = mock_cmd_end_rp;
    hd->fn.vkCmdBeginRenderingKHR = mock_cmd_begin_rendering;
    hd->fn.vkCmdEndRenderingKHR = mock_cmd_end_rendering;
    hd->fn.vkCmdBindPipeline = mock_cmd_bind_pipe;
    hd->fn.vkCmdBindDescriptorSets = mock_cmd_bind_desc;
    hd->fn.vkCmdDraw = mock_cmd_draw;
    hd->fn.vkCmdPipelineBarrier = mock_cmd_barrier_count;
    hd->fn.vkCmdPipelineBarrier2KHR = mock_cmd_barrier2_count;
    hd->fn.vkQueueSubmit = mock_queue_submit_ok;
    hd->fn.vkQueueWaitIdle = mock_queue_wait_idle_count;
    pthread_mutex_init(&hd->diag_lock, NULL);
    host_init_monotonic_cond(&hd->drain_cond);
    hd->id = session_ht_insert(&s, UML_VK_HT_DEVICE, 0u, (uint64_t)(uintptr_t)hd->dev, hd);
    CHECK(hd->id != 0u);
    hd->next = s.devs;
    s.devs = hd;

    /* Populate image -> image_view -> framebuffer -> renderpass -> descriptor -> pipelines. */
    uint64_t img_id = session_ht_insert(&s, UML_VK_HT_IMAGE, hd->id, 0x101u, NULL);
    uint64_t view_id = session_ht_insert(&s, UML_VK_HT_IMAGE_VIEW, hd->id, 0x102u, NULL);
    uint64_t rp_id = session_ht_insert(&s, UML_VK_HT_RENDER_PASS, hd->id, 0x103u, NULL);
    uint64_t fb_id = session_ht_insert(&s, UML_VK_HT_FRAMEBUFFER, hd->id, 0x104u, NULL);
    uint64_t pl_id = session_ht_insert(&s, UML_VK_HT_PIPELINE_LAYOUT, hd->id, 0x105u, NULL);
    uint64_t ds_id = session_ht_insert(&s, UML_VK_HT_DESCRIPTOR_SET, hd->id, 0x106u, NULL);
    uint64_t pipe1_id = session_ht_insert(&s, UML_VK_HT_PIPELINE, hd->id, 0x107u, NULL);
    uint64_t pipe2_id = session_ht_insert(&s, UML_VK_HT_PIPELINE, hd->id, 0x108u, NULL);
    uint64_t cb1_id = session_ht_insert(&s, UML_VK_HT_COMMAND_BUFFER, hd->id, 0x109u, NULL);
    uint64_t cb2_id = session_ht_insert(&s, UML_VK_HT_COMMAND_BUFFER, hd->id, 0x10Au, NULL);
    HostQueue *hq = (HostQueue *)calloc(1u, sizeof(HostQueue));
    pthread_mutex_init(&hq->queue_lock, NULL);
    hq->queue = (VkQueue)(uintptr_t)0x10Bu;
    uint64_t q_id = session_ht_insert(&s, UML_VK_HT_QUEUE, hd->id, (uint64_t)(uintptr_t)hq->queue, hq);
    CHECK(img_id && view_id && rp_id && fb_id && pl_id && ds_id && pipe1_id && pipe2_id && cb1_id && cb2_id && q_id);

    host_meta_record_img(hd, img_id, VK_FORMAT_R8G8B8A8_UNORM, 630u, 674u, 0x10u);
    host_meta_record_view(hd, view_id, img_id, VK_FORMAT_R8G8B8A8_UNORM);
    host_meta_record_rp(hd, rp_id, 1u, VK_FORMAT_R8G8B8A8_UNORM, 1u, 0u, 0u, 2u);
    uint64_t fb_views[1] = { view_id };
    host_meta_record_fb(hd, fb_id, 630u, 674u, 1u, 1u, fb_views);
    host_meta_record_desc_alloc(hd, ds_id);
    host_meta_record_desc_update(hd, ds_id, 0xABCD1234ull);
    const uint64_t fs_hash_target = (0x11223344ull << 32) | 0x55667788ull;
    const uint64_t fs_hash_other  = (0x88776655ull << 32) | 0x44332211ull;
    host_meta_record_pipe(hd, pipe1_id, 0xAAAA0001ull, fs_hash_target, true, false, true);
    uint64_t solid = session_ht_insert(&s, UML_VK_HT_PIPELINE, hd->id, 0x1090u, NULL);
    host_meta_record_pipe(hd, solid, 0xAAAA0002ull, fs_hash_other, false, false, false);
    check_overview_boundary(&s, hd, view_id, solid, pipe1_id);
    host_meta_record_pipe(hd, pipe2_id, 0xAAAA0002ull, fs_hash_other, false, true, false);

    /* CB1: CMD_PIPELINE_BARRIER + CMD_PIPELINE_BARRIER2 (image transitions). */
    RemBuf s1;
    rb_init(&s1, 512u);
    rb_u32(&s1, CMD_PIPELINE_BARRIER);
    rb_u32(&s1, VK_PIPELINE_STAGE_TRANSFER_BIT);
    rb_u32(&s1, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
    rb_u32(&s1, 0u);
    rb_u32(&s1, 0u); rb_u32(&s1, 0u); rb_u32(&s1, 1u);
    rb_u32(&s1, VK_ACCESS_TRANSFER_WRITE_BIT);
    rb_u32(&s1, VK_ACCESS_SHADER_READ_BIT);
    rb_u32(&s1, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
    rb_u32(&s1, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    rb_u32(&s1, VK_QUEUE_FAMILY_IGNORED);
    rb_u32(&s1, VK_QUEUE_FAMILY_IGNORED);
    rb_u64(&s1, img_id);
    VkImageSubresourceRange rng = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u, 0u, 1u };
    rb_write(&s1, &rng, sizeof(rng));

    rb_u32(&s1, CMD_PIPELINE_BARRIER2);
    rb_u32(&s1, 0u);
    rb_u32(&s1, 0u); rb_u32(&s1, 0u); rb_u32(&s1, 1u);
    rb_u64(&s1, VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT);
    rb_u64(&s1, VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT);
    rb_u64(&s1, VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT);
    rb_u64(&s1, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
    rb_u32(&s1, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
    rb_u32(&s1, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    rb_u32(&s1, VK_QUEUE_FAMILY_IGNORED);
    rb_u32(&s1, VK_QUEUE_FAMILY_IGNORED);
    rb_u64(&s1, img_id);
    rb_write(&s1, &rng, sizeof(rng));

    HostCmdStats st1;
    memset(&st1, 0, sizeof(st1));
    st1.cb_id = cb1_id;
    g_test_barrier_calls = 0u;
    g_test_barrier2_calls = 0u;
    CHECK(host_replay_cmd_stream(&s, hd, (VkCommandBuffer)0x1, s1.data, s1.len, NULL, NULL, &st1) == VK_SUCCESS);
    CHECK(g_test_barrier_calls == 1u && g_test_barrier2_calls == 1u);
    CHECK(st1.detail.bar_detail_count == 2u);
    CHECK(st1.detail.bars[0].version == 1u && st1.detail.bars[0].res_gen > 0u);
    CHECK(st1.detail.bars[1].version == 2u && st1.detail.bars[1].old_lay == (uint32_t)VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
    host_cmd_stats_store(hd, &st1);

    /* CB2: RenderPass + BindDescriptorSets + BindPipeline(target) + Draw + BindPipeline(other) + Draw + EndRP. */
    RemBuf s2;
    rb_init(&s2, 512u);
    rb_u32(&s2, CMD_BEGIN_RENDER_PASS);
    rb_u64(&s2, rp_id); rb_u64(&s2, fb_id);
    VkRect2D area = { {0, 0}, {630u, 674u} };
    /* Reuse one imageless framebuffer and replace the render-time attachment.
     * A push descriptor with the same shape must reflect its changed image. */
    hd->fn.vkCmdPushDescriptorSetKHR = mock_push_desc;
    uint64_t img2 = session_ht_insert(&s, UML_VK_HT_IMAGE, hd->id, 0x121u, NULL);
    uint64_t view2 = session_ht_insert(&s, UML_VK_HT_IMAGE_VIEW, hd->id, 0x122u, NULL);
    uint64_t empty_fb = session_ht_insert(&s, UML_VK_HT_FRAMEBUFFER, hd->id, 0x123u, NULL);
    host_meta_record_img(hd, img2, VK_FORMAT_R8G8B8A8_UNORM, 630u, 674u, 0x10u);
    host_meta_record_view(hd, view2, img2, VK_FORMAT_R8G8B8A8_UNORM);
    host_meta_record_fb(hd, empty_fb, 630u, 674u, 1u, 0u, NULL);
    for (unsigned rp2 = 0; rp2 < 2; ++rp2) {
        HostCmdStats pair[2] = {0};
        for (unsigned i = 0; i < 2; ++i) {
            uint64_t view = i ? view2 : view_id;
            RemBuf cmds;
            rb_init(&cmds, 256);
            rb_u32(&cmds, rp2 ? CMD_BEGIN_RENDER_PASS2 : CMD_BEGIN_RENDER_PASS);
            rb_u64(&cmds, rp_id); rb_u64(&cmds, empty_fb); rb_write(&cmds, &area, sizeof(area));
            rb_u32(&cmds, 0u); rb_u32(&cmds, 0u); rb_u32(&cmds, 1u);
            rb_u32(&cmds, 1u); rb_u64(&cmds, view);
            rb_u32(&cmds, CMD_PUSH_DESC_SET); rb_u32(&cmds, VK_PIPELINE_BIND_POINT_GRAPHICS);
            rb_u64(&cmds, pl_id); rb_u32(&cmds, 0u); rb_u32(&cmds, 1u);
            rb_u32(&cmds, 0u); rb_u32(&cmds, 0u); rb_u32(&cmds, 1u);
            rb_u32(&cmds, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE); rb_u32(&cmds, 1u);
            rb_u64(&cmds, 0u); rb_u64(&cmds, i ? view_id : view2);
            rb_u32(&cmds, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            rb_u32(&cmds, rp2 ? CMD_END_RENDER_PASS2 : CMD_END_RENDER_PASS);
            CHECK(host_replay_cmd_stream(&s, hd, (VkCommandBuffer)0x2, cmds.data, cmds.len,
                                         NULL, NULL, &pair[i]) == VK_SUCCESS);
            CHECK(pair[i].detail.att_img_id[0] == (i ? img2 : img_id));
            CHECK(pair[i].detail.att_img_gen[0] != 0);
            rb_free(&cmds);
        }
        CHECK(pair[0].detail.att_img_gen[0] != pair[1].detail.att_img_gen[0]);
        CHECK(pair[0].detail.desc_ver_hash != pair[1].detail.desc_ver_hash);
    }
    rb_write(&s2, &area, sizeof(area));
    rb_u32(&s2, 0u); rb_u32(&s2, 0u); rb_u32(&s2, 0u);
    rb_u32(&s2, CMD_BIND_DESC_SETS);
    rb_u32(&s2, VK_PIPELINE_BIND_POINT_GRAPHICS);
    rb_u64(&s2, pl_id);
    rb_u32(&s2, 0u); rb_u32(&s2, 1u); rb_u32(&s2, 0u);
    rb_u64(&s2, ds_id);
    rb_u32(&s2, CMD_BIND_PIPELINE);
    rb_u32(&s2, VK_PIPELINE_BIND_POINT_GRAPHICS); rb_u64(&s2, pipe1_id);
    rb_u32(&s2, CMD_DRAW); rb_u32(&s2, 4u); rb_u32(&s2, 1u); rb_u32(&s2, 0u); rb_u32(&s2, 0u);
    rb_u32(&s2, CMD_BIND_PIPELINE);
    rb_u32(&s2, VK_PIPELINE_BIND_POINT_GRAPHICS); rb_u64(&s2, pipe2_id);
    rb_u32(&s2, CMD_DRAW); rb_u32(&s2, 6u); rb_u32(&s2, 1u); rb_u32(&s2, 0u); rb_u32(&s2, 0u);
    rb_u32(&s2, CMD_END_RENDER_PASS);

    /* Test SKIP_FS + FORCE_FULL_BARRIER on CB2. */
    hd->diag_skip_fs_hash = fs_hash_target;
    hd->diag_force_full_barrier = true;
    g_mock_draw_calls = 0u;
    g_test_barrier_calls = 0u;
    HostCmdStats st2;
    memset(&st2, 0, sizeof(st2));
    st2.cb_id = cb2_id;
    CHECK(host_replay_cmd_stream(&s, hd, (VkCommandBuffer)0x2, s2.data, s2.len, NULL, NULL, &st2) == VK_SUCCESS);
    CHECK(g_mock_draw_calls == 1u); /* target FS skipped, other FS executed */
    CHECK(st2.detail.draws_skipped == 1u && st2.detail.draw_detail_count == 2u);
    CHECK(g_test_barrier_calls == 2u); /* full barrier emitted before BeginRP and after EndRP */
    CHECK(st2.detail.desc_bind_count == 1u && st2.detail.desc_last_ver == 1u && st2.detail.desc_ver_hash != 0u);
    CHECK(st2.detail.att_img_id[0] == img_id && st2.detail.att_img_gen[0] > 0u);
    host_cmd_stats_store(hd, &st2);

    /* Multi-CB aggregation MUST preserve CB1 barriers alongside CB2 renderpass/draws. */
    uint64_t pair_ids[2] = { cb1_id, cb2_id };
    HostCmdStats agg;
    host_cmd_stats_aggregate(hd, pair_ids, 2u, &agg);
    CHECK(agg.barriers == 2u && agg.rps == 1u && agg.draws == 2u);
    CHECK(agg.detail.has_bar == 1u && agg.detail.bar_detail_count == 2u);
    CHECK(agg.detail.bars[0].version == 1u && agg.detail.bars[1].version == 2u);
    CHECK(agg.detail.rp_att_count == 1u && agg.detail.fb_width == 630u && agg.detail.fb_height == 674u);
    CHECK(agg.detail.att_img_id[0] == img_id && agg.detail.att_img_gen[0] > 0u);
    CHECK(agg.detail.draw_detail_count == 2u && agg.detail.draws_skipped == 1u);

    /* SERIALIZE_SUBMIT invokes vkQueueWaitIdle after vkQueueSubmit. */
    hd->diag_serialize_submit = true;
    g_test_queue_wait_idle_calls = 0u;
    RemBuf sub_req, sub_resp;
    rb_init(&sub_req, 256u);
    rb_init(&sub_resp, 64u);
    rb_u64(&sub_req, hd->id);
    rb_u64(&sub_req, q_id);
    rb_u32(&sub_req, 1u); /* scnt */
    rb_u64(&sub_req, 0u); /* fence */
    rb_u32(&sub_req, 0u); rb_u32(&sub_req, 2u); rb_u32(&sub_req, 0u); rb_u32(&sub_req, 0u);
    rb_u64(&sub_req, cb1_id); rb_u64(&sub_req, cb2_id);
    uint32_t rflags = 0u;
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_QUEUE_SUBMIT, 0u, sub_req.data, sub_req.len, &sub_resp, &rflags) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    CHECK(g_test_queue_wait_idle_calls == 1u);
    CHECK(hd->submit_seq == 1u && hd->recent_submits[0].meta.queue_id == q_id);
    CHECK(hd->recent_submits[0].meta.batch_count == 1u && hd->recent_submits[0].meta.submit_tid_sig != 0u);
    CHECK(hd->recent_submits[0].cmd_stats.detail.bar_detail_count == 2u);
    host_dump_recent_submits_sig(hd, "b2_unit_check", VK_TIMEOUT, 0u, 0u, 0u);

    /* Anonymous SPIR-V dump env validation & atomic non-overwriting write. */
    char dir_tmpl[] = "/tmp/uml-vk-spv-XXXXXX";
    char *tmp_dir = mkdtemp(dir_tmpl);
    CHECK(tmp_dir != NULL);
    setenv("ORCHESTELLA_VK_DIAG_DUMP_SPV_DIR", "../bad", 1);
    char parsed_dir[256];
    CHECK(!host_diag_dump_spv_dir_env(parsed_dir));
    setenv("ORCHESTELLA_VK_DIAG_DUMP_SPV_DIR", tmp_dir, 1);
    CHECK(host_diag_dump_spv_dir_env(parsed_dir));
    snprintf(hd->diag_dump_spv_dir, sizeof(hd->diag_dump_spv_dir), "%s", parsed_dir);
    uint32_t sample_spv[6] = { SPV_MAGIC_NUMBER, 0x00010000u, 0u, 8u, 0u, (1u << 16) | 56u };
    uint64_t spv_hash = host_fnv1a64(sample_spv, sizeof(sample_spv));
    host_dump_spv_module(hd, sample_spv, sizeof(sample_spv), spv_hash, false);
    CHECK(hd->spv_dump_count == 1u);
    /* Duplicate hash is skipped cleanly without incrementing count or overwriting. */
    host_dump_spv_module(hd, sample_spv, sizeof(sample_spv), spv_hash, false);
    CHECK(hd->spv_dump_count == 1u);
    char expected_file[320];
    snprintf(expected_file, sizeof(expected_file), "%s/spv_%016llx_orig.spv",
             tmp_dir, (unsigned long long)spv_hash);
    struct stat fst;
    CHECK(stat(expected_file, &fst) == 0 && (size_t)fst.st_size == sizeof(sample_spv));
    unlink(expected_file);
    rmdir(tmp_dir);
    unsetenv("ORCHESTELLA_VK_DIAG_DUMP_SPV_DIR");

    /* Verify SKIP_FS env parser (accepts exact 16-hex, rejects short/invalid). */
    char valid_skip_fs_hex[17];
    snprintf(valid_skip_fs_hex, sizeof(valid_skip_fs_hex), "%016llx", (unsigned long long)fs_hash_target);
    setenv("ORCHESTELLA_VK_DIAG_SKIP_FS", valid_skip_fs_hex, 1);
    CHECK(host_diag_skip_fs_hash_env() == fs_hash_target);
    /* A compiler A/B changes only the requested pipeline creation bit.
     * The FS and the draw stream must remain intact. */
    VkPipelineCreateFlags flags = VK_PIPELINE_CREATE_ALLOW_DERIVATIVES_BIT;
    setenv("ORCHESTELLA_VK_DIAG_TOGGLE_OPT_FS", valid_skip_fs_hex, 1);
    CHECK(!host_toggle_optimization(fs_hash_target, true, &flags));
    g_isolated_diagnostics = true;
    CHECK(!host_toggle_optimization(fs_hash_other, true, &flags));
    CHECK(!host_toggle_optimization(fs_hash_target, false, &flags));
    CHECK(host_toggle_optimization(fs_hash_target, true, &flags));
    CHECK(flags == (VK_PIPELINE_CREATE_ALLOW_DERIVATIVES_BIT | VK_PIPELINE_CREATE_DISABLE_OPTIMIZATION_BIT));
    CHECK(host_toggle_optimization(fs_hash_target, true, &flags));
    CHECK(flags == VK_PIPELINE_CREATE_ALLOW_DERIVATIVES_BIT);
    setenv("ORCHESTELLA_VK_DIAG_TOGGLE_OPT_FS", "short", 1);
    CHECK(!host_toggle_optimization(fs_hash_target, true, &flags));
    CHECK(!host_toggle_optimization(0, true, &flags));
    g_isolated_diagnostics = false;
    unsetenv("ORCHESTELLA_VK_DIAG_TOGGLE_OPT_FS");
    setenv("ORCHESTELLA_VK_DIAG_SKIP_FS", "short", 1);
    CHECK(host_diag_skip_fs_hash_env() == 0u);
    unsetenv("ORCHESTELLA_VK_DIAG_SKIP_FS");

    rb_free(&s1); rb_free(&s2); rb_free(&sub_req); rb_free(&sub_resp);
    pthread_mutex_lock(&s.lock);
    destroy_session_locked(&s);
    pthread_mutex_unlock(&s.lock);
    pthread_mutex_destroy(&s.lock);
    uml_vk_quota_destroy(&g_quota);
    printf("PASS test_host_b2_diagnostics_aggregate_barriers_and_switches\n");
}

static VkImageTiling g_r16_last_img_tiling = VK_IMAGE_TILING_OPTIMAL;
static bool g_r16_allow_linear = true;
static VkAttachmentLoadOp g_r16_last_rp_load_op = VK_ATTACHMENT_LOAD_OP_LOAD;
static uint32_t g_r16_last_begin_rp_clear_cnt = 0u;
static uint32_t g_r16_submit_calls = 0u;
static bool fail_second_submit;
static uint32_t g_r16_submit_nonnull_fences = 0u;
static uint32_t g_r16_submit_last_cnt = 0u;
static VkFence g_r16_submit_last_fence = VK_NULL_HANDLE;

static VKAPI_ATTR VkResult VKAPI_CALL mock_r16_img_fmt_props(
        VkPhysicalDevice pd, VkFormat fmt, VkImageType type, VkImageTiling til,
        VkImageUsageFlags usage, VkImageCreateFlags flags, VkImageFormatProperties *out) {
    (void)pd; (void)fmt; (void)type; (void)usage; (void)flags;
    if (til == VK_IMAGE_TILING_LINEAR && !g_r16_allow_linear) {
        return VK_ERROR_FORMAT_NOT_SUPPORTED;
    }
    memset(out, 0, sizeof(*out));
    out->maxExtent.width = 4096u;
    out->maxExtent.height = 4096u;
    out->maxExtent.depth = 1u;
    out->maxMipLevels = 12u;
    out->maxArrayLayers = 64u;
    out->sampleCounts = VK_SAMPLE_COUNT_1_BIT;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL mock_r16_create_image(
        VkDevice d, const VkImageCreateInfo *ci, const VkAllocationCallbacks *a, VkImage *out) {
    (void)d; (void)a;
    g_r16_last_img_tiling = ci->tiling;
    *out = (VkImage)(uintptr_t)0x5501u;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL mock_image_requirements(
        VkDevice d, const VkDeviceImageMemoryRequirements *info, VkMemoryRequirements2 *out) {
    (void)d;
    g_r16_last_img_tiling = info->pCreateInfo->tiling;
    out->memoryRequirements.size = 4096u;
}

static VKAPI_ATTR VkResult VKAPI_CALL mock_r16_create_rp(
        VkDevice d, const VkRenderPassCreateInfo *ci, const VkAllocationCallbacks *a, VkRenderPass *out) {
    (void)d; (void)a;
    g_r16_last_rp_load_op = (ci->attachmentCount > 0u) ? ci->pAttachments[0].loadOp : VK_ATTACHMENT_LOAD_OP_LOAD;
    *out = (VkRenderPass)(uintptr_t)0x5502u;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL mock_r16_begin_rp(
        VkCommandBuffer cb, const VkRenderPassBeginInfo *bi, VkSubpassContents contents) {
    (void)cb; (void)contents;
    g_r16_last_begin_rp_clear_cnt = bi->clearValueCount;
}

static HostDevice *completed_device;
static HostCmdStats rerecorded;

static VKAPI_ATTR VkResult VKAPI_CALL mock_r16_queue_submit(
        VkQueue q, uint32_t cnt, const VkSubmitInfo *sis, VkFence fence) {
    (void)q; (void)sis;
    g_r16_submit_calls++;
    g_r16_submit_last_cnt = cnt;
    g_r16_submit_last_fence = fence;
    if (completed_device) host_cmd_stats_store(completed_device, &rerecorded);
    if (fence != VK_NULL_HANDLE) g_r16_submit_nonnull_fences++;
    if (fail_second_submit && g_r16_submit_calls == 2u) return VK_ERROR_OUT_OF_DEVICE_MEMORY;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL mock_r16_queue_submit2(
        VkQueue q, uint32_t cnt, const VkSubmitInfo2 *sis, VkFence fence) {
    (void)sis;
    return mock_r16_queue_submit(q, cnt, NULL, fence);
}

static void test_split_submit_partial_failure(uint32_t opcode) {
    HostSession s = {0};
    pthread_mutex_init(&s.lock, NULL);
    CHECK(uml_vk_ht_init(&s.ht, 128u));
    HostDevice *hd = calloc(1u, sizeof(*hd));
    CHECK(hd != NULL);
    hd->dev = (VkDevice)(uintptr_t)0x5500u;
    hd->diag_split_submit_batches = true;
    hd->fn.vkQueueSubmit = mock_r16_queue_submit;
    hd->fn.vkQueueSubmit2KHR = mock_r16_queue_submit2;
    pthread_mutex_init(&hd->diag_lock, NULL);
    host_init_monotonic_cond(&hd->drain_cond);
    hd->id = session_ht_insert(&s, UML_VK_HT_DEVICE, 0u, (uint64_t)(uintptr_t)hd->dev, hd);
    s.devs = hd;
    HostQueue hq = { .queue = (VkQueue)(uintptr_t)0x5504u };
    pthread_mutex_init(&hq.queue_lock, NULL);
    uint64_t qid = session_ht_insert(&s, UML_VK_HT_QUEUE, hd->id, 0x5504u, &hq);
    uint64_t fid = session_ht_insert(&s, UML_VK_HT_FENCE, hd->id, 0x5505u, NULL);
    uint64_t cb = session_ht_insert(&s, UML_VK_HT_COMMAND_BUFFER, hd->id, 0x5506u, NULL);
    CHECK(hd->id && qid && fid && cb);
    RemBuf req, resp;
    rb_init(&req, 256u); rb_init(&resp, 64u);
    rb_u64(&req, hd->id); rb_u64(&req, qid); rb_u32(&req, 2u); rb_u64(&req, fid);
    for (unsigned i = 0; i < 2; i++) {
        if (opcode == OP_QUEUE_SUBMIT2) rb_u32(&req, 0u);
        rb_u32(&req, 0u); rb_u32(&req, 1u); rb_u32(&req, 0u);
        if (opcode == OP_QUEUE_SUBMIT) rb_u32(&req, 0u);
        rb_u64(&req, cb);
        if (opcode == OP_QUEUE_SUBMIT2) rb_u32(&req, 1u);
    }
    uint32_t flags = 0u;
    pthread_mutex_lock(&s.lock);
    /* A worker observes completion and records new draws before the submitting
     * RPC returns. Both the generation and the aggregate must be the old ones. */
    hd->trace_sync = true;
    HostCmdStats original = { .cb_id = cb, .ops = 3u };
    host_cmd_stats_store(hd, &original);
    uint32_t recording = hd->res_gen_seq;
    rerecorded = (HostCmdStats){ .cb_id = cb, .ops = 7u };
    completed_device = hd;
    CHECK(handle_rpc(&s, opcode, 0u, req.data, req.len, &resp, &flags) == VK_SUCCESS);
    completed_device = NULL;
    CHECK(hd->recent_submits[0].meta.cb_recordings[0] == recording);
    CHECK(hd->recent_submits[0].cmd_stats.ops == 6u);
    g_r16_submit_calls = 0u;
    fail_second_submit = true;
    CHECK(handle_rpc(&s, opcode, 0u, req.data, req.len, &resp, &flags) == VK_ERROR_DEVICE_LOST);
    CHECK(g_r16_submit_calls == 2u && hd->quarantined && !s.devs && s.quarantined_devs == hd);
    CHECK(handle_rpc(&s, OP_DESTROY_DEVICE, 0u, req.data, req.len, &resp, &flags) == VK_ERROR_DEVICE_LOST);
    CHECK(uml_vk_ht_lookup_owned(&s.ht, cb, UML_VK_HT_COMMAND_BUFFER, hd->id, NULL, NULL));
    destroy_session_locked(&s);
    pthread_mutex_unlock(&s.lock);
    free_test_quarantined_devs(&s);
    atomic_store(&g_quarantine_seen, false);
    fail_second_submit = false;
    pthread_mutex_destroy(&hq.queue_lock);
    pthread_mutex_destroy(&s.lock);
    rb_free(&req); rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL legacy_zink_properties(VkPhysicalDevice pd, VkPhysicalDeviceProperties *p) {
    p->apiVersion = (uint32_t)(uintptr_t)pd;
}

static VKAPI_ATTR VkResult VKAPI_CALL legacy_zink_extensions(VkPhysicalDevice pd, const char *layer,
        uint32_t *count, VkExtensionProperties *out) {
    (void)pd; (void)layer;
    static const VkExtensionProperties advertised[] = {
        { VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME, 1 },
        { VK_KHR_VULKAN_MEMORY_MODEL_EXTENSION_NAME, 3 },
        { VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME, 1 },
        { VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME, 1 },
        { VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME, 1 },
    };
    if (out) {
        CHECK(*count == 5);
        memcpy(out, advertised, sizeof(advertised));
    }
    *count = 5;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL legacy_zink_create(VkPhysicalDevice pd,
        const VkDeviceCreateInfo *ci, const VkAllocationCallbacks *alloc, VkDevice *dev) {
    (void)pd; (void)alloc; (void)dev;
    CHECK(ci->enabledExtensionCount == 2);
    CHECK(!strcmp(ci->ppEnabledExtensionNames[0], VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME));
    CHECK(!strcmp(ci->ppEnabledExtensionNames[1], VK_KHR_VULKAN_MEMORY_MODEL_EXTENSION_NAME));
    return VK_ERROR_INITIALIZATION_FAILED; /* Sentinel: reached driver unchanged. */
}

static unsigned clip_calls;
static VKAPI_ATTR VkResult VKAPI_CALL check_depth_pipelines(VkDevice dev, VkPipelineCache cache,
        uint32_t count, const VkGraphicsPipelineCreateInfo *g, const VkAllocationCallbacks *alloc,
        VkPipeline *pipelines) {
    (void)dev; (void)cache; (void)alloc; (void)pipelines;
    ++clip_calls;
    CHECK(count == 3u);
    for (uint32_t i = 0; i < count; ++i) {
        CHECK(!g[i].pNext && g[i].pViewportState && g[i].pRasterizationState);
        const VkPipelineViewportDepthClipControlCreateInfoEXT *vp = g[i].pViewportState->pNext;
        const VkPipelineRasterizationProvokingVertexStateCreateInfoEXT *pv = g[i].pRasterizationState->pNext;
        CHECK(pv && pv->sType == VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_PROVOKING_VERTEX_STATE_CREATE_INFO_EXT);
        const VkPipelineRasterizationLineStateCreateInfoEXT *line = pv->pNext;
        CHECK(line && line->sType == VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_LINE_STATE_CREATE_INFO_EXT);
        const VkPipelineRasterizationDepthClipStateCreateInfoEXT *rs = line->pNext;
        if (i == 2) {
            CHECK(!vp && !rs);
            continue;
        }
        CHECK(vp && !vp->pNext && vp->sType == VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_DEPTH_CLIP_CONTROL_CREATE_INFO_EXT);
        CHECK(rs && !rs->pNext && rs->sType == VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_DEPTH_CLIP_STATE_CREATE_INFO_EXT);
        CHECK(vp->negativeOneToOne == (i == 0) && !rs->flags && rs->depthClipEnable == (i == 1));
    }
    return VK_ERROR_UNKNOWN; /* Reached the mock driver with the full batch. */
}

static void test_depth_clip_wire(HostSession *s, HostDevice *hd) {
    RemBuf req, resp;
    rb_init(&req, 1024); rb_init(&resp, 32);
    rb_u64(&req, hd->id); rb_u64(&req, 0); rb_u32(&req, 3);
    size_t prefix = req.len;
    for (uint32_t i = 0; i < 3; ++i) {
        rb_u32(&req, i == 2 ? 0u : VKREM_CLIP_RASTER | VKREM_CLIP_VIEWPORT);
        if (i != 2) {
            rb_u32(&req, 0); rb_u32(&req, i == 1); rb_u32(&req, i == 0);
        }
        /* flags, stages, vertex input, assembly and tessellation */
        for (int k = 0; k < 5; k++) rb_u32(&req, 0u);
        rb_u32(&req, 1u); /* viewport present */
        for (int k = 0; k < 5; k++) rb_u32(&req, 0u);
        VkPipelineRasterizationStateCreateInfo rs = { .pNext = &req };
        VkPipelineRasterizationLineStateCreateInfoEXT line = { .pNext = &req };
        rb_u32(&req, 1u); rb_write(&req, &rs, sizeof(rs));
        rb_u32(&req, 1u); rb_u32(&req, VK_PROVOKING_VERTEX_MODE_LAST_VERTEX_EXT);
        rb_u32(&req, 1u); rb_write(&req, &line, sizeof(line));
        for (int k = 0; k < 4; k++) rb_u32(&req, 0u); /* multisample through dynamic */
        rb_u64(&req, 0); rb_u64(&req, 0); rb_u32(&req, 0); rb_u64(&req, 0); rb_i32(&req, -1);
    }
    uint32_t flags = 0;
    hd->fn.vkCreateGraphicsPipelines = check_depth_pipelines;
    clip_calls = 0;
#define SEND_CLIP(n) handle_rpc(s, OP_CREATE_GRAPHICS_PIPELINES, VKREM_FLAG_PIPELINE_DEPTH_CLIP, \
                                 req.data, (n), &resp, &flags)
    CHECK(SEND_CLIP(req.len) == VK_ERROR_FEATURE_NOT_PRESENT);
    s->supports_depth_clip = true;
    CHECK(SEND_CLIP(req.len) != VK_ERROR_UNKNOWN); /* no device extensions */
    hd->depth_clip_extensions = VKREM_CLIP_RASTER | VKREM_CLIP_VIEWPORT;
    CHECK(SEND_CLIP(req.len) != VK_ERROR_UNKNOWN); /* negativeOneToOne needs the feature */
    hd->depth_clip_control = true;
    for (size_t i = 0; i < 4; ++i) {
        size_t offset = prefix + 4 * i;
        uint8_t saved = req.data[offset];
        req.data[offset] = 4u; /* unknown mask, reserved flags, invalid booleans */
        CHECK(SEND_CLIP(req.len) != VK_ERROR_UNKNOWN);
        req.data[offset] = saved;
    }
    for (size_t n = prefix; n < prefix + 16; ++n) CHECK(SEND_CLIP(n) != VK_ERROR_UNKNOWN);
    CHECK(SEND_CLIP(req.len - 1) != VK_ERROR_UNKNOWN);
    CHECK(clip_calls == 0);
    CHECK(SEND_CLIP(req.len) == VK_ERROR_UNKNOWN);
    rb_u32(&req, 0u);
    CHECK(SEND_CLIP(req.len) != VK_ERROR_UNKNOWN);
    CHECK(clip_calls == 1);
#undef SEND_CLIP
    hd->fn.vkCreateGraphicsPipelines = NULL;
    hd->depth_clip_extensions = 0;
    hd->depth_clip_control = s->supports_depth_clip = false;
    rb_free(&req); rb_free(&resp);
    printf("PASS test_depth_clip_wire\n");
}

static void test_legacy_zink_negotiation(void) {
    HostSession s = {0};
    CHECK(uml_vk_ht_init(&s.ht, 32));
    s.ifn.vkEnumerateDeviceExtensionProperties = legacy_zink_extensions;
    s.ifn.vkCreateDevice = legacy_zink_create;
    const char *key = "ORCHESTELLA_VK_LEGACY_ZINK";
    const struct { uint32_t version; const char *profile; bool isolated, query, filtered; } cases[] = {
        { VK_API_VERSION_1_1, "1", false, true, false },
        { VK_API_VERSION_1_1, NULL, true, true, false },
        { VK_API_VERSION_1_1, "10", true, true, false },
        { VK_API_VERSION_1_1, "1", true, false, false },
        { VK_API_VERSION_1_0, "1", true, true, false },
        { VK_API_VERSION_1_1, "1", true, true, true },
        { VK_API_VERSION_1_2, "1", true, true, false },
        { VK_MAKE_API_VERSION(0, 1, 1, 255), "1", true, true, true },
        { VK_API_VERSION_1_3, "1", true, true, false },
    };
    RemBuf req, resp;
    rb_init(&req, 256); rb_init(&resp, 1024);
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        g_isolated_diagnostics = cases[i].isolated;
        s.ifn.vkGetPhysicalDeviceProperties = cases[i].query ? legacy_zink_properties : NULL;
        if (cases[i].profile) setenv(key, cases[i].profile, 1);
        else unsetenv(key);
        uint64_t id = uml_vk_ht_insert(&s.ht, UML_VK_HT_PHYSICAL_DEVICE, 0, cases[i].version, NULL);
        req.len = resp.len = 0;
        rb_u64(&req, id);
        uint32_t flags = 0;
        CHECK(handle_rpc(&s, OP_ENUMERATE_DEVICE_EXTENSION_PROPERTIES, 0,
                         req.data, req.len, &resp, &flags) == VK_SUCCESS);
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint32_t count = rr_u32(&rr);
        CHECK(count == (cases[i].filtered ? 2u : 3u));
        VkExtensionProperties exts[3] = {0};
        if (count >= 2 && count <= 3) {
            rr_read(&rr, exts, count * sizeof(*exts));
            CHECK(!rr.err && rr.pos == rr.len);
            CHECK(!strcmp(exts[0].extensionName, VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME));
            CHECK(!strcmp(exts[count - 1].extensionName, VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME));
            if (count == 3) CHECK(!strcmp(exts[1].extensionName, VK_KHR_VULKAN_MEMORY_MODEL_EXTENSION_NAME));
        }
        /* An older v2 guest cannot echo the capability. Both directions
         * must agree before either depth extension becomes visible. */
        for (unsigned side = 0; side < 3; ++side) {
            s.supports_depth_clip = side != 0;
            uint32_t ask = side == 1 ? 0u : VKREM_FLAG_PIPELINE_DEPTH_CLIP;
            resp.len = 0;
            CHECK(handle_rpc(&s, OP_ENUMERATE_DEVICE_EXTENSION_PROPERTIES, ask,
                             req.data, req.len, &resp, &flags) == VK_SUCCESS);
            rr_init(&rr, resp.data, resp.len);
            CHECK(rr_u32(&rr) == count + (side == 2 ? 2u : 0u));
        }
        s.supports_depth_clip = false;
        rb_u32(&req, 0); rb_u32(&req, 2);
        rb_str(&req, VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME);
        rb_str(&req, VK_KHR_VULKAN_MEMORY_MODEL_EXTENSION_NAME);
        rb_u32(&req, 0); rb_u32(&req, 0);
        CHECK(handle_rpc(&s, OP_CREATE_DEVICE, 0, req.data, req.len, &resp, &flags) ==
              (cases[i].filtered ? VK_ERROR_EXTENSION_NOT_PRESENT : VK_ERROR_INITIALIZATION_FAILED));
    }
    unsetenv(key);
    g_isolated_diagnostics = false;
    rb_free(&req); rb_free(&resp);
    uml_vk_ht_destroy(&s.ht);
    printf("PASS test_legacy_zink_negotiation\n");
}

static VkPhysicalDeviceProperties qa_legacy_gpu;

static VKAPI_ATTR void VKAPI_CALL qa_legacy_properties(VkPhysicalDevice pd, VkPhysicalDeviceProperties *p) {
    (void)pd;
    *p = qa_legacy_gpu;
}

static VKAPI_ATTR void VKAPI_CALL qa_legacy_features(VkPhysicalDevice pd, VkPhysicalDeviceFeatures *features) {
    (void)pd;
    memset(features, 0, sizeof(*features));
}

static VKAPI_ATTR void VKAPI_CALL qa_legacy_features2(VkPhysicalDevice pd, VkPhysicalDeviceFeatures2 *features) {
    (void)pd;
    VkPhysicalDeviceExtendedDynamicStateFeaturesEXT *eds = features->pNext;
    CHECK(eds && eds->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT);
    eds->extendedDynamicState = VK_TRUE;
}

static VKAPI_ATTR VkResult VKAPI_CALL qa_unexpected_create(VkPhysicalDevice pd,
        const VkDeviceCreateInfo *ci, const VkAllocationCallbacks *alloc, VkDevice *dev) {
    (void)pd; (void)ci; (void)alloc; (void)dev;
    return VK_ERROR_INITIALIZATION_FAILED;
}

static VKAPI_ATTR void VKAPI_CALL mock_clip_features(VkPhysicalDevice pd, VkPhysicalDeviceFeatures2 *f) {
    (void)pd;
    VkPhysicalDeviceDepthClipEnableFeaturesEXT *rs = f->pNext;
    CHECK(rs && rs->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT);
    VkPhysicalDeviceDepthClipControlFeaturesEXT *vp = rs->pNext;
    CHECK(vp && vp->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT && !vp->pNext);
    rs->depthClipEnable = vp->depthClipControl = VK_TRUE;
    f->features.shaderTessellationAndGeometryPointSize = VK_TRUE;
}

static void test_depth_clip_features(void) {
    HostSession s = { .supports_depth_clip = true };
    CHECK(uml_vk_ht_init(&s.ht, 8));
    uint64_t id = uml_vk_ht_insert(&s.ht, UML_VK_HT_PHYSICAL_DEVICE, 0, 1, NULL);
    s.ifn.vkGetPhysicalDeviceFeatures = qa_legacy_features;
    s.ifn.vkGetPhysicalDeviceFeatures2 = mock_clip_features;
    s.ifn.vkCreateDevice = qa_unexpected_create;
    RemBuf req, resp;
    rb_init(&req, 256); rb_init(&resp, 1024);
    for (unsigned i = 0; i < 2; ++i) {
        uint32_t ask = i ? VKREM_FLAG_PIPELINE_DEPTH_CLIP : 0, flags = 0;
        req.len = resp.len = 0;
        rb_u64(&req, id); rb_u32(&req, 2);
        rb_u32(&req, VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT);
        rb_u32(&req, VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT);
        CHECK(handle_rpc(&s, OP_GET_PHYS_DEV_FEATURES2, ask, req.data, req.len, &resp, &flags) == VK_SUCCESS);
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        VkPhysicalDeviceFeatures core = {0};
        VkPhysicalDeviceDepthClipEnableFeaturesEXT rs = {0};
        VkPhysicalDeviceDepthClipControlFeaturesEXT vp = {0};
        rr_read(&rr, &core, sizeof(core));
        CHECK(core.shaderTessellationAndGeometryPointSize && rr_u32(&rr) == 2);
        CHECK(rr_u32(&rr) == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT);
        CHECK(rr_u32(&rr) == sizeof(rs)); rr_read(&rr, &rs, sizeof(rs));
        CHECK(rr_u32(&rr) == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT);
        CHECK(rr_u32(&rr) == sizeof(vp)); rr_read(&rr, &vp, sizeof(vp));
        CHECK(!rr.err && rr.pos == rr.len && !rs.pNext && !vp.pNext);
        CHECK(rs.depthClipEnable == i && vp.depthClipControl == i);
        req.len = resp.len = 0;
        rb_u64(&req, id); rb_u32(&req, 0); rb_u32(&req, 2);
        rb_str(&req, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME);
        rb_str(&req, VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME);
        rb_u32(&req, 0); rb_u32(&req, 2);
        rb_u32(&req, rs.sType); rb_u32(&req, sizeof(rs)); rb_write(&req, &rs, sizeof(rs));
        rb_u32(&req, vp.sType); rb_u32(&req, sizeof(vp)); rb_write(&req, &vp, sizeof(vp));
        CHECK(handle_rpc(&s, OP_CREATE_DEVICE, ask, req.data, req.len, &resp, &flags) ==
              (i ? VK_ERROR_INITIALIZATION_FAILED : VK_ERROR_EXTENSION_NOT_PRESENT));
    }
    rb_free(&req); rb_free(&resp);
    uml_vk_ht_destroy(&s.ht);
    printf("PASS test_depth_clip_features\n");
}

static void test_legacy_zink_dynamic_state(void) {
    HostSession s = {0};
    CHECK(uml_vk_ht_init(&s.ht, 32));
    s.ifn.vkGetPhysicalDeviceProperties = qa_legacy_properties;
    s.ifn.vkGetPhysicalDeviceFeatures = qa_legacy_features;
    s.ifn.vkGetPhysicalDeviceFeatures2 = qa_legacy_features2;
    s.ifn.vkCreateDevice = qa_unexpected_create;
    const char *ext = VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME;
    const char *rollback = "ORCHESTELLA_VK_LEGACY_ALLOW_DYNAMIC_STATE";
    const char *profile = "ORCHESTELLA_VK_LEGACY_ZINK";
    VkPhysicalDeviceProperties hit = {
        .vendorID = 0x5143, .deviceName = "Adreno (TM) 730",
        .driverVersion = 0x80267062u, .apiVersion = VK_MAKE_API_VERSION(0, 1, 1, 128),
    };
    uint64_t id = uml_vk_ht_insert(&s.ht, UML_VK_HT_PHYSICAL_DEVICE, 0, 1, NULL);
    RemBuf req, resp;
    rb_init(&req, 256); rb_init(&resp, 1024);
    for (int i = 0; i < 9; ++i) {
        qa_legacy_gpu = hit;
        g_isolated_diagnostics = i != 1;
        if (i == 2) qa_legacy_gpu.vendorID++;
        if (i == 3) qa_legacy_gpu.driverVersion++;
        if (i == 4) qa_legacy_gpu.deviceName[0] = 'X';
        if (i == 5) qa_legacy_gpu.apiVersion = VK_API_VERSION_1_2;
        setenv(profile, i == 6 ? "0" : "1", 1);
        if (i == 7) setenv(rollback, "1", 1);
        else if (i == 8) setenv(rollback, "10", 1);
        else unsetenv(rollback);
        bool filtered = i == 0 || i == 8;
        CHECK(host_legacy_zink_excludes(&s.ifn, (VkPhysicalDevice)1, ext) == filtered);
        CHECK(!host_legacy_zink_excludes(&s.ifn, (VkPhysicalDevice)1, VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME));
        req.len = resp.len = 0;
        rb_u64(&req, id); rb_u32(&req, 1);
        rb_u32(&req, VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT);
        uint32_t flags = 0;
        CHECK(handle_rpc(&s, OP_GET_PHYS_DEV_FEATURES2, 0, req.data, req.len, &resp, &flags) == VK_SUCCESS);
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        VkPhysicalDeviceFeatures f;
        rr_read(&rr, &f, sizeof(f));
        CHECK(rr_u32(&rr) == 1);
        CHECK(rr_u32(&rr) == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT);
        VkPhysicalDeviceExtendedDynamicStateFeaturesEXT eds = {0};
        CHECK(rr_u32(&rr) == sizeof(eds));
        rr_read(&rr, &eds, sizeof(eds));
        CHECK(!rr.err && rr.pos == rr.len && eds.extendedDynamicState == !filtered);
        if (!filtered) continue;
        req.len = resp.len = 0;
        rb_u64(&req, id); rb_u32(&req, 0); rb_u32(&req, 1); rb_str(&req, ext);
        rb_u32(&req, 0); rb_u32(&req, 0);
        CHECK(handle_rpc(&s, OP_CREATE_DEVICE, 0, req.data, req.len, &resp, &flags) == VK_ERROR_EXTENSION_NOT_PRESENT);
        eds.extendedDynamicState = VK_TRUE;
        req.len = resp.len = 0;
        rb_u64(&req, id); rb_u32(&req, 0); rb_u32(&req, 0); rb_u32(&req, 0); rb_u32(&req, 1);
        rb_u32(&req, eds.sType); rb_u32(&req, sizeof(eds)); rb_write(&req, &eds, sizeof(eds));
        CHECK(handle_rpc(&s, OP_CREATE_DEVICE, 0, req.data, req.len, &resp, &flags) == VK_ERROR_FEATURE_NOT_PRESENT);
    }
    rb_free(&req); rb_free(&resp);
    uml_vk_ht_destroy(&s.ht);
    unsetenv(rollback); unsetenv(profile);
    g_isolated_diagnostics = false;
    printf("PASS test_legacy_zink_dynamic_state\n");
}

static void test_host_r16_diag_switches_and_unforwarded_exts(void) {
    /* 1. Unforwarded extensions excluded + CSV DISABLE_EXT exact match */
    CHECK(!is_supported_host_device_ext("VK_EXT_inline_uniform_block"));
    CHECK(!is_supported_host_device_ext("VK_EXT_blend_operation_advanced"));
    CHECK(!is_supported_host_device_ext("VK_EXT_sample_locations"));
    CHECK(is_supported_host_device_ext("VK_KHR_synchronization2"));
    CHECK(host_diag_disable_ext_match("VK_KHR_imageless_framebuffer, VK_KHR_foo", "VK_KHR_imageless_framebuffer"));
    CHECK(!host_diag_disable_ext_match("VK_KHR_foo2", "VK_KHR_foo"));
    setenv("ORCHESTELLA_VK_DIAG_DISABLE_EXT", "VK_KHR_synchronization2", 1);
    CHECK(is_supported_host_device_ext("VK_KHR_synchronization2"));
    g_isolated_diagnostics = true;
    CHECK(!is_supported_host_device_ext("VK_KHR_synchronization2"));
    g_isolated_diagnostics = false;
    unsetenv("ORCHESTELLA_VK_DIAG_DISABLE_EXT");

    /* 2. Host diagnostic toggles: FORCE_LINEAR_IMAGES, FORCE_LOAD_CLEAR, SPLIT_SUBMIT_BATCHES, BARRIER2_TO_BARRIER1 */
    UmlVkQuotaConfig cfg = {
        .quota_bytes = 64u * 1024u * 1024u,
        .max_single_alloc_bytes = 16u * 1024u * 1024u,
        .max_alloc_count = 1024u,
        .max_handles = 1024u,
    };
    CHECK(uml_vk_quota_init(&g_quota, &cfg));
    test_split_submit_partial_failure(OP_QUEUE_SUBMIT);
    test_split_submit_partial_failure(OP_QUEUE_SUBMIT2);
    HostSession s;
    memset(&s, 0, sizeof(s));
    pthread_mutex_init(&s.lock, NULL);
    CHECK(uml_vk_ht_init(&s.ht, 128u));
    s.ifn.vkGetPhysicalDeviceImageFormatProperties = mock_r16_img_fmt_props;

    HostDevice *hd = (HostDevice *)calloc(1u, sizeof(HostDevice));
    CHECK(hd != NULL);
    hd->dev = (VkDevice)(uintptr_t)0x5500u;
    hd->phys = (VkPhysicalDevice)(uintptr_t)0x54FFu;
    hd->trace_sync = true;
    hd->diag_force_linear_images = true;
    hd->diag_force_load_clear = true;
    hd->diag_split_submit_batches = true;
    hd->diag_barrier2_to_barrier1 = true;
    hd->destroy_drain_timeout_ms = 200u;
    hd->destroy_wait_idle_timeout_ms = 200u;
    pthread_mutex_init(&hd->diag_lock, NULL);
    host_init_monotonic_cond(&hd->drain_cond);
    hd->fn.vkCreateImage = mock_r16_create_image;
    hd->fn.vkGetDeviceImageMemoryRequirements = mock_image_requirements;
    hd->fn.vkCreateRenderPass = mock_r16_create_rp;
    hd->fn.vkCmdBeginRenderPass = mock_r16_begin_rp;
    hd->fn.vkCmdPipelineBarrier = mock_cmd_barrier_count;
    hd->fn.vkCmdPipelineBarrier2KHR = mock_cmd_barrier2_count;
    hd->fn.vkQueueSubmit = mock_r16_queue_submit;
    hd->id = session_ht_insert(&s, UML_VK_HT_DEVICE, 0u, (uint64_t)(uintptr_t)hd->dev, hd);
    hd->next = s.devs;
    s.devs = hd;

    test_depth_clip_wire(&s, hd);

    /* 2a. FORCE_LINEAR_IMAGES overrides OPTIMAL when supported, leaves OPTIMAL when unsupported. */
    RemBuf req, resp;
    rb_init(&req, 256u); rb_init(&resp, 64u);
    VkExtent3D ext = { 128u, 64u, 1u };
    rb_u64(&req, hd->id); rb_u32(&req, 0u); rb_u32(&req, VK_IMAGE_TYPE_2D);
    rb_u32(&req, VK_FORMAT_R8G8B8A8_UNORM); rb_write(&req, &ext, sizeof(ext));
    rb_u32(&req, 1u); rb_u32(&req, 1u); rb_u32(&req, VK_SAMPLE_COUNT_1_BIT);
    rb_u32(&req, VK_IMAGE_TILING_OPTIMAL);
    rb_u32(&req, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
    rb_u32(&req, VK_SHARING_MODE_EXCLUSIVE); rb_u32(&req, 0u);
    rb_u32(&req, VK_IMAGE_LAYOUT_UNDEFINED); rb_u32(&req, 0u);
    uint32_t rflags = 0u;
    g_r16_allow_linear = true;
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_CREATE_IMAGE, 0u, req.data, req.len, &resp, &rflags) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    CHECK(g_r16_last_img_tiling == VK_IMAGE_TILING_LINEAR);
    /* This packet has neither a format list nor a plane aspect. */
    g_r16_last_img_tiling = VK_IMAGE_TILING_OPTIMAL;
    resp.len = 0u;
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_GET_DEVICE_IMAGE_MEMORY_REQUIREMENTS, 0u,
                     req.data, req.len, &resp, &rflags) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    CHECK(g_r16_last_img_tiling == VK_IMAGE_TILING_LINEAR);
    g_r16_allow_linear = false;
    resp.len = 0u;
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_CREATE_IMAGE, 0u, req.data, req.len, &resp, &rflags) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    CHECK(g_r16_last_img_tiling == VK_IMAGE_TILING_OPTIMAL);

    /* 2b. FORCE_LOAD_CLEAR converts DONT_CARE -> CLEAR and supplies zeroed clearValue. */
    req.len = 0u; resp.len = 0u;
    VkAttachmentDescription att = {
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .loadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE,
        .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .finalLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
    };
    rb_u64(&req, hd->id); rb_u32(&req, 0u); rb_u32(&req, 1u); rb_u32(&req, 0u); rb_u32(&req, 0u);
    rb_write(&req, &att, sizeof(att));
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_CREATE_RENDER_PASS, 0u, req.data, req.len, &resp, &rflags) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    CHECK(g_r16_last_rp_load_op == VK_ATTACHMENT_LOAD_OP_CLEAR);
    uint64_t rp_id = 0u;
    memcpy(&rp_id, resp.data, sizeof(rp_id));
    for (unsigned i = 0u; i < HOST_META_RING; i++) {
        resp.len = 0u;
        pthread_mutex_lock(&s.lock);
        CHECK(handle_rpc(&s, OP_CREATE_RENDER_PASS, 0u, req.data, req.len, &resp, &rflags) == VK_SUCCESS);
        pthread_mutex_unlock(&s.lock);
    }
    HostRpMeta evicted;
    CHECK(!host_meta_lookup_rp(hd, rp_id, &evicted));
    uint64_t fb_id = session_ht_insert(&s, UML_VK_HT_FRAMEBUFFER, hd->id, 0x5503u, NULL);
    req.len = 0u;
    rb_u32(&req, CMD_BEGIN_RENDER_PASS);
    rb_u64(&req, rp_id); rb_u64(&req, fb_id);
    VkRect2D area = { {0, 0}, {128u, 64u} };
    rb_write(&req, &area, sizeof(area));
    rb_u32(&req, 0u); rb_u32(&req, 0u); rb_u32(&req, 0u); /* clearValueCount = 0 */
    g_r16_last_begin_rp_clear_cnt = 0u;
    CHECK(host_replay_cmd_stream(&s, hd, (VkCommandBuffer)0x1, req.data, req.len, NULL, NULL, NULL) == VK_SUCCESS);
    CHECK(g_r16_last_begin_rp_clear_cnt == 1u);

    /* 2c. BARRIER2_TO_BARRIER1 routes CMD_PIPELINE_BARRIER2 through vkCmdPipelineBarrier. */
    req.len = 0u;
    rb_u32(&req, CMD_PIPELINE_BARRIER2);
    rb_u32(&req, 0u); rb_u32(&req, 1u); rb_u32(&req, 0u); rb_u32(&req, 0u);
    rb_u64(&req, VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT);
    rb_u64(&req, VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT);
    rb_u64(&req, VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT);
    rb_u64(&req, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
    g_test_barrier_calls = 0u; g_test_barrier2_calls = 0u;
    CHECK(host_replay_cmd_stream(&s, hd, (VkCommandBuffer)0x1, req.data, req.len, NULL, NULL, NULL) == VK_SUCCESS);
    CHECK(g_test_barrier_calls == 1u && g_test_barrier2_calls == 0u);

    /* 2d. SPLIT_SUBMIT_BATCHES splits batches=2 into 2 calls, fence on last only, and records submit_batch. */
    HostQueue *hq = (HostQueue *)calloc(1u, sizeof(HostQueue));
    pthread_mutex_init(&hq->queue_lock, NULL);
    hq->queue = (VkQueue)(uintptr_t)0x5504u;
    uint64_t q_id = session_ht_insert(&s, UML_VK_HT_QUEUE, hd->id, (uint64_t)(uintptr_t)hq->queue, hq);
    uint64_t fence_id = session_ht_insert(&s, UML_VK_HT_FENCE, hd->id, 0x5505u, NULL);
    uint64_t cb1_id = session_ht_insert(&s, UML_VK_HT_COMMAND_BUFFER, hd->id, 0x5506u, NULL);
    uint64_t cb2_id = session_ht_insert(&s, UML_VK_HT_COMMAND_BUFFER, hd->id, 0x5507u, NULL);
    req.len = 0u; resp.len = 0u;
    rb_u64(&req, hd->id); rb_u64(&req, q_id); rb_u32(&req, 2u); rb_u64(&req, fence_id);
    rb_u32(&req, 0u); rb_u32(&req, 1u); rb_u32(&req, 0u); rb_u32(&req, 0u); rb_u64(&req, cb1_id);
    rb_u32(&req, 0u); rb_u32(&req, 1u); rb_u32(&req, 0u); rb_u32(&req, 0u); rb_u64(&req, cb2_id);
    g_r16_submit_calls = 0u; g_r16_submit_nonnull_fences = 0u;
    pthread_mutex_lock(&s.lock);
    CHECK(handle_rpc(&s, OP_QUEUE_SUBMIT, 0u, req.data, req.len, &resp, &rflags) == VK_SUCCESS);
    pthread_mutex_unlock(&s.lock);
    CHECK(g_r16_submit_calls == 2u && g_r16_submit_last_cnt == 1u);
    CHECK(g_r16_submit_nonnull_fences == 1u && g_r16_submit_last_fence == (VkFence)(uintptr_t)0x5505u);
    CHECK(hd->recent_submits[0].meta.batch_trace_count == 2u);
    CHECK(hd->life_cursor >= 3u); /* 2 img_create + 1 rp_create */

    rb_free(&req); rb_free(&resp);
    pthread_mutex_lock(&s.lock);
    destroy_session_locked(&s);
    pthread_mutex_unlock(&s.lock);
    pthread_mutex_destroy(&s.lock);
    uml_vk_quota_destroy(&g_quota);
    printf("PASS test_host_r16_diag_switches_and_unforwarded_exts\n");
}

int main(void) {
    test_quota_basic_and_boundaries();
    test_quota_overflow_single_count_handles_and_clamp();
    test_handles_type_safety_aba_freelist_cap_and_children();
    test_handles_pool_eviction_and_cross_device_isolation();
    test_proto_buffers_overflow_and_ct_eq();
    test_probe_classification();
    test_spirv_pack_fragment_inputs();
    test_spirv_normalize_bitcast_pos_zero();
    test_host_wait_stall_and_cmd_stats();
    test_host_diag_push_desc_draw_cap_and_sha256();
    test_host_bounded_destroy_device_and_quarantine();
    test_host_b2_diagnostics_aggregate_barriers_and_switches();
    test_uniform_window();
    test_legacy_zink_negotiation();
    test_depth_clip_features();
    test_legacy_zink_dynamic_state();
    test_host_r16_diag_switches_and_unforwarded_exts();
    atomic_store(&g_quarantine_seen, false);
    test_concurrent_icd_connections(false);
    test_concurrent_icd_connections(true);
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
