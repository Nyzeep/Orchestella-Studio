/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Typed generation-counted handle table with freelist reuse, device ownership, and pool eviction. */
#include "uml_vk_handles.h"

#include <stdlib.h>
#include <string.h>

static inline uint64_t make_handle_id(uint32_t gen, uint32_t idx) {
    return (((uint64_t)gen) << 32) | (uint64_t)idx;
}

static inline uint32_t handle_gen(uint64_t id) {
    return (uint32_t)(id >> 32);
}

static inline uint32_t handle_idx(uint64_t id) {
    return (uint32_t)(id & 0xFFFFFFFFu);
}

bool uml_vk_ht_init(UmlVkHandleTable *ht, uint32_t max_handles) {
    if (!ht || max_handles == 0u || max_handles > 0x7FFFFFFFu) return false;
    memset(ht, 0, sizeof(*ht));
    ht->max_handles = max_handles;
    uint32_t init_cap = max_handles < 256u ? (max_handles + 1u) : 257u;
    ht->slots = (UmlVkHandleSlot *)calloc(init_cap, sizeof(UmlVkHandleSlot));
    if (!ht->slots) return false;
    ht->cap = init_cap;
    ht->used_high_water = 0u;
    ht->free_head = 0u;
    ht->active_count = 0u;
    return true;
}

void uml_vk_ht_destroy(UmlVkHandleTable *ht) {
    if (!ht) return;
    free(ht->slots);
    memset(ht, 0, sizeof(*ht));
}

static bool ht_grow(UmlVkHandleTable *ht) {
    uint32_t limit = ht->max_handles + 1u;
    if (ht->cap >= limit) return false;
    uint32_t nc = ht->cap * 2u;
    if (nc < ht->cap || nc > limit) nc = limit;
    UmlVkHandleSlot *ns = (UmlVkHandleSlot *)realloc(ht->slots, (size_t)nc * sizeof(UmlVkHandleSlot));
    if (!ns) return false;
    memset(ns + ht->cap, 0, (size_t)(nc - ht->cap) * sizeof(UmlVkHandleSlot));
    ht->slots = ns;
    ht->cap = nc;
    return true;
}

uint64_t uml_vk_ht_insert_pooled(UmlVkHandleTable *ht, UmlVkHandleType type,
                                 uint64_t parent_device_id, uint64_t parent_pool_id,
                                 uint64_t native_handle, void *aux_ptr) {
    if (!ht || !ht->slots || type == UML_VK_HT_NONE) return 0u;
    if (ht->active_count >= ht->max_handles) return 0u;

    uint32_t idx = 0u;
    if (ht->free_head != 0u) {
        idx = ht->free_head;
        ht->free_head = ht->slots[idx].next_free;
        ht->slots[idx].next_free = 0u;
    } else {
        uint32_t next_idx = ht->used_high_water + 1u;
        if (next_idx > ht->max_handles) return 0u;
        if (next_idx >= ht->cap && !ht_grow(ht)) return 0u;
        idx = next_idx;
        ht->used_high_water = idx;
        ht->slots[idx].generation = 1u;
    }

    UmlVkHandleSlot *slot = &ht->slots[idx];
    if (slot->generation == 0u) slot->generation = 1u;
    slot->native_handle = native_handle;
    slot->parent_device_id = parent_device_id;
    slot->parent_pool_id = parent_pool_id;
    slot->aux_ptr = aux_ptr;
    slot->type = type;
    slot->active = true;
    ht->active_count += 1u;
    return make_handle_id(slot->generation, idx);
}

uint64_t uml_vk_ht_insert(UmlVkHandleTable *ht, UmlVkHandleType type,
                          uint64_t parent_device_id, uint64_t native_handle,
                          void *aux_ptr) {
    return uml_vk_ht_insert_pooled(ht, type, parent_device_id, 0u, native_handle, aux_ptr);
}

static void ht_release_slot(UmlVkHandleTable *ht, uint32_t idx) {
    UmlVkHandleSlot *slot = &ht->slots[idx];
    slot->active = false;
    slot->type = UML_VK_HT_NONE;
    slot->native_handle = 0u;
    slot->parent_device_id = 0u;
    slot->parent_pool_id = 0u;
    slot->aux_ptr = NULL;
    slot->generation = (slot->generation == UINT32_MAX) ? 1u : (slot->generation + 1u);
    slot->next_free = ht->free_head;
    ht->free_head = idx;
    if (ht->active_count > 0u) ht->active_count -= 1u;
}

