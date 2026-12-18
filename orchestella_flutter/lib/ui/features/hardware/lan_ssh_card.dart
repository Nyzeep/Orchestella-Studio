import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/catalog_view.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../instances/instance_catalog.dart';

/// The server is a per-launch Android lease, not an outbound client profile.
/// Never infer exposure from a saved rule, a port field or a stale snapshot.
class LanSshCard extends StatefulWidget {
  const LanSshCard({super.key, required this.instances, this.preferredId});

  final List<InstanceSummary> instances;
  final String? preferredId;

  @override
  State<LanSshCard> createState() => _LanSshCardState();
}

class _LanSshCardState extends State<LanSshCard> with WidgetsBindingObserver {
  static const _channel = MethodChannel('orchestella/lan_ssh/v1');
  final _user = TextEditingController();
  final _port = TextEditingController(text: '2222');
  final _key = TextEditingController();
  Map<Object?, Object?>? _active;
  List<Object?> _activeIds = const [];
  String? _selection;
  String? _notice;
  String? _sending;
  String? _startingToken;
  bool _expanded = false;
  bool _visible = true;
  bool _observed = false;
  int _revision = 0;
  Timer? _poll;

  InstanceSummary? get _selected {
    final all = widget.instances;
    if (all.isEmpty) return null;
    return all.where((i) => i.id == _selection).firstOrNull ??
        all.where((i) => i.id == widget.preferredId).firstOrNull ??
        all.where((i) => i.status == InstanceStatus.running).firstOrNull ??
        all.first;
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _selection = _selected?.id;
    _refresh();
  }

  @override
  void didUpdateWidget(LanSshCard oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (_selection != _selected?.id) _select(_selected?.id);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _visible = state == AppLifecycleState.resumed;
    _poll?.cancel();
    if (_visible && _sending == null) _refresh();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _poll?.cancel();
    _key.dispose();
    _user.dispose();
    _port.dispose();
    super.dispose();
  }

  void _select(String? id) {
    _revision++;
    _poll?.cancel();
    setState(() {
      _selection = id;
      _active = null;
      _observed = false;
      _expanded = false;
      _sending = null;
      _startingToken = null;
      _notice = null;
      _key.clear();
      _user.clear();
    });
    _refresh();
  }

  Future<Map<Object?, Object?>> _request(
    String action,
    String id, [
    Map<String, Object?> args = const {},
  ]) async =>
      await _channel.invokeMapMethod<Object?, Object?>(
        action,
        <String, Object?>{'instanceId': id, ...args},
      ) ??
      const {};

  void _display(Map<Object?, Object?> response) {
    final active = response['active'] as Map<Object?, Object?>?;
    setState(() {
      _active = active?['instanceId'] == _selection ? active : null;
      _activeIds = response['activeIds'] as List<Object?>? ?? const [];
      _notice = response['message'] as String?;
      _observed = true;
    });
    _poll?.cancel();
    if (_activeIds.isNotEmpty && _visible) {
      _poll = Timer(const Duration(seconds: 4), _refresh);
    }
  }

  Future<void> _refresh({String? onFailure, bool preferFailure = false}) async {
    final id = _selection;
    if (id == null || _sending != null) return;
    final rev = ++_revision;
    try {
      final result = await _request('status', id);
      if (mounted && rev == _revision) {
        _display(result);
        if (onFailure != null &&
            _active == null &&
            (_notice == null || preferFailure)) {
          setState(() => _notice = onFailure);
        }
      }
    } catch (_) {
      if (!mounted || rev != _revision) return;
      setState(() {
        _observed = false;
        _notice = preferFailure && onFailure != null
            ? onFailure
            : '未能确认 SSH 服务状态，请刷新后重试。';
      });
    }
  }

  bool get _chinese =>
      View.of(context).platformDispatcher.locale.languageCode == 'zh';

