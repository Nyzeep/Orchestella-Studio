# Orchestella 零设备图形化优化核验、宿主侧合成架构设计与真机成对 A/B 签收方案

> 工作树：`worktrees/gfx-host-composite/Orchestella_dev`（分支 `feat/gfx-host-composite`，基线 `21ed494189161bf6e31d4562c6381b3ead6c233f`）  
> 目标范围：在不破坏 ADR-0017（`DesktopPresentationGate` 零改动、`DesktopEntryPolicy.supportsDesktop() == false` 公开版保持关闭）和既有发布/权限/16KB/API-26 门禁的前提下，实现宿主侧 AHardwareBuffer 多表面零回读合成、Vulkan 远程通道批处理（`OP_BATCH_RPC`），以及与 SHM / ZRLE 三级回退链路的无缝兼容。

---

## 一、现有图形化进度核验（`21ed4941` vs `e2a4df3a` vs `oq1712-gfx`）

通过对三个基线状态的代码核验，当前图形化演进与瓶颈如下：

| 维度 | 远端主干 `origin/main` (`21ed4941`) | 本地原型 `main` (`e2a4df3a`，未合入) | 外部冻结参考 `oq1712-gfx` (`0f5c4a4c` + 补丁) | 核验结论与本轮处置 |
| --- | --- | --- | --- | --- |
| **Guest Vulkan WSI (`uml_vk_wsi_wayland.inc`)** | `icd_QueuePresentKHR` 每帧执行 `vkCmdCopyImageToBuffer` + `vkWaitForFences` + `OP_MEM_READ` + CPU R/B 交换 + `wl_shm` 拷贝，单帧 8+ 次同步 RPC。 | 仅在 W04 QA 下增加单窗口 `OP_QA_PRESENT=180` 旁路（`VKREM_FLAG_QA_PRESENT`），仍缺少通用多表面合成与 `OP_BATCH_RPC` 批处理。 | 与 `21ed4941` 一致。 | **升级**：引入 `VKREM_FLAG_HOST_COMPOSITE` / `VKREM_FLAG_BATCH_RPC` / `VKREM_FLAG_ASYNC_PRESENT`、`OP_QUEUE_PRESENT_COMPOSITE (192)` 与 `IcdBatchQueue`，消除每帧 GPU→CPU 回读与同步阻塞；建立宿主机 AHB 槽位与 Swapchain 图像索引精确映射（支持 2–8 图 swapchain），并将瞬态 `VK_NOT_READY` 改为有界退避重试 + 持续不可恢复再降级。 |
| **Host Vulkan Daemon (`tools/uml-vk-host/`)** | `uml_vk_host.c` 已有进程隔离、`UmlVkQuota`、`dlopen("libvulkan.so")` 与 16KB 确定性构建，但无 AHB 合成导出。 | 新增 `uml_vk_qa_present.inc`（单 `surface_id` AHB 导出），依赖独立 `src/w04Qa/cpp/qa_host_present.c`。 | 与 `21ed4941` 一致（纯 CPU/SHM 路线）。 | **泛化复用**：以 `uml_vk_host_composite.inc` 内联到 `uml_vk_host.c`，支持多表面（最多 32 surface × 3 AHB 槽位）、`--composite-sock` 双向鉴权、`OP_BATCH_RPC` 分发、返回实际使用的 `slot_idx` 并在对端 EOF 断连时即时返回 `VK_ERROR_FEATURE_NOT_PRESENT`。 |
| **显示中继与层元数据 (`display-relay.py`)** | 支持 `ORCHESTELLA/DISPLAY 1` (RFB/ZRLE) 与 `ORCHESTELLA/SHM 1/2` (3-slot Mailbox SHM) 及输入回传。 | 与 `21ed4941` 一致。 | 增强 Wayland socket/capture 稳定性与 `requireShm` 严格校验。 | **扩展**：在保持 `DISPLAY 1` 与 `SHM 1/2` 完全向后兼容的基础上，增加并发 `ORCHESTELLA/LAYERS 1` 场景层元数据帧并放通 64 位 `(pid << 32) | seq` `surface_id`。 |
| **Android GLES 呈现层 (`app/src/main/cpp/`)** | `NativeGlesPresenter` 实现 PBO 双缓冲 RGBA/脏矩形与 seqlock 校验呈现。 | 另起炉灶在 `app/src/w04Qa/cpp/qa_host_present.c` 建独立 `liborchestella_qa_present.so` 覆盖层。 | 修复 `WaylandSurfaceView` / `DesktopActivity` 窗口 Insets、IME、视口手势锁与 `DoubleBufferedRenderer` 代次竞争。 | **统一收口**：将多表面 AHB `HostCompositor` 直接集成至 `liborchestella_gles.so` (`uml_ahb_compositor_jni.cpp`) 并通过 `HostCompositorBridge.java` 统一暴露；补充呈现完成纳秒回调支持真机延迟分位统计；`w04Qa` 复用 `HostCompositorBridge`（零 `w04Qa/cpp/` 重复代码）。 |
| **Android 呈现控制、门禁与 Pin** | `DesktopPresentationGate`、`DesktopEntryPolicy`、`UmlDisplaySession`、`UmlGpuEndpointLayout`、`UmlGpuBackendSupervisor`、`UmlKernelAssets`。 | 改写 `libuml_vk_host.so` pin 并引入 QA 专属 native 库条目。 | 新增 `requireShm` 拒退开关、`DoubleBufferedRenderer.presentedViewport`、Insets 与 IME 修复。 | **兼容加固**：移植非 QA 侵入的 Insets/IME/`requireShm`/视口防撕裂修复；修复 `UmlDisplaySession.setHostCompositorBridge(nonNull)` 在建连后挂载/替换时自动拉起并平滑切换 `ORCHESTELLA/LAYERS 1`；保持 `DesktopPresentationGate` 零改动；同步更新全部 7 处 `libuml_vk_host.so` pin。 |

