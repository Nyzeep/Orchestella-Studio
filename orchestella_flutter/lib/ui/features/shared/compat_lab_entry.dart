import 'package:flutter/foundation.dart' show kDebugMode;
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
    if (kDebugMode) _probe();
  }

  Future<void> _probe() async {
    try {
      final available = await _channel.invokeMethod<bool>('available');
      if (mounted && available == true) setState(() => _available = true);
    } on MissingPluginException {
      // Internal Android builds only.
    } on PlatformException {
      // A failed probe must not advertise a working engine.
    }
  }

  Future<void> _open() async {
    if (_opening) return;
    _opening = true;
    if (_error != null) setState(() => _error = null);
    try {
      await _channel.invokeMethod<void>('open');
    } on MissingPluginException {
      if (mounted) setState(() => _error = '当前构建未包含轻量引擎。');
    } on PlatformException {
      if (mounted) setState(() => _error = '轻量引擎启动失败，请重新打开工作站。');
    } finally {
      _opening = false;
    }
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
          widget.standalone
              ? '免下载打开终端 · 管线、Lua 与绘图'
              : '共享 Android 内核，试用 ARM64 命令行',
          style: Theme.of(context).textTheme.bodySmall?.copyWith(color: ink),
        ),
        trailing: Icon(Icons.chevron_right_rounded, color: ink, size: 18),
      ),
    );
    final content = Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        row,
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