  String _guestPrerequisite(InstanceSummary instance, {String? reason}) {
    final apt = instance.distroId == 'debian' || instance.distroId == 'ubuntu';
    final prefix = switch (reason) {
      'server' =>
        _chinese
            ? '实例内未找到 OpenSSH 服务端（sshd）。'
            : 'OpenSSH server (sshd) was not found in the guest. ',
      'hostkey' =>
        _chinese
            ? '实例内没有可用的 Ed25519 主机密钥。'
            : 'A usable Ed25519 host key was not found in the guest. ',
      'service' =>
        _chinese
            ? '实例内 OpenSSH 未就绪，请检查以下条件。'
            : 'OpenSSH is not ready in the guest. Check these prerequisites. ',
      _ => '',
    };
    if (!apt) {
      return prefix +
          (_chinese
              ? '开启前，请按实例发行版的说明准备 OpenSSH 服务端（不是客户端）和 Ed25519 主机密钥。应用不会代为安装或启动默认 SSH 服务。'
              : 'Before enabling LAN SSH, follow your guest distribution’s instructions for installing the OpenSSH server (not the client) and preparing an Ed25519 host key. The app does not install or start the default SSH service.');
    }
    if (reason == 'hostkey') {
      return prefix +
          (_chinese
              ? '如果密钥尚未生成，请在实例终端以 root 或经授权的 sudo 运行 ssh-keygen -A。若已有密钥但仍报错，请让实例管理员检查，不要删除或替换已有密钥。'
              : 'If the key has not been generated, run ssh-keygen -A in the guest terminal as root or with authorized sudo. If an existing key still fails, ask the guest administrator to check it. Do not delete or replace it.');
    }
    return prefix +
        (_chinese
            ? '在 Debian / Ubuntu 实例终端，以 root 或经授权的 sudo 运行 apt install openssh-server（仅安装客户端不够）。如果缺少 Ed25519 主机密钥，再运行 ssh-keygen -A。应用不会代为安装或启动默认 SSH 服务。'
            : 'In the Debian / Ubuntu guest terminal, run apt install openssh-server as root or with authorized sudo (the client alone is not enough). If the Ed25519 host key is missing, also run ssh-keygen -A. The app does not install or start the default SSH service.');
  }

  Future<void> _start(InstanceSummary instance) async {
    final id = instance.id;
    final rev = ++_revision;
    _poll?.cancel();
    FocusScope.of(context).unfocus();
    setState(() {
      _sending = '正在检查网络和公钥…';
      _notice = null;
    });
    try {
      final port = int.tryParse(_port.text.trim());
      if (port == null || port < 1024 || port > 65535) {
        setState(() => _notice = '请输入 1024–65535 之间的端口');
        return;
      }
      final publicKey = _key.text.trim();
      if (!publicKey.startsWith('ssh-ed25519 ') ||
          publicKey.contains('\n') ||
          publicKey.contains('PRIVATE KEY')) {
        setState(() => _notice = '只粘贴一行 ssh-ed25519 公钥，切勿粘贴私钥。');
        return;
      }
      final preview = await _request('prepare', id, {
        'account': _user.text.trim(),
        'port': port,
        'publicKey': publicKey,
      });
      if (!mounted || rev != _revision) return;
      final token = preview['token'] as String?;
      if (token == null || preview['instanceId'] != id) {
        throw PlatformException(code: 'STALE', message: '实例已变化，请重新选择。');
      }
      final confirmed = await OpticalConfirmDialog.show(
        context,
        title: '允许同一局域网访问？',
        message:
            '${disambiguatedInstanceLabel(instance, widget.instances)} · ${preview['account']}\n'
            '${preview['address']}:${preview['port']}\n\n'
            '同一子网的设备将能尝试连接。仅信任此公钥时开启：\n'
            '${preview['clientFingerprint']}\n\n'
            '使用独立 OpenSSH 服务，仅允许公钥登录。网络切换或实例停止时自动关闭，不会随开机恢复。',
        confirmLabel: '确认开启',
      );
      if (!mounted || rev != _revision || confirmed == null || !_visible) {
        await _request('cancel', id, {'token': token});
        return;
      }
      setState(() {
        _startingToken = token;
        _sending = '正在验证实例内的 OpenSSH 服务…';
      });
      final result = await _request('start', id, {
        'token': token,
        'confirmed': true,
      });
      if (!mounted || rev != _revision) return;
      _display(result);
      if (_active?['token'] != token) {
        setState(() => _notice ??= '服务未就绪，请检查网络和实例状态。');
      } else {
        _key.clear();
        _expanded = false;
      }
    } on PlatformException catch (e) {
      if (mounted && rev == _revision) {
        _finishStart();
        final details = e.details;
        final reason = e.code == 'SSH_UNAVAILABLE' && details is Map
            ? details['reason']
            : null;
        final known =
            reason == 'server' || reason == 'hostkey' || reason == 'service';
        await _refresh(
          onFailure: known
              ? _guestPrerequisite(instance, reason: reason as String)
              : e.message ?? '无法开启 SSH',
          preferFailure: known,
        );
      }
    } catch (_) {
      if (mounted && rev == _revision) {
        _finishStart();
        await _refresh(onFailure: '无法确认开启结果，请刷新状态。');
      }
    } finally {
      if (mounted && rev == _revision) _finishStart();
    }
  }

