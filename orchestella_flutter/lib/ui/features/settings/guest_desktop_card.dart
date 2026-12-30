import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';

const _channel = MethodChannel('orchestella/guest_desktop/v1');
const _desktop = 'desktop-labwc';
const _names = {
  _desktop: 'Wayland 桌面',
  'podman': 'Podman',
  'code-server': 'code-server',
  'docker-cli': 'Docker CLI',
};

/// The host chooses the command from its own catalog. Dart sends only the ID.
Future<String?> requestToolchainDraft(String instanceId) async {
  const failed = '未能打开命令草稿，请确认实例已启动后重试。';
  try {
    final result = await _channel.invokeMapMethod<String, Object?>('DRAFT', {
      'instanceId': instanceId,
    });
    if (result == null || result['instanceId'] != instanceId) return failed;
    if (result['drafted'] == true) return null;
    return result['message'] as String? ?? failed;
  } catch (_) {
    return failed;
  }
}

/// Only the selected profile polls. A manual refresh can discover a new boot.
class GuestDesktopCard extends StatefulWidget {
  const GuestDesktopCard({
    super.key,
    required this.instanceId,
    required this.instanceName,
    this.showEditorFirst = false,
  });

  final String instanceId;
  final String instanceName;
  final bool showEditorFirst;

  @override
  State<GuestDesktopCard> createState() => _GuestDesktopCardState();
}

