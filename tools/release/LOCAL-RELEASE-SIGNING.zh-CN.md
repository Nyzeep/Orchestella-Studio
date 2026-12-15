# Orchestella Studio 单人维护者本地签名与审批操作说明

本文档面向单人维护者本机签名流程，取代依赖远端 Actions 密钥与双人云端审批的旧设计。

## 1. 安全边界与原则

1. **自动化不得代签或代批**：CI、脚本、Agent 或管道输入均无法触发正式签名；`tools/release/local_release_sign.py sign` 强制检测 CI 环境变量与真实交互终端（TTY），并在首次接触密钥库和执行 Gradle 签名前拦截未授权、过期、重放、脏工作树或错误证书请求。
2. **如实标注单人审批**：所有清单与收据均以 `authority_model=solo-maintainer-local-tty`、`approval_scope=local-sign-only` 落盘，不冒充第二名独立审批人。
3. **三项授权严格分离**：
   - 本地签名许可（仅产出本地已签 APK 与验签收据）
   - 推送评审分支（仅普通快进推送，不触发正式签名）
   - 公开发布（打 tag、创建 Release、公开 APK 与更新公开 README 须在人工验收与全部对应源码阻塞关闭后单独执行）
4. **私钥与口令隔离**：正式签名密钥库只保存在本机仓外受控路径；口令仅由本人在交互终端输入并通过临时单次属性文件（`ORCHESTELLA_LOCAL_SIGNING_PROPS`）传递给 Gradle 子进程，不进入命令行参数、日志、Git 历史或全局 `~/.gradle/gradle.properties`，构建结束或异常时立即覆写并删除。
5. **远端 CI 职责**：`.github/workflows/release.yml` 仅执行免签就绪检查（`confirm=yes`、`dry_run=yes`、`publish=no`）；任何远端 `dry_run=no` 或 `publish=yes` 请求都会以退出码 `65` 显式拒绝。

## 2. 执行步骤

### 步骤一：免签预检（生成待签清单）

在干净的目标发布提交上运行预检（不接触任何密钥）：

```sh
python tools/release/local_release_sign.py preflight \
  --runtime-zip <仓外运行输入包.zip> \
  --out-dir <仓外输出目录>
```

预检会校验：工作树无未提交改动、版本与包名（`io.github.nyzeep.orchestella`）、运行包 SHA-256 与 `tools/release/release_bundle_manifest.json` 一致、Linux 内核对应源码锁、以及公开对应源码缺口提示，并在 `<仓外输出目录>/presign-manifest.json` 生成带一次性 `nonce` 与有效期（默认 30 分钟）的待签清单。

### 步骤二：本机交互确认并执行本地签名

由维护者本人在可信本地终端执行：

```sh
python tools/release/local_release_sign.py sign \
  --runtime-zip <仓外运行输入包.zip> \
  --manifest <仓外输出目录>/presign-manifest.json \
  --out-dir <仓外输出目录> \
  --ledger <仓外防重放台账.json>
```

交互流程：
1. 终端展示版本、包名、完整 40 位 Git SHA、工作树状态、运行包与内核源码摘要、预期证书指纹（`c7c2c7dba97dab583991f7c970c5da87ca367b63953f8f939dfecb912caa833e`）与授权范围。
2. 人工输入完整确认口令 `APPROVE SIGN <version> <short-sha8>`。
3. 人工输入密钥库路径、别名及隐藏口令；脚本先通过 `keytool` 校验实际证书指纹与仓库锁定值一致。
4. 校验通过后生成临时批准收据与临时签名属性文件，拉起 `:app:assembleRelease`（含全部 4 组 staging 参数与 pVM 16 KB 重打包，禁止 `allowMissingPayload`），并在 `finally` 块中覆写删除临时签名文件与临时 staging 文件。

### 步骤三：独立验签与交付物核对

`sign` 完成后自动调用 `verify`（也可随时离线重复运行）：
- `verify_apk.py`（包名、版本号、唯一签名者与固定证书指纹）
- `repack_pvm_payload.py --verify-aligned`（5 项 pVM `.so` 16 KB 对齐）
- `check_uml_payload.py --fullpkg --require-release-attribution-closed`（完整单包校验 + 禁止混入 QA 载荷）
- `check_runtime_payload.py --apk <APK> --kernel-source <QEMU-kernel-corresponding-source.tar>`
- `check_busybox_uml_notice.py`、`check_licenses.py`、`check_guest_agent_runtime.py`
- `uml_corresponding_source.py package` 与 `verify-bundle --require-complete`

最终在 `<仓外输出目录>` 输出：
- `Orchestella-Studio-v<version>-release.apk`
- `QEMU-kernel-corresponding-source.tar`
- `UML-corresponding-source.tar.gz`
- `SHA256SUMS`、`release-verification.json`、`release-receipt.json`

## 3. 公开发布前须额外核查的对应源码阻塞项

`QEMU-kernel-corresponding-source.tar` 仅覆盖 Linux 7.2.3 内核，`UML-corresponding-source.tar.gz` 覆盖 UML 相关组件。正式公开发布前，还需另行补齐并核验：
1. 历史 `guest-agent`（`e39fe5af...`）对应源码包（通过 `check_guest_agent_runtime.py --source-bundle` 核验）及对应交叉编译工具链/Ticket 25 基础 initramfs 对应源码；
2. QEMU 11.1.1 本体及其 8 项静态链接依赖（详见 `app/src/main/assets/QEMU-GPL-SOURCES.md`）的对应源码归档。
