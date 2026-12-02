# terminal-bench — 终端帧性能宿主侧闸门

调试专用 `TerminalBenchActivity` 在真机上跑五组固定夹具，把每组的帧统计以 `OE_BENCH {json}` 写入 logcat。本目录是宿主侧闸门：一条命令完成「安装 APK → 跑夹具 → 收结果 → 对比基线 → 退出码」，只用 `adb` 与 Python 标准库。

仓库内的 `baseline.json` 保留 2026-11-17 采集的 `bench-a/35` TextView v1 基线。双渲染器实测基线由后续设备窗采集。GitHub Actions（`.github/workflows/terminal-bench.yml`）运行宿主离线自测和合成回放。

## 1. 边界

- 实机只接受显式指定的 `io.github.nyzeep.orchestella.dev` 或 `io.github.nyzeep.orchestella.qa.<purpose>`，候选 APK 必须可调试。
- 实机读取 `OE_BENCH` / `OE_BENCH_DONE` / `OE_BENCH_ERROR` 三个 tag，用 `runToken` 区分启动。脚本导出当前轮次的基准字段。
- `--json-out` 和 `--out-dir` 使用 Git 仓库外的路径。Studio、Specs、其他 Git 仓库及解析后指向这些位置的别名路径均会拒绝。基线中的设备身份只记录稳定别名。见 `AGENTS.md` 的敏感开发者数据约束与 `tools/accelerator-perf/README.md` §7.1。
- 没有设备也能验收工具本身：`--dry-run` 不碰 adb、不需要 APK。

## 2. 前置条件

| 项 | 要求 |
| --- | --- |
| 宿主 | Windows 或 Linux，Python 3.10+。实机采集还需 `adb` 和 Android SDK Command-Line Tools 的 `apkanalyzer`。可用 `--adb`、`--apkanalyzer` 或 SDK 环境变量指定工具 |
| 构建 | 用 `-Porchestella.buildChannel=dev` 或 `-Porchestella.buildChannel=qa -Porchestella.buildPurpose=w03` 构建 `:app:assembleDebug`。用 `--apk` 指定和 `--package` 对应的候选包 |
| 设备 | 一台已开启 USB 调试（或无线调试）的 Android 设备，`adb devices` 状态为 `device` |
| 屏幕 | 保持常亮、解锁；关闭省电/自动亮度突变；测量期间不要有通知横幅或分屏变化 |
| 环境 | 同一轮 gate 固定刷新率、字体缩放、显示大小；设备温度回到正常档再开跑 |

多台设备同时在线时必须用 `--serial`（或 `$ANDROID_SERIAL`）指定；否则直接报 `NO_DEVICE`。

**运行期间设备上是什么样子**：全屏深色终端 + 顶部一枚 `terminal-bench · <renderer> · <fixture>` 标签，
内容按夹具自走（`flood_*` 是密集文字、`scroll_2000` 是连续滑动）。这是夹具页本身，
不是应用界面也不是故障；每轮结束它会自己退出，前台回到调用前的页面。
把手机拿给不熟悉这套工具的人看之前，请先说明这一点——没有标签的旧版本看起来像应用坏了。

## 3. 命令

一次性跑全部夹具并判定：

```bash
python3 tools/terminal-bench/run.py --package io.github.nyzeep.orchestella.dev --alias bench-a --fixture all
```

实机采集必填 `--alias`，兼容旧参数 `--model`。使用符合 `^[A-Za-z0-9._-]{1,48}$` 的非识别性稳定别名，如 `bench-a`。实机、`--dry-run` 和回放均拒绝 IPv4 字面量，包括带前导零的写法和无线 ADB 序列号中的纯 IPv4 部分。脚本把别名作为 Intent 参数传给 Activity，以结果里的 `alias` 和 `api` 选桶。回放时，每个夹具都必须带有一致的别名和 API。

分夹具跑（排查单个路径时用）：