class _GuestDesktopCardState extends State<GuestDesktopCard>
    with WidgetsBindingObserver {
  static int _nextPage = 0;
  static const _pollDelay = Duration(milliseconds: 2500);
  int? _page;
  String? _observedBoot;
  late String _profile = widget.showEditorFirst ? 'code-server' : _desktop;
  String? _pending;
  _Status? _status;
  Timer? _timer;
  int _revision = 0;
  bool _visible = false;
  bool _confirming = false;
  bool _retrying = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    final state = WidgetsBinding.instance.lifecycleState;
    _visible = state == null || state == AppLifecycleState.resumed;
    _refresh();
  }

  void _retire() {
    _timer?.cancel();
    _revision++;
    _pending = null;
    final page = _page;
    _page = null;
    if (page != null) unawaited(_leave(page));
  }

  Future<void> _leave(int page) async {
    try {
      await _channel.invokeMethod<void>('leave', page);
    } on MissingPluginException {
      // The host was detached.
    } on PlatformException {
      // The local revision still prevents late updates.
    }
  }

  @override
  void didUpdateWidget(GuestDesktopCard oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.instanceId != widget.instanceId ||
        oldWidget.showEditorFirst != widget.showEditorFirst) {
      _retire();
      _profile = widget.showEditorFirst ? 'code-server' : _desktop;
      _observedBoot = null;
      _status = null;
      _refresh();
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _visible = state == AppLifecycleState.resumed;
    if (!_visible) {
      _retire();
    } else {
      _refresh(pinned: true);
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _retire();
    super.dispose();
  }

  void _refresh({bool pinned = false, int attempt = 0}) {
    _request('STATUS', pinned: pinned, attempt: attempt);
  }

  Future<void> _request(
    String action, {
    bool pinned = true,
    int attempt = 0,
  }) async {
    if (!_visible || _pending != null) return;
    final id = widget.instanceId;
    final boot = pinned ? _observedBoot : null;
    if (action != 'STATUS' &&
        (boot == null || _status?.boot != boot || _status?.message != null)) {
      return;
    }
    _timer?.cancel();
    final revision = ++_revision;
    setState(() => _pending = action);
    _Status result;
    try {
      final reply = await _channel.invokeMapMethod<String, Object?>(action, {
        'instanceId': id,
        'profile': _profile,
        'page': _page ??= ++_nextPage,
        'sessionGeneration': ?boot,
      });
      if (reply == null ||
          reply['instanceId'] != id ||
          reply['profile'] != _profile ||
          (boot != null &&
              reply['sessionGeneration'] != null &&
              reply['sessionGeneration'] != boot)) {
        throw const FormatException();
      }
      result = _Status.from(reply);
      if (result.message == null && (result.boot?.isEmpty ?? true)) {
        throw const FormatException();
      }
    } catch (_) {
      result = const _Status(message: '未能确认此实例的状态，请刷新后再操作。');
    }
    if (!mounted || !_visible || revision != _revision) return;
    // A failed read removes the controls but never unpins an observed session.
    if (result.boot != null && result.boot!.isNotEmpty) {
      _observedBoot = result.boot;
    }
    final retry =
        action == 'STATUS' &&
        result.retryable &&
        result.message != null &&
        result.boot != null &&
        result.boot == _observedBoot &&
        attempt < 2;
    setState(() {
      _status = result;
      _retrying = retry;
      _pending = null;
    });
    if (retry) {
      _timer = Timer(
        _pollDelay * (attempt + 1),
        () => _refresh(pinned: true, attempt: attempt + 1),
      );
    } else if (result.poll) {
      _timer = Timer(_pollDelay, () => _refresh(pinned: true));
    }
  }

  Future<void> _act(String action, String label) async {
    if (!_visible || _pending != null || _confirming) return;
    final revision = _revision;
    final name = widget.instanceName;
    final feature = _names[_profile];
    final limited = _profile == _desktop && _status?.entryLimited == true;
    final message = switch (action) {
      'INSTALL' when _profile == 'code-server' &&
          _status?.reason == 'editor-upgrade-required' =>
        '将检查 $name 中的旧版 code-server 服务配置。请先保存文件并停止服务。'
        '核对通过后仅更新受管服务单元，保留现有凭据。完成后请手动启动。',
      'INSTALL' =>
        '将在 $name 中联网安装 $feature，使用实例配置的普通 Linux 用户。请保留足够的磁盘空间。'
            '${limited ? '\n安装后仍无法在手机上打开桌面。' : ''}',
      'START' when limited =>
        '将在 $name 中启动 labwc。桌面会占用实例资源，当前不会在手机上显示。可稍后在此停止桌面。',
      'STOP' => '将停止 $name 中的 $feature。请先保存工作，相关应用可能关闭。',
      'ENABLE_OPEN' => '将在当前测试版应用进程中启用桌面入口，并打开 $name 的 Wayland 桌面。',
      _ => null,
    };
    if (message != null) {
      _timer?.cancel();
      setState(() => _confirming = true);
      final confirmed = await OpticalConfirmDialog.show(
        context,
        title: label,
        message: message,
        confirmLabel: label,
        destructive: action == 'STOP',
      );
      if (!mounted) return;
      setState(() => _confirming = false);
      if (confirmed == null || revision != _revision) return;
    }
    await _request(action);
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final status = _status;
    final busy = _pending != null || _confirming;
    final primary = OpticalSurfaceCard.inkOnCard(context, theme.text);
    final secondary = OpticalSurfaceCard.inkOnCard(context, theme.textDim);
    final description = switch (_profile) {
      _desktop when status?.message != null => null,
      _desktop when status?.entryLimited == true =>
        status?.entryBlocker ?? '可使用普通 Linux 用户管理 labwc。当前版本或显示连接不支持打开桌面。',
      _desktop => 'labwc 使用实例中的普通 Linux 用户。打开桌面前将核对画面和输入连接。',
      'podman' => '使用普通用户运行容器。启动时会验证容器和网络。',
      'docker-cli' => '仅安装和验证客户端，不包含 Docker 守护进程。',
      _ => '使用普通用户启动开发服务。请在终端查看该用户私有配置中的登录密码。',
    };
    final progress = switch (_pending) {
      'INSTALL' => '正在提交安装请求…',
      'START' => '正在提交启动请求…',
      'CANCEL' => '正在请求取消…',
      'STOP' => '正在请求停止…',
      'OPEN' || 'ENABLE_OPEN' => '正在核实桌面连接…',
      _ => null,
    };
    final choices = <String>{_desktop, ...?status?.profiles};
    final buttons = status?.labels(_profile) ?? const <String, String>{};
    return OpticalSurfaceCard(
      key: const ValueKey('guest_desktop_panel'),
      heroHighlight: true,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          OpticalSectionHeading(
            icon: _profile == _desktop
                ? Icons.desktop_windows_outlined
                : Icons.extension_outlined,
            title: _names[_profile]!,
          ),
          if (description != null) ...[
            const SizedBox(height: 8),
            Text(
              description,
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: secondary),
            ),
          ],
          const SizedBox(height: 12),
          Semantics(
            liveRegion: true,
            child: Text(
              progress ??
                  (_retrying
                      ? '暂未收到状态，正在重新查询…'
                      : status?.summary(_profile) ?? '正在读取状态…'),
              style: Theme.of(context).textTheme.bodyMedium
                  ?.copyWith(color: primary),
            ),
          ),
          if (_profile == _desktop && status?.graphicsDetail != null) ...[
            const SizedBox(height: 8),
            Text(
              status!.graphicsDetail!,
              key: const ValueKey('guest_desktop_graphics'),
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: secondary),
            ),
          ],
          if (status?.versions case final versions?)
            if (versions.contains(' · '))
              OpticalDisclosure(
                key: ValueKey('guest_versions_$_profile'),
                embedded: true,
                icon: Icons.inventory_2_outlined,
                title: '软件包版本',
                detail: versions.replaceAll(' · ', '\n'),
              )
            else
              Text(
                versions,
                style: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(color: secondary),
              ),
          const SizedBox(height: 12),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              for (final entry in buttons.entries)
                ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48),
                  child:
                      entry.key == buttons.keys.first &&
                          !{'CANCEL', 'STOP'}.contains(entry.key)
                      ? FilledButton(
                          key: ValueKey('guest_feature_${entry.key}'),
                          onPressed: busy
                              ? null
                              : () => _act(entry.key, entry.value),
                          child: Text(entry.value),
                        )
                      : OutlinedButton(
                          key: ValueKey('guest_feature_${entry.key}'),
                          onPressed: busy
                              ? null
                              : () => _act(entry.key, entry.value),
                          child: Text(entry.value),
                        ),
                ),
              OutlinedButton(
                key: const ValueKey('guest_feature_STATUS'),
                style: OutlinedButton.styleFrom(
                  minimumSize: const Size(48, 48),
                ),
                onPressed: busy ? null : _refresh,
                child: const Text('刷新状态'),
              ),
            ],
          ),
          if (_profile == _desktop &&
              (buttons.containsKey('OPEN') ||
                  buttons.containsKey('ENABLE_OPEN')))
            const OpticalDisclosure(
              key: ValueKey('guest_desktop_landscape_help'),
              embedded: true,
              icon: Icons.view_week_outlined,
              title: '横屏布局与键盘',
              detail:
                  '横屏时点侧栏的「窗口」排列应用。用默认 labwc 快捷键时，'
                  'Super + ← 或 → 可左右分屏，Alt + Tab 可切换窗口。\n'
                  '点「按键」显示虚拟按键。工具栏获得焦点后，点桌面或按 Esc 继续输入。'
                  '按 Ctrl + Alt + H 可收起或展开工具栏。',
            ),
          if (choices.length > 1 || _profile != _desktop) ...[
            const SizedBox(height: 12),
            Text(
              '切换组件',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: secondary),
            ),
            Wrap(
              spacing: 8,
              children: [
                for (final profile in choices)
                  if (profile != _profile)
                    TextButton(
                      key: ValueKey('guest_profile_$profile'),
                      style: TextButton.styleFrom(
                        minimumSize: const Size(48, 48),
                      ),
                      onPressed: busy
                          ? null
                          : () {
                              _profile = profile;
                              _status = null;
                              _refresh(pinned: true);
                            },
                      child: Text(_names[profile]!),
                    ),
              ],
            ),
          ],
        ],
      ),
    );
  }
}