  void _finishStart() {
    setState(() {
      _startingToken = null;
      _sending = null;
    });
  }

  Future<void> _stop() async {
    final id = _selection!;
    final token = _startingToken ?? _active?['token'];
    final rev = ++_revision;
    _poll?.cancel();
    setState(() {
      _startingToken = null;
      _sending = '正在关闭局域网接入…';
    });
    try {
      final result = await _request('stop', id, {'token': token});
      if (!mounted || rev != _revision) return;
      _display(result);
    } catch (_) {
      if (mounted && rev == _revision) {
        setState(() {
          _observed = false;
          _sending = null;
          _notice = '未能确认关闭，请刷新后重试或正常关闭实例。';
        });
        await _refresh();
      }
    } finally {
      if (mounted && rev == _revision) setState(() => _sending = null);
    }
  }

  Widget _connection(Map<Object?, Object?> active, OpticalThemeData theme) {
    final target = '${active['account']}@${active['address']}';
    final port = active['port'];
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (_observed && active['starting'] == true)
          Text(_chinese ? '请先启动实例。' : 'Start the guest first.')
        else if (_observed) ...[
          Text('已开启 · 仅同一子网', style: TextStyle(color: theme.primary)),
          const SizedBox(height: 8),
          SelectableText(
            '首次连接请核对主机指纹\n${active['hostFingerprint']}',
            key: const ValueKey('lan_ssh_fingerprint'),
          ),
          for (final command in [
            ('ssh', 'ssh -p $port $target'),
            ('sftp', 'sftp -P $port $target'),
            ('scp', 'scp -P $port ./file $target:~/'),
          ])
            Row(
              children: [
                Expanded(
                  child: SelectableText(
                    command.$2,
                    style: const TextStyle(fontFamily: 'monospace'),
                  ),
                ),
                IconButton(
                  key: ValueKey('lan_ssh_copy_${command.$1}'),
                  tooltip: '复制 ${command.$1} 命令',
                  onPressed: _sending == null
                      ? () async {
                          await _refresh();
                          if (!mounted ||
                              !_observed ||
                              _active?['token'] != active['token']) {
                            return;
                          }
                          await Clipboard.setData(
                            ClipboardData(text: command.$2),
                          );
                          if (mounted) {
                            setState(() => _notice = '已复制 ${command.$1} 命令');
                          }
                        }
                      : null,
                  icon: const Icon(Icons.copy_outlined),
                ),
              ],
            ),
          Text(
            'SCP 示例里的 ./file 请换成实际文件路径。关闭服务会断开现有连接。',
            style: TextStyle(color: theme.textDim),
          ),
          const SizedBox(height: 8),
        ],
        OutlinedButton(
          key: const ValueKey('lan_ssh_stop'),
          onPressed: _sending == null ? _stop : null,
          child: const Text('关闭局域网 SSH'),
        ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final selected = _selected;
    final busy = _sending != null;
    final running = selected?.status == InstanceStatus.running;
    return OpticalSurfaceCard(
      key: const ValueKey('lan_ssh_card'),
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              const Expanded(
                child: OpticalSectionHeading(
                  icon: Icons.lan_outlined,
                  title: '局域网 SSH 服务器',
                ),
              ),
              IconButton(
                key: const ValueKey('lan_ssh_refresh'),
                onPressed: selected != null && !busy ? _refresh : null,
                tooltip: '刷新局域网 SSH 状态',
                icon: const Icon(Icons.refresh_outlined),
              ),
            ],
          ),
          if (widget.instances.length > 1)
            CatalogFilterBar(
              children: [
                for (final instance in widget.instances)
                  CatalogFilter(
                    key: ValueKey('lan_ssh_instance_${instance.id}'),
                    label:
                        '${_activeIds.contains(instance.id) ? '● ' : ''}'
                        '${disambiguatedInstanceLabel(instance, widget.instances)}',
                    selected: instance.id == _selection,
                    onTap: () {
                      if (!busy && instance.id != _selection) {
                        _select(instance.id);
                      }
                    },
                  ),
              ],
            ),
          if (_sending != null || _notice != null) ...[
            const SizedBox(height: 8),
            Semantics(
              liveRegion: true,
              child: Text(
                _sending ?? _notice!,
                key: const ValueKey('lan_ssh_notice'),
              ),
            ),
          ],
          const SizedBox(height: 8),
          if (_startingToken != null)
            OutlinedButton(
              key: const ValueKey('lan_ssh_stop'),
              onPressed: _stop,
              child: const Text('取消开启'),
            )
          else if (_active case final active?)
            _connection(active, theme)
          else if (!running)
            const Text('请先启动实例并等待 OpenSSH 初始化完成。')
          else if (_observed) ...[
            Text(
              '默认关闭。可从同一私网的电脑登录、执行命令或使用 SFTP / SCP 传输文件。',
              style: TextStyle(color: theme.textDim),
            ),
            const SizedBox(height: 8),
            if (!_expanded)
              OutlinedButton(
                key: const ValueKey('lan_ssh_configure'),
                onPressed: busy ? null : () => setState(() => _expanded = true),
                child: const Text('设置局域网接入'),
              )
            else ...[
              Text(
                _guestPrerequisite(selected!),
                key: const ValueKey('lan_ssh_prerequisite'),
              ),
              const SizedBox(height: 8),
              const Text(
                '需要已有的普通 Linux 账号，不能是 root、锁定账号或免密 sudo 用户。只有 root 时，可先在 Debian / Ubuntu 终端用 adduser 创建普通账号。',
              ),
              const SizedBox(height: 12),
              TextField(
                key: const ValueKey('lan_ssh_account'),
                controller: _user,
                enabled: !busy,
                autocorrect: false,
                enableSuggestions: false,
                decoration: const InputDecoration(
                  labelText: '实例里的普通用户名',
                  border: OutlineInputBorder(),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                key: const ValueKey('lan_ssh_port'),
                controller: _port,
                enabled: !busy,
                keyboardType: TextInputType.number,
                decoration: const InputDecoration(
                  labelText: '手机局域网端口',
                  border: OutlineInputBorder(),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                key: const ValueKey('lan_ssh_key'),
                controller: _key,
                enabled: !busy,
                autocorrect: false,
                enableSuggestions: false,
                minLines: 2,
                maxLines: 4,
                decoration: const InputDecoration(
                  labelText: '电脑上的 Ed25519 公钥',
                  hintText: 'ssh-ed25519 AAAA…',
                  border: OutlineInputBorder(),
                ),
              ),
              const SizedBox(height: 8),
              const Text(
                '从客户端的 ~/.ssh/id_ed25519.pub 复制公钥，切勿粘贴私钥。只开放 SSH 和文件传输，不转发其他端口。',
              ),
              const SizedBox(height: 8),
              FilledButton(
                key: const ValueKey('lan_ssh_prepare'),
                onPressed: busy ? null : () => _start(selected),
                child: const Text('检查接入信息'),
              ),
            ],
          ],
        ],
      ),
    );
  }
}
