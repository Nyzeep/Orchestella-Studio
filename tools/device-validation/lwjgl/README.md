# ARM64 来宾的 Java 窗口检查

在独立 Debian 13 ARM64 测试盘的普通用户 Wayland 会话中运行。这个工具只打开一个 960×540 窗口，不访问启动器、账号、存档或游戏资源，不连接 ADB。它不调整应用的 GPU 或桌面准入。

## 准备

需要 Python 3.11 以上、OpenJDK 21、Mesa 桌面 OpenGL 和 EGL、Wayland、xkbcommon。Zink 需要已验证的来宾 Vulkan ICD 和对应的隔离宿主会话。合成器可用 labwc 与 pixman。不要把整个工作站原卷、用户家目录或授权带入实验。

从可信的 [LWJGL 3.3.3 发布](https://github.com/LWJGL/lwjgl3/releases/tag/3.3.3) 或 Maven Central 准备下列 `org.lwjgl` 包。可用 [Prism 元数据](https://meta.prismlauncher.org/v1/org.lwjgl3/3.3.3.json) 对照 Linux ARM64 文件。目录只放已核实的依赖，不要加入启动器类路径或游戏文件。

- `lwjgl`、`lwjgl-glfw`、`lwjgl-opengl`、`lwjgl-freetype`、`lwjgl-jemalloc`、`lwjgl-openal`、`lwjgl-stb`、`lwjgl-tinyfd` 各需要 `<模块>-3.3.3.jar` 和 `<模块>-3.3.3-natives-linux-arm64.jar`。
- 另需 `lwjgl-vulkan-3.3.3.jar` 查询实例扩展。这个额外绑定不改变客户端渲染路径。

可在开发机从仓库根编译，复制生成的类文件、`tools/device-validation/lwjgl_window.py` 与已核实的依赖到来宾的独立工作目录。下例约定依赖在 `jars/`，类文件在 `classes/`。

```sh
javac --release 17 -encoding UTF-8 -cp 'jars/*' -d classes tools/device-validation/lwjgl/*.java
```

## 分开运行

在来宾终端执行。先确认 Java 指向 21。测试时让窗口保持聚焦，按下并松开 W 以抓取指针，移动鼠标，分别单击左右键，滚动滚轮，最后按 Esc 释放指针。输入窗口限时 30 秒。去掉 `--input` 时只检查画面，输入记为未测。

```sh
python3 -IB lwjgl_window.py --jars jars --classes classes --driver software --input > software.json
# 在已经建立独立回环宿主与 ICD 的测试会话中执行下一条
python3 -IB lwjgl_window.py --jars jars --classes classes --driver zink --input > zink.json
```

失焦恢复另做一轮，使用 `--require-focus-recovery`，该选项包含 `--input` 的全部检查。看到 `OE_WINDOW_INPUT_READY` 后，按下并松开 W，在指针抓取期间让探针窗口失焦，再切回探针。重新按下并松开 W，完成上述整套鼠标动作和 Esc。失焦或重新抓取都会清除上一段输入。只在隔离的测试会话内切换窗口。

`focusLoss` 和 `focusRegain` 分别记录失焦及随后重获焦点的次数。`focusRecovery=complete` 要求最近一次失焦打断了抓取、光标恢复正常、重新获焦且新一次抓取完成了全部动作。未失焦时记录 `unmeasured`，失焦后缺少上述任一证据时记录 `incomplete`。单独的 `--input` 仍只要求完成一套输入。

- 退出码 0 表示所选路径的检查通过。先请求桌面 OpenGL 3.2 核心上下文。失败时再以桌面 GL 3.0 为最低要求读取驱动实际版本并尝试渲染，保留 `strictError`。诊断窗口成功也不会将严格检查改为通过。不会将 GLES 当作桌面 GL，也不会强制报告版本。
- `libraries` 记录八组原生库的 ELF、加载段对齐和摘要。实际执行仅要求核心、GLFW 和 OpenGL 三个库在 JVM 中存在可执行映射，且摘要匹配。其他库只做静态检查。窗口绕开 libdecor，直接使用 GLFW Wayland 后端。
- 两帧分别绘制绿色和红色三角形，后绘制的远处白色三角形应被深度测试遮住。逐帧检查两个颜色附件和深度纹理的中心，再采样到窗口，按三角形几何和最近邻采样逐像素比对整个后缓冲区。建议使用整数缩放，避免纹理采样恰好落在两个像素之间。另检查着色器、GL 对象释放、上下文解绑和子进程退出。单窗口读回无法证明合成器或 Android 已经正确显示，需另取输出帧及进程回收证据。
- `actual` 来自客户端 GL 渲染器。软件标识优先于 Zink。Zink 还需独立核对 ICD、宿主 GPU 和实际提交。若版本停在 3.1，`mesa32NotListed` 列出 [Mesa 25.0.7 桌面 3.2 判定](https://gitlab.freedesktop.org/mesa/mesa/-/blob/mesa-25.0.7/src/mesa/main/version.c) 中未见于上下文的扩展名。扩展字符串本身无法确定根因。结合同一会话的 GLSL 版本和 `vulkaninfo` 对照 [Zink 功能要求](https://docs.mesa3d.org/drivers/zink.html#opengl-3-2)，检查几何着色、深度钳制、点大小和深度裁剪能力。
- `vkRequired` 和 `vkAvailable` 只反映 GLFW 所需与加载器枚举的实例扩展。原生 Vulkan 的设备、队列、特性和交换链须另测。结果不代表任何游戏版本、光影或完整桌面已通过。

## 独立检查合成器输出

后缓冲区正确时合成器仍可能收到全黑画面。仅在隔离的 labwc 测试会话中，确认只有探针窗口并获得焦点，在标准错误输出 `OE_WINDOW_INPUT_READY` 后、发送输入前用 `grim` 抓取一次输出。不要抓取个人桌面或把原图提交到仓库。在装有 Pillow 的验证机上运行

```sh
python3 -B tools/device-validation/lwjgl/check_output.py actual.png
```

默认检查居中的 960×540 不透明客户区，按实际窗口位置可附加 `--origin X Y`。使用 1 倍缩放，不叠加鼠标指针。脚本按第二帧预期图案逐像素检查，差异非零即失败。缺图记未测。图像通过也不能抵消窗口、上下文、输入或退出失败。

本地检查可用 `python3 -B -m unittest discover -s tools/device-validation -p 'test_gfx_lwjgl_window.py'`。测试数据不作为设备成绩。

也可使用准备好的 JAR 在开发机复查输入状态。测试无需加载原生库或打开窗口。

```sh
javac --release 17 -encoding UTF-8 -cp 'jars/*' -d classes tools/device-validation/lwjgl/*.java tools/device-validation/lwjgl/tests/WindowProbeInputTest.java
java -cp 'classes:jars/*' WindowProbeInputTest
```

## 逐层诊断与 S2-R01 已知事实

- `--trace-layers`（可选，默认关闭）给两帧分配独立代次 `gen=1`（绿）与 `gen=2`（红），在 `stdout` 输出 `OE_FRAME_LAYER`（`backbuffer` 像素摘要、`format`、`stride`、`offset`、`bytes`、`allBlack`、`mismatches`）及 `OE_WINDOW_LAYER`（`render_start/done`、`gl_finish`、`swap_start/done`、`poll_done`），不会影响 `stderr` 上供抓图与虚拟席位使用的 `OE_WINDOW_INPUT_READY`。
- 可选探针 `shm_layer_trace.c`（默认不加载，仅限隔离目录）支持两种模式：
  - `OE_TRACE_MODE=observe`：透传真实 Wayland EGL surface，记录 `eglSwapBuffers` 进入/退出与 `swapInterval`。
  - `OE_TRACE_MODE=present`：将 EGL 绑定到私有无角色 surface 并显式设置 `eglSwapInterval(d, 0)`（规避无角色 surface 无限等待 `wl_callback.done` 的 `w1` 死锁模式），逐帧回读后通过不可变 `memfd` 提交 `wl_buffer`，并记录 `wl_shm_precommit`、`wl_shm_commit`、`wl_callback_done` 与 `wl_buffer_release`。
- `check_output.py` 支持 `--gen 1|2` 与 `--layers trace.jsonl`，严格校验 `wl_shm` 格式（仅 `ARGB8888`/`XRGB8888`）、`stride`、`offset` 与缓冲区大小，并定位首个断裂层（`backbuffer` → `wl_shm_precommit` → `wl_shm_commit` → `wl_buffer_release_or_callback` → `compositor`；无屏幕实测时诚实标记 `android=unmeasured`）。
- 真机能力边界（诚实口径）：当前真机集成 GPU 通过转发仅暴露 Vulkan `1.1.128`，缺少 `VK_EXT_depth_clip_enable` 且 `shaderTessellationAndGeometryPointSize=false`，Mesa Zink 因此停在桌面 GL `3.1` / GLSL `1.40`（`GL_ARB_depth_clamp` 缺失，严格 3.2 core 返回 GLFW `65543`）。`396fe619` 继续拦截未转发的 `VK_EXT_depth_clip_control`，不得伪造 GL 3.2 或放宽 `DesktopEntryPolicy.supportsDesktop() == false`。
- `seat_focus_recovery.py` 用于隔离 `labwc` 虚拟席位内验证 `bd2be287` 的“抓取中打开临时窗口失焦 → 光标恢复 `NORMAL` → 关闭临时窗口重获焦 → 重新按 W 抓取并完成全部键鼠与 Esc”流程。
- `stability_skeleton.py` 仅提供 S2-R02 “进桌面→旋转→多窗→后台→回终端”稳定性回归的离线框架与 `RenderThread` SIGSEGV 检测规则，默认 dry-run，不调用 ADB。