class _Status {
  const _Status({
    this.state,
    this.phase,
    this.reason,
    this.boot,
    this.versions,
    this.message,
    this.changed = false,
    this.entryLimited = false,
    this.entryBlocker,
    this.graphicsDetail,
    this.retryable = false,
    this.recovery = false,
    this.actions = const [],
    this.profiles = const [],
  });

  factory _Status.from(Map<String, Object?> map) => _Status(
    state: map['state'] as String?,
    phase: map['phase'] as String?,
    reason: map['reason'] as String?,
    boot: map['sessionGeneration'] as String?,
    versions: map['versions'] as String?,
    message: map['message'] as String?,
    changed: map['changed'] == true,
    entryLimited: map['entryLimited'] == true || map['entryBlocker'] != null,
    entryBlocker: map['entryBlocker'] as String?,
    graphicsDetail: map['graphicsDetail'] as String?,
    retryable: map['retryable'] == true,
    recovery: map['recovery'] == true,
    actions:
        (map['actions'] as List?)?.whereType<String>().toList() ?? const [],
    profiles:
        (map['profiles'] as List?)
            ?.whereType<String>()
            .where(_names.containsKey)
            .toList() ??
        const [],
  );

  final String? state, phase, reason, boot, versions, message;
  final String? entryBlocker, graphicsDetail;
  final List<String> actions, profiles;
  final bool changed, entryLimited, retryable, recovery;

  bool get poll =>
      boot != null &&
      message == null &&
      (state == 'starting' || state == 'installing' || phase == 'cancelling');

  bool get _canPresent =>
      !entryLimited &&
      (state == 'ready' || state == 'awaiting-frame') &&
      (actions.contains('OPEN') || actions.contains('ENABLE_OPEN'));

