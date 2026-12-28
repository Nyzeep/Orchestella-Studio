# 隔离 Android 文档流式验证

只在获准独占的测试窗口使用两个全新、同签名、不同 UID 的 testOnly 应用。校验程序仅通过系统 instrumentation 启动，目标限定自身。无桌面入口和导出 Activity。独立提供方不向文件选择器列根，不接收真实文件或目录。签发方核对签名权限、调用包、UID 和证书，只为指定校验程序创建一份合成文档并显式授予该 URI 临时权限。两者均关闭备份，不申请网络、存储或设备管理权限。校验程序直接打入 Debug 编译的 CompatExport 类，项目限额、单文件交换和命令流上限保持原值。

## 离线准备

先用 QA 变体编译本树 Debug Kotlin。CLASSES 指向 app 构建目录的 tmp/kotlin-classes/debug，STDLIB 为同一次编译使用的 Kotlin 2.4.20 标准库，R8 指向 [Google Maven 9.6.3](https://dl.google.com/dl/android/maven2/com/android/tools/r8/9.6.3/r8-9.6.3.jar)。校验 SHA-256 后用该版本 D8 处理 Kotlin 元数据。ANDROID_HOME 使用 SDK 36 和 build-tools 36.1.0，输出目录必须尚未创建。

```sh
python3 -B tools/native-lane/document-qa/build.py --classes "$CLASSES" --stdlib "$STDLIB" --r8 "$R8" --out "$OUT"
python3 -B -m unittest discover -v -s tools/native-lane/document-qa -p test_audit.py
```

本工具只生成未签名 APK 与输入摘要。另用本地 QA 身份签名、复核双包签名、权限、最终文件摘要和对齐。安装前核对既有实例、设备使用状态、授权和留存数据。只在测试身份及残留均不存在时全新安装提供方，再安装校验程序。不会替换工作站或任何现有包。

## 试验次序

先用系统测试工具显式启动 io.github.nyzeep.orchestella.qa.streamstore/.Ready。检查该进程已写入私有 ready-进程号 标记，再启动 io.github.nyzeep.orchestella.qa.streamcheck/.Check，指定 tier 为 small。只接受 small 与 large 两个固定档位。结束后在提供方私有 files 下创建 done-进程号 标记。即使未收到结束标记，提供方自测也仅等待 300 秒。不调整后台启动权限。

每个试验有独立目录，原件为 3 字节。模拟用户同名另存时由此提供方固定加 (1) 后缀，其他提供方可采用不同规则。校验程序要求回执与实际显示名相符，并核对原件未动。未选择真实云盘或系统下载目录。

- 每个故障用 4 MiB 输入。在 1 MiB 处分别触发取消回调、由提供方实际撤销 URI 权限、代理文件描述符返回 ENOSPC、可靠管道提前关闭。ENOSPC 是注入，不填满手机。断流发生于写端关闭后的回读阶段。失败保留现场，另选新文档重试。
- 正常试验使用真实私有文件描述符。写入、关闭后回读、第三次独立打开分别计时。输入为可复算的 64 KiB 块，每块开头有唯一序号。记录长度、SHA-256、进度、空间和两进程 PSS 抽样。计时包括生成与校验开销，采样峰值只反映检查点。
- 首组所有项目通过并复核主机回执后才执行 large。按批次从 QA 客户端取回独立 JSON。归档时保留故障样本和未完成原因。实机准入不能由合成单测替代。
- 仅在收齐回执、撤销授权并确认测试结束后清退这两个包，核对用户原件、权限、设置、进程和残留。

```sh
python3 -B tools/native-lane/document-qa/audit.py "$RESULTS" --small "$SMALL_BATCH"
python3 -B tools/native-lane/document-qa/audit.py "$RESULTS" --small "$SMALL_BATCH" --large "$LARGE_BATCH"
```

[Android URI 授权](https://developer.android.com/reference/android/content/Context#grantUriPermission(java.lang.String,%20android.net.Uri,%20int))、[文档提供方](https://developer.android.com/reference/android/provider/DocumentsProvider)和[代理描述符回调](https://developer.android.com/reference/android/os/ProxyFileDescriptorCallback)用于核对接口。两包仅供内部验证，不是分发物。
