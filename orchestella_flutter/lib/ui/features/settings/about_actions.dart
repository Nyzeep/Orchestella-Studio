import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';

/// Uses the Android release selector and its cache. No URL from a release
/// description or from this widget is passed to an Android intent.
class AboutActions extends StatefulWidget {
  const AboutActions({super.key, this.preview = false});

  final bool preview;

  @override
  State<AboutActions> createState() => _AboutActionsState();
}

class _AboutActionsState extends State<AboutActions> {
  static const _channel = MethodChannel('orchestella/about/v1');
  Map<String, dynamic> _info = const {};
  bool _checking = false;
  String? _feedback;

  @override
  void initState() {
    super.initState();
    _read();
  }

  Future<void> _read() async {
    try {
      final cached = await _channel.invokeMapMethod<String, dynamic>('read');
      if (!mounted || cached == null || _checking || _info.isNotEmpty) return;
      setState(() => _info = cached);
      if (!widget.preview && cached['due'] == true) await _check(manual: false);
    } on Exception {
      // Keep the profile and the manual retry available on a detached host.
    }
  }

  Future<void> _check({bool manual = true}) async {
    if (_checking) return;
    setState(() {
      _checking = true;
      _feedback = null;
    });
    try {
      final info = await _channel.invokeMapMethod<String, dynamic>(
        manual ? 'check' : 'refresh',
      );
      if (!mounted) return;
      if (info == null) throw const FormatException();
      setState(() {
        _info = info;
        _feedback = switch (info['status']) {
          'UP_TO_DATE' => '当前已是最新版本',
          'BUSY' => '后台正在检查更新，请稍后重试',
          'ERROR' => '检查失败，请检查网络或查看发布记录',
          _ => null,
        };
      });
    } on Exception {
      if (mounted && manual) {
        setState(() => _feedback = '检查失败，请稍后重试');
      }
    } finally {
      if (mounted) setState(() => _checking = false);
    }
  }

