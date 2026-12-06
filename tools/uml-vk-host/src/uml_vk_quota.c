/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Thread-safe, overflow-safe VRAM and handle quota accounting. */
#include "uml_vk_quota.h"

#include <string.h>

bool uml_vk_quota_init(UmlVkQuota *q, const UmlVkQuotaConfig *cfg) {
    if (!q || !cfg) return false;
    memset(q, 0, sizeof(*q));
    q->cfg = *cfg;
    if (q->cfg.max_single_alloc_bytes == 0u) {
        q->cfg.max_single_alloc_bytes = q->cfg.quota_bytes;
    }
    if (pthread_mutex_init(&q->lock, NULL) != 0) {
        return false;
    }
    q->initialized = true;
    return true;
}

void uml_vk_quota_destroy(UmlVkQuota *q) {
    if (!q || !q->initialized) return;
    pthread_mutex_destroy(&q->lock);
    q->initialized = false;
}

UmlVkQuotaStatus uml_vk_quota_try_alloc(UmlVkQuota *q, uint64_t bytes) {
    if (!q || !q->initialized) return UML_VK_QUOTA_ERR_INVALID;
    if (bytes > q->cfg.max_single_alloc_bytes) {
        return UML_VK_QUOTA_ERR_SINGLE_TOO_LARGE;
    }
    pthread_mutex_lock(&q->lock);
    if (q->cfg.max_alloc_count > 0u && q->alloc_count >= q->cfg.max_alloc_count) {
        pthread_mutex_unlock(&q->lock);
        return UML_VK_QUOTA_ERR_COUNT_EXCEEDED;
    }
    uint64_t remaining = (q->cfg.quota_bytes >= q->allocated_bytes)
                             ? (q->cfg.quota_bytes - q->allocated_bytes)
                             : 0u;
    if (bytes > remaining) {
        pthread_mutex_unlock(&q->lock);
        return UML_VK_QUOTA_ERR_EXCEEDED;
    }
    q->allocated_bytes += bytes;
    q->alloc_count += 1u;
    pthread_mutex_unlock(&q->lock);
    return UML_VK_QUOTA_OK;
}

void uml_vk_quota_free(UmlVkQuota *q, uint64_t bytes) {
    if (!q || !q->initialized) return;
    pthread_mutex_lock(&q->lock);
    if (q->allocated_bytes >= bytes) {
        q->allocated_bytes -= bytes;
    } else {
        q->allocated_bytes = 0u;
    }
    if (q->alloc_count > 0u) {
        q->alloc_count -= 1u;
    }
    pthread_mutex_unlock(&q->lock);
}

uint64_t uml_vk_quota_clamp_heap_size(const UmlVkQuota *q, uint64_t raw_heap_size) {
    if (!q || !q->initialized) return raw_heap_size;
    return raw_heap_size < q->cfg.quota_bytes ? raw_heap_size : q->cfg.quota_bytes;
}

uint64_t uml_vk_quota_remaining_bytes(UmlVkQuota *q) {
    if (!q || !q->initialized) return 0u;
    pthread_mutex_lock(&q->lock);
    uint64_t rem = (q->cfg.quota_bytes >= q->allocated_bytes)
                       ? (q->cfg.quota_bytes - q->allocated_bytes)
                       : 0u;
    pthread_mutex_unlock(&q->lock);
    return rem;
}

uint64_t uml_vk_quota_allocated_bytes(UmlVkQuota *q) {
    if (!q || !q->initialized) return 0u;
    pthread_mutex_lock(&q->lock);
    uint64_t v = q->allocated_bytes;
    pthread_mutex_unlock(&q->lock);
    return v;
}

uint32_t uml_vk_quota_alloc_count(UmlVkQuota *q) {
    if (!q || !q->initialized) return 0u;
    pthread_mutex_lock(&q->lock);
    uint32_t v = q->alloc_count;
    pthread_mutex_unlock(&q->lock);
    return v;
}

UmlVkQuotaStatus uml_vk_quota_try_acquire_handle(UmlVkQuota *q) {
    if (!q || !q->initialized) return UML_VK_QUOTA_ERR_INVALID;
    pthread_mutex_lock(&q->lock);
    if (q->cfg.max_handles > 0u && q->handle_count >= q->cfg.max_handles) {
        pthread_mutex_unlock(&q->lock);
        return UML_VK_QUOTA_ERR_HANDLES_EXCEEDED;
    }
    q->handle_count += 1u;
    pthread_mutex_unlock(&q->lock);
    return UML_VK_QUOTA_OK;
}

void uml_vk_quota_release_handle(UmlVkQuota *q) {
    if (!q || !q->initialized) return;
    pthread_mutex_lock(&q->lock);
    if (q->handle_count > 0u) {
        q->handle_count -= 1u;
    }
    pthread_mutex_unlock(&q->lock);
}

uint32_t uml_vk_quota_handle_count(UmlVkQuota *q) {
    if (!q || !q->initialized) return 0u;
    pthread_mutex_lock(&q->lock);
    uint32_t v = q->handle_count;
    pthread_mutex_unlock(&q->lock);
    return v;
}
