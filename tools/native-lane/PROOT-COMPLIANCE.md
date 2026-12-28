# PRoot 与静态依赖声明

本地隔离 QA 使用 Alpine aarch64 的 proot-static 5.4.0-r2。PRoot Developers 版权所有，许可为 GPL-2.0-or-later。原始 usr/bin/proot.static 按字节提取为 libproot.so，内嵌 loader 从偏移 0x41960 原样提取 131896 字节为 libloader.so。未修改两段指令。应用内「许可」附带上游许可全文及依赖声明。

PRoot 与本测试应用共用 UID，只能执行可信命令。没有面向不受信代码的隔离保证。仅允许 QA 实验，发布状态为 **RELEASE_BLOCKED**。

## 来源和核验范围

- [PRoot v5.4.0](https://github.com/proot-me/proot/tree/v5.4.0) 及 [Alpine 打包配方和六个补丁](https://github.com/alpinelinux/aports/tree/a9e2a2dc46f377eb25884f7fea9834492de7f518/community/proot) 对应 APK 签名元数据中的提交。已固定完整 aports 归档，逐个核对 APKBUILD 的 SHA-512。
- [aarch64 构建日志](https://build.alpinelinux.org/buildlogs/build-edge-aarch64/community/proot/proot-5.4.0-r2.log) 记录安装 talloc-static 2.4.3-r0 和 uthash-dev 2.3.0-r0，静态链接参数包含 -ltalloc。talloc 2.4.3 由 Andrew Tridgell、Stefan Metzmacher 等贡献，许可为 LGPL-3.0-or-later。uthash 2.3.0 为 Troy D. Hanson 的 BSD-2-Clause 头文件。
- 同一提交包含 musl 1.2.5-r21（MIT，Rich Felker 等）和 GCC 15.2.0-r2 的配方。编译器标记为 GCC 15.2.0。已归档两个同期源码包，附上 musl 声明、GPLv3 与 GCC Runtime Library Exception 3.1。构建日志未列出预装 libc、libgcc 的精确修订，也未列明实际引入的运行库对象。SPDX 以未确认关系记录候选项。
- [Alpine 公钥](https://alpinelinux.org/keys/) 616ae350 与固定根内公钥一致。[APK v2 格式](https://github.com/alpinelinux/apk-tools/blob/master/doc/apk-v2.5.scd) 下用 OpenSSL 验证原始压缩控制段的 RSA 签名，再按签名元数据中的 datahash 核对压缩数据段。独立校验 ELF、loader、包与分段长度和摘要。

## 各构建物的声明范围

同一日志含两个软件包。第 342 行记录静态程序使用封装后的 loader 对象和静态 talloc。第 385 行已完成 proot-static 打包。第 386 行才开始追踪动态版 proot 的依赖，随后出现的 musl 动态库名称只归动态版。第 215、338 行的 loader 使用静态、无标准库链接选项。不能据此把完整 libc 或 libgcc 自动列为 loader 的静态成员。

离线工具分别记录配方版本、实际安装修订和链接成员。后两项缺证据时保持空值。获取构建方的包清单、源包修订与链接映射后，还要把实际归档成员与最终 ELF 或可复现构建对上。QA 声明附带候选许可原文，SPDX 保留未知关系。正式交付前还需核对根内已装包与替换对象的许可、对应源码和可重链接材料。缺项时维持 RELEASE_BLOCKED。

## 离线复核

在 tools/native-lane 运行。plan 只打印获取命令。对照 [固定清单](proot_compliance_manifest.json) 保存八项原件与 [固定 APK](tools.lock.json)。验签需要 PATH 中的 OpenSSL。verify-apk 只做静态核对，verify-archive 才执行完整归档和普通验签。

```sh
python3 -B proot_compliance.py plan --out-dir "$ARCHIVE"
python3 -B proot_compliance.py verify-apk --apk "$INPUT/proot-static.apk"
python3 -B proot_compliance.py verify-archive --apk "$INPUT/proot-static.apk" --archive-dir "$ARCHIVE"
python3 -B proot_compliance.py sbom
python3 -B proot_compliance.py status
```

离线材料验证通过仍然禁止公开分发。status 保持退出码 2。后续需确认上述构建根与运行库对象、静态链接和重新链接材料、全根文件系统依赖、产品内开源声明、完整对应源码和交付方式，另行审查同 UID 风险及真实 16 KiB 宿主。ELF 段对齐与 APK 对齐不代表真机通过。Debian 保持不支持。独立系统调用观测不能替代 Debian 自身的 siginfo。
