import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import '../bridge/orchestella_bridge.g.dart';

typedef ProjectSummary = ({
  String name,
  String token,
  String mode,
  String state,
  bool preview,
  bool editable,
  bool pendingWriteback,
});

typedef WorkspaceStatus = ({
  ProjectSummary? project,
  TaskReceipt? artifact,
  bool editorSupported,
  bool canInspect,
  String? maintenance,
  String relay,
  String service,
});

// An idle task may still need a decision or an explicit recovery.
typedef TaskReceipt = ({String text, bool busy, bool historyOnly});

// Never display provider errors, paths or unrecognized platform fields.
const _unknownArtifact = (
  text: '成果导出状态未确认，请检查目标文件夹。',
  busy: false,
  historyOnly: false,
);

TaskReceipt? _artifactReceipt(Object? raw) {
  if (raw == null) return null;
  if (raw is! Map) return _unknownArtifact;
  final phase = raw['phase'];
  final count = raw['bytes'];
  final total = raw['total'];
  final residue = raw['residue'];
  if (count is! int ||
      total is! int ||
      count < 0 ||
      count > total ||
      total > 1 << 30 ||
      !const {'NONE', 'CHECK'}.contains(residue)) {
    return _unknownArtifact;
  }
  if (phase == 'FAILED' || phase == 'CANCELLED') {
    final detail = switch (residue) {
      'CHECK' => '请检查目标文件夹，可能留有未核验的副本。应用不会自动删除。',
      _ => '未向目标新建文件。',
    };
    final cancelled = phase == 'CANCELLED';
    return (
      text: '${cancelled ? "已取消。" : "未完成。"}$detail',
      busy: false,
      historyOnly: cancelled && residue != 'CHECK',
    );
  }
  if (residue != 'NONE') return _unknownArtifact;
  if (phase == 'COMPLETE' && count == total) {
    return (
      text: '已完整回读 $count 字节，长度和 SHA-256 一致。',
      busy: false,
      historyOnly: true,
    );
  }
  final text = switch (phase) {
    'PREPARING' => '正在核对实例和文件。',
    'WRITING' => '正在写入新文件，$count / $total 字节。',
    'VERIFYING' => '正在从头回读，$count / $total 字节。',
    'STOPPING' => '正在等待文件服务关闭。可能留有未完成的副本，结束前不能重复导出。',
    _ => null,
  };
  return text == null
      ? _unknownArtifact
      : (text: text, busy: true, historyOnly: false);
}

typedef ComponentReview = ({
  String id,
  String ticket,
  List<String> files,
  String current,
  String target,
});

/// Only session receipts live here. Project identity belongs to the host.
/// Page changes do not cancel a transfer or retry a mutation.
class WorkstationTasks extends ChangeNotifier {
  static const _channel = MethodChannel('orchestella/workstation_tasks/v1');
  Map<String, WorkspaceStatus> _states = {};
  WorkspaceStatus? status(String id) => _states[id];
  final _maintenance = <String, TaskReceipt>{};
  TaskReceipt? maintenance(String id) {
    final phase = _states[id]?.maintenance;
    return phase == null
        ? _maintenance[id]
        : (text: phase, busy: true, historyOnly: false);
  }

  TaskReceipt? install;
  String? retryDistro;
  String? opening;
  ({String id, String text})? projectIssue;
  bool _disposed = false;
  int _revision = 0;
  bool _reading = false;
  bool _sampling = false;
  bool _unavailable = false;
  ComponentReview? _review;
  int _reviewEpoch = 0;

  void _changed() {
    if (!_disposed) notifyListeners();
  }

  static ProjectSummary? _project(Object? raw) {
    if (raw is! Map || raw['name'] is! String) return null;
    return (
      name: raw['name'] as String,
      token: raw['token'] as String? ?? '',
      mode: raw['mode'] as String? ?? 'legacy',
      state: raw['state'] as String? ?? 'invalid',
      preview: raw['hasPreview'] == true,
      editable: raw['editable'] == true,
      pendingWriteback: raw['pendingWriteback'] == true,
    );
  }