```bash
python3 tools/terminal-bench/run.py --package io.github.nyzeep.orchestella.dev \
  --alias bench-a --renderer textview --fixture flood_seq
python3 tools/terminal-bench/run.py --package io.github.nyzeep.orchestella.dev \
  --alias bench-a --renderer canvas --fixture grapheme_scroll
```

常用变体：

```bash
# 指定设备 / 通道包名 / APK
python3 tools/terminal-bench/run.py --alias bench-a --serial <serial> --package <applicationId> --apk /tmp/app-debug.apk

# 复用设备上已安装的 APK
python3 tools/terminal-bench/run.py --package io.github.nyzeep.orchestella.dev \
  --alias bench-a --apk /path/to/dev-debug.apk --no-install

# 离线验收：不碰 adb、不需要 APK，只打印计划并校验基线
python3 tools/terminal-bench/run.py --dry-run --fixture all

# 解析一份已保存的 logcat（可与 --dry-run 组合）
python3 tools/terminal-bench/run.py --logcat /tmp/oe-bench.log --dry-run

# 给发布 checklist 留一份结果
python3 tools/terminal-bench/run.py --package io.github.nyzeep.orchestella.dev \
  --alias bench-a --json-out /tmp/terminal-bench-result.json

# 发布闸门：必须在真实设备上跑；基线未抓取时以 BASELINE_PENDING 退出 2（不再 report-only）
python3 tools/terminal-bench/run.py --package io.github.nyzeep.orchestella.qa.w03 \
  --require-baseline --alias device-4k --fixture all

# 离线回放：synthetic 夹具 → synthetic 基线，只验证判定链，不是设备结果
python3 tools/terminal-bench/run.py --dry-run --fixture all \
  --baseline tools/terminal-bench/fixtures/baseline.ci.json \
  --logcat tools/terminal-bench/fixtures/golden.log
```

`--dry-run` 会打印运行计划并校验基线。加 `--logcat` 时解析单轮 brief 日志，再执行基线判定。省略 `--renderer` 时，由 Activity 选择渲染器；无渲染器字段的历史日志按 TextView v1 处理。

`--require-baseline` 供发布检查清单使用：只有 `status: "captured"` 且桶非空的基线才能继续；`pending-device`、空桶、synthetic 回放夹具或实测设备缺桶都会以退出码 2（`BASELINE_PENDING`）失败。不加该 flag 时行为不变，仍是 report-only。

### 3.1 同机 AB/BA 采集与离线回放

```bash
python3 tools/terminal-bench/run.py --package io.github.nyzeep.orchestella.qa.w03 \
  --apk /path/to/candidate.apk --alias device-4k --renderer both --ab-pairs 5 \
  --out-dir ../evidence/w03-06/ab-run1

python3 tools/terminal-bench/run.py --dry-run \
  --replay ../evidence/w03-06/ab-run1/ab-evidence.json
```

`--renderer both` 默认采集两对。奇数对按 TextView → Canvas，偶数对按 Canvas → TextView。所有实机模式先把本地 APK 复制到临时目录，由 `apkanalyzer` 核对该副本的 applicationId 和 `android:debuggable`，随后才选择设备并用 `adb install -r -t` 覆盖安装一次。`--no-install` 同样要提供对应的本地候选 APK。`pm path` 必须返回单个已安装 APK。每轮前后校验其 SHA-256，所有 `OE_BENCH` 和 `OE_BENCH_DONE` 还要报告 Activity 从 `sourceDir` 实际读取的同一 SHA-256。成对模式同时校验设备 API、结果别名和渲染器。

每轮记录开始和结束时的供电来源、电池温度和 Android 热状态。全组要求供电来源和热状态一致，最高和最低电池温度相差不超过 2°C。所有夹具的实测 `refreshHz` 相差不超过 0.5 Hz，每条结果的 `frameBudgetMs` 须与 `1000 / refreshHz` 匹配（容差 0.01 ms）。证据缺失、状态变化或发现多个候选时，退出码为 `2`。

