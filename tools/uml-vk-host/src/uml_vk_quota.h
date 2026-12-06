/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Thread-safe, overflow-safe VRAM and handle quota accounting. */
#ifndef UML_VK_QUOTA_H
#define UML_VK_QUOTA_H

#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>

typedef struct {
    uint64_t quota_bytes;
    uint64_t max_single_alloc_bytes;
    uint32_t max_alloc_count;
    uint32_t max_handles;
} UmlVkQuotaConfig;

typedef enum {
    UML_VK_QUOTA_OK = 0,
    UML_VK_QUOTA_ERR_INVALID = 1,
    UML_VK_QUOTA_ERR_SINGLE_TOO_LARGE = 2,
    UML_VK_QUOTA_ERR_COUNT_EXCEEDED = 3,
    UML_VK_QUOTA_ERR_EXCEEDED = 4,
    UML_VK_QUOTA_ERR_HANDLES_EXCEEDED = 5,
} UmlVkQuotaStatus;

typedef struct {
    pthread_mutex_t  lock;
    UmlVkQuotaConfig cfg;
    uint64_t         allocated_bytes;
    uint32_t         alloc_count;
    uint32_t         handle_count;
    bool             initialized;
} UmlVkQuota;

bool uml_vk_quota_init(UmlVkQuota *q, const UmlVkQuotaConfig *cfg);
void uml_vk_quota_destroy(UmlVkQuota *q);

UmlVkQuotaStatus uml_vk_quota_try_alloc(UmlVkQuota *q, uint64_t bytes);
void uml_vk_quota_free(UmlVkQuota *q, uint64_t bytes);

uint64_t uml_vk_quota_clamp_heap_size(const UmlVkQuota *q, uint64_t raw_heap_size);
uint64_t uml_vk_quota_remaining_bytes(UmlVkQuota *q);
uint64_t uml_vk_quota_allocated_bytes(UmlVkQuota *q);
uint32_t uml_vk_quota_alloc_count(UmlVkQuota *q);

UmlVkQuotaStatus uml_vk_quota_try_acquire_handle(UmlVkQuota *q);
void uml_vk_quota_release_handle(UmlVkQuota *q);
uint32_t uml_vk_quota_handle_count(UmlVkQuota *q);

#endif /* UML_VK_QUOTA_H */
