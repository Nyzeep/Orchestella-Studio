import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../shared/storage_distribution.dart';

const archRecoveryChannel = MethodChannel('orchestella/arch_recovery/v1');

/// Isolated-QA Arch Linux upgrade recovery panel.
///
/// Strictly reads live state via `inspect` before allowing any user-confirmed
/// recovery action (`cleanup`, `resume`, `verify_backup`). Reuses the guest
/// `w0207_arch_guest.sh` state machine over Android's `ArchRecoveryChannel`
/// and hides itself automatically on standard builds where the channel is absent.
class ArchRecoveryCard extends StatefulWidget {
  const ArchRecoveryCard({
    super.key,
    required this.instanceId,
    required this.instanceName,
    required this.isRunning,
  });

  final String instanceId;
  final String instanceName;
  final bool isRunning;

  @override
  State<ArchRecoveryCard> createState() => _ArchRecoveryCardState();
}

class _ArchRecoveryCardState extends State<ArchRecoveryCard>
    with WidgetsBindingObserver {
  // Process-scoped guard for mutating recovery actions prevents duplicate
  // submissions across re-entry, rotation, or background resume while a guest
  // command runs. Read-only `inspect` is guarded per-mount and on the Android
  // channel so an abandoned inspect can never wedge subsequent views.
  static final Map<String, String> _globalInFlightActions = <String, String>{};

  _ArchRecoverySnapshot? _snapshot;
  bool _channelUnavailable = false;
  bool _hasResponded = false;
  String? _pendingAction;
  String? _error;
  bool _confirming = false;
  int _revision = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    if (_globalInFlightActions.containsKey(widget.instanceId)) {
      _hasResponded = true;
    } else {
      unawaited(_inspect(fromInit: true));
    }
  }

  @override
  void didUpdateWidget(ArchRecoveryCard oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.instanceId != widget.instanceId ||
        oldWidget.isRunning != widget.isRunning) {
      _revision++;
      _snapshot = null;
      _error = null;
      _pendingAction = null;
      _channelUnavailable = false;
      _hasResponded = _globalInFlightActions.containsKey(widget.instanceId);
      if (!_hasResponded) {
        unawaited(_inspect());
      }
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed &&
        !_channelUnavailable &&
        _pendingAction == null &&
        !_confirming &&
        !_globalInFlightActions.containsKey(widget.instanceId)) {
      // Read-only refresh on resume never re-submits mutations.
      unawaited(_inspect());
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _revision++;
    super.dispose();
  }

  Future<void> _inspect({bool fromInit = false}) async {
    final id = widget.instanceId;
    if (_pendingAction != null || _globalInFlightActions.containsKey(id)) return;
    final rev = ++_revision;
    if (fromInit) {
      _pendingAction = 'inspect';
      _error = null;
    } else {
      setState(() {
        _pendingAction = 'inspect';
        _error = null;
      });
    }
    try {
      final raw = await archRecoveryChannel.invokeMapMethod<Object?, Object?>(
        'inspect',
        {'instanceId': id},
      );
      if (!mounted || rev != _revision || id != widget.instanceId) return;
      if (raw == null || raw['instanceId'] != id) {
        setState(() {
          _hasResponded = true;
          _error = '未能验证恢复状态回执，请重新执行只读检查。';
          _snapshot = null;
        });
        return;
      }
      setState(() {
        _hasResponded = true;
        _snapshot = _ArchRecoverySnapshot.fromMap(raw);
      });
    } on MissingPluginException {
      if (!mounted || rev != _revision) return;
      setState(() {
        _channelUnavailable = true;
        _snapshot = null;
      });
    } on PlatformException catch (e) {
      if (!mounted || rev != _revision) return;
      setState(() {
        _hasResponded = true;
        _error = e.message ?? '只读检查失败，未对系统执行任何改动。';
      });
    } catch (_) {
      if (!mounted || rev != _revision) return;
      setState(() {
        _hasResponded = true;
        _error = '读取 Arch 恢复状态失败，未对系统执行任何改动。';
      });
    } finally {
      if (mounted && rev == _revision) {
        setState(() => _pendingAction = null);
      }
    }
  }

  Future<void> _confirmAndRun(String action) async {
    final id = widget.instanceId;
    final snap = _snapshot;
    if (snap == null ||
        _pendingAction != null ||
        _confirming ||
        _globalInFlightActions.containsKey(id) ||
        !snap.allowedActions.contains(action)) {
      return;
    }
    final rev = _revision;
    final (title, message, confirmLabel) = switch (action) {
      'cleanup' => (
        '仅清理残片文件',
        '将仅清理属于事务 ${snap.shortOpId} 的 ${snap.partialFiles} 个 .part 残片文件，保留已验证的完整缓存包，不执行系统升级。此操作可撤回（后续可继续下载或放弃）。',
        '确认清理',
      ),
      'resume' => (
        '按同一事务继续下载与升级',
        '将复用事务 ${snap.shortOpId} 已验证的完整缓存包（计划内已缓存 ${snap.plannedCachedPackages}/${snap.plannedPackages}），清理残片并完成签名验证与升级。若发现仓库漂移或签名异常将自动中止并保留原系统。',
        '确认继续',
      ),
      'verify_backup' => (
        '只读校验升级前元数据备份',
        '将对事务 ${snap.shortOpId} 的升级前配置与元数据备份执行只读 SHA-256 校验，不会修改任何系统文件或状态。',
        '开始校验',
      ),
      _ => ('', '', ''),
    };
    if (title.isEmpty) return;

    setState(() => _confirming = true);
    final confirmed = await OpticalConfirmDialog.show(
      context,
      title: title,
      message: message,
      confirmLabel: confirmLabel,
      cancelLabel: '取消',
    );
    if (!mounted) return;
    setState(() => _confirming = false);
    if (confirmed == null ||
        rev != _revision ||
        _pendingAction != null ||
        _globalInFlightActions.containsKey(id)) {
      return;
    }

    _globalInFlightActions[id] = action;
    setState(() {
      _pendingAction = action;
      _error = null;
    });
    try {
      final raw = await archRecoveryChannel.invokeMapMethod<Object?, Object?>(
        action,
        {
          'instanceId': id,
          'sessionGeneration': snap.sessionGeneration,
          if (snap.operationId != null) 'expectedOperationId': snap.operationId,
        },
      );
      if (!mounted || rev != _revision || id != widget.instanceId) return;
      if (raw == null || raw['instanceId'] != id) {
        setState(() {
          _error = '操作回执异常，请先执行只读检查确认最新状态，切勿重复提交。';
        });
        return;
      }
      setState(() {
        _snapshot = _ArchRecoverySnapshot.fromMap(raw);
      });
    } on PlatformException catch (e) {
      if (!mounted || rev != _revision) return;
      setState(() {
        _error = e.message ?? '恢复操作未确认，请先刷新只读检查。';
      });
    } catch (_) {
      if (!mounted || rev != _revision) return;
      setState(() {
        _error = '恢复操作未确认，请先刷新只读检查。';
      });
    } finally {
      _globalInFlightActions.remove(id);
      if (mounted && rev == _revision) {
        setState(() => _pendingAction = null);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final activeAction =
        _pendingAction ?? _globalInFlightActions[widget.instanceId];
    if (_channelUnavailable ||
        (!_hasResponded && _snapshot == null && activeAction == null)) {
      return const SizedBox.shrink();
    }

    final theme = OpticalTheme.of(context);
    final primaryInk = OpticalSurfaceCard.inkOnCard(context, theme.text);
    final dimInk = OpticalSurfaceCard.inkOnCard(context, theme.textDim);
    final snap = _snapshot;
    final busy = activeAction != null || _confirming;

    final statusColor = switch (snap?.category) {
      'DOWNLOAD_RESUMABLE' => theme.signal,
      'COMPLETED' => theme.statusRunning,
      'BACKUP_RESTORABLE' || 'INSTALL_STATE_UNKNOWN' => theme.statusError,
      _ => theme.textDim,
    };

    return OpticalSurfaceCard(
      key: const ValueKey('arch_recovery_card'),
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              const Expanded(
                child: OpticalSectionHeading(
                  icon: Icons.healing_outlined,
                  title: 'Arch 升级恢复（隔离 QA）',
                ),
              ),
              Container(
                key: const ValueKey('arch_recovery_qa_badge'),
                padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
                decoration: BoxDecoration(
                  color: theme.surfaceRaised,
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Text(
                  'QA 专用 · 先只读后确认',
                  style: Theme.of(context).textTheme.labelSmall?.copyWith(
                    color: dimInk,
                    fontWeight: FontWeight.w600,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Text(
            '直连来宾真实恢复状态机（不改动标准发布版能力）。所有操作前先执行只读检查。',
            style: Theme.of(context).textTheme.bodySmall?.copyWith(color: dimInk),
          ),
          const SizedBox(height: 10),
          if (activeAction != null) ...[
            Semantics(
              liveRegion: true,
              child: Text(
                switch (activeAction) {
                  'inspect' => '正在执行只读状态检查…',
                  'cleanup' => '正在清理本事务残片文件…',
                  'resume' => '正在按同一事务续跑下载、验签与升级…',
                  'verify_backup' => '正在只读校验备份清单…',
                  _ => '正在处理…',
                },
                key: const ValueKey('arch_recovery_busy_text'),
                style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                  color: primaryInk,
                ),
              ),
            ),
            const SizedBox(height: 8),
          ],
          if (_error != null) ...[
            OpticalErrorBanner(
              key: const ValueKey('arch_recovery_error_banner'),
              message: _error!,
            ),
            const SizedBox(height: 8),
          ],
          if (snap != null) ...[
            Text(
              snap.categoryTitle,
              key: const ValueKey('arch_recovery_category_label'),
              style: Theme.of(context).textTheme.titleSmall?.copyWith(
                color: OpticalSurfaceCard.inkOnCard(context, statusColor),
                fontWeight: FontWeight.w700,
              ),
            ),
            const SizedBox(height: 6),
            if (snap.lastActionSummary != null) ...[
              if (snap.lastActionSucceeded == false)
                OpticalErrorBanner(
                  key: const ValueKey('arch_recovery_action_result'),
                  message: snap.lastActionSummary!,
                )
              else
                OpticalInfoBanner(
                  key: const ValueKey('arch_recovery_action_result'),
                  message: snap.lastActionSummary!,
                ),
              const SizedBox(height: 8),
            ],
            _InfoLine(
              label: '已验证进度',
              value:
                  '已验签 ${snap.verifiedPackages} / 计划 ${snap.plannedPackages} 包'
                  '（计划内完整缓存 ${snap.plannedCachedPackages} · 残片 ${snap.partialFiles}）',
            ),
            if (snap.freeSpaceKib != null)
              _InfoLine(
                label: '可用空间',
                value: snap.requiredSpaceKib != null
                    ? '${capacityText(snap.freeSpaceKib! * 1024, gibDecimals: 2)} / 需求 ${capacityText(snap.requiredSpaceKib! * 1024, gibDecimals: 2)}'
                    : capacityText(snap.freeSpaceKib! * 1024, gibDecimals: 2),
              ),
            _InfoLine(
              label: '事务状态',
              value:
                  '阶段 ${snap.stage} · 事务 ${snap.shortOpId}'
                  '${snap.dbLockPresent ? ' · 存在 db.lck' : ''}',
            ),
            if (snap.remainingWork.isNotEmpty && snap.remainingWork != 'none')
              _InfoLine(label: '剩余工作', value: snap.remainingWork),
            if (snap.refusalReason != null && snap.refusalReason!.isNotEmpty)
              Padding(
                padding: const EdgeInsets.only(top: 6),
                child: OpticalErrorBanner(
                  key: const ValueKey('arch_recovery_refusal_banner'),
                  message: '拒绝原因：${snap.refusalReason!}',
                ),
              ),
            Padding(
              padding: const EdgeInsets.only(top: 6),
              child: Text(
                '下一步：${snap.nextStep}',
                key: const ValueKey('arch_recovery_next_step'),
                style: Theme.of(context).textTheme.bodySmall?.copyWith(
                  color: primaryInk,
                ),
              ),
            ),
          ],
          const SizedBox(height: 12),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: OutlinedButton(
                  key: const ValueKey('arch_recovery_inspect_btn'),
                  onPressed: busy ? null : _inspect,
                  child: const Text('只读检查'),
                ),
              ),
              if (snap != null && snap.allowedActions.contains('cleanup'))
                ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48),
                  child: OutlinedButton(
                    key: const ValueKey('arch_recovery_cleanup_btn'),
                    onPressed: busy ? null : () => _confirmAndRun('cleanup'),
                    child: const Text('仅清理残片'),
                  ),
                ),
              if (snap != null && snap.allowedActions.contains('resume'))
                ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48),
                  child: FilledButton(
                    key: const ValueKey('arch_recovery_resume_btn'),
                    onPressed: busy ? null : () => _confirmAndRun('resume'),
                    child: const Text('继续下载与升级'),
                  ),
                ),
              if (snap != null && snap.allowedActions.contains('verify_backup'))
                ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48),
                  child: OutlinedButton(
                    key: const ValueKey('arch_recovery_verify_backup_btn'),
                    onPressed: busy
                        ? null
                        : () => _confirmAndRun('verify_backup'),
                    child: const Text('校验备份'),
                  ),
                ),
            ],
          ),
        ],
      ),
    );
  }
}

