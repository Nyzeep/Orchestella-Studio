# AGENTS.md

Orchestella Studio（曾用工作名 DroidLayer）：无需 Root 的 Android 原生双引擎 Linux 运行环境与移动工作站 —— 在不要求 Root 的前提下，在 Android 手机上运行完整 ARM64 Linux 虚拟机（AVF 硬件虚拟化 + QEMU 软件虚拟化全透明降级、Mesa VirGL 3D 加速、Wayland 桌面、每实例随机凭据与持久后台保活）。

**当前源码状态（截至 2026-12-27，对应 v0.7.1 基线 2026-12-18）**：0.7.1 / code701（`app/build.gradle.kts` 与 `accel-extension/build.gradle.kts` 同步为 `versionCode 701` / `versionName "0.7.1"`；v0.7.0 已于 2026-12-16、v0.7.1 已于 2026-12-18 发布，tag `v0.6.0`/`v0.6.1`/`v0.6.2`/`v0.6.3`/`v0.7.0`/`v0.7.1` 均存在，`CHANGELOG.md` 已记到 0.7.1）。Wave 1–4 四轮优化工单已全部收口完成，总验收报告见 [Wave 4 与四轮打磨收口验收报告](docs/reports/wave-4-acceptance-20261126.zh-CN.md)；公开桌面入口 `DesktopEntryPolicy.supportsDesktop()` 按实证门槛维持 `false`（`DesktopPresentationGate` 零改动），W4-05 显示原型已归档至只读标签 `archive/prototype-wave4-display-spike`。发布工程、双包形态与四车道口径见 [README.md](README.md)（中文，默认）；原 `docs/README.md` 已于 2026-11-14（`104e2e75`）移出公开仓树。开头产品描述是目标，不代表 AVF、GPU、桌面或所有设备均已验收；截至 2026-11-04，真实 AVF Guest 成功样本为 0。不要跳过决策直接写代码。

**当前主线（截至 2026-12-27）**：四轮优化（Wave 1–4）收口基线已于 2026-11-26 冻结并演进至 `v0.7.1`（2026-12-18，当前 `main` 位于 `4d657a68`；QEMU 全设备可靠可用优先，桌面显示收敛于受控 RFB Raw/ZRLE 通道；UML 公开准出 3 项外部阻塞与 Wave 1–4 后续架构深化清单见 Wave 4 总验收报告第八节）；AVF protected 保留为时间盒研究线，不阻塞发布。设备窗后续跟进：Wave 1–2 成对设备基准、高负载 `resize` 超时收敛与物理 16 KB 设备矩阵补齐。

**文档跟踪**：`/docs/` 仍默认被 `.gitignore` 忽略；经审查的文档必须显式 `git add -f`，不要整体强制添加，且 `git add -f` 前必须先过敏感开发者数据检查门。2026-10-18 优化方案与两份 2026-10-15 支撑研究已显式纳入版本控制；历史阶段报告已移入 `docs/reports/archive/`，旧交接已移入 `docs/agent-handoff/archive/`。

**版本与构建通道**：发布版 / 内部开发版 / 隔离 QA 版的版本号、applicationId、签名与分发边界原以 `docs/standards/VERSIONING.md` 第 5 节为硬约束，但该文件已于 2026-11-14（`6f74a816`）移出公开仓树且受 `.gitignore` 忽略，当前仓内与本地工作树均不存在（仅历史提交可见）；只读规格快照 `.local/r14-spec-checkout/docs/agent-handoff/DEFENSIVE_CONSTRAINTS/VERSIONING_POLICY.md` 仍停留在 2026-10-14（`0.4.0`）且指向同一已移出路径，不得据此补造缺失章节。现行通道与版本号以 `app/build.gradle.kts` 及 `accel-extension/build.gradle.kts` 为准；合并到 `main` 不等于发布，不自动递增版本号。

**历史阶段记录**：v0.1.5-preview 的“全链路测试通过”只说明当时所列范围，不能作为当前版本或后续硬件能力的证明。下列旧 platform map/default tracker 指针保留历史用途；本轮任务以 **UML fabric** 为当前 effort，`avf-shizuku` 保留时间盒研究入口。

