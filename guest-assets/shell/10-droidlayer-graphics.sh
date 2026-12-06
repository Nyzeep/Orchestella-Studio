#!/bin/sh
# Orchestella Guest Vulkan + Mesa Zink & 3-Tier Honest Graphics Configuration
# Configures Track 2 UML Vulkan Remoting ICD + Mesa Zink (Tier 1 vulkan-zink /
# Tier 2 basic-3d vulkan-gles3), legacy VirGL DRM render nodes, or falls back
# honestly to llvmpipe CPU rasterization.
#
# Honesty invariants:
#   - NEVER sets MESA_GL_VERSION_OVERRIDE or MESA_GLES_VERSION_OVERRIDE.
#   - NEVER advertises lavapipe, llvmpipe, softpipe, swrast, swiftshader, or CPU Vulkan devices
#     as hardware_accelerated.
#   - Always honors ORCHESTELLA_GPU_DISABLED=1, DROIDLAYER_GPU_DISABLED=1,
#     VIRGL_FORCE_LLVMPIPE=1, and /proc/cmdline gpu=0 / nomodeset escape hatches.
#
# Installed into /etc/profile.d/10-orchestella-graphics.sh

__orchestella_gfx_set_llvmpipe() {
    export GALLIUM_DRIVER=llvmpipe
    export ORCHESTELLA_GRAPHICS_BACKEND=llvmpipe
    export DROIDLAYER_GRAPHICS_BACKEND=llvmpipe
    export ORCHESTELLA_GPU_TIER=llvmpipe
    export ORCHESTELLA_GPU_HARDWARE_ACCELERATED=0
    export ORCHESTELLA_GPU_FALLBACK_REASON="$1"
    export ORCHESTELLA_GPU_GL_VERSION=""
    export ORCHESTELLA_GPU_VK_API_VERSION=""
    export ORCHESTELLA_BLENDER_GL43_SUPPORTED=0
    export ORCHESTELLA_BLENDER_VK12_SUPPORTED=0
    unset VK_ICD_FILENAMES
    unset ORCHESTELLA_VK_HOST
    unset ORCHESTELLA_VK_PORT
    unset ORCHESTELLA_VK_TOKEN_FILE
    unset ORCHESTELLA_VK_HOSTFS_DIR
    unset MESA_GL_VERSION_OVERRIDE
    unset MESA_GLES_VERSION_OVERRIDE
}

__orchestella_gfx_ver_ge() {
    _or_gfx_v="$1"
    _or_gfx_req_maj="$2"
    _or_gfx_req_min="$3"
    [ -n "$_or_gfx_v" ] || return 1
    _or_gfx_maj="${_or_gfx_v%%.*}"
    _or_gfx_rest="${_or_gfx_v#*.}"
    if [ "$_or_gfx_rest" = "$_or_gfx_v" ]; then
        _or_gfx_min=0
    else
        _or_gfx_min="${_or_gfx_rest%%.*}"
    fi
    case "$_or_gfx_maj" in ''|*[!0-9]*) return 1 ;; esac
    case "$_or_gfx_min" in ''|*[!0-9]*) _or_gfx_min=0 ;; esac
    if [ "$_or_gfx_maj" -gt "$_or_gfx_req_maj" ]; then
        return 0
    fi
    if [ "$_or_gfx_maj" -eq "$_or_gfx_req_maj" ] && [ "$_or_gfx_min" -ge "$_or_gfx_req_min" ]; then
        return 0
    fi
    return 1
}

__orchestella_gfx_json_str() {
    printf '%s\n' "$1" | sed -n 's/.*"'"$2"'"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1
}

__orchestella_gfx_json_bool() {
    _or_gfx_bv="$(printf '%s\n' "$1" | sed -n 's/.*"'"$2"'"[[:space:]]*:[[:space:]]*\([a-z]*\).*/\1/p' | head -n 1)"
    case "$_or_gfx_bv" in
        true|false) printf '%s\n' "$_or_gfx_bv" ;;
    esac
}