新外部目录内的 `ab-evidence.json` 使用 `terminal-bench-ab-v1`，保存候选摘要、别名与 API、顺序样本的 `before`/`after` 快照、由 `runToken` 绑定的 brief 记录，以及重新计算的 `comparison` 和 `rendererSummaries`。也可用 `--json-out` 指定单个外部文件。导出时按允许的字段重建结果和 DONE，剔除额外负载、其他日志和设备型号。

`--replay` 重新校验证据结构。结果和 DONE 的 `apkSha256` 必须和证据头及前后快照一致。可用 `--ab-pairs`、`--alias`、`--api` 或 `--apk` 核对预期。这是本地记录的一致性检查，信任负责保存证据的一方。`--dry-run --renderer both` 可只预览启动计划。

每个 `AB_COMPARE` 夹具对照值先按一对内的数据计算，再取跨对中位数。P50 改善倍率为 TextView P50 / Canvas P50，P95 降幅为 `(TextView P95 - Canvas P95) / TextView P95` 的百分比，逾期帧降幅为两者的百分点差。连串卡顿分别显示两方每轮最大值的中位数和成对差值的中位数。PSS 差值为 Canvas − TextView（KiB），`pssPairs` 记录双方均有 PSS 的对数。分母为零或双方缺一端 PSS 的对从对应统计中略过。

## 4. 夹具

| id | 内容 | 目的 |
| --- | --- | --- |
| `flood_seq` | 每 16 ms 把 8×1024 字符的顺序文本块直接追加到终端模型 | 持续输出下的帧稳定性；**绕过 PTY**，结果偏乐观 |
| `flood_color` | 同样节奏，但每块带颜色/样式变化 | 属性变化引发的重绘开销 |
| `scroll_2000` | 建立 2000 行内容后连续滑动 20 次 | 滚动、布局复用与缓冲裁剪 |
| `type_100` | 通过真实输入连接提交 100 次 ASCII 字符与 20 次 CJK 组合输入 | 输入法/回显/光标重绘路径 |
| `resize_font` | 字号 10→20sp 往返 5 次（每次改字号都走真实的 `applyTheme` + 重新布局） | 主题应用与 relayout 成本 |

`--fixture all` 依次跑上面五个；缺任何一个都按 harness 失败处理（退出码 2，`BENCH_INCOMPLETE`），因为「全部在阈值内」的前提是五个都跑完。

`--fixture grapheme_scroll` 可单独采集 CJK、ZWJ Emoji 与彩色 SGR 混合滚屏。

注意 `scroll_2000` 的 2000 行受 `TerminalScreenModel` 的 100k 单元格上限约束（`MAX_HISTORY_CELLS`）：屏幕列数越宽，实际能留在回滚区的行越少（42 列约 2000 行，100 列约 1000 行）。结果行的 `historyRows` 是测量结束时的真实回滚行数，用它核对，而不是假定一定是 2000。

## 5. 输出字段

每行结果是一个 JSON 对象，字段如下：