bool uml_vk_ht_lookup(const UmlVkHandleTable *ht, uint64_t id,
                      UmlVkHandleType expected_type,
                      uint64_t *native_out, void **aux_out) {
    if (!ht || !ht->slots || id == 0u || expected_type == UML_VK_HT_NONE) return false;
    uint32_t idx = handle_idx(id);
    uint32_t gen = handle_gen(id);
    if (idx == 0u || idx > ht->used_high_water || gen == 0u) return false;
    const UmlVkHandleSlot *slot = &ht->slots[idx];
    if (!slot->active || slot->generation != gen || slot->type != expected_type) {
        return false;
    }
    if (native_out) *native_out = slot->native_handle;
    if (aux_out) *aux_out = slot->aux_ptr;
    return true;
}

bool uml_vk_ht_lookup_owned(const UmlVkHandleTable *ht, uint64_t id,
                            UmlVkHandleType expected_type,
                            uint64_t expected_parent_device_id,
                            uint64_t *native_out, void **aux_out) {
    if (!ht || !ht->slots || id == 0u || expected_type == UML_VK_HT_NONE ||
        expected_parent_device_id == 0u) {
        return false;
    }
    uint32_t idx = handle_idx(id);
    uint32_t gen = handle_gen(id);
    if (idx == 0u || idx > ht->used_high_water || gen == 0u) return false;
    const UmlVkHandleSlot *slot = &ht->slots[idx];
    if (!slot->active || slot->generation != gen || slot->type != expected_type ||
        slot->parent_device_id != expected_parent_device_id) {
        return false;
    }
    if (native_out) *native_out = slot->native_handle;
    if (aux_out) *aux_out = slot->aux_ptr;
    return true;
}

bool uml_vk_ht_remove(UmlVkHandleTable *ht, uint64_t id,
                      UmlVkHandleType expected_type,
                      uint64_t *native_out, void **aux_out) {
    if (!ht || !ht->slots || id == 0u || expected_type == UML_VK_HT_NONE) return false;
    uint32_t idx = handle_idx(id);
    uint32_t gen = handle_gen(id);
    if (idx == 0u || idx > ht->used_high_water || gen == 0u) return false;
    UmlVkHandleSlot *slot = &ht->slots[idx];
    if (!slot->active || slot->generation != gen || slot->type != expected_type) {
        return false;
    }
    if (native_out) *native_out = slot->native_handle;
    if (aux_out) *aux_out = slot->aux_ptr;
    ht_release_slot(ht, idx);
    return true;
}

bool uml_vk_ht_remove_owned(UmlVkHandleTable *ht, uint64_t id,
                            UmlVkHandleType expected_type,
                            uint64_t expected_parent_device_id,
                            uint64_t *native_out, void **aux_out) {
    if (!ht || !ht->slots || id == 0u || expected_type == UML_VK_HT_NONE ||
        expected_parent_device_id == 0u) {
        return false;
    }
    uint32_t idx = handle_idx(id);
    uint32_t gen = handle_gen(id);
    if (idx == 0u || idx > ht->used_high_water || gen == 0u) return false;
    UmlVkHandleSlot *slot = &ht->slots[idx];
    if (!slot->active || slot->generation != gen || slot->type != expected_type ||
        slot->parent_device_id != expected_parent_device_id) {
        return false;
    }
    if (native_out) *native_out = slot->native_handle;
    if (aux_out) *aux_out = slot->aux_ptr;
    ht_release_slot(ht, idx);
    return true;
}

uint32_t uml_vk_ht_count(const UmlVkHandleTable *ht) {
    return ht ? ht->active_count : 0u;
}

void uml_vk_ht_for_each_child(UmlVkHandleTable *ht, uint64_t parent_device_id,
                              UmlVkHandleVisitor cb, void *user_ctx) {
    if (!ht || !ht->slots || !cb || parent_device_id == 0u) return;
    for (uint32_t idx = 1u; idx <= ht->used_high_water; ++idx) {
        UmlVkHandleSlot *slot = &ht->slots[idx];
        if (!slot->active) continue;
        if (slot->parent_device_id != parent_device_id) continue;
        uint64_t id = make_handle_id(slot->generation, idx);
        cb(id, slot->type, slot->native_handle, slot->aux_ptr, user_ctx);
    }
}

uint32_t uml_vk_ht_evict_by_pool(UmlVkHandleTable *ht, uint64_t parent_device_id,
                                 uint64_t parent_pool_id,
                                 UmlVkHandleVisitor cb, void *user_ctx) {
    if (!ht || !ht->slots || parent_device_id == 0u || parent_pool_id == 0u) return 0u;
    uint32_t evicted = 0u;
    for (uint32_t idx = 1u; idx <= ht->used_high_water; ++idx) {
        UmlVkHandleSlot *slot = &ht->slots[idx];
        if (!slot->active) continue;
        if (slot->parent_device_id != parent_device_id || slot->parent_pool_id != parent_pool_id) continue;
        uint64_t id = make_handle_id(slot->generation, idx);
        if (cb) {
            cb(id, slot->type, slot->native_handle, slot->aux_ptr, user_ctx);
        }
        ht_release_slot(ht, idx);
        evicted++;
    }
    return evicted;
}