__orchestella_gfx_is_cpu_name() {
    _or_gfx_lc="$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')"
    case "$_or_gfx_lc" in
        *lavapipe*|*llvmpipe*|*softpipe*|*swrast*|*swiftshader*|*lvp_icd*|*libvulkan_lvp*|*software*|cpu|*physical_device_type_cpu*)
            return 0 ;;
    esac
    return 1
}

__orchestella_gfx_check_icd() {
    _or_gfx_cand="$1"
    [ -r "$_or_gfx_cand" ] && [ -f "$_or_gfx_cand" ] || return 1
    _or_gfx_base="${_or_gfx_cand##*/}"
    if __orchestella_gfx_is_cpu_name "$_or_gfx_base"; then
        _or_gfx_cpu_vk_seen=1
        return 1
    fi
    _or_gfx_icd_content="$(tr '\n\r' '  ' < "$_or_gfx_cand" 2>/dev/null || true)"
    _or_gfx_lib="$(__orchestella_gfx_json_str "$_or_gfx_icd_content" "library_path")"
    if [ -z "$_or_gfx_lib" ]; then
        _or_gfx_vk_broken=1
        return 1
    fi
    if __orchestella_gfx_is_cpu_name "$_or_gfx_lib"; then
        _or_gfx_cpu_vk_seen=1
        return 1
    fi
    case "$_or_gfx_lib" in
        /*)
            if [ -r "$_or_gfx_lib" ]; then
                _or_gfx_selected_icd="$_or_gfx_cand"
                return 0
            fi
            ;;
        *)
            _or_gfx_icd_dir="${_or_gfx_cand%/*}"
            for _or_gfx_search in "$_or_gfx_icd_dir" /usr/local/lib/orchestella /usr/local/lib /usr/lib/aarch64-linux-gnu /usr/lib; do
                if [ -r "${_or_gfx_search}/${_or_gfx_lib}" ]; then
                    _or_gfx_selected_icd="$_or_gfx_cand"
                    return 0
                fi
            done
            ;;
    esac
    _or_gfx_vk_broken=1
    return 1
}

__orchestella_probe_graphics() {
    # Always clear legacy fake version overrides first
    unset MESA_GL_VERSION_OVERRIDE
    unset MESA_GLES_VERSION_OVERRIDE

    # 1. Explicit disable escape hatches (environment variables)
    if [ "${ORCHESTELLA_GPU_DISABLED:-0}" = "1" ] \
        || [ "${DROIDLAYER_GPU_DISABLED:-0}" = "1" ] \
        || [ "${VIRGL_FORCE_LLVMPIPE:-0}" = "1" ]; then
        __orchestella_gfx_set_llvmpipe "disabled"
        return 0
    fi

    # 2. Explicit disable escape hatches (/proc/cmdline)
    _or_gfx_cmdline="${ORCHESTELLA_PROC_CMDLINE:-/proc/cmdline}"
    if [ -r "$_or_gfx_cmdline" ]; then
        if grep -Eq '(^|[[:space:]])(orchestella\.gpu=0|droidlayer\.gpu=0|nomodeset)([[:space:]]|$)' "$_or_gfx_cmdline" 2>/dev/null; then
            __orchestella_gfx_set_llvmpipe "cmdline-disabled"
            return 0
        fi
    fi

    # 3. Load optional structured GPU probe metadata (from host preflight / guest probe)
    _or_gfx_probe_raw=""
    if [ -n "${ORCHESTELLA_GPU_PROBE_JSON:-}" ]; then
        _or_gfx_probe_raw="$(printf '%s' "$ORCHESTELLA_GPU_PROBE_JSON" | tr '\n\r' '  ')"
    elif [ -n "${ORCHESTELLA_GPU_PROBE_FILE:-}" ]; then
        if [ -r "$ORCHESTELLA_GPU_PROBE_FILE" ]; then
            _or_gfx_probe_raw="$(tr '\n\r' '  ' < "$ORCHESTELLA_GPU_PROBE_FILE" 2>/dev/null || true)"
        fi
    else
        for _or_gfx_pf in /run/orchestella/gpu.probe.json /etc/orchestella/gpu.probe.json; do
            if [ -r "$_or_gfx_pf" ]; then
                _or_gfx_probe_raw="$(tr '\n\r' '  ' < "$_or_gfx_pf" 2>/dev/null || true)"
                break
            fi
        done
    fi

    _or_gfx_probe_tier=""
    _or_gfx_probe_dev_type=""
    _or_gfx_probe_dev_name=""
    _or_gfx_probe_avail=""
    _or_gfx_probe_hw=""
    _or_gfx_vk_ver=""
    _or_gfx_gl_ver=""
    _or_gfx_b_gl43=""
    _or_gfx_b_vk12=""
    _or_gfx_cpu_vk_seen=0
    _or_gfx_vk_broken=0
    _or_gfx_vk_rejected=0

    if [ -n "$_or_gfx_probe_raw" ]; then
        _or_gfx_probe_tier="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "tier")"
        [ -n "$_or_gfx_probe_tier" ] || _or_gfx_probe_tier="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "gpu_tier")"
        _or_gfx_probe_dev_type="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "deviceType")"
        [ -n "$_or_gfx_probe_dev_type" ] || _or_gfx_probe_dev_type="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "device_type")"
        _or_gfx_probe_dev_name="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "deviceName")"
        [ -n "$_or_gfx_probe_dev_name" ] || _or_gfx_probe_dev_name="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "device_name")"
        _or_gfx_probe_avail="$(__orchestella_gfx_json_bool "$_or_gfx_probe_raw" "available")"
        _or_gfx_probe_hw="$(__orchestella_gfx_json_bool "$_or_gfx_probe_raw" "hardware_accelerated")"
        _or_gfx_vk_ver="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "deviceApiVersion")"
        [ -n "$_or_gfx_vk_ver" ] || _or_gfx_vk_ver="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "device_api_version")"
        [ -n "$_or_gfx_vk_ver" ] || _or_gfx_vk_ver="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "vk_api_version")"
        _or_gfx_gl_ver="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "gl_version")"
        [ -n "$_or_gfx_gl_ver" ] || _or_gfx_gl_ver="$(__orchestella_gfx_json_str "$_or_gfx_probe_raw" "glVersion")"
        _or_gfx_b_gl43="$(__orchestella_gfx_json_bool "$_or_gfx_probe_raw" "blender_gl43_supported")"
        _or_gfx_b_vk12="$(__orchestella_gfx_json_bool "$_or_gfx_probe_raw" "blender_vk12_supported")"

        # Reject CPU / software renderers reported by probe metadata
        if __orchestella_gfx_is_cpu_name "$_or_gfx_probe_dev_type" \
            || __orchestella_gfx_is_cpu_name "$_or_gfx_probe_dev_name" \
            || [ "$_or_gfx_probe_tier" = "llvmpipe" ]; then
            _or_gfx_cpu_vk_seen=1
            _or_gfx_vk_rejected=1
        elif [ "$_or_gfx_probe_avail" = "false" ] || [ "$_or_gfx_probe_hw" = "false" ] || [ "$_or_gfx_probe_tier" = "unavailable" ]; then
            _or_gfx_vk_broken=1
            _or_gfx_vk_rejected=1
        fi
    fi

    # 4. Probe Track 2 / Track 1 non-CPU Vulkan ICD (excluding lavapipe / llvmpipe / swiftshader)
    _or_gfx_selected_icd=""
    if [ "$_or_gfx_vk_rejected" -eq 0 ]; then
        if [ -n "${ORCHESTELLA_VK_ICD_PATH:-}" ]; then
            __orchestella_gfx_check_icd "$ORCHESTELLA_VK_ICD_PATH" || true
        else
            _or_gfx_icd_dirs="${ORCHESTELLA_VK_ICD_DIRS:-}"
            if [ -z "$_or_gfx_icd_dirs" ]; then
                _or_gfx_icd_dirs="/etc/orchestella/vulkan"
                _or_gfx_icd_dirs="${_or_gfx_icd_dirs}:/usr/share/vulkan/icd.d"
                _or_gfx_icd_dirs="${_or_gfx_icd_dirs}:/etc/vulkan/icd.d"
            fi
            # First pass: prefer managed Orchestella Vulkan Remoting ICD
            _or_gfx_rem="${_or_gfx_icd_dirs}:"
            while [ -n "$_or_gfx_rem" ] && [ -z "$_or_gfx_selected_icd" ]; do
                _or_gfx_dir="${_or_gfx_rem%%:*}"
                _or_gfx_rem="${_or_gfx_rem#*:}"
                [ -n "$_or_gfx_dir" ] && [ -d "$_or_gfx_dir" ] || continue
                for _or_gfx_file in "$_or_gfx_dir"/orchestella_icd.json "$_or_gfx_dir"/orchestella*.json; do
                    [ -f "$_or_gfx_file" ] || continue
                    if __orchestella_gfx_check_icd "$_or_gfx_file"; then
                        break
                    fi
                done
            done
            # Second pass: other non-CPU hardware / Venus ICDs
            _or_gfx_rem="${_or_gfx_icd_dirs}:"
            while [ -n "$_or_gfx_rem" ] && [ -z "$_or_gfx_selected_icd" ]; do
                _or_gfx_dir="${_or_gfx_rem%%:*}"
                _or_gfx_rem="${_or_gfx_rem#*:}"
                [ -n "$_or_gfx_dir" ] && [ -d "$_or_gfx_dir" ] || continue
                for _or_gfx_file in "$_or_gfx_dir"/*.json; do
                    [ -f "$_or_gfx_file" ] || continue
                    if __orchestella_gfx_check_icd "$_or_gfx_file"; then
                        break
                    fi
                done
            done
        fi
    fi

    # 4b. Prepare Orchestella Vulkan transport variables before live vulkaninfo probe
    _or_gfx_is_orchestella_icd=0
    _or_gfx_vk_host=""
    _or_gfx_vk_port=""
    _or_gfx_vk_token=""
    _or_gfx_vk_hostfs=""
    if [ -n "$_or_gfx_selected_icd" ]; then
        case "${_or_gfx_selected_icd##*/}" in
            orchestella*.json) _or_gfx_is_orchestella_icd=1 ;;
        esac
        if [ "$_or_gfx_is_orchestella_icd" -eq 1 ]; then
            _or_gfx_vk_host="${ORCHESTELLA_VK_HOST:-10.0.2.2}"
            _or_gfx_port_file="${ORCHESTELLA_GPU_PORT_FILE:-/run/orchestella/gpu.port}"
            if [ -r "$_or_gfx_port_file" ]; then
                _or_gfx_port_raw="$(tr -d ' \t\r\n' < "$_or_gfx_port_file" 2>/dev/null || true)"
                case "$_or_gfx_port_raw" in
                    ''|0*|*[!0-9]*) _or_gfx_vk_port="" ;;
                    *)
                        if [ "$_or_gfx_port_raw" -ge 1 ] && [ "$_or_gfx_port_raw" -le 65535 ]; then
                            _or_gfx_vk_port="$_or_gfx_port_raw"
                        fi
                        ;;
                esac
            fi
            if [ -z "$_or_gfx_vk_port" ]; then
                _or_gfx_vk_port="${ORCHESTELLA_VK_PORT:-65356}"
            fi
            _or_gfx_vk_token="${ORCHESTELLA_VK_TOKEN_FILE:-${ORCHESTELLA_GPU_TOKEN_FILE:-/run/orchestella/gpu.token}}"
            _or_gfx_hostfs_cand="${ORCHESTELLA_GPU_HOSTFS_DIR:-/run/orchestella/gpu-hostfs}"
            if [ -d "$_or_gfx_hostfs_cand" ]; then
                _or_gfx_vk_hostfs="$_or_gfx_hostfs_cand"
            fi
        fi
    fi

    # 5. Live vulkaninfo sanity check when available (strictly reject CPU Vulkan devices)
    if [ -n "$_or_gfx_selected_icd" ]; then
        _or_gfx_vkinfo_bin="${ORCHESTELLA_VULKANINFO_BIN:-vulkaninfo}"
        if command -v "$_or_gfx_vkinfo_bin" >/dev/null 2>&1 || [ -x "$_or_gfx_vkinfo_bin" ]; then
            if [ "$_or_gfx_is_orchestella_icd" -eq 1 ]; then
                if [ -n "$_or_gfx_vk_hostfs" ]; then
                    _or_gfx_vk_out="$(VK_ICD_FILENAMES="$_or_gfx_selected_icd" \
                        ORCHESTELLA_VK_HOST="$_or_gfx_vk_host" \
                        ORCHESTELLA_VK_PORT="$_or_gfx_vk_port" \
                        ORCHESTELLA_VK_TOKEN_FILE="$_or_gfx_vk_token" \
                        ORCHESTELLA_VK_HOSTFS_DIR="$_or_gfx_vk_hostfs" \
                        "$_or_gfx_vkinfo_bin" --summary 2>/dev/null)"
                else
                    _or_gfx_vk_out="$(VK_ICD_FILENAMES="$_or_gfx_selected_icd" \
                        ORCHESTELLA_VK_HOST="$_or_gfx_vk_host" \
                        ORCHESTELLA_VK_PORT="$_or_gfx_vk_port" \
                        ORCHESTELLA_VK_TOKEN_FILE="$_or_gfx_vk_token" \
                        "$_or_gfx_vkinfo_bin" --summary 2>/dev/null)"
                fi
            else
                _or_gfx_vk_out="$(VK_ICD_FILENAMES="$_or_gfx_selected_icd" "$_or_gfx_vkinfo_bin" --summary 2>/dev/null)"
            fi
            _or_gfx_vk_rc=$?
            if [ "$_or_gfx_vk_rc" -ne 0 ] || [ -z "$_or_gfx_vk_out" ]; then
                _or_gfx_selected_icd=""
                _or_gfx_vk_broken=1
            else
                _or_gfx_live_type="$(printf '%s\n' "$_or_gfx_vk_out" | sed -n 's/.*deviceType[[:space:]]*=[[:space:]]*\([^[:space:]]*\).*/\1/p' | head -n 1)"
                _or_gfx_live_name="$(printf '%s\n' "$_or_gfx_vk_out" | sed -n 's/.*deviceName[[:space:]]*=[[:space:]]*\(.*\)/\1/p' | head -n 1)"
                _or_gfx_live_api="$(printf '%s\n' "$_or_gfx_vk_out" | sed -n 's/.*apiVersion[[:space:]]*=[[:space:]]*\([0-9][0-9.]*\).*/\1/p' | head -n 1)"
                if __orchestella_gfx_is_cpu_name "$_or_gfx_live_type" || __orchestella_gfx_is_cpu_name "$_or_gfx_live_name"; then
                    _or_gfx_selected_icd=""
                    _or_gfx_cpu_vk_seen=1
                elif [ -n "$_or_gfx_live_api" ] && [ -z "$_or_gfx_vk_ver" ]; then
                    _or_gfx_vk_ver="$_or_gfx_live_api"
                fi
            fi
        fi
    fi

    # 6. Activate Mesa Zink over verified non-CPU Vulkan ICD
    if [ -n "$_or_gfx_selected_icd" ]; then
        export VK_ICD_FILENAMES="$_or_gfx_selected_icd"
        export GALLIUM_DRIVER=zink
        if [ "$_or_gfx_is_orchestella_icd" -eq 1 ]; then
            export ORCHESTELLA_VK_HOST="$_or_gfx_vk_host"
            export ORCHESTELLA_VK_PORT="$_or_gfx_vk_port"
            export ORCHESTELLA_VK_TOKEN_FILE="$_or_gfx_vk_token"
            if [ -n "$_or_gfx_vk_hostfs" ]; then
                export ORCHESTELLA_VK_HOSTFS_DIR="$_or_gfx_vk_hostfs"
            else
                unset ORCHESTELLA_VK_HOSTFS_DIR
            fi
        else
            unset ORCHESTELLA_VK_HOST
            unset ORCHESTELLA_VK_PORT
            unset ORCHESTELLA_VK_TOKEN_FILE
            unset ORCHESTELLA_VK_HOSTFS_DIR
        fi
        unset MESA_GL_VERSION_OVERRIDE
        unset MESA_GLES_VERSION_OVERRIDE

        _or_gfx_is_tier2=0
        case "$_or_gfx_probe_tier" in
            basic-3d|vulkan-gles3)
                _or_gfx_is_tier2=1 ;;
            vulkan-native-1.2|vulkan-zink-gl43|vulkan-zink)
                _or_gfx_is_tier2=0 ;;
            *)
                if [ -n "$_or_gfx_gl_ver" ] && ! __orchestella_gfx_ver_ge "$_or_gfx_gl_ver" 4 3; then
                    _or_gfx_is_tier2=1
                elif [ -n "$_or_gfx_vk_ver" ] && ! __orchestella_gfx_ver_ge "$_or_gfx_vk_ver" 1 2; then
                    if ! __orchestella_gfx_ver_ge "$_or_gfx_gl_ver" 4 3; then
                        _or_gfx_is_tier2=1
                    fi
                fi
                ;;
        esac

        if [ "$_or_gfx_is_tier2" -eq 1 ]; then
            export ORCHESTELLA_GRAPHICS_BACKEND=vulkan-gles3
            export DROIDLAYER_GRAPHICS_BACKEND=vulkan-gles3
            export ORCHESTELLA_GPU_TIER=basic-3d
            export ORCHESTELLA_GPU_HARDWARE_ACCELERATED=1
            export ORCHESTELLA_GPU_FALLBACK_REASON=""
            export ORCHESTELLA_GPU_GL_VERSION="$_or_gfx_gl_ver"
            export ORCHESTELLA_GPU_VK_API_VERSION="$_or_gfx_vk_ver"
            export ORCHESTELLA_BLENDER_GL43_SUPPORTED=0
            export ORCHESTELLA_BLENDER_VK12_SUPPORTED=0
        else
            export ORCHESTELLA_GRAPHICS_BACKEND=vulkan-zink
            export DROIDLAYER_GRAPHICS_BACKEND=vulkan-zink
            export ORCHESTELLA_GPU_TIER=vulkan-zink
            export ORCHESTELLA_GPU_HARDWARE_ACCELERATED=1
            export ORCHESTELLA_GPU_FALLBACK_REASON=""
            export ORCHESTELLA_GPU_GL_VERSION="$_or_gfx_gl_ver"
            export ORCHESTELLA_GPU_VK_API_VERSION="$_or_gfx_vk_ver"
            if [ "$_or_gfx_b_gl43" = "true" ]; then
                export ORCHESTELLA_BLENDER_GL43_SUPPORTED=1
            elif [ "$_or_gfx_b_gl43" = "false" ]; then
                export ORCHESTELLA_BLENDER_GL43_SUPPORTED=0
            elif [ "$_or_gfx_probe_tier" = "vulkan-zink-gl43" ] || __orchestella_gfx_ver_ge "$_or_gfx_gl_ver" 4 3; then
                export ORCHESTELLA_BLENDER_GL43_SUPPORTED=1
            else
                export ORCHESTELLA_BLENDER_GL43_SUPPORTED=0
            fi
            if [ "$_or_gfx_b_vk12" = "true" ]; then
                export ORCHESTELLA_BLENDER_VK12_SUPPORTED=1
            elif [ "$_or_gfx_b_vk12" = "false" ]; then
                export ORCHESTELLA_BLENDER_VK12_SUPPORTED=0
            elif [ "$_or_gfx_probe_tier" = "vulkan-native-1.2" ] || __orchestella_gfx_ver_ge "$_or_gfx_vk_ver" 1 2; then
                export ORCHESTELLA_BLENDER_VK12_SUPPORTED=1
            else
                export ORCHESTELLA_BLENDER_VK12_SUPPORTED=0
            fi
        fi
        return 0
    fi

    # 7. Legacy VirGL DRM render node fallback (NO MESA_GL_VERSION_OVERRIDE!)
    _or_gfx_dri_dir="${ORCHESTELLA_DRI_DIR:-/dev/dri}"
    _or_gfx_sys_drm="${ORCHESTELLA_SYS_DRM_DIR:-/sys/class/drm}"
    _or_gfx_sys_virtio="${ORCHESTELLA_SYS_VIRTIO_GPU_DIR:-/sys/bus/virtio/drivers/virtio_gpu}"
    _or_gfx_proc_mods="${ORCHESTELLA_PROC_MODULES:-/proc/modules}"
    _or_gfx_has_virgl=0
    if [ -c "${_or_gfx_dri_dir}/renderD128" ] || [ -d "${_or_gfx_sys_drm}/renderD128" ]; then
        _or_gfx_has_virgl=1
    elif [ -c "${_or_gfx_dri_dir}/card0" ] || [ -d "${_or_gfx_sys_drm}/card0" ]; then
        if [ -d "$_or_gfx_sys_virtio" ] || grep -qs 'virtio_gpu' "$_or_gfx_proc_mods" 2>/dev/null; then
            _or_gfx_has_virgl=1
        fi
    fi

    if [ "$_or_gfx_has_virgl" -eq 1 ]; then
        export GALLIUM_DRIVER=virgl
        export ORCHESTELLA_GRAPHICS_BACKEND=virgl
        export DROIDLAYER_GRAPHICS_BACKEND=virgl
        export ORCHESTELLA_GPU_TIER=virgl
        export ORCHESTELLA_GPU_HARDWARE_ACCELERATED=1
        export ORCHESTELLA_GPU_FALLBACK_REASON=""
        export ORCHESTELLA_GPU_GL_VERSION=""
        export ORCHESTELLA_GPU_VK_API_VERSION=""
        export ORCHESTELLA_BLENDER_GL43_SUPPORTED=0
        export ORCHESTELLA_BLENDER_VK12_SUPPORTED=0
        unset VK_ICD_FILENAMES
        unset ORCHESTELLA_VK_HOST
        unset ORCHESTELLA_VK_PORT
        unset ORCHESTELLA_VK_TOKEN_FILE
        unset ORCHESTELLA_VK_HOSTFS_DIR
        unset MESA_GL_VERSION_OVERRIDE
        unset MESA_GLES_VERSION_OVERRIDE
        return 0
    fi

    # 8. Tier 3 honest software rasterization fallback
    if [ "$_or_gfx_cpu_vk_seen" -eq 1 ]; then
        __orchestella_gfx_set_llvmpipe "cpu-vulkan-rejected"
    elif [ "$_or_gfx_vk_broken" -eq 1 ]; then
        __orchestella_gfx_set_llvmpipe "vulkan-probe-failed"
    else
        __orchestella_gfx_set_llvmpipe "no-gpu-channel"
    fi
}