  void _notify(String message) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(message)));
  }

  Future<void> _open(String destination, [String? version]) async {
    try {
      await _channel.invokeMethod<void>(destination, version);
    } on PlatformException catch (e) {
      _notify(switch (e.code) {
        'PREVIEW_CHANNEL' => '体验版请从原安装来源获取更新',
        'STALE_UPDATE' => '请重新检查更新',
        'NO_BROWSER' => '没有可用的浏览器',
        'DENIED' => '系统未允许打开链接',
        _ => '无法打开链接',
      });
    } on MissingPluginException {
      _notify('无法打开链接');
    }
  }

  Future<void> _copy(String url) async {
    try {
      await Clipboard.setData(ClipboardData(text: url));
      _notify('链接已复制');
    } on Exception {
      _notify('复制失败，请稍后重试');
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final accent = OpticalSurfaceCard.inkOnCard(context, theme.primary);
    final body = Theme.of(context).textTheme.bodyMedium
        ?.copyWith(color: OpticalSurfaceCard.inkOnCard(context, theme.text));
    final action = TextButton.styleFrom(
      foregroundColor: accent,
      minimumSize: const Size(48, 48),
    );
    final version = _info['version'] as String?;
    final summary = _info['summary'] as String? ?? '';
    final author = _info['author'] as String? ?? 'Nyzeep';
    final avatar = _info['avatarUrl'] as String?;
    final authorUrl =
        _info['authorUrl'] as String? ?? 'https://github.com/Nyzeep';
    final projectUrl =
        _info['projectUrl'] as String? ??
        'https://github.com/Nyzeep/Orchestella-Studio';
    final placeholder = ColoredBox(
      color: theme.primaryContainer,
      child: Center(
        child: Text(
          'N',
          style: Theme.of(context).textTheme.headlineSmall?.copyWith(
            color: theme.primaryOnContainer,
            fontWeight: FontWeight.bold,
          ),
        ),
      ),
    );

    Widget link(String destination, String label, String url) => Row(
      children: [
        Expanded(
          child: Align(
            alignment: Alignment.centerLeft,
            child: TextButton.icon(
              key: ValueKey('about_open_$destination'),
              onPressed: () => _open(destination),
              style: action,
              icon: const Icon(Icons.open_in_new_rounded, size: 18),
              label: Text(label),
            ),
          ),
        ),
        IconButton(
          key: ValueKey('about_copy_$destination'),
          tooltip: destination == 'author' ? '复制作者链接' : '复制项目链接',
          onPressed: () => _copy(url),
          icon: Icon(Icons.content_copy_rounded, size: 20, color: accent),
        ),
      ],
    );

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (widget.preview)
          OpticalSurfaceCard(
            flat: true,
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const OpticalSectionHeading(
                  icon: Icons.science_outlined,
                  title: '独立体验版',
                ),
                const SizedBox(height: 8),
                Text(
                  '体验版与正式版分别保存数据。请从原安装来源更新，换包前先导出项目。'
                  '轻量 Linux 可从实例页打开，请只运行可信脚本。',
                  style: body,
                ),
              ],
            ),
          )
        else
          OpticalSurfaceCard(
            flat: true,
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Wrap(
                  spacing: 4,
                  children: [
                    TextButton.icon(
                      key: const ValueKey('about_check_update'),
                      onPressed: _checking ? null : _check,
                      style: action,
                      icon: const Icon(Icons.refresh_rounded, size: 20),
                      label: Text(_checking ? '正在检查…' : '检查更新'),
                    ),
                    TextButton(
                      key: const ValueKey('about_releases'),
                      onPressed: () => _open('releases'),
                      style: action,
                      child: const Text('查看发布记录'),
                    ),
                  ],
                ),
                if (_feedback != null || _info['automatic'] == false)
                  Padding(
                    padding: const EdgeInsets.fromLTRB(12, 2, 12, 8),
                    child: Semantics(
                      liveRegion: true,
                      child: Text(_feedback ?? '自动检查已关闭，仍可手动检查', style: body),
                    ),
                  ),
                if (version != null)
                  Padding(
                    padding: const EdgeInsets.symmetric(horizontal: 12),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          '发现新版本 $version',
                          style: body?.copyWith(fontWeight: FontWeight.bold),
                        ),
                        if (summary.isNotEmpty)
                          Text(
                            summary,
                            maxLines: 6,
                            overflow: TextOverflow.ellipsis,
                            style: body,
                          ),
                        TextButton(
                          key: const ValueKey('about_download'),
                          style: action,
                          onPressed: () => _open('download', version),
                          child: const Text('前往 GitHub 下载'),
                        ),
                      ],
                    ),
                  ),
              ],
            ),
          ),
        const SizedBox(height: 12),
        OpticalSurfaceCard(
          key: const ValueKey('about_author_card'),
          flat: true,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Semantics(
                    button: true,
                    label: '访问 $author 的 GitHub 主页',
                    child: InkWell(
                      onTap: () => _open('author'),
                      customBorder: const CircleBorder(),
                      child: ClipOval(
                        child: SizedBox.square(
                          dimension: 56,
                          child: avatar == null
                              ? placeholder
                              : Image.network(
                                  avatar,
                                  cacheWidth: 168,
                                  fit: BoxFit.cover,
                                  excludeFromSemantics: true,
                                  frameBuilder: (_, child, frame, _) =>
                                      frame == null ? placeholder : child,
                                  errorBuilder: (_, _, _) => placeholder,
                                ),
                        ),
                      ),
                    ),
                  ),
                  const SizedBox(width: 14),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text('项目作者', style: body),
                        Text(
                          author,
                          style: Theme.of(context).textTheme.titleLarge
                              ?.copyWith(
                                color: accent,
                                fontWeight: FontWeight.bold,
                              ),
                        ),
                      ],
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              link('author', '访问作者 GitHub', authorUrl),
              const Divider(height: 16),
              const OpticalSectionHeading(
                icon: Icons.code_rounded,
                title: '开源项目',
              ),
              link('project', 'Orchestella Studio', projectUrl),
            ],
          ),
        ),
      ],
    );
  }
}
