import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';
import 'docker_service_list.dart';

/// Guest-owned jobs outlive the page. Only observe them while it is visible.
class DockerEngineCard extends StatefulWidget {
  const DockerEngineCard({
    super.key,
    required this.viewModel,
    required this.instanceId,
    required this.instanceName,
    this.hideUnsupported = false,
    this.showServiceContainers = false,
  });

  final WorkstationViewModel viewModel;
  final String instanceId;
  final String instanceName;
  final bool hideUnsupported;
  final bool showServiceContainers;

  @override
  State<DockerEngineCard> createState() => _DockerEngineCardState();
}

class _DockerEngineCardState extends State<DockerEngineCard>
    with WidgetsBindingObserver {
  static const _pollInterval = Duration(milliseconds: 2500);
  static const _retryDelays = [_pollInterval, Duration(seconds: 5)];
  DockerEngineSnapshot? _status;
  String? _lastProgress;
  bool _rechecking = false;
  Timer? _poll;
  bool _visible = true;
  DockerEngineAction? _sending;
  bool _containersBusy = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _observe();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _visible = state == AppLifecycleState.resumed;
    _poll?.cancel();
    if (_visible) _observe();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _poll?.cancel();
    super.dispose();
  }

  // Only automatic reads can schedule a recheck. Manual refresh discovers
  // the current boot; polls and retries must stay on the observed boot.
  void _observe([int attempt = 0]) {
    _request(DockerEngineAction.status, observation: attempt);
  }

  Future<void> _request(DockerEngineAction action, {int? observation}) async {
    if (_sending != null || _containersBusy || !_visible) return;
    final reading = action == DockerEngineAction.status;
    final generation = reading && observation == null
        ? null
        : _status?.sessionGeneration;
    if (!reading && generation == null) return;
    _poll?.cancel();
    setState(() => _sending = action);
    DockerEngineSnapshot result;
    try {
      result = await widget.viewModel.dockerEngine(
        widget.instanceId,
        action,
        generation,
      );
      if (result.instanceId != widget.instanceId ||
          (generation != null &&
              result.sessionGeneration != null &&
              result.sessionGeneration != generation)) {
        throw StateError('Mismatched Docker session');
      }
    } catch (_) {
      result = DockerEngineSnapshot(
        instanceId: widget.instanceId,
        state: 'unavailable',
        installed: false,
        message: '未能确认所选实例的 Docker 状态，请刷新后再操作。',
      );
    }
    if (!mounted) return;
    final ambiguous =
        reading &&
        result.state == 'unavailable' &&
        result.reason == 'features-unavailable' &&
        result.sessionGeneration != null;
    final retry =
        ambiguous &&
        observation != null &&
        observation < _retryDelays.length &&
        _visible;
    setState(() {
      _sending = null;
      _rechecking = retry;
      if (!ambiguous ||
          _status?.sessionGeneration != result.sessionGeneration) {
        _lastProgress = null;
      } else if (_status?.inProgress == true) {
        _lastProgress = _status!.description;
      }
      _status = result;
    });
    if (retry) {
      _poll = Timer(_retryDelays[observation], () => _observe(observation + 1));
    } else if (_visible && result.inProgress) {
      _poll = Timer(_pollInterval, _observe);
    }
  }

  Future<void> _act(DockerEngineAction action) async {
    final before = _status;
    if (before == null) return;
    final name = widget.instanceName;
    // The guest's verification worker stops the daemon on failure. A cold
    // boot may already have restored real workloads before the first read.
    final prompt = switch (action) {
      DockerEngineAction.start when before.active => (
        '验证运行中的 Docker',
        '$name 的 Docker 已在运行。完整验证需要联网，失败时会停止服务并中断容器。仅查看状态可用“刷新状态”。',
        '继续验证',
      ),
      DockerEngineAction.install when before.installed => (
        '修复 Docker Engine',
        '将在 $name 内停止 Docker 并联网修复软件包。正在运行的容器可能中断。',
        '修复',
      ),
      DockerEngineAction.install => (
        '安装 Docker Engine',
        '将在 $name 内联网安装软件包。请至少留出 1500 MiB 可用磁盘空间。',
        '安装',
      ),
      DockerEngineAction.stop => (
        '停止 Docker Engine',
        '将停止 $name 内的 Docker 服务，正在运行的容器可能中断。',
        '停止',
      ),
      _ => null,
    };
    if (prompt != null) {
      final confirmed = await OpticalConfirmDialog.show(
        context,
        title: prompt.$1,
        message: prompt.$2,
        confirmLabel: prompt.$3,
        destructive: before.installed,
      );
      if (!mounted || confirmed == null || !identical(before, _status)) return;
    }
    await _request(action);
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final status = _status;
    if (widget.hideUnsupported && status?.state == 'unsupported') {
      return const SizedBox.shrink();
    }
    final controls =
        status?.sessionGeneration != null && status?.state != 'unavailable';
    final canCancel =
        status != null &&
        status.inProgress &&
        status.phase != 'cancelling' &&
        status.phase != 'stop';
    final idle = status != null && !status.inProgress;
    final failed = status?.state == 'failed';
    final pending = switch (_sending) {
      DockerEngineAction.install => '正在提交安装请求…',
      DockerEngineAction.start => '正在提交启动请求…',
      DockerEngineAction.stop => '正在提交停止请求…',
      DockerEngineAction.cancel => '正在提交取消请求…',
      _ => null,
    };
    Widget button(
      DockerEngineAction action,
      String text, {
      bool primary = false,
    }) {
      final key = ValueKey('docker_${action.name}_btn');
      final tap = _sending != null || _containersBusy
          ? null
          : () => _act(action);
      return ConstrainedBox(
        constraints: const BoxConstraints(minHeight: 48),
        child: primary
            ? FilledButton(key: key, onPressed: tap, child: Text(text))
            : OutlinedButton(key: key, onPressed: tap, child: Text(text)),
      );
    }

    final card = OpticalSurfaceCard(
      key: const ValueKey('guest_docker_panel'),
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const OpticalSectionHeading(
            icon: Icons.layers_outlined,
            title: 'Docker Engine',
          ),
          const SizedBox(height: 8),
          Semantics(
            liveRegion: true,
            child: Text(
              pending ??
                  (_rechecking
                      ? '暂未收到 Docker 状态，正在重新查询…'
                      : status?.description ?? '正在查询 Docker 状态…'),
              style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                color: failed && pending == null
                    ? theme.statusError
                    : theme.text,
              ),
            ),
          ),
          if (_lastProgress case final progress?) ...[
            const SizedBox(height: 4),
            Text(
              '上次进度：$progress',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.textDim),
            ),
          ],
          if (status?.engineVersion case final version?) ...[
            const SizedBox(height: 4),
            Text(
              'docker.io $version',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.textDim),
            ),
          ],
          if (status != null && status.state != 'unsupported') ...[
            const SizedBox(height: 12),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                if (controls &&
                    idle &&
                    (!status.installed || status.needsRepair))
                  button(
                    DockerEngineAction.install,
                    status.needsRepair
                        ? '修复安装'
                        : failed
                        ? '重试安装'
                        : '安装',
                    primary: true,
                  ),
                if (controls &&
                    idle &&
                    status.installed &&
                    !status.needsRepair &&
                    status.state != 'ready')
                  button(
                    DockerEngineAction.start,
                    status.active
                        ? '完整验证'
                        : failed
                        ? '重试启动'
                        : '启动',
                    primary: !status.active,
                  ),
                if (controls &&
                    idle &&
                    status.installed &&
                    (status.state == 'ready' || failed || status.active))
                  button(DockerEngineAction.stop, '停止'),
                if (controls && canCancel)
                  button(DockerEngineAction.cancel, '取消任务'),
                button(DockerEngineAction.status, '刷新状态'),
              ],
            ),
            if (widget.showServiceContainers &&
                controls &&
                status.installed &&
                _sending == null &&
                (status.state == 'ready' || status.active))
              DockerServiceList(
                key: ValueKey(status.sessionGeneration),
                instanceId: widget.instanceId,
                instanceName: widget.instanceName,
                generation: status.sessionGeneration!,
                onBusy: (busy) => setState(() => _containersBusy = busy),
              ),
          ],
        ],
      ),
    );
    return Semantics(
      container: true,
      explicitChildNodes: true,
      identifier: 'guest_docker_panel',
      child: card,
    );
  }
}