  Future<void> refresh() async {
    if (_disposed || _unavailable) return;
    final revision = ++_revision;
    _reading = true;
    final next = <String, WorkspaceStatus>{};
    try {
      final rows = await _channel.invokeListMethod<Object?>('read');
      for (final item in rows ?? const []) {
        if (item is! Map || item['instanceId'] is! String) continue;
        next[item['instanceId'] as String] = (
          project: _project(item['project']),
          artifact: _artifactReceipt(item['artifact']),
          editorSupported: item['editorSupported'] == true,
          canInspect: item['canInspect'] == true,
          maintenance: item['maintenance'] as String?,
          relay: item['relay'] as String? ?? 'unknown',
          service: item['service'] as String? ?? 'unknown',
        );
      }
    } on MissingPluginException {
      _unavailable = true;
    } on PlatformException {
      // No stale project or upgrade affordances after an unreadable sample.
      next.clear();
    } finally {
      if (revision == _revision) _reading = false;
    }
    if (_disposed || revision != _revision || mapEquals(next, _states)) return;
    _states = next;
    _changed();
  }

  /// Piggyback on the host telemetry cadence. No disk reads or login probes.
  Future<void> sample(List<InstanceSummary> instances) async {
    if (_disposed || _unavailable || _reading || _sampling || _states.isEmpty) {
      return;
    }
    final running = {
      for (final guest in instances)
        if (guest.status == InstanceStatus.running) guest.id,
    };
    final ids = [
      for (final guest in instances)
        if (_states.containsKey(guest.id) &&
            (running.contains(guest.id) || _states[guest.id]?.artifact != null))
          guest.id,
    ];
    if (ids.isEmpty) return;
    final revision = _revision;
    _sampling = true;
    try {
      Map<Object?, Object?>? rows;
      try {
        rows = await _channel.invokeMapMethod('sample', ids);
      } on PlatformException {
        // Unknown is preferable to retaining an old generation's readiness.
      } on MissingPluginException {
        _unavailable = true;
      }
      if (_disposed || revision != _revision) return;
      var changed = false;
      for (final id in ids) {
        final row = rows?[id];
        final old = _states[id];
        if (old == null) continue;
        final relay = row is Map ? row['relay'] as String? : null;
        final service = row is Map ? row['service'] as String? : null;
        final next = (
          project: old.project,
          // A missed sample must not erase a cleanup warning, nor leave
          // running progress on screen indefinitely after losing the host.
          artifact: row is Map && row.containsKey('artifact')
              ? _artifactReceipt(row['artifact'])
              : old.artifact?.busy == true
              ? _unknownArtifact
              : old.artifact,
          editorSupported: old.editorSupported,
          canInspect: !running.contains(id) && old.canInspect,
          maintenance: old.maintenance,
          relay: relay ?? 'unknown',
          service: service ?? 'unknown',
        );
        if (old != next) {
          changed = true;
          _states[id] = next;
        }
      }
      if (changed) _changed();
    } finally {
      _sampling = false;
    }
  }

  Future<void> openProject(InstanceSummary guest) async {
    final id = guest.id;
    final row = status(id);
    final project = row?.project;
    if (_disposed ||
        opening != null ||
        maintenance(id)?.busy == true ||
        row?.editorSupported != true ||
        project == null ||
        project.state != 'ready' ||
        !project.editable ||
        project.token.isEmpty ||
        project.pendingWriteback ||
        !(guest.canOpenTerminal ||
            guest.status == InstanceStatus.stopped && guest.canLaunch)) {
      return;
    }
    opening = id;
    projectIssue = null;
    _changed();
    String? outcome;
    try {
      outcome = await _channel.invokeMethod<String>('openProject', {
        'instanceId': id,
        'projectToken': project.token,
        'start': guest.status == InstanceStatus.stopped,
      });
    } on PlatformException {
      // An interrupted launch can still complete. Never submit it twice.
    } on MissingPluginException {
      _unavailable = true;
    }
    if (_disposed) return;
    opening = null;
    final message = switch (outcome) {
      'opened' => null,
      'changed' => '项目或授权已变更。请在原实例的终端打开「项目目录」核对。',
      'left' => '已离开项目入口。实例就绪后可再次打开项目。',
      'unsupported' => '当前实例不支持受管编辑器，请使用终端。',
      'startFailed' => '未确认实例启动。请到实例详情检查启动状态。',
      _ => '未确认编辑器已打开。请核对实例和服务状态。',
    };
    if (message != null) projectIssue = (id: id, text: message);
    _changed();
    await refresh();
  }

  Future<void> leaveProject() async {
    final active =
        opening != null ||
        _review != null ||
        _maintenance.values.any((job) => job.busy);
    _review = null;
    _reviewEpoch++;
    if (!active || _disposed) return;
    try {
      await _channel.invokeMethod<void>('leave');
    } on PlatformException {
      // Activity pause independently invalidates foreground navigation.
    } on MissingPluginException {
      _unavailable = true;
    }
  }