  Map<String, String> labels(String profile) {
    if (boot == null || message != null) return {};
    final desktop = profile == _desktop;
    return {
      if (desktop && _canPresent && actions.contains('ENABLE_OPEN'))
        'ENABLE_OPEN': '启用并打开 QA 桌面',
      if (desktop && _canPresent && actions.contains('OPEN')) 'OPEN': '打开桌面',
      if (actions.contains('START'))
        'START': desktop
            ? '启动桌面'
            : profile == 'docker-cli'
            ? '验证客户端'
            : '启动',
      if (actions.contains('INSTALL'))
        'INSTALL': profile == 'code-server' && reason == 'editor-upgrade-required'
            ? '修复编辑器服务'
            : recovery
            ? '清理并重试安装'
            : desktop
            ? '安装 labwc'
            : '安装',
      if (actions.contains('CANCEL')) 'CANCEL': '取消任务',
      if (actions.contains('STOP')) 'STOP': desktop ? '停止桌面' : '停止',
    };
  }

  String summary(String profile) {
    if (message != null) return message!;
    final desktop = profile == _desktop;
    final detail = switch (phase) {
      'waiting-for-base' => '等待 Linux 基础环境就绪',
      'package-index' => '正在同步签名软件源',
      'packages' => '正在下载并安装软件包',
      'configuration' => '正在配置组件',
      'compositor' => '正在启动 labwc 合成器',
      'wayland-protocols' => '正在检查 Wayland 协议',
      'desktop-clients' => '正在启动桌面应用',
      'wayvnc' => '正在连接桌面显示服务',
      'verified-download' => '正在下载并校验组件',
      'verified-extract' => '正在解压已验证的组件',
      'container-run' => '正在验证容器启动',
      'container-dns-tls' => '正在检查容器网络',
      'guest-capture' => '正在检查桌面捕获',
      'stop' => desktop ? '正在停止桌面…' : '正在停止服务…',
      'cancelling' => '正在取消任务…',
      _ => null,
    };
    final text = switch (state) {
      'planned' => '尚未安装',
      'installing' => detail ?? '正在安装…',
      'starting' => detail ?? '正在启动…',
      'installed' when phase == 'stopped' => '已停止，可重新启动。',
      'installed' when phase == 'cli-verified' => '客户端已验证。',
      'installed' when desktop && entryLimited => 'labwc 已安装。',
      'installed' => desktop ? '桌面已安装，请先启动。' : '已安装',
      'awaiting-frame' when !_canPresent => 'Linux 桌面已启动，手机尚未显示画面。',
      'awaiting-frame' => '正在等待手机显示首帧。',
      'ready' when desktop && !_canPresent => 'Linux 桌面正在运行。',
      'ready' => desktop ? '桌面首帧已确认。' : '已通过运行验证。',
      'cancelled' => phase == 'cancelling' ? '正在取消任务…' : '任务已取消。',
      'failed' => '任务失败，请检查后重试。',
      _ => '状态未确认，请刷新。',
    };
    final hint = switch (reason) {
      'ordinary-user-action-required' ||
      'ordinary-user-missing' ||
      'unsafe-instance-identity' ||
      'unsafe-ordinary-user' ||
      'profile-identity-action-required' =>
        '请在终端配置实例的普通 Linux 用户并确认身份。不会改用 root 或重置密码。',
      'interrupted' => '上次安装中断，可清理残留任务并重试。',
      'editor-upgrade-required' => '旧版编辑器服务需要修复。请先停止服务，确认修复后再启动。',
      'busy' => '已有任务运行中，请稍后刷新。',
      'disk-full' => '请先清理实例的磁盘空间。',
      'package-index-failed' || 'package-install-failed' => '请检查实例网络和软件源。',
      'service-not-active' => '服务已停止，请重新启动。',
      'auth-unverified' => '认证配置未通过检查，请恢复密码认证后重试。',
      'port-conflict' || 'port-in-use' => '监听端口已被占用，请先停止冲突进程后重试。',
      _ => recovery ? '上次任务未完成，请检查后重试。' : null,
    };
    final disabled =
        desktop &&
        !entryLimited &&
        (state == 'ready' || state == 'awaiting-frame') &&
        !_canPresent;
    return [
      if (changed) '状态已变化，未执行刚才的操作。',
      text,
      ?hint,
      if (disabled) '当前版本或显示连接不支持打开桌面。可停止桌面或返回终端。',
    ].join('\n');
  }
}
