# W04·06 UML GPU Hardware Acceleration Hard-Gate Prototypes (Throwaway Spike Branch)

> **PROTOTYPE — DO NOT MERGE INTO `main`**
>
> This directory exists exclusively on the isolated archive branch `prototype/wave4-uml-gpu-spike` (branched from `fecaf904`) to preserve the reproducible primary-source hard-gate prototypes for **Wave 04 Ticket W04·06**. Production integration belongs in **W04·07** and **W04·08** on `main`.

## Architecture Verdict Summary

- **Winning Route**: **Track 2 — Userspace Byte-Stream Vulkan API Remoting (`vk.xml`-generated clean-room NDK Host Daemon + Guest Khronos ICD v5 + Mesa Zink)** with **zero UML kernel changes**.
- **Track 1 (`virtio-uml` + `DRM_VIRTIO_GPU` + `virglrenderer` Venus) Early-Stopped on Double Hard Gate**:
  1. `linux-um-arm64` (`um-arm64-v0.3.0`) `arch/um/drivers/virtio_uml.c` lacks `.get_shm_region` and vhost-user `SHMEM`, keeping `vgdev->has_host_visible == false` (all Venus `HOST3D` mappable blobs return `-EINVAL`).
  2. Real `device-4k` Android NDK `libvulkan.so` lacks `VK_EXT_external_memory_host` (~6.5% Android coverage) and `VK_EXT_external_memory_dma_buf`, fails `vkGetMemoryFdKHR(OPAQUE_FD)` (`-1`), and `virglrenderer` Venus rejects `AHardwareBuffer`.
- **Track 2 End-to-End Proof on `device-4k` (`untrusted_app` + Stock Unmodified UML `7.2.0-rc4`)**:
  - `vulkaninfo --summary` via Debian 13 Khronos `libvulkan.so.1`: **PASS** (`apiVersion=1.1.128`, `INTEGRATED_GPU`, `90` extensions, sanitized).
  - Guest offscreen hardware Vulkan triangle pixel readback: **PASS** (`2.580 ms`, bit-exact SHA-256 `69c69843fc708baae09cfe080995e6751181717d7154d2290532f062d2821f4e` matching Day 1 native host).
  - Real Debian 13 Mesa `25.0.7` Zink (`GALLIUM_DRIVER=zink`): **PASS** (`OpenGL ES 3.2` + `OpenGL 3.1` honest cap on `device-4k`, FBO `glReadPixels` bit-exact SHA-256 `69c69843…`).
  - `1280×720` 30-frame render+readback: `passt` TCP P50 `16.694 ms` (`193.21 MB/s`) vs `hostfs` bulk P50 `15.066 ms` (`66 FPS`, `219.90 MB/s`, P95 `-38.7%`).
  - Auth fail-closed, VRAM quota rejection (`VK_ERROR_OUT_OF_DEVICE_MEMORY`), `SIGKILL` fault-domain isolation (`appAlive=true`, `VK_ERROR_DEVICE_LOST`, `0` residuals): **5/5 PASS**.
  - Core remoting payload size: `217,323 B` raw / `88,281 B` deflated, 16 KB `PT_LOAD` + `GNU_RELRO` + `zipalign -c -P 16 4` PASS.

## Subdirectories

| Directory | Purpose |
| --- | --- |
| `vk-probe-apk/` | Day 1 standalone 16 KB `untrusted_app` NDK `libvulkan.so` capability census, external memory smoke test, and native offscreen triangle render probe. |
| `track1-kernel-gate/` | Track 1 `linux-um-arm64` Kconfig (`CONFIG_VIRTIO_UML` + `CONFIG_DRM_VIRTIO_GPU` + `UML_DMA_EMULATION`) reproducible build and 16 KB gate harness. |
| `track1-virgl-cost/` | Track 1 `virglrenderer 1.3.0` Venus-only NDK r29 Meson cross-compile cost & 16 KB ELF verification script. |
| `track2-vk-remoting/` | Track 2 end-to-end userspace Vulkan API Remoting host daemon (`libvk_remote_host.so`), Guest ARM64 ICD (`libvulkan_orchestella_spike.so`), `guest_vk_smoke`, `zink_probe`, and stock-UML spike APK harness. |