| 字段 | 单位 / 含义 |
| --- | --- |
| `fixture` | 夹具 id |
| `device` | 新版 Activity 中为稳定别名，历史日志可能记录型号 |
| `alias` | `--alias`（或 `--model`）传入的稳定别名 |
| `api` | `Build.VERSION.SDK_INT` |
| `renderer` / `runToken` | 渲染器标签和实机采集的单次启动令牌 |
| `apkSha256` | 带 `runToken` 的 Activity 从当前已安装 APK 读取的 SHA-256，结果和 DONE 均包含 |
| `frames` | 测量窗口内呈现的帧数（不含预热阶段） |
| `janky` | 帧耗时超过 **2×帧预算** 的帧数，用于 v1 阈值 |
| `jankyRatio` / `maxConsecutiveJanky` | 耗时超过 **1×帧预算** 的帧占比（0–1）和最长连续逾期帧数 |
| `p50` / `p95` / `p99` / `max` | `FrameMetrics.TOTAL_DURATION` 分位数与最大值，**毫秒** |
| `fps` | `frames * 1000 / durationMs`，帧/秒；上限受 `refreshHz` 限制 |
| `javaKb` / `nativeKb` | 夹具前后 Java / native 堆的**差值**，KiB，可为负 |
| `pssKb` | 夹具结束时的进程总 PSS，KiB；读不到时为 `null` |
| `cols` / `rows` | 终端网格列数 / 行数 |
| `historyRows` | 测量结束时的回滚行数（受 100k 单元格上限约束；`-1` 表示读取失败） |
| `refreshHz` / `frameBudgetMs` | 实测刷新率，Hz；每帧预算，毫秒 |
| `durationMs` | 测量窗口长度，毫秒 |
| `drawP95` / `layoutP95` | 绘制 / 布局阶段的 p95，毫秒 |
| `dropped` | 平台报告的掉帧计数，仅诊断，不参与阈值 |

## 6. 阈值

阈值存在 `baseline.json` 顶层的 `thresholds` 里，`run.py` 运行时读取；字段缺失时回退到代码里的同名常量：

| 键 | 默认 | 含义 |
| --- | --- | --- |
| `p95MaxRegressionRatio` | `0.15` | 实测 p95 超过基线 p95 的 15% 判回归 |
| `jankyMaxRegressionPoints` | `5.0` | janky 比例比基线高 5 个百分点判回归 |
| `fpsMaxDrop` | `3.0` | 实测 fps 比基线低 3.0 判回归 |

判定只在**基线与实测两边都是数字**时进行；基线缺某个夹具或某个指标时，该夹具只报告、不判失败。阈值改动只改 `baseline.json`，不要改脚本常量。

## 7. 基线文件

`tools/terminal-bench/baseline.json` 的结构：

```json
{
  "schema": "terminal-bench-baseline-v1",
  "status": "pending-device",
  "capturedAt": null,
  "thresholds": {
    "p95MaxRegressionRatio": 0.15,
    "jankyMaxRegressionPoints": 5.0,
    "fpsMaxDrop": 3.0
  },
  "buckets": {}
}
```

抓到一个桶之后长这样（数值仅为结构示例，**不是本仓库的测量结果**）：

```json
"<alias>/<api>": {
  "alias": "<stable alias>",
  "api": 36,
  "capturedAt": "2026-01-01T00:00:00Z",
  "fixtures": {
    "flood_seq": {
      "frames": 0,
      "janky": 0,
      "p50": 0.0,
      "p95": 0.0,
      "p99": 0.0,
      "max": 0.0,
      "fps": 0.0,
      "javaKb": 0,
      "nativeKb": 0
    }
  }
}
```

新版写入 `<别名>/<api>/<renderer>`。历史 `<别名>/<api>` 桶可并存，供旧日志使用，也供尚未建立专属桶的 TextView 使用。Canvas 使用自己的桶。比较时要求别名、API 一致，并核对新版结果与基线所记的刷新率档位。需要分别采集多个档位时，用 `--baseline` 指定各自的文件。

成对捕获时，帧数、v1 卡顿帧数和丢失计数按每个渲染器汇总，其余指标按轮取中位数。每个新版成对夹具同时记录候选 `apkSha256` 和对数 `abPairs`。

### 7.1 离线回放夹具（不是基线）

`fixtures/baseline.ci.json` 与 `fixtures/golden.log` 只服务于 CI 与本地自测：前者 `status: "synthetic"`、`synthetic: true`、桶为 `ci-replay/34`，后者的结果行不带 `device` 字段。它们用来证明判定链既能 PASS 也能 FAIL，**不是任何设备的测量结果**，不得作为发布依据：

- `--require-baseline` 只接受 `status: "captured"` 的基线，synthetic 文件会被 `BASELINE_PENDING` 拒绝；
- `--update-baseline` 指向带 `synthetic: true` 的文件时直接报 `BASELINE_SYNTHETIC_READONLY`，防止把真机数字写进回放夹具。

