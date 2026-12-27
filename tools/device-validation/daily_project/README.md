# 在 Linux 来宾中验证日常开发项目

将本目录和上一级的 `uml_daily.py` 一起放到独立的可丢弃卷。用普通来宾账号运行。需要 Python 3.10 及以上、venv、SQLite、Git、CMake、Ninja 和 C 编译环境。Debian 13 可预装 `python3-venv git cmake ninja-build gcc libc6-dev`。运行时不下载包，不依赖 pip 或外网。

## 从新项目到重启续用

进入包含 `uml_daily.py` 的目录。示例假设已单独启动 full-smp-arm64 UML，传入 `ncpus=2`，且下列新目录尚不存在。

```sh
python3 -IB uml_daily.py probe
python3 -IB uml_daily.py run "$HOME/daily-2" --expect-vcpus 2 --jobs 2 --rounds 3 --events
```

保存最后一行 JSON 及其中的 `seal` 到副本之外。确认退出成功，正常关闭来宾，从同一实验卷重新启动。用刚才保存的值设置 `SEAL`，执行以下命令。

```sh
python3 -IB uml_daily.py resume "$HOME/daily-2" --expect-vcpus 2 --require-reboot --seal "$SEAL"
```

- `probe` 只读取实际发行版、UID、EUID、PID 1、架构、页大小、内存和 CPU 信息。可将脚本单独交给其他来宾探针使用。
- `run` 只创建新目录。固定作者与时间，在隔离的 Git 仓中提交本目录的源码。创建 venv，在随机回环端口启动 SQLite 服务。每轮先清除构建输出，编译四个 C 文件，输入三笔订单，核对 6 件、1375 分和折后 1306 分。只把 `price.c` 的折扣从 5% 改到 10%，确认 Ninja 只重编该对象并重新链接，核对折后 1238 分、对象与可执行文件摘要变化，再经 Git 签出恢复原文件。
- 开始计时前先发一笔跳号写入，要求 HTTP 409，事务计数器和明细一起回滚。每轮通过 HTTP 提交一条结果，计数器与明细在同一事务中更新。服务在线时用 SQLite 备份接口生成独立快照，停服后从快照新建恢复库。原库、快照、恢复库必须是三个独立文件。逐库执行完整性检查，逐行比对运行标记、计数、序号与完整结果。再分别启动只读服务，读回原库和恢复库，逐次确认端口关闭。
- `resume` 先核对外部保存的回执摘要、来宾身份、请求与实际 CPU 配置。它只读检查 Git 仓、项目文件、venv、最终二进制、四个编译对象和三份库，再经可信脚本和系统 Python 读回 API 结果。不会执行旧卷上的程序。默认可同一次开机复查。加 `--require-reboot` 后，Linux 启动标识必须改变。单独的进程重启不满足这项条件。
- 失败返回非零，保留现场。若编译完成后在写入前收到停止标记或发现观察异常，`uncommittedBuild` 保存该轮摘要，不计入成功轮。中断、提前停止或没有完成回执的目录不能继续计分。不要把其他运行的快照填进去。下一次实验使用新的副本和目录。

## 配对和持续运行

4 核组请用同一冷源的另一份副本，启动参数和上述命令都改为 4。宿主记录实际传入的 `ncpus`，将其作为 `--expect-vcpus` 的值。来宾核对在线 CPU、sysconf 和亲和性。完整 UML 可能在处理参数时移除 `ncpus`，此时来宾该字段保留 null，仅在可见 `um.standalone=1` 时接受缺项。若可见则必须相符。宿主和来宾页大小各自采样。

普通 Linux 或 QEMU 可省略该选项做离线验证。`--jobs` 只指定 Ninja 并发度。独立记录应用提交和模式、内核、stub、冷源摘要、来宾内存配置及电源状态。比较前先确认 `sourceCommit`（样例项目）、工具版本和输入一致。