class _InfoLine extends StatelessWidget {
  const _InfoLine({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 2),
      child: Text(
        '$label：$value',
        style: Theme.of(context).textTheme.bodySmall?.copyWith(
          color: OpticalSurfaceCard.inkOnCard(context, theme.textDim),
        ),
      ),
    );
  }
}

class _ArchRecoverySnapshot {
  const _ArchRecoverySnapshot({
    required this.instanceId,
    required this.sessionGeneration,
    required this.category,
    required this.operationId,
    required this.stage,
    required this.dbLockPresent,
    required this.verifiedPackages,
    required this.plannedPackages,
    required this.plannedCachedPackages,
    required this.partialFiles,
    required this.freeSpaceKib,
    required this.requiredSpaceKib,
    required this.remainingWork,
    required this.refusalReason,
    required this.nextStep,
    required this.allowedActions,
    required this.lastActionSucceeded,
    required this.lastActionSummary,
  });

  factory _ArchRecoverySnapshot.fromMap(Map<Object?, Object?> map) =>
      _ArchRecoverySnapshot(
        instanceId: map['instanceId'] as String? ?? '',
        sessionGeneration: map['sessionGeneration'] as String? ?? '',
        category: map['category'] as String? ?? 'UNSUPPORTED',
        operationId: map['operationId'] as String?,
        stage: map['stage'] as String? ?? 'UNKNOWN',
        dbLockPresent: map['dbLockPresent'] == true,
        verifiedPackages: (map['verifiedPackages'] as num?)?.toInt() ?? 0,
        plannedPackages: (map['plannedPackages'] as num?)?.toInt() ?? 0,
        plannedCachedPackages:
            (map['plannedCachedPackages'] as num?)?.toInt() ?? 0,
        partialFiles: (map['partialFiles'] as num?)?.toInt() ?? 0,
        freeSpaceKib: (map['freeSpaceKib'] as num?)?.toInt(),
        requiredSpaceKib: (map['requiredSpaceKib'] as num?)?.toInt(),
        remainingWork: map['remainingWork'] as String? ?? 'none',
        refusalReason: map['refusalReason'] as String?,
        nextStep: map['nextStep'] as String? ?? '请先执行只读检查。',
        allowedActions:
            (map['allowedActions'] as List?)?.whereType<String>().toList() ??
            const <String>[],
        lastActionSucceeded: map['lastActionSucceeded'] as bool?,
        lastActionSummary: map['lastActionSummary'] as String?,
      );

  final String instanceId;
  final String sessionGeneration;
  final String category;
  final String? operationId;
  final String stage;
  final bool dbLockPresent;
  final int verifiedPackages;
  final int plannedPackages;
  final int plannedCachedPackages;
  final int partialFiles;
  final int? freeSpaceKib;
  final int? requiredSpaceKib;
  final String remainingWork;
  final String? refusalReason;
  final String nextStep;
  final List<String> allowedActions;
  final bool? lastActionSucceeded;
  final String? lastActionSummary;

  String get shortOpId {
    final op = operationId;
    if (op == null || op.isEmpty) return '无';
    return op.length > 12 ? op.substring(0, 12) : op;
  }

  String get categoryTitle => switch (category) {
    'DOWNLOAD_RESUMABLE' => '下载可继续（同事务安全续跑）',
    'INSTALL_STATE_UNKNOWN' => '安装状态不明（已阻止自动重试）',
    'BACKUP_RESTORABLE' => '备份可恢复（需按冷备流程还原）',
    'COMPLETED' => '升级已完成（幂等终态）',
    'UNINITIALIZED' => '暂无进行中的升级事务',
    _ => '当前不支持受控恢复',
  };
}