  Future<CreateInstanceResultData> observeInstall(
    String distro,
    Future<CreateInstanceResultData> Function() begin,
  ) async {
    if (install?.busy == true) {
      return CreateInstanceResultData(
        requestId: 'install-busy',
        status: CommandStatus.rejected,
        errorCode: 'INSTALL_IN_PROGRESS',
        message: '已有安装任务，请先核对其结果。',
        retryable: false,
      );
    }
    retryDistro = null;
    install = (text: '$distro · 正在使用安装向导', busy: true, historyOnly: false);
    _changed();
    String? stage;
    _channel.setMethodCallHandler((call) async {
      final data = call.arguments;
      if (_disposed || call.method != 'deployment' || data is! Map) return;
      final phase = switch (data['phase']) {
        'CheckingInput' => '核验镜像',
        'Fetching' => '下载镜像',
        'Provisioning' => '准备实例',
        'Finalizing' => '写入实例',
        'Stopping' => '停止部署',
        'Failed' => '部署未完成',
        'KeptRunning' => '创建进度待确认',
        _ => null,
      };
      if (phase == null) return;
      final value = data['percent'];
      final percent = value is int && value >= 0 && value <= 100
          ? ' $value%'
          : '';
      stage = '$phase$percent';
      install = (text: '$distro · $stage', busy: true, historyOnly: false);
      _changed();
    });
    String message = '结果待核对，请查看实例列表，勿重复提交。';
    var historyOnly = false;
    try {
      final result = await begin();
      if (result.status == CommandStatus.completed) {
        message = '实例已创建';
        historyOnly = true;
      } else if (result.status == CommandStatus.rejected &&
          result.errorCode == 'INSTALL_CANCELLED') {
        message = '已退出安装向导';
        historyOnly = true;
      } else if (result.retryable && result.createdInstanceId == null) {
        message = '部署未完成，请回到向导核对镜像和配置。';
        retryDistro = distro;
      }
      return result;
    } finally {
      if (!_disposed) _channel.setMethodCallHandler(null);
      final last = stage == null ? '' : '\n上次进度 · $stage';
      install = (
        text: '$distro · $message$last',
        busy: false,
        historyOnly: historyOnly,
      );
      _changed();
    }
  }

  /// A review ticket belongs to one native inspection and one confirmation.
  Future<ComponentReview?> components(
    String id, {
    ComponentReview? review,
  }) async {
    if (_disposed ||
        status(id)?.canInspect != true ||
        _maintenance.values.any((job) => job.busy) ||
        opening == id ||
        review != null && (review.id != id || review != _review)) {
      return null;
    }
    _review = null;
    final epoch = ++_reviewEpoch;
    _maintenance[id] = (
      text: review == null ? '正在检查组件' : '正在更新并验证副本',
      busy: true,
      historyOnly: false,
    );
    _changed();
    var message = '未确认结果，请重新检查组件，勿重复更新。';
    var historyOnly = false;
    try {
      final result = await _channel.invokeMapMethod<String, Object?>(
        review == null ? 'inspect' : 'apply',
        {'instanceId': id, if (review != null) 'ticket': review.ticket},
      );
      if (result == null || result['instanceId'] != id) return null;
      final state = result['state'];
      if (state == 'AVAILABLE' && review == null) {
        final ticket = result['ticket'] as String?;
        if (ticket == null || ticket.isEmpty || epoch != _reviewEpoch) {
          return null;
        }
        message = '发现组件更新。应用前请确认已备份。';
        return _review = (
          id: id,
          ticket: ticket,
          files: (result['files'] as List).cast<String>(),
          current: result['current'] as String,
          target: result['target'] as String,
        );
      }
      if (state == 'CURRENT' && review == null) {
        message = '受管功能文件、权限和版本记录均与当前应用一致。';
        historyOnly = true;
      } else if (state == 'APPLIED' && review != null ||
          const {'UNSUPPORTED', 'BLOCKED', 'FAILED'}.contains(state)) {
        final detail = result['message'] as String?;
        if (detail != null && detail.trim().isNotEmpty) {
          message = detail;
          historyOnly = state == 'APPLIED';
        }
      }
    } on PlatformException {
      // Never include exception details, a token or a path in the receipt.
    } on MissingPluginException {
      _unavailable = true;
    } finally {
      _maintenance[id] = (text: message, busy: false, historyOnly: historyOnly);
      _changed();
      await refresh();
    }
    return null;
  }

  @override
  void dispose() {
    if (install?.busy == true) _channel.setMethodCallHandler(null);
    _disposed = true;
    super.dispose();
  }
}
