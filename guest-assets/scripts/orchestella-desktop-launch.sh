#!/usr/bin/env bash
# Orchestella One-Click Desktop Launch Script
set -euo pipefail

# 1. Initialize XDG Runtime Directory
if [[ -z "${XDG_RUNTIME_DIR:-}" ]]; then
    CURRENT_UID="$(id -u)"
    if [[ "$CURRENT_UID" -eq 0 && -d "/run/user/1000" ]]; then
        export XDG_RUNTIME_DIR="/run/user/1000"
    else
        export XDG_RUNTIME_DIR="/run/user/$CURRENT_UID"
    fi
fi

mkdir -p "$XDG_RUNTIME_DIR"
chmod 0700 "$XDG_RUNTIME_DIR"

# 2. Export Standard Wayland & Desktop Variables
unset DISPLAY XAUTHORITY
export WLR_XWAYLAND=/bin/false
export WAYLAND_DISPLAY="wayland-0"
export XDG_CURRENT_DESKTOP="labwc:wlroots"
export XDG_SESSION_TYPE="wayland"
export MOZ_ENABLE_WAYLAND=1
export QT_QPA_PLATFORM="wayland"
export GDK_BACKEND="wayland"
export SDL_VIDEODRIVER="wayland"
export _JAVA_AWT_WM_NONREPARENTING=1

# High-DPI Desktop Scaling (2.0x default for high density mobile displays)
export GDK_SCALE="${GDK_SCALE:-2}"
export QT_SCALE_FACTOR="${QT_SCALE_FACTOR:-2}"
export XCURSOR_SIZE="${XCURSOR_SIZE:-32}"
export QT_AUTO_SCREEN_SCALE_FACTOR=1

# Source Vulkan / Mesa Zink graphics environment configuration if available
GRAPHICS_SCRIPT="${ORCHESTELLA_GRAPHICS_SCRIPT:-/etc/profile.d/10-orchestella-graphics.sh}"
if [[ -f "$GRAPHICS_SCRIPT" ]]; then
    # shellcheck disable=SC1090
    source "$GRAPHICS_SCRIPT"
fi

# 3. Launch droidlayer-display-agent in background if available
if [[ "${ORCHESTELLA_SKIP_DISPLAY_AGENT:-0}" != "1" ]]; then
    SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
    DISPLAY_AGENT_BIN="${SCRIPT_DIR}/../agent/display-agent"
    if [[ -x "$DISPLAY_AGENT_BIN" ]] && ! pgrep -f "display-agent" >/dev/null 2>&1; then
        "$DISPLAY_AGENT_BIN" &
    fi
fi

# 4. Check if compositor is already running
if [[ "${ORCHESTELLA_SKIP_PGREP:-0}" != "1" ]] && pgrep -x labwc >/dev/null 2>&1; then
    printf 'labwc compositor is already running.\n'
    exit 0
fi

# 5. Background watcher to link orchestella-wayland socket
if [[ "${ORCHESTELLA_SKIP_SOCKET_WATCHER:-0}" != "1" ]]; then
    (
        for _ in $(seq 1 50); do
            if [[ -S "$XDG_RUNTIME_DIR/wayland-0" ]]; then
                ln -sf "$XDG_RUNTIME_DIR/wayland-0" "$XDG_RUNTIME_DIR/orchestella-wayland" 2>/dev/null || true
                break
            fi
            sleep 0.1
        done
    ) &
fi

# 6. Configure wlroots backend and honest hardware vs pixman renderer
DRI_DIR="${ORCHESTELLA_DRI_DIR:-/dev/dri}"
if [[ ! -d "$DRI_DIR" ]] || [[ ! -e "$DRI_DIR/card0" ]]; then
    export WLR_BACKENDS="${WLR_BACKENDS:-headless}"
fi

case "${ORCHESTELLA_GRAPHICS_BACKEND:-llvmpipe}" in
    vulkan-zink|vulkan-gles3|virgl)
        if [[ "${ORCHESTELLA_GPU_HARDWARE_ACCELERATED:-0}" == "1" ]]; then
            export WLR_RENDERER="${WLR_RENDERER:-gles2}"
        else
            export WLR_RENDERER="pixman"
            export GALLIUM_DRIVER="llvmpipe"
            unset VK_ICD_FILENAMES
            unset ORCHESTELLA_VK_HOST
            unset ORCHESTELLA_VK_PORT
            unset ORCHESTELLA_VK_TOKEN_FILE
            unset ORCHESTELLA_VK_HOSTFS_DIR
        fi
        ;;
    *)
        export WLR_RENDERER="pixman"
        export GALLIUM_DRIVER="llvmpipe"
        unset VK_ICD_FILENAMES
        unset ORCHESTELLA_VK_HOST
        unset ORCHESTELLA_VK_PORT
        unset ORCHESTELLA_VK_TOKEN_FILE
        unset ORCHESTELLA_VK_HOSTFS_DIR
        ;;