extension on DockerEngineSnapshot {
  bool get active => state == 'installed' && phase == 'service-active';

  bool get needsRepair =>
      installed &&
      state == 'failed' &&
      const {
        'dependency-missing',
        'package-version-unsupported',
        'package-index-failed',
        'package-install-failed',
        'docker-cli-unavailable',
      }.contains(reason);

  bool get inProgress =>
      state == 'installing' ||
      state == 'starting' ||
      (state == 'cancelled' && phase == 'cancelling');

  String get description {
    if (message != null) return message!;
    if (inProgress) {
      return switch (phase) {
        'cancelling' => '正在取消任务…',
        'stop' => '正在停止 Docker 服务…',
        'waiting-for-base' => '正在等待 Linux 基础环境就绪…',
        'package-index' => '正在更新软件源索引…',
        'packages' => '正在下载并安装软件包…',
        'configuration' => '正在配置 Docker 服务…',
        'docker-daemon' => '正在检查 Docker 守护进程…',
        'container-run' => '正在验证容器启动…',
        'container-dns-tls' => '正在验证容器网络…',
        'container-volume' => '正在验证容器数据卷…',
        'container-port' => '正在验证容器端口…',
        _ => state == 'installing' ? '正在安装 Docker Engine…' : '正在启动 Docker 服务…',
      };
    }
    return switch (state) {
      'planned' => '尚未安装。安装后可在此实例中启动 Docker 服务。',
      'installed' => switch (phase) {
        'stopped' => '服务已停止。启动时会联网验证容器运行环境。',
        'service-active' => '后台服务已运行（尚未完成容器验证）。完整验证需要联网。',
        _ => '已安装。启动时会联网验证容器运行环境。',
      },
      'ready' => '服务运行中，已通过容器运行验证。',
      'cancelled' => '任务已取消。',
      'failed' => '$_failureHint（${reason ?? 'unknown'}）',
      _ => '状态未确认，请刷新后再操作。',
    };
  }

