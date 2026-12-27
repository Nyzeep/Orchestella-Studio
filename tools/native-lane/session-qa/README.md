# 轻量会话实验

这是独立的 ARM64 QA 探针。应用、Preview 和 Release 的构建都不引用本目录。没有增加引擎、终端子命令或通用程序加载入口。探针只接受界面按钮，忽略启动参数。安装身份为 `io.github.nyzeep.orchestella.qa.litesession`，targetSdk 36，独立 UID，禁用备份，无网络和存储权限。只可在无用户数据的专用测试环境运行。

## 生成未签名 APK

从 [tools.lock.json](../tools.lock.json) 的 `proot-static` 条目获取固定的 Alpine 5.4.0-r2 ARM64 包。准备 JDK 17、Android SDK 36、Build Tools 36.1.0 和 NDK 27.0.12077973。下列命令在本目录执行，输出目录必须尚未创建。

```sh
python3 -B test_session.py -v
python3 -B build.py --proot-apk "$INPUT/proot-static.apk" --out "$OUT"
```

构建时校验包长度、包和程序摘要，以及内嵌加载器摘要。按[上游加载器选择逻辑](https://github.com/proot-me/proot/blob/v5.4.0/src/execve/enter.c#L517-L533)，把原始 loader 随 APK 安装，由 `PROOT_LOADER` 指向安装目录。遵守 [Android 可写目录执行限制](https://developer.android.com/about/versions/10/behavior-changes-10#execute-permission)，不修改目标 SDK、seccomp 或系统策略。脚本没有签名或安装步骤。第三方二进制仅用作本机实验输入，分发前须另行完成许可和对应源码核验。

## 判读结果

1. 按「检查轻量会话」。子进程请求由父进程跟踪，父进程等待停止事件并分离。随后在新 PTY 里运行随包子进程，验证输入、窗口尺寸 96×32、Ctrl+C 和退出回收。
2. 前一步通过后，PRoot 只运行随包的固定标记程序，测试根为 QA 组件自己的空目录。要求出现 `loader=ok exit=0 signal=0`、`proot=ok reaped=ok` 及探针退出码 0。拒绝、超时、信号退出或遗留子进程都停止该组合。不要将已装工具的成功外推到发行版、其他内核或 16 KiB 真机。
3. Android 探针不装发行版，不接收用户文件或凭据。PRoot 跟踪的是同 UID 进程，平级目录没有互不信任的安全隔离能力。

## Linux 离线对照

准备 Linux 下的 QEMU system AArch64、静态交叉 GCC、GNU cpio、tar、gzip、gpgv 和项目固定的 `app/src/main/assets/Image`。对照在无网络、无持久卷的临时虚拟机中运行，监控程序由同一份 C 源码静态编译。取用 QA APK 中的 PRoot、loader 和程序样本。只使用本机从本目录构建的可信 APK。

```sh
python3 -B vm_smoke.py --proot-apk "$INPUT/proot-static.apk" --apk "$OUT/session-unsigned.apk"
python3 -B vm_smoke.py --proot-apk "$INPUT/proot-static.apk" --apk "$OUT/session-unsigned.apk" --roots "$INPUT"
```

第二条命令在跟踪、PTY、加载和回收验证通过后启动两份独立根。实验进程的真实 UID 为 1001，`-0` 只在工具里模拟管理员。使用两次独立的 PRoot 进程分别安装与复查，验证同名文件和已安装程序。持久性仅指同一测试根保留到下一次会话。虚拟机关机后销毁全部副本。

| 输入名 | 来源与检查 |
| --- | --- |
| `alpine.tar.gz` | 上级锁文件中的 Alpine minirootfs 3.24.3 aarch64 |
| `tree.apk` | [Alpine v3.24 main](https://dl-cdn.alpinelinux.org/alpine/v3.24/main/aarch64/tree-2.3.2-r0.apk)，由 apk 用根内密钥验证。要求软件包已登记，且执行独立的 2.3.2 程序，排除镜像已有的 BusyBox 同名链接 |
| `debian.tar.xz` | 项目发行版目录固定的 Debian 13 ARM64 rootfs |
| `InRelease`、`Packages.xz` | Debian [trixie 签名元数据](https://deb.debian.org/debian/dists/trixie/InRelease) 和匹配的 [ARM64 索引](https://deb.debian.org/debian/dists/trixie/main/binary-arm64/Packages.xz)，用固定根内密钥环、索引摘要和包记录核对 |
| `hello.deb` | [Debian hello 2.10-5 arm64](https://deb.debian.org/debian/pool/main/h/hello/hello_2.10-5_arm64.deb)，按签名索引核对 SHA-256 后交由 dpkg 安装 |

包和根的固定摘要见 [vm_roots.py](vm_roots.py)。不接受未经核对的替代版本。此对照不验证 Android 目录执行、联网更新或系统服务。
