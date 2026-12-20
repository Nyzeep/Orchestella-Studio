import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../core/overlays/optical_overlays.dart';
import '../../core/theme/optical_tokens.dart';

/// Display a bounded snapshot only after a user asks for it. An engine
/// refresh unmounts this list, including any outstanding confirmation.
class DockerServiceList extends StatefulWidget {
  const DockerServiceList({
    super.key,
    required this.instanceId,
    required this.instanceName,
    required this.generation,
    required this.onBusy,
  });

  final String instanceId;
  final String instanceName;
  final String generation;
  final ValueChanged<bool> onBusy;

  @override
  State<DockerServiceList> createState() => _DockerServiceListState();
}

class _DockerServiceListState extends State<DockerServiceList> {
  static const _channel = MethodChannel('orchestella/docker_services/v1');
  List<_Container>? _rows;
  bool _truncated = false;
  String? _pending;
  String? _error;

  Future<void> _request([_Container? target]) async {
    if (_pending != null) return;
    final action = target?.action ?? 'list';
    if (target != null) {
      final start = action == 'start';
      final confirmed = await OpticalConfirmDialog.show(
        context,
        title: start ? '启动服务容器' : '停止服务容器',
        message:
            '${widget.instanceName} · ${target.name}（${target.id.substring(0, 12)}）\n'
            '${start ? '将按已有配置启动此容器，应用不会开启局域网转发。' : '依赖它的服务可能中断。10 秒内未退出时，Docker 将强制停止该容器。'}',
        confirmLabel: start ? '启动' : '停止',
        destructive: !start,
      );
      if (!mounted ||
          confirmed == null ||
          _pending != null ||
          !(_rows?.contains(target) ?? false)) {
        return;
      }
    }
    widget.onBusy(true);
    setState(() {
      _pending = switch (action) {
        'start' => '正在启动容器…',
        'stop' => '正在停止容器…',
        _ => '正在读取容器…',
      };
      _error = null;
    });
    try {
      final result = await _channel.invokeMapMethod<Object?, Object?>(action, {
        'instanceId': widget.instanceId,
        'sessionGeneration': widget.generation,
        if (target != null) 'containerId': target.id,
      });
      if (!mounted) return;
      if (result == null ||
          result['instanceId'] != widget.instanceId ||
          result['sessionGeneration'] != widget.generation) {
        throw StateError('Unexpected Docker session');
      }
      final rows = (result['containers'] as List<Object?>)
          .cast<Map<Object?, Object?>>()
          .map(_Container.new)
          .toList(growable: false);
      if (target != null) {
        final actual = rows.singleWhere((row) => row.id == target.id);
        if (actual.state != (action == 'start' ? 'running' : 'exited')) {
          throw StateError('Unconfirmed state');
        }
      }
      _rows = rows;
      _truncated = result['truncated'] == true;
    } catch (_) {
      if (!mounted) return;
      _rows = null;
      _truncated = false;
      _error = '未确认容器状态。请检查 Docker 和独立终端是否可用，再刷新容器列表。';
    } finally {
      if (mounted) {
        setState(() => _pending = null);
        widget.onBusy(false);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final rows = _rows;
    final style = Theme.of(context).textTheme.bodySmall
        ?.copyWith(color: theme.textDim);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const SizedBox(height: 8),
        ConstrainedBox(
          constraints: const BoxConstraints(minHeight: 48),
          child: OutlinedButton(
            key: const ValueKey('docker_services_list'),
            onPressed: _pending == null ? () => _request() : null,
            child: Text(
              _pending ??
                  (rows == null && _error == null ? '查看服务容器' : '刷新容器列表'),
            ),
          ),
        ),
        if (_error != null)
          Semantics(
            liveRegion: true,
            child: Text(
              _error!,
              style: style?.copyWith(color: theme.statusError),
            ),
          ),
        if (rows != null) ...[
          const SizedBox(height: 8),
          Text(
            rows.isEmpty
                ? '未找到服务容器。创建容器时添加标签 io.orchestella.service=true。'
                : _truncated
                ? '仅显示最近创建的 12 个已标记容器。'
                : '已标记的服务容器（${rows.length}）',
            style: style,
          ),
          for (final row in rows) ...[
            const Divider(),
            Text(
              row.name,
              style: Theme.of(context).textTheme.titleSmall
                  ?.copyWith(color: theme.text),
            ),
            Semantics(
              liveRegion: true,
              child: Text(
                row.description,
                style: style?.copyWith(
                  color: row.failed ? theme.statusError : theme.text,
                ),
              ),
            ),
            if (row.ports.isNotEmpty)
              Text('实例内回环端口 · ${row.ports.join('、')}', style: style),
            if (row.action != null)
              Align(
                alignment: AlignmentDirectional.centerStart,
                child: ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48),
                  child: OutlinedButton(
                    key: ValueKey('docker_service_${row.id}'),
                    onPressed: _pending == null ? () => _request(row) : null,
                    child: Text(row.action == 'start' ? '启动容器' : '停止容器'),
                  ),
                ),
              ),
          ],
          if (rows.isEmpty || rows.any((row) => !row.controllable))
            Text(
              '仅支持单一桥接网络、只读且无挂载的容器。使用用户 65534:65534、cap_drop ALL 和 no-new-privileges。发布端口须绑定 127.0.0.1，端口号至少为 1024。',
              style: style,
            ),
        ],
      ],
    );
  }
}

class _Container {
  _Container(Map<Object?, Object?> row)
    : id = row['id'] as String,
      name = row['name'] as String,
      state = row['state'] as String,
      health = row['health'] as String,
      exit = row['exitCode'] as int,
      controllable = row['controllable'] == true,
      ports = (row['ports'] as List<Object?>).cast<int>() {
    if (!RegExp(r'^[0-9a-f]{64}$').hasMatch(id)) throw const FormatException();
  }

  final String id, name, state, health;
  final int exit;
  final bool controllable;
  final List<int> ports;

  bool get failed =>
      health == 'unhealthy' ||
      state == 'dead' ||
      (state == 'exited' && exit != 0);
  String? get action => !controllable
      ? null
      : switch (state) {
          'running' => 'stop',
          'created' || 'exited' => 'start',
          _ => null,
        };

  String get description => [
    switch (state) {
      'running' => '运行中',
      'exited' => '已退出 · 退出码 $exit',
      'created' => '尚未启动',
      'restarting' => '正在重启',
      'paused' => '已暂停',
      'removing' => '正在删除',
      'dead' => '容器异常，请在终端检查',
      _ => '状态未知',
    },
    if (state == 'running' && health != 'none')
      switch (health) {
        'healthy' => '健康检查通过',
        'unhealthy' => '健康检查失败',
        _ => '健康检查中',
      },
    if (!controllable) '仅查看',
  ].join(' · ');
}