__orchestella_probe_graphics
unset -f __orchestella_probe_graphics __orchestella_gfx_set_llvmpipe \
    __orchestella_gfx_ver_ge __orchestella_gfx_json_str __orchestella_gfx_json_bool \
    __orchestella_gfx_is_cpu_name __orchestella_gfx_check_icd 2>/dev/null || true
unset _or_gfx_v _or_gfx_req_maj _or_gfx_req_min _or_gfx_maj _or_gfx_rest _or_gfx_min \
    _or_gfx_bv _or_gfx_lc _or_gfx_cand _or_gfx_base _or_gfx_icd_content _or_gfx_lib _or_gfx_icd_dir \
    _or_gfx_search _or_gfx_cmdline _or_gfx_probe_raw _or_gfx_pf _or_gfx_probe_tier \
    _or_gfx_probe_dev_type _or_gfx_probe_dev_name _or_gfx_probe_avail _or_gfx_probe_hw \
    _or_gfx_vk_ver _or_gfx_gl_ver _or_gfx_b_gl43 _or_gfx_b_vk12 _or_gfx_cpu_vk_seen \
    _or_gfx_vk_broken _or_gfx_vk_rejected _or_gfx_selected_icd _or_gfx_icd_dirs \
    _or_gfx_rem _or_gfx_dir _or_gfx_file _or_gfx_vkinfo_bin _or_gfx_vk_out _or_gfx_vk_rc \
    _or_gfx_live_type _or_gfx_live_name _or_gfx_live_api _or_gfx_is_tier2 \
    _or_gfx_dri_dir _or_gfx_sys_drm _or_gfx_sys_virtio _or_gfx_proc_mods _or_gfx_has_virgl \
    _or_gfx_is_orchestella_icd _or_gfx_port_file _or_gfx_port_raw _or_gfx_vk_host \
    _or_gfx_vk_port _or_gfx_vk_token _or_gfx_hostfs_cand _or_gfx_vk_hostfs \
    2>/dev/null || true