esac
unset MESA_GL_VERSION_OVERRIDE
unset MESA_GLES_VERSION_OVERRIDE

if [[ "${ORCHESTELLA_SKIP_SYSTEMCTL_IMPORT:-0}" != "1" ]] \
    && [[ -S "${XDG_RUNTIME_DIR}/bus" ]] \
    && command -v systemctl >/dev/null 2>&1; then
    systemctl --user import-environment \
        GALLIUM_DRIVER VK_ICD_FILENAMES \
        ORCHESTELLA_VK_HOST ORCHESTELLA_VK_PORT \
        ORCHESTELLA_VK_TOKEN_FILE ORCHESTELLA_VK_HOSTFS_DIR 2>/dev/null || true
fi

# Ensure headless backend initializes at least one virtual output (Bug 1 fix)
# Without this, wlroots headless backend creates 0 outputs, preventing window mapping
if [[ "${WLR_BACKENDS:-}" =~ headless ]]; then
    export WLR_HEADLESS_OUTPUTS="${WLR_HEADLESS_OUTPUTS:-1}"
fi

# 7. Launch labwc Compositor with automatic single-shot fallback to pixman
unset WAYLAND_DISPLAY
if command -v labwc >/dev/null 2>&1; then
    if [[ "${WLR_RENDERER:-pixman}" != "pixman" ]]; then
        _or_hw_renderer="${WLR_RENDERER}"
        set +e
        labwc "$@"
        _or_labwc_rc=$?
        set -e
        if [[ "$_or_labwc_rc" -eq 0 ]]; then
            exit 0
        fi
        printf 'ORCHESTELLA_DESKTOP_FALLBACK from=%s to=pixman reason=compositor-init-failed exit_code=%d\n' \
            "$_or_hw_renderer" "$_or_labwc_rc" >&2
        _or_fb_file="${ORCHESTELLA_DESKTOP_FALLBACK_FILE:-${XDG_RUNTIME_DIR}/orchestella-compositor-fallback}"
        printf 'renderer=pixman\ncompositor_renderer=pixman\nhardware_accelerated=false\nfallback_reason=compositor-init-failed\nfailed_renderer=%s\nexit_code=%d\n' \
            "$_or_hw_renderer" "$_or_labwc_rc" > "$_or_fb_file" 2>/dev/null || true
        export WLR_RENDERER="pixman"
        export GALLIUM_DRIVER="llvmpipe"
        export ORCHESTELLA_GRAPHICS_BACKEND="llvmpipe"
        export DROIDLAYER_GRAPHICS_BACKEND="llvmpipe"
        export ORCHESTELLA_GPU_TIER="llvmpipe"
        export ORCHESTELLA_GPU_HARDWARE_ACCELERATED="0"
        export ORCHESTELLA_GPU_FALLBACK_REASON="compositor-init-failed"
        export ORCHESTELLA_BLENDER_GL43_SUPPORTED="0"
        export ORCHESTELLA_BLENDER_VK12_SUPPORTED="0"
        unset VK_ICD_FILENAMES
        unset ORCHESTELLA_VK_HOST
        unset ORCHESTELLA_VK_PORT
        unset ORCHESTELLA_VK_TOKEN_FILE
        unset ORCHESTELLA_VK_HOSTFS_DIR
        unset MESA_GL_VERSION_OVERRIDE
        unset MESA_GLES_VERSION_OVERRIDE
        if [[ "${ORCHESTELLA_SKIP_SYSTEMCTL_IMPORT:-0}" != "1" ]] \
            && [[ -S "${XDG_RUNTIME_DIR}/bus" ]] \
            && command -v systemctl >/dev/null 2>&1; then
            systemctl --user unset-environment \
                VK_ICD_FILENAMES ORCHESTELLA_VK_HOST ORCHESTELLA_VK_PORT \
                ORCHESTELLA_VK_TOKEN_FILE ORCHESTELLA_VK_HOSTFS_DIR 2>/dev/null || true
        fi
    fi
    exec labwc "$@"
elif command -v weston >/dev/null 2>&1; then
    exec weston "$@"
else
    printf 'Error: neither labwc nor weston is installed. Run orchestella-desktop-setup.sh first.\n' >&2
    exit 127
fi