## 8. 更新基线

```bash
python3 tools/terminal-bench/run.py \
  --update-baseline --alias device-4k --api 35 --renderer both --ab-pairs 5 \
  --package io.github.nyzeep.orchestella.qa.w03 --apk /path/to/candidate.apk
```

- 必须同时给 `--alias`（或 `--model`）和 `--api`，否则退出码 2（`MODEL_REQUIRED` / `API_REQUIRED`）。
- 必须在与 gate 相同的别名、相同的 API、相同的刷新率上抓；换设备就换桶，不要覆盖别的桶。
- 按本次实测夹具合并到对应桶。`both` 在校验全部样本后一次写入两个渲染器桶，保留已有 v1 桶与其他夹具。
- 跑完打印逐指标 diff（旧值 → 新值，p95 额外给百分比），并把顶层 `status` 置为 `captured`、写入 UTC 秒级 `capturedAt`。
- 实测 `api` 与 `--api` 不一致 → `API_MISMATCH` 退出 2；activity 回传的 `alias` 与 `--model` 不一致 → `ALIAS_MISMATCH` 退出 2。两者都是为了禁止把 A 设备的数字写进 B 桶。
- 基线是代码的一部分：`baseline.json` 的改动走正常评审，并在 PR 里贴出 diff 与结果 JSON。

发布基线通过实机采集更新。`--dry-run --update-baseline` 只预览桶键。带别名的历史 v1 日志仍可导入用于本地对照，目标文件须在 Git 仓库之外，写入的桶会标记 `source: "legacy-logcat"` 并由 `--require-baseline` 拒绝。带渲染器的日志、成对回放和合成夹具仅供离线比较。

## 9. 无基线时

默认仍是 report-only。以下情况打印 `NO_BASELINE bucket=<key>` 和本次实测指标，然后退出 0（不判定）：

- 基线里没有对应设备和渲染器的桶；
- 桶存在但 `fixtures` 为空；
- `baseline.json` 仍是 `pending-device` 空桶。

`--require-baseline` 要求每个渲染器的所有预期夹具都有可比较的基线指标。基线状态、桶或夹具覆盖不足时返回 2，stderr 打印 `ERROR=BASELINE_PENDING`。

## 10. 退出码

| 退出码 | 含义 |
| --- | --- |
| `0` | 全部夹具在阈值内；默认模式下无基线/缺夹具只报告（`--require-baseline` 下为 2） |
| `1` | 至少一个夹具判回归（p95、janky 比例或 fps） |
| `2` | 环境或 harness 失败：无 adb、无设备、安装失败、启动失败、超时、`OE_BENCH_ERROR`、基线/参数错误；`--require-baseline` 下基线未捕获或缺桶（`BASELINE_PENDING`）、试图写入 synthetic 夹具（`BASELINE_SYNTHETIC_READONLY`） |

退出码 2 会在 stderr 打印 ASCII 错误代码并说明失败原因。成对校验常见错误有 `APK_MISMATCH`、`AB_ORDER_MISMATCH`、`ALIAS_REQUIRED`、`RENDERER_MISMATCH`、`POWER_MISMATCH`、`THERMAL_MISMATCH` 和 `REFRESH_MISMATCH`。

## 11. 结果贴到哪里

- 发版前在代表设备上用隔离 QA 包、`--require-baseline` 和外部 `--json-out` 路径采集，把证据索引加入 release checklist。
- 本仓库的 `docs/` 目录默认被 `.gitignore` 忽略；本 README 是 terminal-bench 的唯一入口，结果与基线变更都引用这里。
- `--json-out` 与 `--out-dir` 使用仓库外的 artifact 根或临时目录。
- 不要提交完整 logcat、设备序列号、截图或录屏；这些只留在本地或外部 artifact 根。

## 12. 测量陷阱

