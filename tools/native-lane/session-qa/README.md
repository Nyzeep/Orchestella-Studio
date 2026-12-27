# 轻量会话实验

本目录提供独立的 ARM64 QA 探针和 Alpine 交互组件。两者都使用 targetSdk 36、独立 UID，禁用备份，不请求网络或存储权限。只可在无用户数据的专用测试环境运行。没有新增引擎。正式版、Preview 和普通 QA 不包含组件。

## 在轻量 Linux 内进入 Alpine

先按[离线清单](../PROOT-COMPLIANCE.md)准备八项归档。仅需下表中的 Alpine 3.24.3 根和 tree 2.3.2-r0，加上固定的 proot-static APK。构建和验证分别从本目录执行。控制实验需要 Linux 的静态 ARM64 交叉编译器、QEMU、cpio 和固定内核。

```sh
python3 -B build.py --proot-apk "$INPUT/proot-static.apk" --out "$OUT" --alpine "$INPUT" --archive-dir "$ARCHIVE"
python3 -B vm_pty.py --inputs "$INPUT" --apk "$OUT/session-unsigned.apk"
```

从仓库根构建专用宿主。需要本树 Flutter AAR 和经过摘要核验的标准运行时。

```sh
./gradlew -I tools/native-lane/session-qa/lite_host.gradle -Porchestella.buildChannel=qa -Porchestella.buildPurpose=litefiles :app:assembleDebug
```

使用同一测试证书签名。核准包名、空态、独立 UID 及目录后，先装无桌面图标的 `.qa.litealpine`，再装 `.qa.litefiles`。保留工作站。专用初始化脚本只给宿主的 debug 清单加入目标可见性与签名权限。轻量 Linux 打开后，只有专用宿主通过包名、权限及同签名检查才显示 `alpine`。交互组件也检查调用包和签名，不读取启动参数或承接手机文件。PRoot 与交互组件共用 UID。不要运行不受信任的命令。

输入 `alpine` 后在测试组件私有目录首次展开固定根，离线验签安装 tree，重进只复核。看到提示符再输入命令。用 `stty size` 查看 32 行 96 列，切换按钮后查看 40 行 120 列。输入 `sleep 30` 并按 Ctrl+C，再输入 `tree --version`。写入合成标记，切到后台再返回，检查输入和文件。用 `exit` 或「退出」结束，核实无子进程后再做应用冷启和重开。未确认清退会保留运行标记，禁止自动重试或重装。

Linux 对照使用同一单根、程序与 loader，监督器以同一 C 源码静态构建。只验证跨进程持久性、尺寸、连续输入、中断、后台子进程和退出回收。Android 生命周期、真实冷启及 16 KiB 物理设备仍须分开验证。

前台不读输入时，对照持续写入 4095 字节的行，直到写端稳定阻塞。分别验证撤销私有输入标记和直接断管能在 6 秒内退出。另以只在内存机使用的故障程序模拟跟踪器意外退出。监督器仅处理由内核确认为本次直接子进程的任务。退出 13 表示异常后已确认清退，退出 12 表示未确认。两者都保留运行标记并阻止自动重启。若内核无法提供子进程列表，测试等待限时夹具自行退出，再独立检查 ECHILD。此结果不能证明任意脱离会话的进程都能即时清退。

## 独立导出压力测试

专用 Gradle JVM 测试 `CompatExportTest.streamedSnapshotReopensAndChecksEveryByte` 用实际临时文件和 Robolectric 文件提供方，按 64 KiB 分块生成、导出、关闭回读并独立重开验证 SHA-256。默认 1 MiB，环境变量 `ORCHESTELLA_STREAM_MIB=128` 时连同全部 CompatExportTest 反例一起跑，确认通过再选 1024。换档须重新执行测试任务，避免复用测试缓存。输出吞吐和授权检查点采样的 JVM 堆使用量。此实验不改变用户入口的 64 KiB 文件交换或 4 MiB 分块命令上限。

HTML 从 /home 导出和直接转换均请求 text/html，其他文件请求 application/octet-stream。提供方可能调整同名后缀，成功提示取自核验后查询到的安全显示名。工作区生成、导出已取消、写入未完成、已写入未核验和已保存并核验分别判定。失败后检查部分文件并另选空文档，不自动覆盖。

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
3. 默认 Android 探针不装发行版，不接收用户文件或凭据。PRoot 跟踪的是同 UID 进程，平级目录没有互不信任的安全隔离能力。

## Linux 离线对照

准备 Linux 下的 QEMU system AArch64、静态交叉 GCC、GNU cpio、tar、gzip、gpgv 和项目固定的 `app/src/main/assets/Image`。对照在无网络、无持久卷的临时虚拟机中运行，监控程序由同一份 C 源码静态编译。取用 QA APK 中的 PRoot、loader 和程序样本。只使用本机从本目录构建的可信 APK。

