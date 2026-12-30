# 隔离 QA · 单应用 Wayland 笔记

该工具独立于应用构建。Android 包名以 `qa.s2r04window` 结尾，目标 SDK 36，独立一次性 QA 签名。只在新建的私有实验副本中操作合成笔记。禁止将调试包、实验盘、密钥、个人路径和真机原件入库或分发。W04、公开桌面、硬件门槛、GL 版本判断均保持原状。

## 两条路径

普通用户下的 Cairo 客户端向私有 wlroots 合成器提交一个 xdg_toplevel。输出固定 1280×720，中央编辑区 800×448，以 1:1 显示。每次最多一个未确认请求。空闲时不抓屏、不轮询帧。

- 默认**审计**。等待 frame 回调，再用独立 grim 读取合成器的编辑区，与应用 RGB 逐点比较。只有首次映射可在记录旧背景后有限重读。发送变化扫描行的 zlib 数据和全图 SHA-256。接收端独立重组验证，Android 在交换链提交回调之后写入 `frame-N.z`。
- 按 F7 切到**低开销**。沿用同一文档、渲染、SHM 和回调链路，从用于本次提交的应用画布取色。发送变动的 80×32 RGB 图块。每块以一个 0–139 的编号开头，共 7681 字节，编号严格递增。首帧须有全部 140 块。无每帧外部进程、合成器抓图、压缩、全图摘要或图像文件。应用源无法反映遮挡、指针和合成器附加效果。未做跨内核零复制或硬件纹理导入。
- 两个 SHM 槽各自累计尚未复制的变化块，收到对应 [wl_buffer.release](https://wayland.freedesktop.org/docs/html/apa.html#protocol-spec-wl_buffer) 才可复用。回调和归还分别记账。Android 低开销模式只转换并上传变动块，逐块使用双缓冲。View 重绘仍绘制完整图块集合。每条连接只保留当前模式的位图池，低开销接收区按满帧分配一次，图块认证、校验和显示只消费实际长度。转换区按一块分配。每帧采样 FD 和 PSS，另在单帧或连帧末记录 Java 堆、原生堆、上传区字节数和位图槽数。时序回执缓存到退出时批量写出，崩溃或缺少退出记录判不完整。
- F7 或 F4 在已接收操作之后重连。失焦与连接中断立即停止输入，废止旧队列和组合文本。存在未确认操作时提示核对。重新握手后先拉全帧，不补发原编辑或保存命令。每连接请求从 1 起，同一连接内代次连续，重连首代必须大于已接收代次。最多 1024 代。
- IPv4 回环临时端口与 32 字节随机密钥经私有 `endpoint` 交接。双方各提供随机数，以不同角色做 HMAC-SHA256 双向认证。会话消息密钥绑定两个随机数，请求与响应使用不同前缀认证头和载荷，包括模式选择和退出。仅限受控本机测试，未提供网络加密。认证失败、长度异常、损坏、重复或越界图块、缺基准等均不得发布为有效画面。

## 窗口生命周期

单个窗口只管理私有连接和输入。进程启动、窗口可显示、来宾握手、首帧提交和编辑区可输入是分开的事件。记录 `lifecycle`、`epoch` 和相对 [Android 进程启动](https://developer.android.com/reference/android/os/Process#getStartElapsedRealtime()) 的 `process_ms`，用同一端的 elapsedRealtime。重开或重连时按代次分别计时。同一进程重开不能计作冷启动。

1. `created` 表示 Activity 已创建。前台、有焦点、硬件画布且能容纳固定分辨率时进入 `CONNECTING`。失焦、空间不足或画布无法观测提交时分别暂停，保留明确提示。同一条件下反复布局不会重复发起连接。
2. `connected` 表示本次握手完成。`first_submit` 表示首个完整帧已收到 Android 提交回调。`input_ready` 表示同代指令队列已开放且编辑区获得焦点。仅按钮可操作时为 `commands_only`。自动化需等对应代次的就绪事件再发按键。`ime_connection` 单列系统请求的输入连接，F8 仅记 `synthetic_connection`，均不能证明候选选择或物理输入生效。首次实际编辑仍须按提交与文档回执核对。
3. 空闲时用选择器同时等待输入和断链，无心跳帧。旧连接不能发布下一代画面或删除新窗口的端点。暂停、重连、新建或关闭输入连接都令先前的预编辑所有权失效。F6 仅结束本次合成笔记会话。实验来宾收尾由独立监督器负责，窗口没有停用其他应用或用户服务的接口。

## 使用与输入

| 操作 | 按键或事件 | 边界 |
|---|---|---|
| 编辑 | 字符、回车、退格、Delete、方向键、Home、End | 来宾编辑固定 UTF-8 文件，最多 2048 码点 |
| 定位和滚动 | 点按或鼠标主键点击、竖向滚轮 | 仅限编辑区，尺寸改变时取消悬挂的点按。累计滚轮小数步，每格三行，单事件最多八格 |
| 保存、重开 | Ctrl+S / F1、Ctrl+O / F2 | 重开会舍弃未保存修改 |
| 组合输入 | Android InputConnection | 本地显示预编辑串，提交后才向来宾发文本。只接受光标在末尾的常见替换，未实现任意选区或完整字形布局 |
| 私有复制粘贴 | Ctrl+C、Ctrl+V | 仅在光标前是固定合成词“中文”时可复制它，失焦重连清空。没有系统剪贴板读写 |
| 缩放、重连、连帧 | F3、F4、F5 | 100% / 150%，48 次逐次确认的按键 |
| 退出、切换 | F6、F7 | 退出需签名回执并等来宾清退。切换在新连接选模式 |
| 合成自检 | F8、F9 | 经 View 的输入连接、按键和指针回调模拟组合更新与提交、保存、样例复制粘贴、定位和滚动，不代表物理外设或系统输入法候选 |
| 宿主能力 | F10 | 手动运行普通应用权限的独立探针，结果仅写本地 QA 日志，不切换显示后端 |

这里的 Android 输入使用受限应用命令。通用 wl_seat 转发、外接屏、长时浸泡以及系统输入法的联想和选区恢复仍需另验。字号、旋转与配置变化不会改变源分辨率，空间不足时拒绝提交。

## 离线复验

Linux 普通用户，Sway、grim、Cairo、DejaVu Sans Mono、Python 3、JDK 17。从本目录运行，OUT 指向仓外新目录的父目录，临时目录放在 Linux 文件系统。脚本为每一次运行创建独立 HOME、XDG_RUNTIME_DIR 和禁用 Xwayland 的无头 Sway，回收两个子进程。Windows 可单独跑 Python/Java 协议测试。

```sh
python3 -B offline.py "$OUT/audit"
python3 -B offline.py "$OUT/direct" --mode direct
python3 -B offline.py "$OUT/check" --mode check
python3 -B compare.py --desktop "$OUT/audit" "$OUT/direct" "$OUT/check"
python3 -B -m unittest discover -s .. -p 'test_gfx_wayland_*.py'
```

桌面三组都运行相同的 66 帧命令、三次连接和保存重开。仅第三组在 JVM 另做完整图像重组，与第一组的逐代审计摘要相对照，不将第三组计入性能。无 Android 呈现结论。Java 接收端使用与 APK 相同的协议实现。测试在本机回环上注入逐帧错误，验证拒绝损坏、残缺首帧、重复、截断、越界、请求号错误和跳代。

## 独立 Android 测量

编译本目录不带 Test 后缀的 Java 类和清单。使用核验过的完整 UML 内核、stub、无入站监督器和 passt，确认 TCP、UDP 均无入站。准备全新 Debian 13 ARM64 实验盘。私有 hostfs 目录仅提供本次 endpoint、guest.sh、editor.py、surface.py 及可选的已固定摘要 Droid Sans Fallback 字体。挂载 proc、sysfs、运行目录、共享内存、devpts 和私有交接目录。由 guest.sh 核对系统和用户、清除已转交的端点，再以普通用户运行 labwc 和笔记。保持控制台输入打开，持续读输出，直到确认窗口消失、编辑器和子进程退出、来宾同步及关机。

### 可选宿主探针

用 NDK 的 `aarch64-linux-android30-clang -std=c11 -O2 -fPIE -pie -Wall -Wextra -Werror -Wl,-z,max-page-size=16384 window_probe.c -o liboe_window_probe.so -lvulkan -landroid -lEGL -lGLESv2` 构建，随隔离包放到 `lib/arm64-v8a`。F10 逐项运行，每项最多等五秒。只允许从安装目录启动该文件。缺包、被拒、无回执、超时或进程崩溃均保留原图块路径。

- `kgsl` 仅以只读、无符号链接方式打开字符节点后关闭，不发 ioctl，不改系统策略。可读不能推导可提交命令。
- `vk` 仅查询系统加载器的唯一物理设备、驱动 ID、裁剪扩展和特性、深度钳制、几何与点大小。驱动 ID 为零表示未识别。没有随包提供第三方驱动。按 [Zink 要求](https://docs.mesa3d.org/drivers/zink.html#opengl-3-2) 还需独立验证实际转发、GL 核心上下文与整帧，枚举不能放行。
- `ahb` 用 [NDK 公共接口](https://developer.android.com/ndk/reference/group/a-hardware-buffer) 分配宿主 800×448 RGBA8，按实际行距写入含变化透明度的图案，同步解锁，经 Unix 套接字传递完整句柄，导入 EGLImage 后在 GLES 帧缓冲逐点回读。只有全部 358400 点一致才缓存，系统指纹、安装更新时间或 Vulkan 结果变化即重测。缓存命中标明 cached。该结果只覆盖宿主同进程传柄。当前来宾经 TCP 发送字节，没有可导入的 DMA-BUF 文件描述符，始终回退到原 SHM 传输。没有仿造厂商句柄或修改驱动。

实验顺序为初始空文档、n、保存、b、重开、放大、两组 F5，每次后接 F2。按 F7 切换，同样两组 F5 和 F2。按 F8、b、F2、F9、F2，切后台再唤回，F4，两个横屏方向分别按 F3，回竖屏按 F2，最后 F6。退出时笔记须为 `n中文`。每张截图前后核对焦点、旋转和同一条提交。按需在实验包启动前放入由 `p3_table.py` 根据本显示器 ICC 生成并核对摘要的 48 MiB 映射表。只改变显示副本。截图以各自 ICC 从原始 sRGB 单向转换，逐点零容差。

```sh
python3 -B compare.py --android "$OUT/device-run"
python3 -B compare.py --android "$OUT/device-run" --replay "$OUT/offline-cairo"
```

需要 guest.jsonl、submitted.txt、timings.txt、审计帧文件、笔记、前后台回执、组合输入当时日志、退出日志、关机输出和 screens.json 对应的 16 张原始 PNG。可选 replay 目录来自独立环境用相同绘制库按合成输入重新渲染的结果。`cairo.json` 的 frames 逐项绑定 gen、doc、cursor、first、rgb，每张 `<label>.rgbz` 为压缩完整 RGB。先要求所有审计帧与重画一致，再核对抽样实屏。缺少 replay 时仅检查低开销截图的来源、格式、方向、ICC、透明度和重复，采样像素判定留空。返回 0 表示所选检查通过，1 表示像素差异，2 表示输入或证据缺失、不一致。`verify.py` 保留上一版审计记录的复核入口。

## 读数

按每组 48 次真实文档改变报告中位数、最近秩 P95 与最大值，单位为毫秒。来宾时间为 monotonic_ns，接收端为 System.nanoTime。每端仅相减本端时间戳。

| 阶段 | 起点与终点 |
|---|---|
| 来宾渲染 | 完整命令验签后至画布渲染及图块比较结束，含文档处理 |
| SHM 提交 | 渲染结束至发出 wl_surface.commit，含等待空槽和复制 |
| 传输相关等待 | 提交至来宾报文就绪另列回调、审计抓图。exchangeResidual 取接收端发请求至收齐的间隔扣除来宾验完请求至报文就绪的耗时，含双向传输、调度、协议和时钟速率误差，不能推为单向网络延迟 |
| 接收解码 | 收齐含认证码的报文至完成验签、解码或图块验证 |
| Android 提交 | 解码结束至 [交换链提交回调](https://developer.android.com/reference/android/view/ViewTreeObserver#registerFrameCommitCallback(java.lang.Runnable))，另列显示转换上传和等待 UI 提交 |

完整软件时延直接取 Android 发起请求至交换链回调。文件写入耗时在回调之后，影响下一帧间隔。末帧归还可能要等下一次更新或卸载。未测用户触摸到发光，不能由此推导游戏帧率。
