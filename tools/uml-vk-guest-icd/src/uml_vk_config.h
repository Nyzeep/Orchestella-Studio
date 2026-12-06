/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Runtime endpoint auto-discovery and hardened hostfs bulk transfer helpers. */
#ifndef UML_VK_GUEST_CONFIG_H
#define UML_VK_GUEST_CONFIG_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include "generated/vk_remoting_proto_limits_gen.h"

#define UML_VK_DEFAULT_HOST    "10.0.2.2"
#define UML_VK_DEFAULT_RUN_DIR "/run/orchestella"

typedef struct UmlVkGuestConfig {
    char     host[128];
    int      port;
    char     token[VKREM_TOKEN_HEX_LEN + 1u];
    bool     has_token;
    char     hostfs_dir[512];
    bool     debug;
} UmlVkGuestConfig;

/* Resolve Guest ICD runtime configuration using environment variables with
 * automatic fallback to <run_dir>/gpu.port, <run_dir>/gpu.token, and
 * <run_dir>/gpu-hostfs (defaulting to /run/orchestella). */
bool uml_vk_resolve_config_with_defaults(const char *run_dir, UmlVkGuestConfig *out);
bool uml_vk_resolve_config(UmlVkGuestConfig *out);

/* Hardened hostfs bulk-transfer I/O (O_NOFOLLOW + atomic write/rename). */
bool uml_vk_hostfs_write_atomic(const char *dir, const char *filename,
                                const void *data, size_t len);
bool uml_vk_hostfs_read_strict(const char *dir, const char *filename,
                               void *dst, size_t len);

#endif /* UML_VK_GUEST_CONFIG_H */