  String get _failureHint => switch (reason) {
    'interrupted' => installed ? '上次任务中断，请刷新状态再重试' : '上次任务中断，请重试安装',
    'busy' => '另一个安装任务正在运行，请稍后刷新',
    'disk-full' => '可用磁盘空间不足，请清理后重试',
    'dependency-missing' || 'docker-cli-unavailable' => '缺少 Docker 组件，请修复安装',
    'package-version-unsupported' => 'Docker 组件版本过低，请检查软件源后修复安装',
    'package-index-failed' || 'package-install-failed' => '软件包获取失败，请检查实例网络和软件源',
    'ordinary-user-action-required' ||
    'ordinary-user-missing' ||
    'unsafe-instance-identity' ||
    'unsafe-ordinary-user' ||
    'profile-identity-action-required' => '请先在终端配置实例的普通 Linux 用户',
    'docker-daemon-unavailable' => 'Docker 守护进程未就绪',
    'container-image-failed' => '无法取得固定版本的容器镜像，请检查仓库和证书',
    'container-import-failed' => '无法导入已校验的 Alpine 根文件系统',
    'input-download-failed' => '无法下载验证用的 Alpine 根文件系统，请检查实例网络',
    'input-hash-mismatch' ||
    'input-size-mismatch' ||
    'cached-input-mismatch' => 'Alpine 根文件系统校验失败，已停止验证',
    'container-run-failed' => '镜像已就绪，容器启动验证失败',
    'container-limits-failed' => '容器未应用指定的内存或进程数限制',
    'container-volume-failed' => '跨容器读写数据卷验证失败',
    'container-port-failed' => '容器本地端口映射验证失败',
    'container-network-failed' => switch (phase) {
      'container-dns' => '容器 DNS 解析失败',
      'container-tls' => '容器 HTTPS/TLS 验证失败',
      _ => '容器网络验证失败',
    },
    _ => 'Docker 任务失败',
  };
}