---

## 二、可复用 UML 图形化资产盘点（Reusable UML Asset Inventory）

本轮严格复用并演进既有 UML 图形化基础资产，避免重复造轮子或破坏安全/发布边界：

1. **进程隔离与准入控制底座 (`runtime/engine-uml/`)**
   - `UmlGpuEndpointLayout`：私有 `0700` 端点目录、`0600` 64-hex `gpu.token` 零覆写清理，扩展 `compositeSocketFile`（`c.sock` + `sun_path <= 107` 字节约束与 `cacheDir/ug-<sha12>` 短路径回退），并保留 8 参旧构造兼容。
   - `UmlGpuBackendSupervisor`：子进程 `--probe` 预检、非阻塞 stderr 环形排空、崩溃自愈 `FALLBACK` 与 fail-closed `stop()` 回收机制，扩展 `StartRequest.compositeSocketPath`（保留 10 参旧构造）与 `--composite-sock` 透传。
   - `UmlShmDisplayChannel` & `UmlShmRingFormat`：3-slot Mailbox SHM、seqlock 撕裂检测与输入帧二进制复用为 Tier 2 零拷贝回退层与非 Vulkan 窗口底座。
2. **宿主 GLES 双缓冲 PBO 与锁自由调度 (`app/src/main/java` & `cpp/graphics/`)**
   - `DoubleBufferedRenderer`：保留 O(1) 最新帧替换、脏矩形合并与 `ReadAccess` 引脚安全释放，补充 `renderGeneration` 代次防撕裂与 `presentedViewport()`。
   - `NativeGlesSurfacePresenter` + `native_gles_presenter.cpp`：保留 PBO 乒乓与 seqlock 校验路径作为基层桌面画布（`z_order = 0`）渲染底座，新增 `flushDeferredSwap()` 与零分配呈现完成时间戳监听钩子。
3. **代码生成与 16 KB 确定性构建链 (`tools/uml-vk-host/`, `tools/uml-vk-guest-icd/`, `tools/release/`)**
   - `codegen_vk_remoting.py` + `uml-vk-host.lock.json`：保持 Khronos `vk.xml` v1.4.309 单源生成校验。
   - `build-uml-vk-host.sh`：保持 `dlopen("libvulkan.so")` / `dlopen("libandroid.so")` 零 `DT_NEEDED` 泄漏、`GNU_RELRO` + `BIND_NOW` + 16 KB ELF 对齐与双路径字节可复现校验。
   - `check_api26_compat.py` & `check_uml_payload.py`：继续作为 API 26 字节码兼容与发布载荷/许可证不可绕过的自动门禁。

---

## 三、宿主侧多表面合成、RPC 批处理与分级回退技术设计

### 3.1 零回读主链路与 `--composite-sock` 契约

```
Guest Vulkan App (libvulkan_orchestella.so)
  │  1. 延迟批处理队列 IcdBatchQueue (<=64 ops / 16 MiB)
  │  2. vkQueuePresentKHR -> OP_QUEUE_PRESENT_COMPOSITE (返回 host slot_idx + 槽位引用映射)
  ▼  TCP Loopback (TCP_NODELAY) + OP_BATCH_RPC (190)
Host Vulkan Daemon (libuml_vk_host.so --composite-sock <c.sock>)
  │  3. 3-slot AHB 环 (VK_ANDROID_external_memory_android_hardware_buffer)
  │  4. 单次 vkCmdCopyImage + 导出 acquire_sync_fd (VK_KHR_external_fence_fd)
  ▼  AF_UNIX SOCK_STREAM (SO_PEERCRED uid == getuid() + 64-hex token)
Host GLES Compositor (liborchestella_gles.so / HostCompositorBridge)
  │  5. 缓存 (surface_id, slot_idx, generation) -> EGLImageKHR -> GL_TEXTURE_EXTERNAL_OES
  │  6. 单遍合成: Base Canvas (z=0: SHM/ZRLE) + Vulkan AHB Layers (z>0, GPU eglWaitSyncKHR)
  ▼  eglSwapBuffers -> ANativeWindow (SurfaceView)
```

1. **`--composite-sock` 启动时序与鉴权**：
   - App 进程内 `HostCompositorBridge` 先绑定并监听 `0600` 的 `AF_UNIX` `SOCK_STREAM`（路径由 `UmlGpuEndpointLayout.resolve(runtimeDir, cacheDir, instanceId, gen)` 生成并强制 `sun_path <= 107` 字节）。
   - 随后 `UmlGpuBackendSupervisor` 拉起 `libuml_vk_host.so --composite-sock <path>`。
   - `accept()` 后立即校对 `SO_PEERCRED`（`cred.uid == getuid()`）与 64 字节常量时间 hex `gpu.token` 校验；校验失败直接关闭句柄且不污染 GLES 场景图。
