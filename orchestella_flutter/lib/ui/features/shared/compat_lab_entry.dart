import 'package:flutter/services.dart'
    show MethodChannel, MissingPluginException, PlatformException;
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';

/// A local terminal shortcut, never a synthetic VM in the instance catalog.
class CompatLabEntry extends StatefulWidget {
  const CompatLabEntry({super.key, this.standalone = false});

  final bool standalone;

  @override
  State<CompatLabEntry> createState() => _CompatLabEntryState();
}

class _CompatLabEntryState extends State<CompatLabEntry> {
  static const _channel = MethodChannel('orchestella/compat/v1');
  bool _available = false;
  bool _opening = false;
  String? _error;

  @override
  void initState() {
    super.initState();
    // Preview also uses a release Flutter engine. The Android host verifies
    // package identity, build channel and ABI before registering the channel.
    _probe();
  }

  Future<void> _probe() async {
    try {
      final available = await _channel.invokeMethod<Object?>('available');
      if (mounted && available == true) setState(() => _available = true);
    } on MissingPluginException {
      // A formal release has no lightweight Linux channel.
    } on PlatformException {
      // A failed probe must not advertise a working engine.
    }
  }

  Future<void> _open() async {
    if (_opening) return;
    setState(() {
      _opening = true;
      _error = null;
    });
    try {
      await _channel.invokeMethod<void>('open');
    } on MissingPluginException {
      _error = '当前版本未包含轻量引擎。';
    } on PlatformException catch (error) {
      _error = switch (error.code) {
        'UNAVAILABLE' => '当前设备无法启动随应用安装的 ARM64 命令行工具。',
        'INACTIVE' => '请返回工作站后再打开终端。',
        _ => '轻量引擎启动失败，请重新打开工作站。',
      };
    } finally {
      if (mounted) setState(() => _opening = false);
    }
  }

  Future<void> _guide() async {
    final action = await OpticalConfirmDialog.show(
      context,
      title: '轻量 Linux 使用说明',
      message:
          '终端共享 Android 内核，仍以应用身份运行。系统调用受限，无法完全隔离第三方程序。仅运行可信脚本。'
          '\n\n输入 isolation 检查运行限制，输入 help 查看命令。试试 echo hi | wc -c，结果应为 3。'
          '\n\n用 files 交换小文件（最多 64 KiB）。用 projects 提取文件或同步项目'
          '（每个文件最多 4 MiB，合计 8 MiB）。'
          '\n\n所有轻量会话共用 /home。清除应用数据会删除这里的文件，请先导出。',
      confirmLabel: '打开终端',
      cancelLabel: '返回',
    );
    if (mounted && action == 'confirmed') await _open();
  }

  @override
  Widget build(BuildContext context) {
    if (!_available) return const SizedBox.shrink();
    final theme = OpticalTheme.of(context);
    final ink = OpticalSurfaceCard.inkOnCard(context, theme.textDim);
    final row = prism.PressSurface(
      key: ValueKey(
        widget.standalone ? 'instances_open_compat' : 'settings_nav_compat_lab',
      ),
      shape: theme.roundedActionShape,
      fill: Colors.transparent,
      childFills: true,
      onPressed: _open,
      child: prism.ListRow(
        padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 4),
        minHeight: 54,
        horizontalTitleGap: 12,
        leading: OrchestellaIcon(
          OrchestellaIconAssets.icSymTerminal,
          size: 20,
          color: ink,
        ),
        title: Text(
          '轻量 Linux · 实验版',
          style: Theme.of(context).textTheme.titleSmall
              ?.copyWith(fontWeight: FontWeight.w600, color: theme.text),
        ),
        subtitle: Text(
          _opening
              ? '正在打开终端…'
              : widget.standalone
              ? '免下载镜像 · 仅运行可信脚本'
              : '共享 Android 内核 · 仅运行可信脚本',
          style: Theme.of(context).textTheme.bodySmall?.copyWith(color: ink),
        ),
      ),
    );
    final content = Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Row(
          children: [
            Expanded(child: row),
            SizedBox.square(
              dimension: 48,
              child: IconButton(
                key: const ValueKey('compat_usage'),
                tooltip: '轻量 Linux 使用说明',
                onPressed: _opening ? null : _guide,
                icon: OrchestellaIcon(
                  OrchestellaIconAssets.icSymInfo,
                  size: 20,
                  color: ink,
                ),
              ),
            ),
          ],
        ),
        if (_error case final message?)
          OpticalErrorBanner(
            key: const ValueKey('compat_open_error'),
            message: message,
            onDismiss: () => setState(() => _error = null),
          ),
      ],
    );
    if (!widget.standalone) return content;
    return Padding(
      padding: const EdgeInsets.only(top: 12),
      child: OpticalSurfaceCard(
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
        hasBackdropArtwork: theme.hasWallpaper,
        child: content,
      ),
    );
  }
}
