import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/glass/prism_controls.dart';
import '../../core/glass/traveling_glass_tabs.dart';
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
  // Older hosts can send exception messages through status, even after a
  // failed start. Accept only notices defined by LanSshServer.Notice.
  static const _notices = {
    '实例 SSH 已退出，局域网接入已关闭',
    '监听意外关闭，请重新检查端口',
    '实例或网络已变化，局域网接入已关闭',
    '新网络端口绑定失败，局域网接入已关闭',
    '已取消局域网 SSH 的启动',
    '局域网已断开，正在等待可信 Wi-Fi 或有线私网恢复',
    '实例异常退出，等待重启后自动恢复局域网 SSH',
    '局域网已关闭，本机临时转发清理未确认，请正常关闭实例',
    '实例已恢复，正在等待转发引擎与终端通道就绪后自动恢复 SSH',
    '实例已恢复，等待局域网重新连接后重试 SSH',
    '实例已恢复，正在等待 SSH 服务就绪后重试',
    '等待局域网重连超时，请手动重新开启局域网 SSH',
    '无法确认实例和转发通道已就绪，请核对状态后手动开启局域网 SSH',
    '自动恢复局域网 SSH 失败，请检查服务与网络后手动开启',
  };
  static const _invalidInput = {
    'account': '请填写实例里已有的普通用户名，不能使用 root',
    'port': '端口须为 1024–65535，3632 和 3633 已保留',
    'clients': '最大并发连接数须在 1–16 之间',
    'idle': '空闲超时须在 60–3600 秒之间',
    'forward': '请检查转发目标，只允许明确的本机回环地址和非保留端口',
    'subnet': '请检查子网白名单，使用局域网 IPv4 CIDR 格式',
    'key': '仅接受一行 ssh-ed25519 公钥，请勿粘贴私钥',
  };
  final _user = TextEditingController();
  final _port = TextEditingController(text: '2222');
  final _key = TextEditingController();
  final _permitOpen = TextEditingController();
  Map<Object?, Object?>? _active;
  List<Object?> _activeIds = const [];
  List<Map<Object?, Object?>> _connections = const [];
  String? _networkState;
  String? _selection;
  String? _notice;
  String? _sending;
  String? _startingToken;
  bool _expanded = false;
  bool _visible = true;
  bool _observed = false;
  bool _allowTcpForwarding = false;
  bool _autoResumeOnRestart = false;
  int _maxClients = 8;
  int _idleTimeoutMs = 600000;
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
    _permitOpen.dispose();
    super.dispose();
  }

  void _select(String? id) {
    _revision++;
    _poll?.cancel();
    setState(() {
      _selection = id;
      _active = null;
      _connections = const [];
      _networkState = null;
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
    final matched = active?['instanceId'] == _selection ? active : null;
    final rawConns = matched?['connections'] as List<Object?>? ?? const [];
    setState(() {
      _active = matched;
      _connections = rawConns.whereType<Map<Object?, Object?>>().toList(
        growable: false,
      );
      _networkState =
          (matched?['networkState'] ?? response['networkState']) as String?;
      _activeIds = response['activeIds'] as List<Object?>? ?? const [];
      final notice = response['message'];
      _notice = notice is String && _notices.contains(notice) ? notice : null;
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
    if (reason == 'docker') {
      return _chinese
          ? '无法确认账号与 Docker 管理权限隔离，SSH 未开启。请使用不在 docker 组且不能写入 Docker 套接字的普通账号。实例内有 Docker 套接字时，还需提供 setpriv。'
          : 'SSH stayed off because Docker access could not be ruled out. Use an account outside the docker group without write access to the Docker socket. The guest needs setpriv when that socket exists.';
    }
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
      final permitTargets = <String>[];
      if (_allowTcpForwarding) {
        final parts = _permitOpen.text
            .split(',')
            .map((e) => e.trim())
            .where((e) => e.isNotEmpty)
            .toList(growable: false);
        if (parts.isEmpty) {
          setState(() => _notice = '开启 TCP 转发时请填写至少一个 127.0.0.1:<端口> 目标');
          return;
        }
        final pattern = RegExp(r'^127\.0\.0\.1:([1-9][0-9]{0,4})$');
        for (final target in parts) {
          final m = pattern.firstMatch(target);
          final targetPort = m == null ? null : int.tryParse(m.group(1)!);
          if (targetPort == null ||
              targetPort < 1 ||
              targetPort > 65535 ||
              targetPort == 3632 ||
              targetPort == 3633) {
            setState(
              () => _notice = '转发目标仅允许显式 127.0.0.1:<port>（不可为 0.0.0.0 或保留端口）',
            );
            return;
          }
          if (!permitTargets.contains(target)) permitTargets.add(target);
        }
      }
      final preview = await _request('prepare', id, {
        'account': _user.text.trim(),
        'port': port,
        'publicKey': publicKey,
        'allowTcpForwarding': _allowTcpForwarding,
        'permitOpenTargets': permitTargets,
        'maxClients': _maxClients,
        'idleTimeoutMs': _idleTimeoutMs,
        'autoResumeOnRestart': _autoResumeOnRestart,
      });
      if (!mounted || rev != _revision) return;
      final token = preview['token'] as String?;
      if (token == null || preview['instanceId'] != id) {
        throw PlatformException(code: 'STALE', message: '实例已变化，请重新选择。');
      }
      final fwdWarning = _allowTcpForwarding
          ? '\n\n注意：已启用受限 TCP 转发（PermitOpen ${permitTargets.join(', ')}）。'
          : '';
      final confirmed = await OpticalConfirmDialog.show(
        context,
        title: '允许同一局域网访问？',
        message:
            '${disambiguatedInstanceLabel(instance, widget.instances)} · ${preview['account']}\n'
            '${preview['address']}:${preview['port']}\n\n'
            '同一子网的设备将能尝试连接。仅信任此公钥时开启：\n'
            '${preview['clientFingerprint']}\n\n'
            '使用独立 OpenSSH 服务，仅允许公钥登录。断网或切至蜂窝/VPN 时暂停监听，'
            '可信私网恢复或地址变更时自动重绑，实例停止时自动关闭，'
            '${_autoResumeOnRestart ? '崩溃看门狗恢复后将自动重建。' : '不会随开机恢复。'}$fwdWarning',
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
        final known = const {
          'server',
          'hostkey',
          'service',
          'docker',
        }.contains(reason);
        await _refresh(
          onFailure: known
              ? _guestPrerequisite(instance, reason: reason as String)
              : switch (e.code) {
                  'BUSY' => '局域网地址不可用或端口已被占用，请换一个端口',
                  'PERMISSION' => '系统未允许此应用访问局域网，请检查网络权限',
                  'SSH_INVALID_INPUT' when details is Map =>
                    _invalidInput[details['field']] ?? '请检查局域网 SSH 配置',
                  _ => '无法开启 SSH，请检查实例和网络后重试',
                },
          preferFailure: known || e.code == 'SSH_INVALID_INPUT',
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

  Future<void> _disconnectClient(String connectionId) async {
    final id = _selection;
    final token = _active?['token'];
    if (id == null || _sending != null) return;
    setState(() => _sending = '正在断开客户端连接…');
    try {
      final result = await _request('disconnectClient', id, {
        'connectionId': connectionId,
        'token': token,
      });
      if (mounted) {
        _display(result);
        setState(() => _notice ??= '已断开指定客户端');
      }
    } catch (_) {
      if (mounted) {
        await _refresh(onFailure: '断开客户端失败，请刷新状态');
      }
    } finally {
      if (mounted) setState(() => _sending = null);
    }
  }

  String _formatBytes(Object? raw) {
    final bytes = (raw is int ? raw : (raw as num?)?.toInt()) ?? 0;
    if (bytes < 1024) return '$bytes B';
    if (bytes < 1024 * 1024) return '${(bytes / 1024).toStringAsFixed(1)} KiB';
    return '${(bytes / (1024 * 1024)).toStringAsFixed(1)} MiB';
  }

  String _formatDuration(Object? connectedAtRaw) {
    final connectedAt =
        (connectedAtRaw is int ? connectedAtRaw : (connectedAtRaw as num?)?.toInt()) ??
        0;
    if (connectedAt <= 0) return '刚连接';
    final secs =
        ((DateTime.now().millisecondsSinceEpoch - connectedAt) ~/ 1000).clamp(
          0,
          86400 * 30,
        );
    if (secs < 60) return '${secs}s';
    if (secs < 3600) return '${secs ~/ 60}m${secs % 60}s';
    return '${secs ~/ 3600}h${(secs % 3600) ~/ 60}m';
  }

  Widget _connection(Map<Object?, Object?> active, OpticalThemeData theme) {
    final target = '${active['account']}@${active['address']}';
    final port = active['port'];
    final waitingForNetwork = _networkState == 'WAITING_FOR_NETWORK';
    final fwdEnabled = active['allowTcpForwarding'] == true;
    final permitTargets =
        (active['permitOpenTargets'] as List<Object?>? ?? const [])
            .whereType<String>()
            .toList(growable: false);
    final maxClients = active['maxClients'] ?? 8;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (waitingForNetwork) ...[
          Container(
            key: const ValueKey('lan_ssh_waiting_network_banner'),
            padding: const EdgeInsets.all(10),
            margin: const EdgeInsets.only(bottom: 8),
            decoration: BoxDecoration(
              color: theme.statusError.withValues(alpha: 0.14),
              borderRadius: BorderRadius.circular(10),
            ),
            child: Text(
              '局域网连接已断开，正在等待可用 Wi-Fi / 以太网恢复监听…',
              style: TextStyle(color: theme.statusError),
            ),
          ),
        ],
        if (_observed && active['starting'] == true)
          Text(_chinese ? '请先启动实例。' : 'Start the guest first.')
        else if (_observed) ...[
          Row(
            children: [
              Expanded(
                child: Text(
                  waitingForNetwork
                      ? '等待网络恢复 · 暂未监听'
                      : '已开启 · 仅同一子网（上限 $maxClients）',
                  style: TextStyle(
                    color: waitingForNetwork ? theme.statusError : theme.primary,
                  ),
                ),
              ),
              Container(
                key: const ValueKey('lan_ssh_forwarding_badge'),
                padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
                decoration: BoxDecoration(
                  color: (fwdEnabled ? theme.accent : theme.surfaceRaised)
                      .withValues(alpha: fwdEnabled ? 0.18 : 1.0),
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Text(
                  fwdEnabled ? 'TCP 转发受限开启' : '仅 SFTP / Shell',
                  style: Theme.of(context).textTheme.labelSmall?.copyWith(
                    color: fwdEnabled ? theme.accent : theme.textDim,
                  ),
                ),
              ),
            ],
          ),
          if (fwdEnabled && permitTargets.isNotEmpty) ...[
            const SizedBox(height: 4),
            Text(
              'PermitOpen: ${permitTargets.join(', ')}',
              style: Theme.of(context).textTheme.bodySmall?.copyWith(
                color: theme.textDim,
                fontFamily: 'monospace',
              ),
            ),
          ],
          const SizedBox(height: 8),
          SelectableText(
            '首次连接请核对主机指纹\n${active['hostFingerprint']}',
            key: const ValueKey('lan_ssh_fingerprint'),
          ),
          if (!waitingForNetwork)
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
          const SizedBox(height: 8),
          Text(
            '活跃客户端（${_connections.length} / $maxClients）',
            key: const ValueKey('lan_ssh_connections_header'),
            style: Theme.of(context).textTheme.labelMedium?.copyWith(
              color: theme.text,
              fontWeight: FontWeight.w600,
            ),
          ),
          const SizedBox(height: 4),
          if (_connections.isEmpty)
            Text(
              '暂无已连接的 SSH 客户端。',
              style: Theme.of(context).textTheme.bodySmall?.copyWith(
                color: theme.textDim,
              ),
            )
          else
            for (final conn in _connections)
              Container(
                key: ValueKey('lan_ssh_conn_${conn['id']}'),
                margin: const EdgeInsets.only(bottom: 6),
                padding: const EdgeInsets.symmetric(
                  horizontal: 10,
                  vertical: 8,
                ),
                decoration: BoxDecoration(
                  color: theme.surfaceRaised,
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            '${conn['remoteAddress']}:${conn['remotePort']}',
                            style: const TextStyle(fontFamily: 'monospace'),
                          ),
                          Text(
                            '已连接 ${_formatDuration(conn['connectedAtMillis'])} · ↑ ${_formatBytes(conn['bytesToGuest'])} · ↓ ${_formatBytes(conn['bytesFromGuest'])}',
                            style: Theme.of(context).textTheme.bodySmall
                                ?.copyWith(color: theme.textDim),
                          ),
                        ],
                      ),
                    ),
                    OutlinedButton(
                      key: ValueKey('lan_ssh_disconnect_${conn['id']}'),
                      onPressed: _sending == null && conn['id'] is String
                          ? () => _disconnectClient(conn['id'] as String)
                          : null,
                      child: const Text('断开'),
                    ),
                  ],
                ),
              ),
          const SizedBox(height: 6),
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
                '请选择未锁定的普通 Linux 账号，不能是 root、免密 sudo 用户或拥有 Docker 管理权限的账号。只有 root 时，可先在 Debian / Ubuntu 终端用 adduser 创建普通账号。',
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
                '从客户端的 ~/.ssh/id_ed25519.pub 复制公钥，切勿粘贴私钥。',
              ),
              const SizedBox(height: 12),
              Text(
                '最大并发客户端数',
                style: Theme.of(context).textTheme.labelMedium,
              ),
              const SizedBox(height: 6),
              GlassChoices<int>(
                keyPrefix: 'lan_ssh_max_clients_',
                items: const [(2, '2'), (4, '4'), (8, '8'), (16, '16')],
                value: _maxClients,
                onChanged: busy ? null : (v) => setState(() => _maxClients = v),
              ),
              const SizedBox(height: 12),
              Text(
                '空闲连接超时',
                style: Theme.of(context).textTheme.labelMedium,
              ),
              const SizedBox(height: 6),
              GlassChoices<int>(
                keyPrefix: 'lan_ssh_idle_',
                items: const [
                  (60000, '60 秒'),
                  (600000, '10 分钟'),
                  (1800000, '30 分钟'),
                  (3600000, '60 分钟'),
                ],
                value: _idleTimeoutMs,
                onChanged: busy
                    ? null
                    : (v) => setState(() => _idleTimeoutMs = v),
              ),
              const SizedBox(height: 8),
              PreferenceSwitch(
                key: const ValueKey('lan_ssh_allow_forwarding'),
                title: const Text('允许受限 TCP 隧道转发'),
                subtitle: const Text(
                  '默认关闭（DisableForwarding）。开启后仅允许下方白名单内的 127.0.0.1 目标',
                ),
                value: _allowTcpForwarding,
                onChanged: busy
                    ? null
                    : (v) => setState(() => _allowTcpForwarding = v),
              ),
              if (_allowTcpForwarding) ...[
                const SizedBox(height: 8),
                TextField(
                  key: const ValueKey('lan_ssh_permit_open'),
                  controller: _permitOpen,
                  enabled: !busy,
                  autocorrect: false,
                  enableSuggestions: false,
                  decoration: const InputDecoration(
                    labelText: 'PermitOpen 允许目标（逗号分隔）',
                    hintText: '127.0.0.1:8080, 127.0.0.1:3000',
                    border: OutlineInputBorder(),
                  ),
                ),
              ],
              PreferenceSwitch(
                key: const ValueKey('lan_ssh_auto_resume'),
                title: const Text('崩溃看门狗重启后自动恢复接入'),
                subtitle: const Text(
                  '实例异常重启后使用新随机一次性标识重新启动局域网 SSH',
                ),
                value: _autoResumeOnRestart,
                onChanged: busy
                    ? null
                    : (v) => setState(() => _autoResumeOnRestart = v),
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