2. **三缓冲 AHB 槽位环、精确映射与反压处理**：
   - Host Daemon 维护 `HostCompositeTable`（上限 `32` surface × `3` slot，单边 `<= 4096`），`OP_QUEUE_PRESENT_COMPOSITE` 成功时在响应载荷回传实际选用的 `slot_idx`，并仅将本次提交之后新收到的 retire ACK 保留在 `retired_mask` 中。
   - 合成器保留当前可见槽位，供桌面重绘复用。下一次渲染时归还所有被替换的旧槽。跳过的帧传回生产者的写入栅栏，已显示的帧传回最近一次采样的读取栅栏。宿主优先复用空闲槽或栅栏已就绪的槽，无可用槽时最多等待 50 ms，超时交由原有背压逻辑处理。重复确认不能提前释放槽位。
   - Guest ICD 维护 `comp_slot_to_img[3]` 与 `comp_img_inflight[8]` 引用计数，彻底解耦宿主机 3-slot AHB 环索引与 Guest 2–8 图像 swapchain 索引；遇到瞬态 `VK_NOT_READY` 时执行最多 5 次有界退避重试（并严守 `VKREM_RESP_FLAG_SEMAPHORES_CONSUMED` 绝不重复等待已消费二值信号量），仅在连续 3 帧不可恢复反压或 `VK_ERROR_FEATURE_NOT_PRESENT` 时永久降级 `wl_shm`。
   - `AHardwareBuffer_sendHandleToUnixSocket` 仅在槽位首次分配或 `generation` 变更（窗口 resize）时发送句柄，稳态帧仅传固定 `VkCompFrameMsg`（`magic=0x4F434D50`）+ `SCM_RIGHTS acquire_sync_fd`。

### 3.2 远程通道批处理（`OP_BATCH_RPC`）与同步降本

| 阶段 | 基线 `21ed4941` | 批处理优化后 | 降本机理 |
| --- | --- | --- | --- |
| `vkAcquireNextImageKHR` | 每次发送同步 `OP_QUEUE_SUBMIT` | **0 次独立 RPC**（仅在存在 `fence` 时触发，否则信号量合并至下一批；通过精确的 `slot_idx -> img_idx` 映射和 `VkRemRespHdr.reserved` 回收槽位） | 消除冗余往返 |
| `vkEndCommandBuffer` + `MemWrite` + `vkQueueSubmit` | 多次串行 `OP_SUBMIT_COMMAND_STREAM` + N 次 `OP_MEM_WRITE` + `OP_QUEUE_SUBMIT` | `IcdBatchQueue` 缓冲异步写/销毁操作，由同步点通过单次 `OP_BATCH_RPC (190)` 原子刷出 | 8+ 次 RTT 折叠为 1–2 次 |
| `vkQueuePresentKHR` | 6+ 同步 RPC + 全帧回读 + CPU RB 交换 | 单次 `OP_QUEUE_PRESENT_COMPOSITE (192)`（在 `VKREM_FLAG_HOST_COMPOSITE` 协商开启时） | 消除回读与 CPU 拷贝 |
| 脏页与 TCP 参数 | 无脏页比对 + 默认 Nagle | 4 KiB 页粒度 `memcmp` 跳过干净页 + `TCP_NODELAY` & `>=256 KiB` 缓冲 | 消除 40 ms delayed-ACK 抖动 |

### 3.3 三级确定性呈现选择与运行时无损回退（`HostCompositePolicy`）

- **Tier 1 (`HOST_COMPOSITE_ACTIVE`)** 在当前合成器首次成功呈现新 AHB 帧后生效。监听就绪、仅底图交换、重复绘制原图层均不计为新合成帧。
- **Tier 2 (`FALLBACK_SHM`)**：`preferShm == true` 且 `UmlShmDisplayChannel` 可用（非 Vulkan 窗口同时在 `z_order = 0` 保留）。
- **Tier 3 (`FALLBACK_ZRLE`)**：60 FPS RFB ZRLE (`RfbDisplaySession` + `DoubleBufferedRenderer`)。
- **运行时降级不杀 VM**：当复合 socket 断开、`AHardwareBuffer` 分配失败（`VK_ERROR_OUT_OF_HOST_MEMORY`）或 `eglCreateImageKHR` 失败时，`HostCompositePolicy.SessionState` 记录原因码并自动降级到 Tier 2 或 Tier 3，`UmlDisplaySession` 维持既有 Guest VM 与终端会话存活；当 `requireShm == true` 时严格拒绝静默回落至 RFB。
- **ADR-0017 与安全边界**：`DesktopPresentationGate.java` 零修改；`DesktopEntryPolicy.supportsDesktop()` 在非隔离 QA 构建（`!BuildConfig.IS_ISOLATED_QA_BUILD`）恒为 `false`。

---

### 3.4 双表面像素核验

`LAYERS 1` 的目标位置和大小使用 Guest 桌面像素，裁剪矩形使用源纹理像素。宿主在底图的实际显示矩形内合成，裁掉越界区域。较高的单个不透明窗口完全盖住下层窗口时，跳过被盖住纹理的导入与绘制，保留最新槽位及写入栅栏。移走上层窗口后可以直接取用下层的最新图像。

收到空的 `layers` 数组表示隐藏全部表面。元数据连接结束时仅清理对应连接的场景，恢复缓冲区自带的位置和尺寸。新生产者可单独重连元数据通道，SHM 底图与 VM 继续运行。

从仓库根目录使用 Bash 执行以下命令。独立测试只需要 ARM64 Android 设备和 NDK，使用真实合成器、两块合成测试图案的 AHardwareBuffer 和 AImageReader。测试程序通过抽象 Unix socket 运行，APK 继续使用私有文件 socket。通过时输出 `GFX_SCENE_OK`。该测试覆盖遮挡、移动、透明度、重排、边界裁剪、空场景和断开生产者后的底图恢复。

