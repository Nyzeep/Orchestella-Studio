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

完整档仅在经核验的运行包包含 full-profile/ 时随包发布。签名后，APK 必须同时包含完整档内核、stub 和 release 通道清单，且内核与 stub 摘要必须匹配 UmlKernelAssets.java；不接受 QA 标记和 GPU 载荷。打包源码与核验源码两步均追加 --include-full-profile（standard+full），不能用 --include-qa 替代。单独 verify 时须提供 --upstream-dir；缺少对应源码则完整档不通过。旧的纯快速档仍使用 standard。

最终在 `<仓外输出目录>` 输出：
- `Orchestella-Studio-v<version>-release.apk`
- `QEMU-kernel-corresponding-source.tar`
- 预先放在输出目录中的 `Guest-initramfs-corresponding-source.tar.gz` 和 `QEMU-engine-corresponding-source.tar` 通过核验后会列入校验和及本地收据。
- `UML-corresponding-source.tar.gz`
- `SHA256SUMS`、`release-verification.json`、`release-receipt.json`

## 3. 核验随附源码

`QEMU-kernel-corresponding-source.tar` 覆盖 Linux 7.2.3 内核，`UML-corresponding-source.tar.gz` 覆盖 UML 组件。另两份源码包应在预检前放进同一 `--out-dir`。工具按文件名自动识别，缺件会保留对应阻塞项，损坏的附件会中止流程。预检将已核验的文件名和摘要写入清单。签名前检查附件是否有变化，验签时对照 APK 复查。可单独运行以下命令。

```sh
python tools/release/runtime_sources.py --out-dir <仓外输出目录> verify --apk <APK>
```

- Guest 包包含历史 C 文件、可重链接对象、重放收据、Ubuntu 源包及版权记录、BusyBox、e2fsprogs、musl 和实装脚本。旧包摘要保留在 `guest_agent_runtime.json` 的 `previous_source_bundle_sha256`，完整重建包使用 `source_bundle_sha256`。重建步骤见包内 `BUILD.md`。
- QEMU 包包含 11.1.1、8 个静态依赖、Android 兼容层、构建入口和锁文件。校验对照 `qemu-jni.lock` 和实装 ELF 摘要。重建说明见包内 `BUILD.md`。

重新生成附件可运行 `python tools/release/runtime_sources.py --out-dir <仓外暂存目录> package --cache <源码缓存> --runtime <解压的运行输入> --evidence <历史重打包证据目录>`。缓存根目录存放锁定的上游源码和 Ubuntu 源包，`snapshot/` 存放基础编译器的旧版源包，`repro/` 存放复建结果和 `copyright/`。新产物必须经过独立核验。公开发布时仍需将四份归档和校验和随 APK 一起提供。
