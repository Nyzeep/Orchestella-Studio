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

class _InFlightRecoveryEntry {
  const _InFlightRecoveryEntry({
    required this.instanceId,
    required this.action,
    required this.sessionGeneration,
    required this.operationId,
    required this.lastConfirmed,
    required this.result,
  });

  final String instanceId;
  final String action;
  final String sessionGeneration;
  final String operationId;
  final _ArchRecoverySnapshot lastConfirmed;
  final Future<Map<Object?, Object?>?> result;
}

class _ArchRecoveryCardState extends State<ArchRecoveryCard>
    with WidgetsBindingObserver {
  // Process-scoped guard for mutating recovery actions prevents duplicate
  // submissions across re-entry, rotation, or background resume while a guest
  // command runs, strictly bound to instanceId + sessionGeneration + operationId.
  static final _globalInFlightActions = <String, _InFlightRecoveryEntry>{};

  _ArchRecoverySnapshot? _snapshot;
  bool _channelUnavailable = false;
  bool _hasResponded = false;
  String? _pendingAction;
  String? _error;
  bool _confirming = false;
  int _revision = 0;
  Timer? _progressTimer;
  bool _readingProgress = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    final active = _globalInFlightActions[widget.instanceId];
    if (active != null && widget.isRunning) {
      _hasResponded = true;
      _snapshot = active.lastConfirmed.asLastConfirmedInFlight(active.action);
      unawaited(
        _observeAction(
          widget.instanceId,
          _revision,
          active.sessionGeneration,
          active.operationId,
          active.result,
        ),
      );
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
      _progressTimer?.cancel();
      _snapshot = null;
      _error = null;
      _pendingAction = null;
      _channelUnavailable = false;
      final active = widget.isRunning
          ? _globalInFlightActions[widget.instanceId]
          : null;
      _hasResponded = active != null;
      if (active == null) {
        unawaited(_inspect());
      } else {
        _snapshot = active.lastConfirmed.asLastConfirmedInFlight(active.action);
        unawaited(
          _observeAction(
            widget.instanceId,
            _revision,
            active.sessionGeneration,
            active.operationId,
            active.result,
          ),
        );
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
    _progressTimer?.cancel();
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
      final parsed = _ArchRecoverySnapshot.fromMap(raw);
      setState(() {
        _hasResponded = true;
        _snapshot = parsed;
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
        _snapshot = null;
        _error = e.message ?? '只读检查失败，未对系统执行任何改动。';
      });
    } catch (_) {
      if (!mounted || rev != _revision) return;
      setState(() {
        _hasResponded = true;
        _snapshot = null;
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
        snap.operationId == null ||
        snap.sessionGeneration.isEmpty ||
        snap.inFlight ||
        _pendingAction != null ||
        _confirming ||
        _globalInFlightActions.containsKey(id) ||
        !snap.allowedActions.contains(action)) {
      return;
    }
    final expectedGen = snap.sessionGeneration;
    final expectedOpId = snap.operationId!;
    final rev = _revision;
    final (title, message, confirmLabel) = switch (action) {
      'cleanup' => (
        '仅清理残片文件',
        '仅删除事务 ${snap.shortOpId} 的 ${snap.partialFiles} 个 .part 残片，保留完整包。点击「取消」不做任何改动；确认后删除不可撤回，稍后仍可继续升级。',
        '确认清理',
      ),
      'resume' => (
        '按同一事务继续下载与升级',
        '事务 ${snap.shortOpId} 上次确认：计划内完整缓存 ${snap.plannedCachedPackages}/${snap.plannedPackages} 包。'
            '点击「取消」不做任何改动。'
            '\n\n• 可安全中止阶段：下载、残片清理与验签阶段中断后保留已验签包；'
            '\n• 不可取消阶段：进入系统安装（INSTALL_UPGRADE / INSTALL_PROBE）后不可取消，严禁强杀或强删 db.lck；若安装中断须停机从宿主外部冷备恢复。',
        '确认继续',
      ),
      'verify_backup' => (
        '只读校验升级前元数据备份',
        '将对事务 ${snap.shortOpId} 的升级前配置与元数据备份执行只读 SHA-256 校验，点击「取消」不做任何改动。',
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
    final currentSnap = _snapshot;
    if (confirmed == null ||
        rev != _revision ||
        id != widget.instanceId ||
        currentSnap == null ||
        currentSnap.sessionGeneration != expectedGen ||
        currentSnap.operationId != expectedOpId ||
        _pendingAction != null ||
        _globalInFlightActions.containsKey(id)) {
      return;
    }

    final result = archRecoveryChannel.invokeMapMethod<Object?, Object?>(
      action,
      {
        'instanceId': id,
        'sessionGeneration': expectedGen,
        'expectedOperationId': expectedOpId,
      },
    );
    _globalInFlightActions[id] = _InFlightRecoveryEntry(
      instanceId: id,
      action: action,
      sessionGeneration: expectedGen,
      operationId: expectedOpId,
      lastConfirmed: currentSnap,
      result: result,
    );
    setState(() {
      _pendingAction = action;
      _snapshot = currentSnap.asLastConfirmedInFlight(action);
      _error = null;
    });
    await _observeAction(id, rev, expectedGen, expectedOpId, result);
  }

  // An instance detail route can be replaced while the native request runs.
  // Every mount observes the original completion without posting a new action.
  Future<void> _observeAction(
    String id,
    int rev,
    String expectedGen,
    String expectedOpId,
    Future<Map<Object?, Object?>?> result,
  ) async {
    bool current() => mounted && rev == _revision && widget.instanceId == id &&
        identical(_globalInFlightActions[id]?.result, result);

    Future<void> refresh() async {
      if (!current() || _readingProgress) return;
      _readingProgress = true;
      try {
        final raw = await archRecoveryChannel.invokeMapMethod<Object?, Object?>(
          'inspect',
          {
            'instanceId': id,
            'sessionGeneration': expectedGen,
            'expectedOperationId': expectedOpId,
          },
        );
        if (!current() || raw == null || raw['instanceId'] != id ||
            raw['sessionGeneration'] != expectedGen ||
            raw['operationId'] != expectedOpId || raw['inFlight'] != true ||
            raw['activeAction'] != _globalInFlightActions[id]?.action) {
          return;
        }
        setState(() => _snapshot = _ArchRecoverySnapshot.fromMap(raw));
      } on PlatformException {
        // The original request owns the final receipt. Keep the last confirmed read.
      } on MissingPluginException {
        _progressTimer?.cancel();
      } finally {
        _readingProgress = false;
      }
    }

    _progressTimer?.cancel();
    final timer = _progressTimer = Timer.periodic(
      const Duration(seconds: 2),
      (_) => unawaited(refresh()),
    );
    try {
      final raw = await result;
      if (!mounted || rev != _revision || id != widget.instanceId) return;
      if (raw == null || raw['instanceId'] != id) {
        setState(() {
          _snapshot = null;
          _error = '操作回执异常，请先执行只读检查确认最新状态，切勿重复提交。';
        });
        return;
      }
      final parsed = _ArchRecoverySnapshot.fromMap(raw);
      if (parsed.category == 'UNSUPPORTED') {
        setState(() {
          _snapshot = parsed;
          _error = '会话状态已变化，请先执行只读检查确认最新状态。';
        });
        return;
      }
      if (parsed.sessionGeneration != expectedGen ||
          parsed.operationId != expectedOpId) {
        setState(() {
          _snapshot = null;
          _error = '回执与当前会话或事务标识不一致，已拒绝套用旧数据，请重新只读检查。';
        });
        return;
      }
      setState(() {
        _snapshot = parsed;
      });
    } on PlatformException catch (e) {
      if (!mounted || rev != _revision) return;
      setState(() {
        _snapshot = null;
        _error = e.message ?? '恢复操作未确认，请先刷新只读检查。';
      });
    } catch (_) {
      if (!mounted || rev != _revision) return;
      setState(() {
        _snapshot = null;
        _error = '恢复操作未确认，请先刷新只读检查。';
      });
    } finally {
      timer.cancel();
      if (identical(_globalInFlightActions[id]?.result, result)) {
        _globalInFlightActions.remove(id);
      }
      if (mounted && rev == _revision) {
        setState(() => _pendingAction = null);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final activeEntry = _globalInFlightActions[widget.instanceId];
    final snap = _snapshot;
    final activeAction =
        _pendingAction ??
        activeEntry?.action ??
        (snap?.inFlight == true ? snap?.activeAction : null);
    if (_channelUnavailable || !_hasResponded) {
      return const SizedBox.shrink();
    }

    final theme = OpticalTheme.of(context);
    final primaryInk = OpticalSurfaceCard.inkOnCard(context, theme.text);
    final dimInk = OpticalSurfaceCard.inkOnCard(context, theme.textDim);
    final busy = activeAction != null || _confirming || (snap?.inFlight == true);
    final isStaleInFlight =
        snap != null && (snap.inFlight || snap.staleSnapshot || activeEntry != null);
    final nonCancellableInstall =
        snap != null &&
        (snap.installStarted ||
            snap.installEverStarted ||
            snap.phaseClass == 'transaction' ||
            snap.stage == 'INSTALL_UPGRADE' ||
            snap.stage == 'INSTALL_PROBE');

    final statusColor = switch (snap?.category) {
      'DOWNLOAD_RESUMABLE' => theme.signal,
      'COMPLETED' => theme.statusRunning,
      'BACKUP_RESTORABLE' ||
      'METADATA_ONLY' ||
      'INSTALL_STATE_UNKNOWN' => theme.statusError,
      _ => theme.textDim,
    };

    return OpticalSurfaceCard(
      key: const ValueKey('arch_recovery_card'),
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Wrap(
            alignment: WrapAlignment.spaceBetween,
            crossAxisAlignment: WrapCrossAlignment.center,
            runSpacing: 4,
            children: [
              const OpticalSectionHeading(
                icon: Icons.healing_outlined,
                title: 'Arch 升级恢复',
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
            '先读取实例中的升级记录。继续升级前，请确认已在实例外保存完整冷备。',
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
                  'resume' =>
                    nonCancellableInstall
                        ? '正在安装升级（不可取消，请勿强杀或强删 db.lck）…'
                        : '正在按同一事务续跑下载、验签与升级…（完成后复查）',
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
              isStaleInFlight
                  ? '正在核对 · 上次确认：${snap.categoryTitle}'
                  : snap.categoryTitle,
              key: const ValueKey('arch_recovery_category_label'),
              style: Theme.of(context).textTheme.titleSmall?.copyWith(
                color: OpticalSurfaceCard.inkOnCard(context, statusColor),
                fontWeight: FontWeight.w700,
              ),
            ),
            if (snap.showPhaseBadge) ...[
              const SizedBox(height: 6),
              Wrap(
                spacing: 6,
                runSpacing: 4,
                children: [
                  Container(
                    key: const ValueKey('arch_recovery_phase_badge'),
                    padding: const EdgeInsets.symmetric(
                      horizontal: 8,
                      vertical: 3,
                    ),
                    decoration: BoxDecoration(
                      color: theme.surfaceRaised,
                      borderRadius: BorderRadius.circular(8),
                    ),
                    child: Text(
                      nonCancellableInstall
                          ? '安装阶段 · 不可取消'
                          : isStaleInFlight || !snap.cancellable
                          ? '正在核对阶段，请勿中止'
                          : '下载阶段 · 可安全中止',
                      style: Theme.of(context).textTheme.labelSmall?.copyWith(
                        color: OpticalSurfaceCard.inkOnCard(
                          context,
                          nonCancellableInstall ? theme.statusError : theme.signal,
                        ),
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ),
                ],
              ),
            ],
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
              key: const ValueKey('arch_recovery_progress_line'),
              label: isStaleInFlight ? '上次确认进度' : '已验证进度',
              value: snap.progressSummary(isStaleInFlight: isStaleInFlight),
            ),
            _InfoLine(
              key: const ValueKey('arch_recovery_cache_space'),
              label: '可用空间',
              value: snap.spaceSummary(),
            ),
            _InfoLine(
              label: '事务状态',
              value:
                  '${isStaleInFlight ? '上次确认阶段' : '阶段'} ${snap.localizedStage}'
                  ' · 事务 ${snap.shortOpId}'
                  '${snap.dbLockPresent ? ' · 存在 db.lck' : ''}',
            ),
            _InfoLine(
              key: const ValueKey('arch_recovery_last_refresh'),
              label: '上次刷新',
              value: snap.formattedRefreshTime,
            ),
            if (!isStaleInFlight && snap.localizedRemainingWork != null)
              _InfoLine(
                key: const ValueKey('arch_recovery_remaining_work'),
                label: isStaleInFlight ? '上次确认待处理' : '剩余工作',
                value: snap.localizedRemainingWork!,
              ),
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
                    child: const Text('校验配置与元数据'),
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
  const _InfoLine({super.key, required this.label, required this.value});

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
    required this.phaseClass,
    required this.failureReason,
    required this.recoveryAction,
    required this.installStarted,
    required this.installEverStarted,
    required this.installCompleted,
    required this.dbLockPresent,
    required this.verifiedPackages,
    required this.plannedPackages,
    required this.plannedCachedPackages,
    required this.partialFiles,
    required this.freeSpaceKib,
    required this.requiredSpaceKib,
    required this.cacheDirKib,
    required this.remainingWork,
    required this.refusalReason,
    required this.nextStep,
    required this.allowedActions,
    required this.lastActionSucceeded,
    required this.lastActionSummary,
    required this.stateUpdatedAtUtc,
    required this.refreshedAtUtc,
    required this.inFlight,
    required this.activeAction,
    required this.staleSnapshot,
    required this.cancellable,
  });

  factory _ArchRecoverySnapshot.fromMap(Map<Object?, Object?> map) =>
      _ArchRecoverySnapshot(
        instanceId: map['instanceId'] as String? ?? '',
        sessionGeneration: map['sessionGeneration'] as String? ?? '',
        category: map['category'] as String? ?? 'UNSUPPORTED',
        operationId: map['operationId'] as String?,
        stage: map['stage'] as String? ?? 'UNKNOWN',
        phaseClass: map['phaseClass'] as String? ?? 'unknown',
        failureReason: map['failureReason'] as String? ?? 'NONE',
        recoveryAction: map['recoveryAction'] as String? ?? 'NONE',
        installStarted: map['installStarted'] == true,
        installEverStarted: map['installEverStarted'] == true,
        installCompleted: map['installCompleted'] == true,
        dbLockPresent: map['dbLockPresent'] == true,
        verifiedPackages: (map['verifiedPackages'] as num?)?.toInt() ?? 0,
        plannedPackages: (map['plannedPackages'] as num?)?.toInt() ?? 0,
        plannedCachedPackages:
            (map['plannedCachedPackages'] as num?)?.toInt() ?? 0,
        partialFiles: (map['partialFiles'] as num?)?.toInt() ?? 0,
        freeSpaceKib: (map['freeSpaceKib'] as num?)?.toInt(),
        requiredSpaceKib: (map['requiredSpaceKib'] as num?)?.toInt(),
        cacheDirKib: (map['cacheDirKib'] as num?)?.toInt(),
        remainingWork: map['remainingWork'] as String? ?? 'none',
        refusalReason: map['refusalReason'] as String?,
        nextStep: map['nextStep'] as String? ?? '请先执行只读检查。',
        allowedActions:
            (map['allowedActions'] as List?)?.whereType<String>().toList() ??
            const <String>[],
        lastActionSucceeded: map['lastActionSucceeded'] as bool?,
        lastActionSummary: map['lastActionSummary'] as String?,
        stateUpdatedAtUtc: map['stateUpdatedAtUtc'] as String?,
        refreshedAtUtc: map['refreshedAtUtc'] as String?,
        inFlight: map['inFlight'] == true,
        activeAction: map['activeAction'] as String?,
        staleSnapshot: map['staleSnapshot'] == true,
        cancellable: map['cancellable'] == true,
      );

  final String instanceId;
  final String sessionGeneration;
  final String category;
  final String? operationId;
  final String stage;
  final String phaseClass;
  final String failureReason;
  final String recoveryAction;
  final bool installStarted;
  final bool installEverStarted;
  final bool installCompleted;
  final bool dbLockPresent;
  final int verifiedPackages;
  final int plannedPackages;
  final int plannedCachedPackages;
  final int partialFiles;
  final int? freeSpaceKib;
  final int? requiredSpaceKib;
  final int? cacheDirKib;
  final String remainingWork;
  final String? refusalReason;
  final String nextStep;
  final List<String> allowedActions;
  final bool? lastActionSucceeded;
  final String? lastActionSummary;
  final String? stateUpdatedAtUtc;
  final String? refreshedAtUtc;
  final bool inFlight;
  final String? activeAction;
  final bool staleSnapshot;
  final bool cancellable;

  _ArchRecoverySnapshot asLastConfirmedInFlight(String action) =>
      _ArchRecoverySnapshot(
        instanceId: instanceId,
        sessionGeneration: sessionGeneration,
        category: category,
        operationId: operationId,
        stage: stage,
        phaseClass: phaseClass,
        failureReason: failureReason,
        recoveryAction: recoveryAction,
        installStarted: installStarted,
        installEverStarted: installEverStarted,
        installCompleted: installCompleted,
        dbLockPresent: dbLockPresent,
        verifiedPackages: verifiedPackages,
        plannedPackages: plannedPackages,
        plannedCachedPackages: plannedCachedPackages,
        partialFiles: partialFiles,
        freeSpaceKib: freeSpaceKib,
        requiredSpaceKib: requiredSpaceKib,
        cacheDirKib: cacheDirKib,
        remainingWork: remainingWork,
        refusalReason: refusalReason,
        nextStep: '操作进行中，以下数值为上次确认快照；完成后将自动重新只读核对。',
        allowedActions: allowedActions,
        lastActionSucceeded: lastActionSucceeded,
        lastActionSummary: lastActionSummary,
        stateUpdatedAtUtc: stateUpdatedAtUtc,
        refreshedAtUtc: refreshedAtUtc,
        inFlight: true,
        activeAction: action,
        staleSnapshot: true,
        cancellable: false,
      );

  String get shortOpId {
    final op = operationId;
    if (op == null || op.isEmpty) return '无';
    return op.length > 12 ? op.substring(0, 12) : op;
  }

  bool get showPhaseBadge {
    if (category == 'COMPLETED' ||
        category == 'UNSUPPORTED' ||
        category == 'UNINITIALIZED') {
      return false;
    }
    return installStarted ||
        installEverStarted ||
        phaseClass == 'transaction' ||
        phaseClass == 'download' ||
        cancellable;
  }

  String get localizedStage => switch (stage) {
    'PREFLIGHT' => '预检中（PREFLIGHT）',
    'KEYRING' => '初始化密钥环（KEYRING）',
    'SYNC' => '同步仓库元数据（SYNC）',
    'PLAN' => '计算升级计划（PLAN）',
    'DOWNLOAD' => '下载阶段（DOWNLOAD）',
    'VERIFY' => '验签阶段（VERIFY）',
    'BACKUP' => '元数据备份（BACKUP）',
    'INSTALL_UPGRADE' => '系统安装升级（INSTALL_UPGRADE）',
    'INSTALL_PROBE' => '验证包安装（INSTALL_PROBE）',
    'POST_CHECK' => '后置校验（POST_CHECK）',
    'FINALIZED' => '已完成（FINALIZED）',
    'CONFIG_RESTORED' => '配置已恢复（CONFIG_RESTORED）',
    'ROLLED_BACK' => '已回滚（ROLLED_BACK）',
    'FAILED' => '已中止（FAILED）',
    'UNINITIALIZED' => '未初始化',
    'UNSUPPORTED' => '不支持',
    _ => '正在核对（$stage）',
  };

  String progressSummary({required bool isStaleInFlight}) {
    if (plannedPackages <= 0) {
      return isStaleInFlight ? '正在核对（暂无有效计划包数）' : '暂无有效计划包数（正在核对）';
    }
    final remaining = (plannedPackages - verifiedPackages).clamp(
      0,
      plannedPackages,
    );
    final base =
        '已验签 $verifiedPackages / 计划 $plannedPackages 包 · 剩余 $remaining 包'
        '（计划内完整缓存 $plannedCachedPackages · 残片 $partialFiles）';
    return isStaleInFlight ? '上次确认：$base（进行中，未核定最终计数）' : base;
  }

  String spaceSummary() {
    final parts = <String>[];
    if (freeSpaceKib != null) {
      parts.add(
        requiredSpaceKib != null
            ? '${capacityText(freeSpaceKib! * 1024, gibDecimals: 2)} / 需求 ${capacityText(requiredSpaceKib! * 1024, gibDecimals: 2)}'
            : capacityText(freeSpaceKib! * 1024, gibDecimals: 2),
      );
    } else {
      parts.add('正在核对');
    }
    if (cacheDirKib != null) {
      parts.add('缓存占用 ${capacityText(cacheDirKib! * 1024, gibDecimals: 2)}');
    }
    return parts.join(' · ');
  }

  String get formattedRefreshTime {
    final raw = refreshedAtUtc ?? stateUpdatedAtUtc;
    if (raw == null || raw.isEmpty || raw == 'unknown') {
      return '正在核对（暂无刷新时间）';
    }
    final parsed = DateTime.tryParse(raw)?.toLocal();
    if (parsed == null) return '正在核对';
    String two(int n) => n.toString().padLeft(2, '0');
    return '${two(parsed.hour)}:${two(parsed.minute)}:${two(parsed.second)}';
  }

  String? get localizedRemainingWork {
    final raw = remainingWork.trim();
    if (raw.isEmpty || raw == 'none') {
      return inFlight ? '正在核对剩余步骤' : null;
    }
    final lower = raw.toLowerCase();
    if (lower.contains('abrupt pre-install exit verified unmodified')) {
      return '已只读核验异常退出前未改系统；清理本事务残片后可同事务续跑下载（下载阶段可中止）。';
    }
    if (lower.contains('verified packages and user files preserved')) {
      return '已保留完整缓存包与用户文件；可安全续跑下载阶段。';
    }
    if (lower.contains('remove only orphaned .part')) {
      return '清理本事务遗留的 .part 残片后重新下载未完成包。';
    }
    if (lower.contains('failed to remove orphaned .part')) {
      return '残片清理失败；排查缓存目录异常前禁止继续重试。';
    }
    if (lower.contains('free disk space')) {
      return '根盘可用空间不足；释放空间后重新预检。';
    }
    if (lower.contains('do not bypass signatures')) {
      return '签名校验未通过；请检查密钥环与镜像 TLS，严禁跳过验签。';
    }
    if (lower.contains('check network/dns/tls')) {
      return '镜像不可达；请检查网络、DNS 与 TLS 后重试受信任镜像。';
    }
    if (lower.contains('refresh sync metadata')) {
      return '仓库元数据已变化；需刷新同步库并重新规划后再继续下载。';
    }
    if (lower.contains('active install transaction interrupted') ||
        lower.contains('do not replay pacman -su') ||
        lower.contains('live installed packages differ')) {
      return '已触及安装阶段或系统已变更；不可自动重试，须停机从宿主外部冷备恢复。';
    }
    if (lower.contains('db.lck') ||
        lower.contains('still active') ||
        lower.contains('pacman pid')) {
      return '检测到数据库锁或运行中进程；禁止盲目删锁，请先确认进程已退出。';
    }
    if (lower.contains('restore verified system config')) {
      return '系统配置已变更；请先核对或恢复已校验配置基线。';
    }
    if (lower.contains('in-guest metadata rollback incomplete')) {
      return '来宾元数据回滚未完成；请使用宿主侧完整冷备恢复。';
    }
    if (lower.contains('state validation failed') ||
        lower.contains('stopped read-only')) {
      return '状态校验未通过，已保持只读未改动；请先排查日志或核对宿主冷备。';
    }
    // Never surface unmapped raw English text directly to users.
    return switch (recoveryAction) {
      'RETRY_DOWNLOAD' => '已保留完整缓存包；可清理残片后继续下载阶段。',
      'FREE_DISK_SPACE' => '请先释放根盘可用空间并重新预检。',
      'CHECK_MIRROR_OR_TLS' => '请检查镜像网络、TLS 与签名校验状态。',
      'REFRESH_AND_REPLAN' => '请刷新仓库元数据并重新规划升级。',
      'INSPECT_CACHE' => '请排查缓存目录中的异常残片文件。',
      'INSPECT_LOCK_AND_PROCESS' => '请核对数据库锁与运行中进程（禁止盲目删锁）。',
      'RESTORE_BACKUP' => '已进入安装或不可续跑状态；须停机从宿主外部冷备恢复。',
      'INSPECT_STATE' => '正在只读核对状态记录，请勿盲目重试。',
      _ => inFlight ? '正在核对剩余步骤…' : '正在核对剩余步骤，请以只读检查与日志为准。',
    };
  }

  String get categoryTitle => switch (category) {
    'DOWNLOAD_RESUMABLE' => '下载可继续（同事务安全续跑）',
    'INSTALL_STATE_UNKNOWN' => '安装状态不明（已阻止自动重试）',
    'BACKUP_RESTORABLE' => '整盘冷备已核验，可停机恢复',
    'METADATA_ONLY' => '仅有配置与元数据记录，整盘冷备未核实',
    'COMPLETED' => stage == 'FINALIZED' ? '升级已完成' : '配置已恢复',
    'UNINITIALIZED' => '暂无进行中的升级事务',
    _ => '当前不支持受控恢复',
  };
}