```bash
bash tools/device-validation/build_gfx_scene_probe.sh
adb push build/gfx-scene/gfx-scene-probe /data/local/tmp/gfx-scene-probe
adb shell chmod 700 /data/local/tmp/gfx-scene-probe
adb shell /data/local/tmp/gfx-scene-probe
adb shell rm -f /data/local/tmp/gfx-scene-probe
```

Guest 测试需要 ARM64 Linux 交叉编译器、匹配的 w04 QA 主包与测试包、已配置的 UML Debian 桌面实例和 Vulkan 后端。设置 `INSTANCE_ID` 指向专用测试实例。普通桌面用户启动测试客户端，连接现有 Wayland 服务并创建两个 `wl_surface`、两个 Vulkan 交换链。客户端在一次 `vkQueuePresentKHR` 调用中提交两条交换链，通过 `orchestella-layers.sock` 发送预设场景。宿主通过已认证的显示中继接收，使用 [PixelCopy](https://developer.android.com/reference/android/view/PixelCopy) 在内存中核对桌面 Surface 最新入队缓冲区的颜色，不保存图像。

```bash
bash tools/device-validation/build_gfx_wayland_scene.sh
qa=io.github.nyzeep.orchestella.qa.w04
client=build/gfx-scene/gfx-wayland-scene
adb exec-in run-as "$qa" dd of=cache/gfx-wayland-scene bs=65536 < "$client"
adb shell am instrument -w -r -e phase host_composite_scene \
    -e instance_id "${INSTANCE_ID:?set the QA desktop instance ID}" \
    -e run_token "$(python3 -c 'import secrets; print(secrets.token_hex(16))')" \
    -e scene_sha256 "$(sha256sum "$client" | cut -d' ' -f1)" \
    "$qa.test/io.github.nyzeep.orchestella.W04GpuBlenderAcceptanceProbe"
adb shell run-as "$qa" rm -f cache/gfx-wayland-scene
```

检查 `status=ok`、`matched_stages=5`、`ahb_errors=0`、非零的 `composite_frames` 和 `ahb_cache_hits`，并核对本轮运行标识和停机结果。该场景的位置和层级由测试客户端提供，没有从 labwc 提取任意应用的窗口树。采样包含主动限速和读像素，不能作为实际屏幕刷新率、输入延迟或完整 A/B 签收依据。

### 3.5 W04 单应用自动全屏与回退

此项单独运行。启动器通过 [WAYLAND_SOCKET](https://wayland.freedesktop.org/docs/html/apb.html) 把未改造的 `vkcube` 连接转发给 labwc，向该客户端创建的 `xdg_toplevel` 请求全屏。测试 ICD 先在原 `wl_surface` 上提交真实 `wl_shm` 帧。启动器核对单输出、[xdg-shell 的 fullscreen 与 activated 状态](https://wayland.app/protocols/xdg-shell)、配置序号、客户端确认和后续提交，要求配置尺寸、已提交的 SHM 缓冲区、交换链与桌面像素一致。此时全屏窗口左上角为输出原点。应用无需自行填报图层。

交换链通过本次启动私有的 Unix socketpair 提供表面编号和尺寸。两端核对进程与用户，启动器还核对 Wayland 连接 inode、表面对象 ID、首个缓冲区的提交和销毁事件。这样可以区分同尺寸配置后重建的交换链。只有已匹配的图层会经原有的 `LAYERS 1` 中继发给宿主。图层的默认透明度为零，元数据掉线后不会自动铺满桌面。激活状态丢失、窗口关闭、第二角色、尺寸不符或数据通道失效时撤销授权。ICD 在下一次提交时检查授权，超时上限 750 ms，已直呈的交换链降回 SHM。Wayland 连接本身断开仍可能导致应用退出。

从仓库根目录运行下列 Bash 命令。沿用 §3.4 的匹配 W04 隔离 QA 主包、测试包和 `INSTANCE_ID`。新阶段 `host_composite_recovery` 与 `host_composite_app` 只接收已正常关机、开启 GPU 且已安装桌面的专用 Debian UML 实例，不自动调整内存、换源、安装桌面、覆盖实例脚本或开启剪贴板同步。实例须已有支持 `ORCHESTELLA/LAYERS 1` 的 display-relay.py，能启动 SHM 桌面及宿主 GPU 服务。Guest 须有 `python3`、`gzip`、`foot`，以及 `vkcube-wayland` 或支持 `--wsi wayland` 的 `vkcube`。启动器与测试 ICD 必须来自同一次构建。仅本次运行使用临时 ICD 配置，已安装的 ICD 保持原样。

```bash
set -euo pipefail
bash tools/device-validation/build_gfx_wayland_window.sh
out=build/wayland2/r3
python3 -B -m unittest discover -s tools/device-validation -p test_gfx_wayland_window.py
cc -std=c11 -Wall -Wextra -Werror -fsanitize=address,undefined \
    tools/uml-vk-guest-icd/test_qa_window.c -o "$out/test_qa_window"
"$out/test_qa_window"
qa=io.github.nyzeep.orchestella.qa.w04
trap 'adb shell run-as "$qa" rm -f cache/gfx-window-icd.gz cache/gfx-window-launcher.gz' EXIT
for name in gfx-window-icd.gz gfx-window-launcher.gz; do
    adb exec-in run-as "$qa" dd "of=cache/$name" bs=65536 < "$out/$name"
done
adb shell am instrument -w -r -e phase host_composite_recovery \
    -e instance_id "${INSTANCE_ID:?set the QA desktop instance ID}" \
    -e run_token "$(python3 -c 'import secrets; print(secrets.token_hex(16))')" \
    -e window_icd_sha256 "$(sha256sum "$out/gfx-window-icd.gz" | cut -d' ' -f1)" \
    -e window_launcher_sha256 "$(sha256sum "$out/gfx-window-launcher.gz" | cut -d' ' -f1)" \
    "$qa.test/io.github.nyzeep.orchestella.W04GpuBlenderAcceptanceProbe"
```

通过条件包括 `status=ok`、`initial_shm_commits>0`、`composite_frames>=4`、`pixel_changes>=2`、`ahb_errors=0`。像素变化只在内存中检查。

启动器随后启动真实 `foot`，等待 labwc 取消激活并观察至少 3 次新的 SHM 缓冲区提交。两个客户端持续运行。Android 必须观测到零活动图层、SHM 接收和桌面呈现继续增长、AHB 合成帧数不再增长，才写入本轮专属确认文件。启动器最多等待 15 秒，并在收到确认后再观察一次 SHM 提交。核对 `live_fallback_confirmed=true`、`live_desktop_frames>0`、`unfocused_shm_commits>=4` 和 `final_layers=0`。

此路径限单进程、单输出、单个不透明顶层窗口、缩放 1。协议中的 activated 不能证明键盘焦点或无遮挡。未触发状态变化的菜单、指针和系统叠层仍可能被盖住。该项不验证自由窗口位置、多窗口层级或物理显示延迟。

#### 3.5.1 恢复与退出

`host_composite_window` 保留原先的失活回退检查。上面的 `host_composite_recovery` 还会关闭遮挡窗口，等待同一客户端收到激活配置并确认、提交新的 SHM 帧。失活时先发空场景和零租约，ICD 在下一次 present 时销毁旧宿主表面，清除占用槽位，用新编号重新申请。显式撤销后不能用过期授权恢复。重建交换链时需要新的首缓冲区提交。[Khronos 关于 oldSwapchain 的说明](https://docs.vulkan.org/refpages/latest/refpages/source/VkSwapchainCreateInfoKHR.html) 允许旧交换链仍有已获取的图像。编号倒退、第二窗口、弹窗或通道失效时保留桌面合成。跨内核 Vulkan RPC、宿主图像复制和 SHM 回退仍然存在。

恢复后 Android 必须观测到同一会话的 `resumed_composite_frames >= 4`、`resumed_pixel_changes >= 2`、缓存命中增长和零新增 AHB 错误。确认后才允许启动器清理客户端和 socket。最终图层数在清理后重新采集，检查 `final_layers=0` 和正常停机。脚本不保存像素、输入和 Wayland 消息。

Linux 主机可用单独的无头 labwc 校验控制协议，需普通用户、Python 3、foot、wayland-scanner、Wayland 客户端开发包、wayland-protocols 和 Vulkan 头文件。下列测试使用真实 Wayland、Guest ICD 和回环 RPC 模拟宿主，检查两次直呈请求之间的 SHM 回读、图层换号和退出，无 Android AHB 或硬件性能结论。可选追加 `--lavapipe /path/to/lvp_icd.json`，使用系统的 `vkcube-wayland` 验证无授权路径。

```bash
set -eu
out=build/wayland2/r3
mkdir -p "$out"
xml="$(pkg-config --variable=pkgdatadir wayland-protocols)/stable/xdg-shell/xdg-shell.xml"
wayland-scanner client-header "$xml" "$out/xdg-shell-client-protocol.h"
wayland-scanner private-code "$xml" "$out/xdg-shell-protocol.c"
cc -O1 -std=c11 -Wall -Wextra -Wno-unused-parameter -DORCHESTELLA_QA_WINDOW \
    -I"$out" -Itools/uml-vk-host -Itools/uml-vk-guest-icd/src "$out/xdg-shell-protocol.c" \
    tools/uml-vk-guest-icd/{test_qa_wayland.c,src/uml_vk_config.c,src/uml_vk_guest_icd.c} \
    -lwayland-client -pthread -ldl -o "$out/test_qa_wayland"
timeout -k 5 50 python3 -B tools/device-validation/check_gfx_wayland_session.py "$out/test_qa_wayland"
```

### 3.6 W04 桌面用户入口

完成 §3.5 的构建后，`build/wayland2/r3/wl-vk` 可独立部署。它只需要 Python 标准库、现有的 Wayland 桌面、Vulkan 加载器和 `wlr-randr`。追加 `--app "$out/wl-vk"` 到 §3.5.1 的主机测试，可检查应用先启动、稍后接入、切回桌面合成、重新接入、重复启动保护和退出清理。主机测试客户端直接使用本地编译的 ICD，包内 ARM64 驱动留给真机验证。

以下步骤仅供真机总验收会话执行。使用匹配的新 W04 主包和测试包，在专用实例上运行。先确认 §3.5 停机成功。此项会在测试成功后把一个可执行文件装到普通桌面用户的 `~/wl-vk`。已有同名文件只接受相同摘要，不跟随符号链接。需要更新时，先由该用户自行保留或移走原文件。卸载仅需删除自己安装的 `~/wl-vk`。

```bash
set -euo pipefail
qa=io.github.nyzeep.orchestella.qa.w04
out=build/wayland2/r3
(
  trap 'adb shell run-as "$qa" rm -f cache/gfx-window-app.pyz' EXIT
  adb exec-in run-as "$qa" dd of=cache/gfx-window-app.pyz bs=65536 < "$out/wl-vk"
  adb shell am instrument -w -r -e phase host_composite_app \
      -e instance_id "${INSTANCE_ID:?set the QA desktop instance ID}" \
      -e run_token "$(python3 -c 'import secrets; print(secrets.token_hex(16))')" \
      -e window_app_sha256 "$(sha256sum "$out/wl-vk" | cut -d' ' -f1)" \
      "$qa.test/io.github.nyzeep.orchestella.W04GpuBlenderAcceptanceProbe"
)
```

核对本轮运行标识、`status=ok`、`installed=true`、初次和重连后的 `pixel_changes` 与 `resumed_pixel_changes` 均至少 2、`final_layers=0`、`ahb_errors=0`、`stop.stopped=true`、`stop.forced=false`、`gpu_residual_process_count=0`。该阶段使用与工具栏相同的接入和断开逻辑，读取屏幕变化只用于验收。还需手动确认以下体验。

1. 重新启动该 UML 实例，在 Guest 功能中选择「启用并打开 QA 桌面」或「打开桌面」。保留「UML 共享内存低延迟呈现」。在桌面里的 **foot** 运行 `~/wl-vk --check`，然后输入 `~/wl-vk`。也能用 `~/wl-vk -- 程序名 参数` 启动其他单进程 Wayland 客户端，参数按原样传递。程序本身须支持原生 Wayland 与该 ICD 实现的 Vulkan 功能。
2. 首先可以在桌面合成路径操作应用。展开 Android 控制条，横向滑动找到「全屏 Vulkan」，选择「接入当前应用」。只有收到新合成帧才会提示已呈现。试用虚拟左右键、空格暂停和继续。切换到其他窗口再回来，验证全屏恢复。
3. 选择「切回桌面合成」后确认应用仍能操作。再次接入，无需重启客户端。立方体用虚拟 Esc 退出。其他程序优先正常退出，必要时在同用户的另一个桌面终端运行 `~/wl-vk --stop`，该命令只请求启动器结束自己的子进程，未保存的工作会丢失。
4. `~/wl-vk --shm -- 程序名 参数` 绕过图层通道并沿用现有驱动。无法确认单屏、常规方向、缩放 1、有效输出尺寸或 GPU 凭据时也使用此路径。应用启动失败不会自动重跑用户命令。

启动器只为本次应用在私有运行目录展开匹配的 ICD，并使用 [Vulkan Loader 的驱动覆盖变量](https://github.com/KhronosGroup/Vulkan-Loader/blob/main/docs/LoaderDriverInterface.md#overriding-the-default-driver-discovery)。不修改桌面配置、普通系统 ICD、发布包或终端。合成授权有时限，静止画面不会不断积压续期。恢复呈现时若已过期，将用新的表面编号再次申请。多屏、非等比缩放、复杂窗口角色和无法判断遮挡的场景请使用桌面合成。

## 四、物理真机成对 A/B 签收实验方案（Paired A/B Sign-Off Protocol）

### 4.1 实验脚本与运行约束

- 专用运行器：`tools/device-validation/gfx_host_composite_ab.py`（配套零设备单测 `tools/device-validation/test_gfx_host_composite_ab.py`，不触碰 AX-07 `tools/accelerator-perf/`）。
- 包体隔离：仅允许 `io.github.nyzeep.orchestella.qa.w04` 隔离 QA 包（拒绝 release/dev/其他 QA 包）；证据目录必须位于仓库之外（`validate_evidence_dir`）；日志与 JSON 严格脱敏（剥离设备序列号、型号、非回环 IP、MAC 与 64 位 token）。
- 运行前后检查 `libuml_vk_host`、`libuml_kernel`、`orchestella-shm-capture`、`labwc`、`wayvnc` 零残留。运行前读取 `stay_on_while_plugged_in`，退出时恢复原值。设备端结果文件和命令行回包都要通过本次运行标识、阶段、状态与参数核对。

### 4.2 成对设计（`n >= 10` 轮交替 AB/BA）

- **对照组 A (`BASELINE_SHM_READBACK`)**：关闭宿主侧合成（`ORCHESTELLA_VK_HOST_COMPOSITE=0`，`wl_shm` + 读回路径）。
- **实验组 B (`CANDIDATE_HOST_COMPOSITE`)**：开启 `ORCHESTELLA_VK_HOST_COMPOSITE=1`（`VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_BATCH_RPC`），严格禁止静默降级为 SHM/ZRLE（若出现 `actual_tier != HOST_COMPOSITE_ACTIVE` 直接判完整性失败）。
- **前置热稳态**：固定屏幕亮度、电源策略设为 `Performance`，预热 `120s` 后按 `AB/BA` 交替执行 `n >= 10` 轮。
- **工作负载（均已在 `W04GpuBlenderAcceptanceProbe.runHostCompositeAb` 真实实现）**：
  1. `vkcube`（单窗口全屏 3D Vulkan 基准，基于 `NativeGlesSurfacePresenter` / `HostCompositorBridge` 真实逐帧呈现完成时间戳计算 FPS 中位数与帧间隔 P50/P95）
  2. `two_window_vulkan_terminal`（真实双窗口合成：后台独立 Wayland 终端窗口 `foot --app-id w04-ab-term` / `weston-terminal` / `xterm` 持续刷新 SHM 基层画布 + `vkcube` Vulkan AHB 前景层同屏合成）
  3. `desktop_compositor_drag` 经 `UmlDisplaySession.sendInputEvent` 注入 Alt+左键拖拽，记录已接受的输入与下一个呈现回调之间的时间。该指标无法单独证明对应窗口移动或物理屏幕已刷新。签收前还需核对图层元数据来源、窗口位置变化、遮挡与输入响应，保留独立的真机采样。

### 配对结果和完整签收

使用 `--paired-only` 单独检查配对性能。报告中的 `paired_passed` 表示所选工作负载的配对指标通过。当前 Android 探针只采集配对样本，未自动生成 30 分钟稳定性数据。缺少该数据时完整签收保留 `SOAK_MISSING`，默认命令返回非零。完整评估还需三项工作负载、至少 10 轮交替配对、至少 120 秒预热，以及同轮的 `soak` 记录，包含 `duration_minutes`、`anr_count`、`egl_vk_error_count`、`rss_growth_mb`、`pss_growth_mb` 和 `fd_delta`。请勿以缺省零值代替缺失的监测数据。

### 4.3 预注册指标与通过门槛（Sign-Off Thresholds）

| 指标维度 | 采样来源 | 通过门槛（全部满足方可通过签收） |
| --- | --- | --- |
| **帧率（FPS 中位数 & IQR）** | `NativeGlesSurfacePresenter` / `HostCompositorBridge` 逐帧呈现完成时间戳序列 | Candidate 中位数 `>= 1.5x` Baseline（或 60 Hz 面板 `>= 55.0 FPS`）且对 Baseline 零回退 |
| **输入到显示 / 帧间隔延迟（P50 / P95 ms）** | 实采 `W04ProcSampler.percentile(samples, 0.50/0.95)`（`desktop_compositor_drag` 为真实输入注入至呈现完成延迟） | Candidate `P95 <= 0.70 * Baseline P95` 且 `<= 33.0 ms` |
| **Host + Guest 总 CPU 占用（%）** | `/proc/<pid>/stat` 按核心数归一化采样 | Candidate 中位数严格 `< Baseline`（预期降幅 `>= 25%`） |
| **30 分钟持续稳定性与泄漏检查** | 30 min 连续混合负载 + `/proc/<pid>/smaps_rollup` / `/proc/<pid>/fd` | `0` ANR、`0` EGL/VK 错误、预热后 RSS/PSS 增长 `< 15.0 MiB`、打开 FD 增长 `delta_fd <= 4` |

---

## 五、零设备验收验证摘要（本轮最终基线）

下列宿主库摘要与测试数量已同步为本轮深度优化、并发/生命周期修复与 SHM 唤醒丢失兜底修复后的最终产物（`libuml_vk_host.so` = `c4d613e59fedd061b57a738f1c871f428cceb9077997353570b8c00b0a133b1a`，`190,288` bytes）。

### 5.1 Android / Gradle / APK / Flutter / Release 联合门禁

- [x] `:runtime:contract:test`：**188 tests, 0 failures, 0 errors**（含 `RfbDisplayChannel.Streams.setReadTimeoutMillis`）
- [x] `:runtime:engine-uml:test`：**196 tests, 0 failures, 0 errors**（新增 `UmlShmDisplayChannelTest.readerRecoversFrameOnSocketTimeoutAndPreservesPartialNotifyOffset`）
- [x] `:app:testDebugUnitTest`：**418 suites, 3,611 tests, 0 failures, 0 errors, 15 skipped**（新增 `HostCompositorBridgeTest.hasActiveLayersUsesFastPathAndApplySceneLayersIsBatched`、`scheduleCompositeFrameCoalescesWakesArrivingDuringRender`）
- [x] `w04Qa` APK 与 AndroidTest 联合构建（`:app:assembleDebug :app:assembleDebugAndroidTest`）：**BUILD SUCCESSFUL**
- [x] `python -B tools/release/check_api26_compat.py --apk app/build/outputs/apk/debug/app-debug.apk`：**API26_COMPAT_OK**（`min_sdk=26, classes_scanned=5234, refs_checked=54231, violations=0`）
- [x] `python -B tools/release/check_uml_payload.py --apk app/build/outputs/apk/debug/app-debug.apk --qa-full-profile --qa-gpu-backend`：**UML_QA_FULL_PROFILE_GATE_OK**（8 项产物校验全过，含 `libuml_vk_host.so` = `c4d613e59fedd061b57a738f1c871f428cceb9077997353570b8c00b0a133b1a`）
- [x] `python -B tools/release/check_licenses.py`：**SUMMARY: 124 passed, 0 failed**（全部 7 处 pin 文件均已同步为 `c4d613e59fedd061b57a738f1c871f428cceb9077997353570b8c00b0a133b1a` / `190,288` bytes）
- [x] `python -m pytest -q tools/release/ tools/device-validation/test_gfx_host_composite_ab.py tools/uml-vk-host/test_codegen_vk_remoting.py`：**206 passed, 2 skipped**
- [x] `flutter analyze --no-pub` & `flutter test --no-pub`：**No issues found!** / **+251: All tests passed!**

### 5.2 Native C / Guest ICD / Display Relay 零设备验证

- [x] WSL `python3 -m unittest discover -s guest-assets/display/tests -p "test_*.py" -v`：**47 tests OK**
- [x] WSL C11 ASan/UBSan (`-Wall -Wextra -Werror`) `test_host_unit` & `test_guest_icd_unit`：**ALL HOST UNIT TESTS PASSED / ALL_GUEST_ICD_TESTS_PASSED (7/7)**（本轮新增：Vulkan barrier/semaphore 阶段掩码收窄与 `FOREIGN` `TOP_OF_PIPE` 拆分、`foreign_owned` 仅在提交成功后置位、`VK_TIMEOUT` `fence_pending` 保留/销毁前等待与 `<= 5 ms` 轮询上限、`POLLERR`/`POLLNVAL` 不永久泄漏槽位、锁外无锁 `poll()` 并发与 `shutdown(SHUT_RDWR)` 回收、单调递增 `next_surface_gen` 防 ABA、`pool_family` 校验、`!sent_ok` 保留 fence）
- [x] WSL ARM64 交叉编译与二进制安全门禁（输出至 gitignored `build/uml-vk-host-staging/`）：
  - `tools/uml-vk-host/build-uml-vk-host.sh`（Android NDK r29 双目录可复现构建）：**REPRODUCIBLE_BUILD_OK**，`sha256=c4d613e59fedd061b57a738f1c871f428cceb9077997353570b8c00b0a133b1a`（`190,288` bytes）、`ELF_CLOSURE_16KB_OK`、`GNU_RELRO_OK`、`BIND_NOW_OK`、`DT_NEEDED_AUDIT_OK libs=libdl.so libc.so`。
  - `tools/uml-vk-guest-icd/build-uml-vk-guest-icd.sh`（`aarch64-linux-gnu-gcc`）：**ELF_ARCH_OK machine=AArch64**，`sha256=8b6c305f8d3b67dcc43315a8c6d139278adba39bb5b31b27f9690ef27e534af4`（`198,496` bytes）、`DT_NEEDED_AUDIT_OK libs=libc.so.6 ld-linux-aarch64.so.1`。

### 5.3 真机正式签收结果（`n=10, warmup=120s` 成对 A/B + `30.06 min` Soak，`sign_off_passed=true`）

在已授权 4 KB ARM64 Android 17（SDK 37）120 Hz 真机（隔离 QA 包 `io.github.nyzeep.orchestella.qa.w04`，已先备份可复用暖实例 `ee327b65-114b-405d-9027-7db7538124b9` 并卸载旧包重装恢复）上固定亮度与 Performance 电源策略，运行 `tools/device-validation/gfx_host_composite_ab.py`（证据存于仓库外 `evidence/gfx-host-composite-20261219/`）：

| 负载 | 模式 | FPS 中位数 (IQR) | 延迟 P50 / P95 (ms) | 总 CPU 中位数 (%) | 相对基线收益 | `ahb_errors` |
| --- | --- | --- | --- | --- | --- | --- |
| `vkcube` | `BASELINE_SHM_READBACK` | 40.635 (1.05) | 24.61 / 43.52 | 113.74% | — | 0 |
| `vkcube` | `CANDIDATE_HOST_COMPOSITE` | **121.215 (0.73)** | **8.25 / 8.89** | **86.93%** | FPS **2.983×**、P95 **0.204×**、CPU **-23.57%** | 0 |
| `two_window_vulkan_terminal` | `BASELINE_SHM_READBACK` | 24.255 (0.54) | 41.235 / 125.295 | 120.705% | — | 0 |
| `two_window_vulkan_terminal` | `CANDIDATE_HOST_COMPOSITE` | **120.555 (0.87)** | **8.295 / 9.745** | **98.635%** | FPS **4.970×**、P95 **0.078×**、CPU **-18.28%** | 0 |
| `desktop_compositor_drag` | `BASELINE_SHM_READBACK` | 40.54 (3.26) | 14.85 / 38.84 | 112.67% | — | 0 |
| `desktop_compositor_drag` | `CANDIDATE_HOST_COMPOSITE` | **121.285 (1.33)** | **4.46 / 8.125** | **86.75%** | FPS **2.992×**、输入延迟 P95 **0.209×**、CPU **-23.01%** | 0 |

- [x] **30 分钟混合负载稳定性测试（`host_composite_soak`, `warmup_seconds=120`）**：持续 **30.06 min**（`522` cycles，桌面呈现 `64,020` 帧、合成呈现 `56,384` 帧）、`anr_count=0`、`egl_vk_error_count=0`、`ahb_errors=0`、`rss_growth_mb=-78.6`（GPU daemon `84,728 -> 84,840 KiB`）、`pss_growth_mb=-79.04`（GPU daemon `29,530 -> 29,673 KiB`）、`app_fd_delta=2`（`263 -> 265`）、`gpu_fd_delta=0`（`9 -> 9`）、`fd_delta=2`、`actual_tier=HOST_COMPOSITE_ACTIVE`、`gpu_stop_result=CONFIRMED`。
- [x] **完整评估器结果**：`integrity_ok=true`、`integrity_errors=[]`、`paired_passed=true`、`soak.passed=true`、`sign_off_passed=true`、`residuals_clean=true`（`gpu_residual_process_count=0`）。
- **诚实备注与后续项**：
  1. 本轮 `ab-n10-final-logcat.txt` 实测 `OrchestellaShmBench` 记录 `timeoutRecover=2095 / 3026`（`tornRetries=0, unmapErrno=0, invalid=30` 冻结于前 60 帧内）：证实 `busybox nc -> passt` TCP 唤醒通道在长压下会间歇性静默，新加入的 `UmlShmDisplayChannel` `20 ms` `SocketTimeoutException` 本地 `mmap` 轮询兜底（保留 `notifyBuf[0..offset)`）彻底消除了永久卡死（后续仍建议根治 guest `busybox nc`/relay 唤醒链路）。
  2. 暖 Debian 根文件系统内的 `display-relay.py` 未被 `guest_sync` 覆盖，诊断时观测到 `65354` 监听队列存在 `0x56` 字节（`ORCHESTELLA/LAYERS 1`）未读取，待后续更新 guest `display-relay.py` 后进一步验证多窗口 `ORCHESTELLA/LAYERS 1` 在线元数据、半透明 alpha 混合与窗口遮挡/位置移动。
  3. 仅 CPU 降幅略低于非阻塞参考预期 `25%`（实测 `-18.28% ~ -23.57%`，已严格满足 `< Baseline` 正式门禁）；`desktop_compositor_drag` 仍按 §4.2 备注仅度量输入接受到下一呈现回调时间。