1. **debug 构建 vs release**：夹具 activity 只在 debug 源集里；debug 包没有 R8 优化、断言更多，绝对数值天然更差。永远不要把 release 包的数字和本基线比。
2. **JIT / 冷启动预热**：脚本或手动跑之前先 `am force-stop <包名>`，activity 在测量窗口前也有预热，但安装后的第一次运行仍会受 dexopt、类加载、着色器初始化影响。gate 前先手动跑一轮，正式结果取预热后的那一轮。
3. **刷新率与 fps 上限**：`fps` 的理论上限是 `refreshHz`；60/90/120 Hz 下同一份代码的 fps 不可比。抓基线和跑 gate 必须同刷新率，并记录 `refreshHz`。
4. **模拟器与真机不可比**：模拟器的 GPU、vsync、调度都与真机不同；基线桶只对同一稳定别名（同一台设备）有效。
5. **flood 夹具偏乐观**：`flood_seq` / `flood_color` 绕过 PTY 直接写屏幕模型，省掉了 guest 输出与传输成本，只应作为渲染路径的下限参考。
6. **真实视图路径**：`type_100` 与 `resize_font` 走真实的输入连接、主题应用与布局路径，更接近用户操作，但仍不等于完整虚拟机负载。
7. **热与后台**：设备发热降频、后台应用、系统更新都会污染结果；每轮开始前静置到正常温度，保持相同后台状态。
8. **字体缩放 / 显示大小**：会改变 `cols`/`rows` 与布局成本；同一桶必须保持同一设置。
9. **日志开销**：采集只过滤三个 tag 并每 2 秒轮询一次，但测量期间不要同时跑全量 `adb logcat` 或其他 adb 大流量操作。
10. **本夹具只测帧**：`type_100`/`resize_font` 输出的是帧分位数，不含「输入到上屏 ≤50ms」「重排 ≤100ms」这类端到端时延；后者需要单独打点，属于后续轮次。别把帧指标当成端到端时延。

## 13. 自测

全部离线，不需要 adb 或设备：

```bash
python3 -m py_compile tools/terminal-bench/run.py

python3 -B -m unittest discover -s tools/terminal-bench -p 'test_*.py'

python3 tools/terminal-bench/run.py --dry-run --fixture all

# 判定链回放：synthetic 基线 + golden 日志必须 PASS
python3 tools/terminal-bench/run.py --dry-run --fixture all \
  --baseline tools/terminal-bench/fixtures/baseline.ci.json \
  --logcat tools/terminal-bench/fixtures/golden.log

# 发布门反向用例：合成基线必须退出 2
python3 tools/terminal-bench/run.py --dry-run --require-baseline \
  --baseline tools/terminal-bench/fixtures/baseline.ci.json
```

测试覆盖：brief 格式解析（含 CRLF）、`OE_BENCH_DONE` 不被当成夹具、p95/janky/fps 三条回归规则、缺桶与缺指标的 report-only 行为、`--update-baseline` 的分桶/保留旧桶/diff、`--dry-run` 无设备退出 0、synthetic 回放 PASS 与 p95 调坏 20% 退出 1、`--require-baseline` 对 pending-device/空桶/缺桶/部分夹具 SKIP/synthetic 的拒绝与对已捕获基线的放行。

成对测试使用合成日志和 fake ADB，覆盖 AB/BA 启动与回放、夹具指标、混候选、缺别名或混身份、混渲染器、供电与热态变化、刷新率冲突，以及新版基线原子写入并保留 v1 桶。

这套测试已接进 GitHub Actions：`.github/workflows/terminal-bench.yml` 会在 push / PR 改到 `tools/terminal-bench/**` 或该 workflow 时自动跑单测、synthetic 回放和 `--require-baseline` 反向用例，并把桶与夹具判定写进 job summary。该 job 不接设备、不装 adb、不需要 secrets，因此只验证 harness 与基线文件；真机夹具与 `--update-baseline` 仍是人工步骤（见 §8）。