```sh
python3 -B vm_smoke.py --proot-apk "$INPUT/proot-static.apk" --apk "$OUT/session-unsigned.apk"
python3 -B vm_smoke.py --proot-apk "$INPUT/proot-static.apk" --apk "$OUT/session-unsigned.apk" --roots "$INPUT"
```

第二条命令在跟踪、PTY、加载和回收验证通过后启动两份独立根。实验进程的真实 UID 为 1001，`-0` 只在工具里模拟管理员。每套根先用 Android 实验的原生监督程序安装并重入，再用新的监督进程复查持久性。验证仅覆盖同一测试根跨会话保留文件。虚拟机关机后销毁全部副本。`vm_init.c` 只供临时虚拟机内的 PID 1 使用，禁止在宿主运行。

| 输入名 | 来源与检查 |
| --- | --- |
| `alpine.tar.gz` | 上级锁文件中的 Alpine minirootfs 3.24.3 aarch64 |
| `tree.apk` | [Alpine v3.24 main](https://dl-cdn.alpinelinux.org/alpine/v3.24/main/aarch64/tree-2.3.2-r0.apk)，由 apk 用根内密钥验证。要求软件包已登记，且执行独立的 2.3.2 程序，排除镜像已有的 BusyBox 同名链接 |
| `debian.tar.xz` | 项目发行版目录固定的 Debian 13 ARM64 rootfs |
| `InRelease`、`Packages.xz` | Debian [trixie 签名元数据](https://deb.debian.org/debian/dists/trixie/InRelease) 和匹配的 [ARM64 索引](https://deb.debian.org/debian/dists/trixie/main/binary-arm64/Packages.xz)，用固定根内密钥环、索引摘要和包记录核对 |
| `hello.deb` | [Debian hello 2.10-5 arm64](https://deb.debian.org/debian/pool/main/h/hello/hello_2.10-5_arm64.deb)，按签名索引核对 SHA-256 后交由 dpkg 安装 |

包和根的固定摘要见 [vm_roots.py](vm_roots.py)。不接受未经核对的替代版本。此对照不验证 Android 目录执行、联网更新或系统服务。

## 可选的 Android 双根实验

只有目标设备上的独立探针通过跟踪、PTY、加载和回收检查后才进入本组。使用 Linux 上的 Python 3.11 或更高版本将上表固定输入转换为本地数据文件。脚本调用 gpgv，仅读取已验签正文。下列命令在本目录执行。所用的两个输出路径必须是新的。

```sh
python3 -B -c 'from pathlib import Path; import sys; from pack_roots import fixture; fixture(Path(sys.argv[1]), Path(sys.argv[2]))' "$INPUT" "$PAIR"
python3 -B build.py --proot-apk "$INPUT/proot-static.apk" --out "$ROOT_OUT" --roots "$PAIR"
```

构建脚本对完整数据文件及 APK 内副本再次核对摘要。启用本组选项后，包名为 `io.github.nyzeep.orchestella.qa.litepair`，不复用默认探针或工作站的 UID 和目录。仅在本机使用，禁止把这些第三方二进制或测试包提交入库。

点击「检查轻量会话与双根安装」。组件重新运行前置探针，然后在自己的私有目录展开两个平级根，先写普通文件，最后创建符号链接。每套根先检查 shell 执行权限。禁止替换解释器、关闭过滤器或降低 targetSdk 来改变实测结果。

- 只有首次展开根的那次检查允许安装。成功回执按顺序显示 `shell`、`install`、`reentry`。若已有持久化标记则拒绝安装。
- 再次检查只允许 `shell`、`persistence`。缺少标记、包登记或程序会使复查失败，禁止补装。任一根仍有运行标记时，前置检查和两个根都不续跑。

## 早期双根实验结果

以下真机结果来自原版 `0.1-qa.litesession`。旧版冷启动回执中的 `install exit=0` 允许跳过安装，仅按后续重入结果判读。修订版 `0.0.1-qa.litesession` 的分阶段回执尚未在真机复测。

在 Android 15、ARM64、4 KiB 页、targetSdk 36 的一次设备窗口，独立 QA 实测自有子进程跟踪、PTY 输入与尺寸调整、Ctrl+C、固定程序加载及退出回收成功。两次全新根试验得到相同结果。

- Alpine 3.24.3 完成 shell、签名包安装及重入。另一次应用进程冷启动仍能运行独立的 tree 2.3.2，核对包登记、标记内容和另一根程序缺席。
- Debian 13 的 dash 通过执行权限预检。首个失败在 shell 阶段，监督程序返回 5，PRoot 退出 255，直接子进程的终止信号为 0，回收成功。未取得可定位原因的标准错误。该结果不足以判断具体的拒绝策略。没有执行 Debian 安装，应用重开后也未续跑失败事务。
- ARM64 Linux 对照使用相同监督程序源码和固定命令，两套根均完成安装与重入。未覆盖其他 Android 设备和真实 16 KiB 宿主，不据此开放发行版。