- 治理规范与防御性硬约束：`docs/agent-handoff/DEFENSIVE_CONSTRAINTS/README.md` 及其目录内全部 policy；该目录规则是所有 Agent 的硬约束。
- 敏感开发者数据与真机证据：真机序列号/IMEI/Android ID/设备指纹及其哈希、真机截图/录屏/完整设备日志、真实 LAN/公网 IP/MAC、个人邮箱/本机路径、签名与凭据永不入库；设备证据只用稳定别名并放外部 artifact 根。提交前执行 [SENSITIVE_DEVELOPER_DATA_POLICY](docs/agent-handoff/DEFENSIVE_CONSTRAINTS/SENSITIVE_DEVELOPER_DATA_POLICY.md)。
- 当前决策地图（截至 2026-11-10）：
  - **当前研究主线**：`.scratch/orchestella-uml-fabric/map.md`（UML fabric，13/13 工单 resolved；ACR 待投票，技术缺项为 16K 宿主与 distcc@36）。
  - **并行线**：`.scratch/round-20261104-device-window/spec.md`（设备窗第三轮）、`docs/reports/quality-backlog-20261104.zh-CN.md`（P0–P3 积压 21 项）。
  - **历史入口**：`.scratch/orchestella-fastlane/map.md`、`.scratch/orchestella-avf-shizuku/map.md`（AVF 时间盒研究线）、`.scratch/orchestella-platform/map.md`。
- 研究资料（已核实的外部事实）：`docs/research/`；旧 Phase 5 专项见 `docs/research/archive/2026-10-phase5/`。
- 当前报告索引：`docs/reports/README.md`；归档索引：`docs/reports/archive/README.md`。
- 架构决策索引：`docs/adr/README.md`；ADR-0015 缺失，不得按引用标题补造正文。

## Agent skills

### Issue tracker

工单、spec 与开发文档存放在独立私有仓库 `Nyzeep/Orchestella-Specs`（SSH 访问，本地镜像 `/workspace/.specs/Orchestella-Specs`），不在本仓库内。见 `docs/agents/issue-tracker.md`。

### Triage labels

使用五个默认 triage 角色：`needs-triage` / `needs-info` / `ready-for-agent` / `ready-for-human` / `wontfix`。见 `docs/agents/triage-labels.md`。

### Domain docs

single-context：根目录 `GLOSSARY.md`（原名 `CONTEXT.md`）+ `docs/adr/`。见 `docs/agents/domain.md`。

## 零设备本地验证命令

- Android Lint 0-error 门（CI 同款）：`./gradlew :app:lintDebug -Porchestella.assets.allowMissingPayload=true`。无 QEMU runtime payload 的本地检出必须带 `-Porchestella.assets.allowMissingPayload=true`；样式/排版类噪声已按 P2-3 收敛进 `app/lint.xml`（informational，全量报告仍可见），正确性/安全/a11y 类保持 warning，`abortOnError` 对新增 error 仍然 fail。
- AVF 设备验证工具单测：`AVF_VALIDATION_TEST_ROOT=<绝对临时目录> python -B -m unittest discover -s tools/device-validation -p 'test_avf*.py'`（CI 用 python3；fake adb 依赖 POSIX shebang 机制，Windows 宿主自动 skip，ubuntu CI 全量运行）。
- CI/release 模块覆盖门：`python tools/ci/check_ci_module_coverage.py`（Windows；CI 用 python3，同名自测跑 `tools/ci/test_check_ci_module_coverage.py`），245 项全 PASS 才算绿。
- NOTICE.UML 载荷门禁说明：`python -B -m unittest discover -s tools/release -p "test_check_uml_payload.py"`（fullpkg 模式含 UML manifest/QEMU manifest/pVM manifest 与 NOTICE.UML↔APK 实装一致性 fail-closed 校验，W1-04/R-08）。

## 已知缺口与禁止补造

- `docs/adr/0015-release-channels.md`、`docs/agent-handoff/GPL_RELEASE_DELIVERY_POLICY.md` 以及 ADR-0018/0019 引用的部分研究文档不存在；只能记录缺口，不能根据标题编造正文。ADR-0017 已于 2026-11-19 以现状裁决型正文补齐（`docs/adr/0017-desktop-presentation-wayland-first.md`，GUI 桌面线工单 G-01；不重建历史正文，历史正文仍在主仓 git 历史）。
- ADR-0010 关于 protected VM 双向通信的绝对表述与官方 vsock 证据冲突，等待 ACR-02 裁定；不要直接改写 accepted 正文。
- 历史报告中的测试数量、版本号、签名状态和 AVF 结论只覆盖当时范围；当前事实以 0.7.1 源码（`app/build.gradle.kts`、`accel-extension/build.gradle.kts`）、`CHANGELOG.md`、`v0.7.1` 标签与当前 `main` 为准（截至 2026-12-27）；原 `docs/standards/VERSIONING.md` 已于 2026-11-14（`6f74a816`）移出公开仓树，现存本地快照仅见 `.local/r14-spec-checkout/docs/agent-handoff/DEFENSIVE_CONSTRAINTS/VERSIONING_POLICY.md`（2026-10-14 / `0.4.0`），不得按缺失章节补造正文。