- `--seconds 120` 指定连续构建的最短时长，`--rounds` 同时给出最少轮数。首次配置与获取依赖不计入编译时间。`timings` 各行依次为全量、单文件增量的毫秒数，包含链接。持续阶段不自动调整线程数。
- `health` 是并行观察的来宾回环请求，`writes` 是每轮构建后的 API 提交。v2 回执中的 `requests` 每行依次记录完成时刻相对窗口起点的毫秒数、请求耗时毫秒数和成功标志。请求计时从发起到响应读完并校验，包含回环建连。采集内存、等待下一次心跳和编译的耗时不计入请求延迟。汇总从逐次耗时求 P50、P95 和最大值。另算 `maxGapMs`，即窗口起点、各次成功完成与窗口终点之间的最大间隔。这是观测空隙，无法精确推断中断时长。
- `--events` 逐次向标准错误发送 `health` 和 `round` 两类 JSON，分别记录心跳和成功写入后的构建摘要。主回执写到标准输出。若两路输出合并，按完整 JSON 行解析，缺行、截断、穿插内核消息都应保留原件并拒绝计分。`failedHealth` 和 `failedWrite` 保存首错请求时刻、耗时、错误类型、内存、FD 数及端口状态。
- 已获设备窗口的宿主执行器可调用同级 `uml_daily_host.android_sample(shell)`，传入已锁定目标且失败抛错的 shell 函数。对单次连续窗口调用 `host_summary(samples)`。宿主使用 Android uptime，来宾使用单调时钟，两者分别计算间隔。热状态、电池温度（十分之一摄氏度）与可用内存分开记录。观察到异常时，可让来宾管理员创建 `--stop-file` 指定的来宾内标记，在构建边界终止测试。不要映射用户目录。
- 核数对比可采用 `2→4→4→2` 或反向顺序。各三组时可用 `2→4→4→2→2→4`，槽位序号从零开始，总和 15，最小位置和偏差为 1。汇总在 `positionSum4Minus2` 保留带方向的差值。分组比较前核对供电、冷源、内核、试验时长和实际传入的核数。单机小项目结果不足以调整全局默认核数。
- 增量构建首错会通过 `failedBuild.diagnostic` 保存修改前后源码与目标 `.o` 的 SHA-256 及 `st_mtime_ns`、`ninja -d explain`、构建日志、`.ninja_log`/`.ninja_deps` 快照、时钟偏移（含 `wallBackwardDetected`）、`minPositiveMtimeDiffNs`（纳入源码与构建产物）、`meminfo`、FD 数和端口监听状态；正常路径及 `full→edit` 等待循环内也会实时检测壁钟回退与偏移并即时报 `clock_skew`（避免空转 3 秒误报 `source_timestamp_stalled`），若增量期间 `.ninja_log` 被替换 inode，直接报 `ninja_log_replaced`。每轮成功摘要 `roundSummaries` 同步记录 `wallMinusMonoDriftMs`、`tickWaitLoops`、`editDeltaNs`、`minPositiveMtimeDiffNs` 与 `portStatus`。宿主采样推荐经 `uml_daily_host.poll_host_samples` 按 `<= 1.0 s`（默认 `0.5 s`）高频节拍采集以匹配约 `1.6 s` 四核全编译粒度。
- 每个健康轮次也保留四个对象在增量前后的 SHA-256、两次可执行文件摘要、Ninja 实际构建条目和解释。应仅有 `price.c.o` 变化，且重新链接了 `orders`。诊断可能包含本机路径，所有原始证据留在仓外。
- 本项目只测来宾回环。Android 端口转发、前台保活、熄屏与局域网需另行验证。既有 W04 受管服务回归使用独立的 `run_w04_server.py`。禁止在既有长测卷上进行本实验。

## 宿主汇总

在仓外证据目录运行 `python3 -B "$TOOLS/uml_daily_host.py" summarize --input manifest.json --output result.json`，其中 `TOOLS` 指向仓库内的 `tools/device-validation`。输出必须是仓外新文件。输入为带 `slots` 数组的 JSON 对象。各槽按真实执行顺序排列，宿主时间窗不得重叠。Python 的 `summarize_interleaved(slots)` 接受同一数组。

| 字段 | 证据 |
| --- | --- |
| `label`, `jobs`, `hostNcpusArg` | 唯一名称、Ninja 并发数、宿主实际传给 UML 的核数 |
| `measured`, `resumed` | 原始 v2 运行与同盘重启回执，运行 ID 不可跨槽复用 |
| `hostSamples` | 按到达顺序记录的连续宿主样本，覆盖运行窗口 |
| `resumeSamples` | 另一次启动的宿主样本，提供时单独校验，不跨关机窗口求间隔 |

宿主采样默认 0.5 秒。相邻 Android uptime 必须严格递增且相差不超过 1000 毫秒。实时采集先把异常样本交给 `on_sample`，再抛错。调用者应当逐样本落盘并通知来宾停止。汇总只能收紧上限，不能排序、补采或去重后再送检。输入 `summary`、放宽亲和性或跳过重启均会拒绝。仅离线调试时可直接调用 `summarize_run(..., require_reboot=False)`，不能把它作为交错组槽位。

## 隔离编辑器

另备仅启用回环接口的可丢弃 Linux 环境。使用无特权账号、空的私有临时目录、已核验的 code-server 4.141.0、Node.js、playwright-core 和带沙箱的 Chromium。在能解析 playwright-core 的环境中运行以下命令。脚本不安装依赖，也不操作 Android。

```sh
node uml_daily_editor.cjs "$CODE_SERVER_BIN" "$CHROMIUM_BIN"
```

脚本拒绝已存在的 TCP 监听或非回环网络。服务使用独立 HOME、随机密码和 Cookie 后缀，仅监听 127.0.0.1 的 8080 端口。测试匿名拒绝、登录、编辑保存、关闭页面并离线访问、同一上下文重连重读、再次保存和注销。两次保存均从磁盘读回。

- `browserLogout` 在服务仍监听时验证当前上下文的 Cookie 已清除、新页需要登录。未验证其他客户端的既有会话是否失效。
- `isolationCleanup` 单独记录服务进程组退出、监听消失和测试脚本主动执行 `chmod 000` 后项目不可读。文件权限由测试脚本回收。正常停服超时会强制清退本次专属进程组并将测试判为失败。在 Linux 用 `node --test test_uml_daily_editor.cjs` 验证正常退出和忽略停止请求的负例。

结束时销毁独立临时环境，保留无凭据的 JSON 结果。不要使用用户项目或浏览器配置。

仓库根目录可执行以下无设备回归。Linux 下安装上述工具即可实跑项目。

```sh
python3 -B -m unittest discover -s tools/device-validation -p 'test_run_uml_daily.py'
```
