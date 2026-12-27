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
- 每轮通过 HTTP 写一条结果。服务在线时用 SQLite 备份接口生成独立快照。每份数据库都要通过完整性检查，运行标记、序号和全部结果逐项相同。随后关闭端口，以独立只读进程重开原库并再次确认监听关闭。
- `resume` 先核对外部保存的回执摘要、来宾身份、请求与实际 CPU 配置。它只读检查 Git 仓、项目文件、venv、二进制、独立的原库和快照，再经可信脚本和系统 Python 读回 API 结果。不会执行旧卷上的程序。默认可同一次开机复查。加 `--require-reboot` 后，Linux 启动标识必须改变。单独的进程重启不满足这项条件。
- 失败返回非零，保留现场。中断、提前停止或没有完成回执的目录不能继续计分。不要把其他运行的快照填进去。下一次实验使用新的副本和目录。

## 配对和持续运行

4 核组请用同一冷源的另一份副本，启动参数和上述命令都改为 4。宿主记录实际传入的 `ncpus`，将其作为 `--expect-vcpus` 的值。来宾核对在线 CPU、sysconf 和亲和性。完整 UML 可能在处理参数时移除 `ncpus`，此时来宾该字段保留 null，仅在可见 `um.standalone=1` 时接受缺项。若可见则必须相符。宿主和来宾页大小各自采样。

普通 Linux 或 QEMU 可省略该选项做离线验证。`--jobs` 只指定 Ninja 并发度。独立记录应用提交和模式、内核、stub、冷源摘要、来宾内存配置及电源状态。比较前先确认 `sourceCommit`（样例项目）、工具版本和输入一致。

- `--seconds 120` 指定连续构建的最短时长，`--rounds` 同时给出最少轮数。首次配置与获取依赖不计入编译时间。`timings` 各行依次为全量、单文件增量的毫秒数，包含链接。持续阶段不自动调整线程数。
- `health` 是并行观察的来宾回环请求，`writes` 是每轮构建后的 API 提交。各自报告尝试、成功、错误率和最大成功间隔，包含其观测窗口边界。采样间隔无法排除两点间的短暂异常。`--events` 把心跳 JSON 发送到标准错误，供外部独立记录。主回执写到标准输出。
- 已获设备窗口的宿主执行器可调用同级 `uml_daily_host.android_sample(shell)`，传入已锁定目标且失败抛错的 shell 函数。对单次连续窗口调用 `host_summary(samples)`。宿主使用 Android uptime，来宾使用单调时钟，两者分别计算间隔。热状态、电池温度（十分之一摄氏度）与可用内存分开记录。观察到异常时，可让来宾管理员创建 `--stop-file` 指定的来宾内标记，在构建边界终止测试。不要映射用户目录。
- 核数对比建议采用无线性温升偏置的交错顺序（如 `2→4→4→2` 或 `4→2→2→4`），并用 `python3 -B uml_daily_host.py summarize --input <manifest.json>` 汇总各组全量/增量 P50 与 P95、心跳最大间隔、最小可用内存、温控曲线及槽位漂移。单机短时基准默认不建议修改全局默认核数。
- 增量构建首错会通过 `failedBuild.diagnostic` 保存修改前后源码与目标 `.o` 的 SHA-256 及 `st_mtime_ns`、`ninja -d explain`、构建日志、`.ninja_log`/`.ninja_deps` 快照、时钟偏移（含 `wallBackwardDetected`）、`minPositiveMtimeDiffNs`（纳入源码与构建产物）、`meminfo`、FD 数和端口监听状态；正常路径及 `full→edit` 等待循环内也会实时检测壁钟回退与偏移并即时报 `clock_skew`（避免空转 3 秒误报 `source_timestamp_stalled`），若增量期间 `.ninja_log` 被替换 inode，直接报 `ninja_log_replaced`。每轮成功摘要 `roundSummaries` 同步记录 `wallMinusMonoDriftMs`、`tickWaitLoops`、`editDeltaNs`、`minPositiveMtimeDiffNs` 与 `portStatus`。宿主采样推荐经 `uml_daily_host.poll_host_samples` 按 `<= 1.0 s`（默认 `0.5 s`）高频节拍采集以匹配约 `1.6 s` 四核全编译粒度。
- 本项目只测来宾回环，不覆盖 Android 端口转发、前台保活、熄屏、局域网或登录。既有 W04 受管服务回归使用独立的 `run_w04_server.py`。禁止在既有长测卷上进行本实验。

仓库根目录可执行以下无设备回归。Linux 下安装上述工具即可实跑项目。

```sh
python3 -B -m unittest discover -s tools/device-validation -p 'test_run_uml_daily.py'
```
