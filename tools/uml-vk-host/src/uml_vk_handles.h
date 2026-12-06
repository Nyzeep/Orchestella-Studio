/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Typed generation-counted handle table with freelist reuse, device ownership, and pool eviction. */
#ifndef UML_VK_HANDLES_H
#define UML_VK_HANDLES_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef enum {
    UML_VK_HT_NONE = 0,
    UML_VK_HT_INSTANCE,
    UML_VK_HT_PHYSICAL_DEVICE,
    UML_VK_HT_DEVICE,
    UML_VK_HT_QUEUE,
    UML_VK_HT_DEVICE_MEMORY,
    UML_VK_HT_BUFFER,
    UML_VK_HT_BUFFER_VIEW,
    UML_VK_HT_IMAGE,
    UML_VK_HT_IMAGE_VIEW,
    UML_VK_HT_SAMPLER,
    UML_VK_HT_SHADER_MODULE,
    UML_VK_HT_DESCRIPTOR_SET_LAYOUT,
    UML_VK_HT_PIPELINE_LAYOUT,
    UML_VK_HT_DESCRIPTOR_POOL,
    UML_VK_HT_DESCRIPTOR_SET,
    UML_VK_HT_DESCRIPTOR_UPDATE_TEMPLATE,
    UML_VK_HT_RENDER_PASS,
    UML_VK_HT_FRAMEBUFFER,
    UML_VK_HT_PIPELINE_CACHE,
    UML_VK_HT_PIPELINE,
    UML_VK_HT_COMMAND_POOL,
    UML_VK_HT_COMMAND_BUFFER,
    UML_VK_HT_FENCE,
    UML_VK_HT_SEMAPHORE,
    UML_VK_HT_EVENT,
    UML_VK_HT_QUERY_POOL,
} UmlVkHandleType;

typedef struct {
    uint64_t        native_handle;
    uint64_t        parent_device_id;
    uint64_t        parent_pool_id;
    void           *aux_ptr;
    uint32_t        generation;
    uint32_t        next_free;
    UmlVkHandleType type;
    bool            active;
} UmlVkHandleSlot;

typedef struct {
    UmlVkHandleSlot *slots; /* 1-indexed; slot 0 is unused sentinel */
    uint32_t         cap;   /* allocated slots count (including slot 0) */
    uint32_t         used_high_water;
    uint32_t         free_head;
    uint32_t         active_count;
    uint32_t         max_handles;
} UmlVkHandleTable;

typedef void (*UmlVkHandleVisitor)(uint64_t id, UmlVkHandleType type,
                                   uint64_t native_handle, void *aux_ptr,
                                   void *user_ctx);

bool uml_vk_ht_init(UmlVkHandleTable *ht, uint32_t max_handles);
void uml_vk_ht_destroy(UmlVkHandleTable *ht);

uint64_t uml_vk_ht_insert(UmlVkHandleTable *ht, UmlVkHandleType type,
                          uint64_t parent_device_id, uint64_t native_handle,
                          void *aux_ptr);

uint64_t uml_vk_ht_insert_pooled(UmlVkHandleTable *ht, UmlVkHandleType type,
                                 uint64_t parent_device_id, uint64_t parent_pool_id,
                                 uint64_t native_handle, void *aux_ptr);

bool uml_vk_ht_lookup(const UmlVkHandleTable *ht, uint64_t id,
                      UmlVkHandleType expected_type,
                      uint64_t *native_out, void **aux_out);

bool uml_vk_ht_lookup_owned(const UmlVkHandleTable *ht, uint64_t id,
                            UmlVkHandleType expected_type,
                            uint64_t expected_parent_device_id,
                            uint64_t *native_out, void **aux_out);

bool uml_vk_ht_remove(UmlVkHandleTable *ht, uint64_t id,
                      UmlVkHandleType expected_type,
                      uint64_t *native_out, void **aux_out);

bool uml_vk_ht_remove_owned(UmlVkHandleTable *ht, uint64_t id,
                            UmlVkHandleType expected_type,
                            uint64_t expected_parent_device_id,
                            uint64_t *native_out, void **aux_out);

uint32_t uml_vk_ht_count(const UmlVkHandleTable *ht);

void uml_vk_ht_for_each_child(UmlVkHandleTable *ht, uint64_t parent_device_id,
                              UmlVkHandleVisitor cb, void *user_ctx);

uint32_t uml_vk_ht_evict_by_pool(UmlVkHandleTable *ht, uint64_t parent_device_id,
                                 uint64_t parent_pool_id,
                                 UmlVkHandleVisitor cb, void *user_ctx);

#endif /* UML_VK_HANDLES_H */
