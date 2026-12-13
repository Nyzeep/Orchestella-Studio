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

int main(void) {
    test_quota_basic_and_boundaries();
    test_quota_overflow_single_count_handles_and_clamp();
    test_handles_type_safety_aba_freelist_cap_and_children();
    test_handles_pool_eviction_and_cross_device_isolation();
    test_proto_buffers_overflow_and_ct_eq();
    test_probe_classification();
    test_spirv_pack_fragment_inputs();

    if (g_failures != 0) {
        fprintf(stderr, "UNIT TESTS FAILED: %d failure(s)\n", g_failures);
        return 1;
    }
    printf("ALL HOST UNIT TESTS PASSED\n");
    return 0;
}
