# 隔离 QA · 从 Android 打开一个 Linux 笔记窗口

该目录独立于应用构建。包名以 `qa.s2r03window` 结尾，目标 SDK 36。只在自有测试根中运行，禁止安装到用户实例、复用用户主目录或分发带调试权限的包。公开桌面、硬件准入、GL 版本判断均保持原状。

## 运行方式

Linux 端是独立的 Python 3 Wayland 客户端，用 Cairo 绘制一个可编辑的 UTF-8 文档，向私有 wlroots 合成器提交 xdg_toplevel。输出固定为 1280×720，传送中间 800×448 的编辑区。Android 只发送操作和已提交文本。文字插入、退格、左右移动、缩放、保存和重开均在 Linux 进程执行。输入走私有应用协议，未实现通用 wl_seat、候选词预编辑、系统剪贴板或任意程序转发。中文字符显示取决于来宾字体。缩放改变来宾字号，实屏像素仍按 1:1 提交。横屏前收起软键盘，显示区域不足时拒绝提交。

**普通用户离线复验**需要 Sway、grim、Python 3、Cairo、DejaVu Sans Mono、JDK 17。将私有临时目录放在原生 Linux 文件系统，使用新的仓外输出目录。脚本会创建临时 HOME 和 XDG_RUNTIME_DIR，在其中禁用 Xwayland、启动无头 Sway 和 Java 接收端。退出关闭进程并释放临时目录。

```sh
python3 -B offline.py "$OUT"
python3 -B verify.py "$OUT"
python3 -B -m unittest discover -s .. -p test_gfx_wayland_notes.py
```

`WindowLinkTest` 使用与 APK 完全相同的解码器，检查完整帧、增量前置帧、边界、摘要、压缩包长度和尾部垃圾。实际编写后重开，连续追加 48 个字符，两次主动重建连接，最终读回 `Linux notes`。接收端就绪等待上限 10 秒，半行回执也不能无限等候。逐进程尝试正常退出，超时强制结束并继续回收另一进程，仍未回收则报错。Linux 模式没有 Android 提交时间和截图，不推断屏幕通过。

**Android 独立夹具**使用自有临时 QA 签名、私有空目录及 Debian 13 ARM64 测试根的独立副本。仅编译 `WindowActivity.java` 和 `WindowLink.java`。实验包另需固定的完整 UML 内核、stub、无入站规则的网络监督器和 passt。确认 TCP、UDP 入站均为 none。禁止绑定全接口。Android 生命周期由用户启动的界面拥有。启动后接收端只监听 IPv4 回环临时端口。端口和 32 字节临时凭据以私有文件发布，仅复制到该次实验的私有 hostfs 交接目录。双方各提供随机数，以不同角色做 HMAC-SHA256 双向认证。连接只用于隔离的本机测试，不对外提供加密网络服务。不要将 endpoint、设备信息、真实截图或实验盘入库。

在测试根挂载 proc、sysfs、运行目录、共享内存和 devpts。将本次独占的交接目录挂载到来宾 `/run/oeqa`，其中仅放 `endpoint`、`guest.sh`、`editor.py` 和 `surface.py`。运行 `sh /run/oeqa/guest.sh`，它检查账户和系统，删除已转交的临时凭据，用非特权账号启动单应用与 labwc。正常退出后收取回执，停止来宾并核验关机。实验包和实验目录由当前设备持有者清退。强停界面不证明来宾已关闭。

| 操作 | 键盘 | 核验 |
|---|---|---|
| 输入 | 字符、回车、左右、退格 | 屏幕内容由来宾绘制 |
| 保存、重开 | F1、F2 | 编辑后保存，再打入其他内容，重开恢复已保存字节 |
| 缩放、重连 | F3、F4 | 字号 100% / 150%，重连首帧必须为全帧 |
| 连帧 | F5 | 自动键入 48 次，每次只有一条未确认请求 |
| 退出 | F6 | 等回执、实际释放、卸载窗口和来宾退出 |

## 判据与局限

复算使用两组固定 Android 脚本。第一组从空文档输入 n、保存、追加 b、重开、缩放和一次 F5。第二组从已保存的 n 续写 otes、保存、追加 b、重开、缩放和两次 F5。每次 F5 从 a 开始循环键入 48 个字母。之后依次重开、回前台、重连、两个方向的缩放、恢复竖屏和重开。按已知输入逐代重建文本、校验字符数、UTF-8 摘要和字号，允许旋转期间额外的配置刷新。桌面脚本单独重建。退出阶段按顺序精确匹配各条成功记录，重复和冲突均拒绝。此判据限这些实验序列。

- 每次编辑先形成 Cairo 基准，再向共享内存写入并提交。只在收到对应的 [wl_buffer.release](https://wayland.freedesktop.org/docs/html/apa.html#protocol-spec-wl_buffer) 后复用该缓冲。frame 回调与 release 独立，可以先收到 release。初次映射的回调可能早于有效画面，记录旧背景，有限次重读。其余任意像素差异直接失败。每帧由独立 grim 读回，无编辑请求时不持续抓屏。
- 重连后清空解码基准并要求全帧。其余帧将变化的扫描行合并为覆盖首尾的一条矩形，zlib 压缩，逐帧复核收发字节和完整图像 SHA-256。只允许固定尺寸、单文档、限定操作、最多 1024 帧。两块共享内存与 Android 双缓冲分别管理。连接失效会丢弃未确认的输入，重新认证后同步来宾实际状态。失败时不补发旧编辑命令。
- Android 记录发出请求、收齐字节和 [registerFrameCommitCallback](https://developer.android.com/reference/android/view/ViewTreeObserver#registerFrameCommitCallback(java.lang.Runnable))。最后一项仅表示提交至交换链。单独记录聚焦状态、实测旋转、屏幕位置、同一提交前后不变的回执及截图。设备与来宾分别使用各自单调时钟，不能直接相减。包含抓图、压缩、核验和写证据开销，不测物理触控、发光或游戏 FPS。
- 默认 sRGB。可用 `python3 -B p3_table.py sample.png display-p3.rgb` 从同一台显示器当前配置的 Display P3 ICC 生成整色域查找表，仅在独立实验包启动前放入其私有文件目录。只读 ICC，枚举全部 16777216 色。由执行方核对表的 SHA-256 和目标屏幕配置，不可跨配置复用。仅支持宽色域且存在正确长度的表时才启用 P3 位图。48 MiB 文件按需映射，和常驻内存分开计算。接收原始帧始终保留 sRGB，校准只改显示副本。截图按其真实 ICC 做独立单向转换，全像素零容差。
- `python3 -B verify.py "$OUT" --android` 校验 `guest.jsonl`、`submitted.txt`、每代 `frame-N.z`、保存的笔记、`background.json`、`screens.json` 绑定的原始 PNG、退出回执和关机日志。按回执的会话标识、序号和全局代次逐条匹配，首帧、回前台、手动重连、两个横屏、保存重开和连续输入均必需。返回 0 表示本模式全部匹配，1 表示实屏像素差异，2 表示证据不完整或不一致。日志只能证明本地记录自洽，无法代替独立的设备起止清点。
