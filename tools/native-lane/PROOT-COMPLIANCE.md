# `proot-static 5.4.0-r2` 合规与离线补齐清单（仅隔离 QA）

> 状态：**`RELEASE_BLOCKED`**。`proot-static` 当前**仅限独立隔离 QA 包**（`qa.litesession` / `qa.litepair`），**未随**正式版、`main`、Preview 或 `qa.w04` 分发。
> 适用范围：轻量 PRoot 路线当前**仅将 Alpine `musl` 列为候选**；Debian 13 `glibc 2.41` 在 Android `targetSdk 36` `seccomp-bpf` 策略下触发 `set_robust_list (99)` / `rseq (293)` `SIGSYS (31)`，列为平台硬限不予支持（严禁降 `targetSdk`、严禁伪造 `-ENOSYS` 绕过 `seccomp`）。

## 1. 机器可读清单与零设备校验工具

- 锁文件锚点：[tools.lock.json](tools.lock.json) (`artifacts.proot-static`)
- 完整元数据 / ELF / 静态依赖 SBOM 模板 / 待归档 URL：[proot_compliance_manifest.json](proot_compliance_manifest.json)
- 离线校验与补齐计划脚本（仅标准库，不修改原 APK）：[proot_compliance.py](proot_compliance.py)
- 零设备单测：[test_proot_compliance.py](test_proot_compliance.py)

常用离线命令（在 `tools/native-lane/` 下执行）：

```sh
python3 -B test_proot_compliance.py -v
python3 -B proot_compliance.py verify-apk --apk "$CACHE/proot-static.apk"
python3 -B proot_compliance.py plan --out-dir ./proot-compliance-archive
python3 -B proot_compliance.py sbom-template
python3 -B proot_compliance.py status   # 阻断项未清零时退出码为 2
```

## 2. 已实测核验基线（不改写字节）

- APK：`proot-static-5.4.0-r2.apk`，`124909` 字节，SHA-256 `31d0e21ee87435ed819112cef84b8ce7d004c2835d8f61eeabe422e122b4b6cf`，三段 gzip 流与 `.PKGINFO` `datahash`（`e4dbecbf1f47a58e0e79aa8a85c1b1c16b8404ebacc1b2017bd0a5d1bf38e739`）逐段匹配。
- `libproot.so`（`usr/bin/proot.static`）：`402600` 字节，SHA-256 `05e07c2dca260a720b3c191bb1c85c80126bb28991ba9060115bf19c8ba0a9a0`，GNU Build ID（SHA-1）`e1e25d5798098f7fd346b0e37a630cd4512a291f`，ELF64 `ET_DYN` AArch64，`static-pie`，`DT_NEEDED` 为空，无 `PT_INTERP`，2 个 `PT_LOAD` 对齐 `0x10000`（64 KiB），`GNU_RELRO` + `BIND_NOW` + 非可执行 `GNU_STACK`，`.comment`：`GCC: (Alpine 15.2.0) 15.2.0`。
- `libloader.so`（偏移 `0x41960`，长度 `131896` 字节，原样抽取）：SHA-256 `2ce2923d28939c1166e6e7b0676a4fcc3eb741d6fe1feb3e3dcd15819d58eef8`，ELF64 `ET_DYN` AArch64，`DT_NEEDED` 为空，无 `PT_INTERP`，3 个 `PT_LOAD` 对齐 `0x10000`（64 KiB），`GNU_RELRO` + `BIND_NOW` + 非可执行 `GNU_STACK`，`.comment`：`GCC: (Alpine 15.2.0) 15.2.0`。

## 3. 待离线补齐归档与发布前阻断项

本环境不执行外网拉取，以下项在归档并回填 SHA-256 前诚实保持 `PENDING_OFFLINE_ARCHIVE` / `RELEASE_BLOCKED`：

1. **PRoot 上游源码 (`v5.4.0`)**：`https://codeload.github.com/proot-me/proot/tar.gz/refs/tags/v5.4.0`（对应 `GPL-2.0-or-later`）。
2. **Alpine `aports` 配方与补丁**：提交 `a9e2a2dc46f377eb25884f7fea9834492de7f518` 下 `community/proot/`（`https://gitlab.alpinelinux.org/alpine/aports/-/archive/a9e2a2dc46f377eb25884f7fea9834492de7f518/aports-a9e2a2dc46f377eb25884f7fea9834492de7f518.tar.gz?path=community/proot`）。
3. **Alpine 官方 RSA 公钥验签**：包内含 512 B 签名条目（key id `616ae350`，SHA-256 `72342138dd9164167414f399274d74f4462b728769fd166dfc50fe601900f106`），待用 `proot_compliance.py plan` 生成的官方公钥 URL 离线下载验签。
4. **静态链接依赖 SBOM 锁定**：二进制字符串实见 `../../talloc.c`，且 `.comment` 为 `GCC: (Alpine 15.2.0) 15.2.0`，精确 `talloc`、`musl`、`libgcc` 包版本、补丁与许可须待 `APKBUILD` / `abuild` 构建记录锁定（当前模板均标 `PENDING`）。
5. **应用内许可文本接入位置**（当前未接入正式包）：
   - `app/src/main/assets/third-party-notices.txt`（由 `AndroidWorkspaceHostPort.kt` `readAppAboutInfo()` 读取并展示于 `orchestella_flutter/lib/ui/features/settings/about_screen.dart`）
   - `app/src/main/assets/LICENSE.GPL-2.0`（复用仓内已有 GPLv2 全文）
   - `app/src/main/assets/licenses/`（待 SBOM 锁定后补 `talloc`/`musl` 许可；已有 `GPL-3.0.txt` 与 `GCC-Runtime-Exception-3.1.txt`）
   - `tools/release/release_bundle_manifest.json`（仅在获准正式分发后登记）
   - `guest-assets/SOURCE-OFFER.txt`（3 年书面要约模板）
6. **真实 16 KiB 宿主设备实测缺失**：静态 `p_align=0x10000` 与 `zipalign -P 16` 已核验，当前无真实 16 KiB 宿主内核设备实测结论。
7. **同 UID 无互不信任隔离评审**：PRoot `ptrace` 运行于宿主同 UID，平级 rootfs 与宿主私有目录间无命名空间或权限墙。
