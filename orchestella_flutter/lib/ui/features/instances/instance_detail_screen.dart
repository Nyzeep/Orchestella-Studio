import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../../data/services/secondary_page_service.dart';
import '../../../data/services/workspace_bridge_service.dart'
    show workspaceFailureMessage;
import '../../../data/repositories/workspace_repository.dart'
    show CommandFeedback, CommandFeedbackPhase;
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/glass/prism_controls.dart';
import '../../core/glass/traveling_glass_tabs.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/catalog_view.dart';
import '../shared/backup_banner.dart';
import '../workstation/widgets/project_tasks.dart';
import '../shared/capacity_row.dart';
import '../shared/lan_port_forward.dart';
import '../shared/server_access.dart';
import '../shared/storage_distribution.dart';
import '../shared/session_commands.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../hardware/lan_ssh_card.dart';
import '../settings/docker_engine_card.dart';
import '../workstation/workstation_view_model.dart';
import 'instance_catalog.dart';
import 'arch_recovery_card.dart';
import 'guest_login_dialog.dart';

enum _DetailSection { overview, hardware, network, diagnostics }

/// Instance-specific lifecycle, hardware quotas, connections and diagnostics.
class InstanceDetailScreen extends StatefulWidget {
  const InstanceDetailScreen({
    super.key,
    required this.instanceId,
    required this.viewModel,
    required this.onClose,
    this.openOnServices = false,
    this.onOpenLogs,
    this.onOpenGuestFeatures,
    this.onOpenCompat,
  });

  final String instanceId;
  final WorkstationViewModel viewModel;
  final VoidCallback onClose;
  final bool openOnServices;
  final VoidCallback? onOpenLogs;
  final VoidCallback? onOpenGuestFeatures;
  final VoidCallback? onOpenCompat;

  @override
  State<InstanceDetailScreen> createState() => _InstanceDetailScreenState();
}

class _InstanceDetailScreenState extends State<InstanceDetailScreen>
    with WidgetsBindingObserver {
  late _DetailSection _section = widget.openOnServices
      ? _DetailSection.network
      : _DetailSection.overview;
  InstanceDetailData? _detail;
  HostHardwareInfoData? _hostInfo;
  List<PortForwardRuleData> _portRules = const <PortForwardRuleData>[];
  bool _loading = true;
  String? _statusMessage;
  bool _statusIsError = false;
  CommandFeedback? _power;
  Object _backupOwner = Object();
  int _loadEpoch = 0;
  (InstanceSummary?, PendingCommandInfo?)? _observedLifecycle;

  // Hardware editor draft state
  int _draftCpu = 2;
  int _draftRamMb = 2048;
  int _draftDiskGb = 8;
  bool _draftGpu = false;
  Map<String, dynamic>? _graphics;
  int _graphicsEpoch = 0;
  bool _savingHardware = false;

  // Port forward add form state
  final TextEditingController _hostPortCtrl = TextEditingController();
  final TextEditingController _guestPortCtrl = TextEditingController();
  final TextEditingController _pfDescCtrl = TextEditingController();
  // In a short IME viewport reserve more of the caret margin above the
  // editor for its floating label, while keeping the bottom border visible.
  static const _portScrollPadding = EdgeInsets.fromLTRB(20, 32, 20, 10);
  PortProtocolValue _pfProtocol = PortProtocolValue.tcp;
  String _pfBindAddress = '127.0.0.1';

  @override
  void initState() {
    super.initState();
    _power = widget.viewModel.powerFor(widget.instanceId);
    _observedLifecycle = _workspaceLifecycle;
    widget.viewModel.addListener(_workspaceChanged);
    WidgetsBinding.instance.addObserver(this);
    unawaited(_loadAll());
  }

  (InstanceSummary?, PendingCommandInfo?) get _workspaceLifecycle {
    final snapshot = widget.viewModel.snapshot;
    final pending = snapshot?.pendingCommand;
    return (
      snapshot?.instances
          .where((item) => item.id == widget.instanceId)
          .firstOrNull,
      pending?.instanceId == widget.instanceId ? pending : null,
    );
  }

  void _workspaceChanged() {
    final power = widget.viewModel.powerFor(widget.instanceId);
    if (!identical(power, _power)) setState(() => _power = power);
    final next = _workspaceLifecycle;
    if (next == _observedLifecycle) return;
    _observedLifecycle = next;
    unawaited(_loadAll(background: true));
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      // Native terminal sits above this Flutter route without disposing it.
      unawaited(_loadAll(background: true));
    }
  }

  @override
  void didUpdateWidget(InstanceDetailScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.viewModel == widget.viewModel &&
        oldWidget.instanceId == widget.instanceId) {
      return;
    }
    oldWidget.viewModel.removeListener(_workspaceChanged);
    _backupOwner = Object();
    widget.viewModel.addListener(_workspaceChanged);
    _observedLifecycle = _workspaceLifecycle;
    _detail = null;
    _graphics = null;
    _graphicsEpoch++;
    _hostInfo = null;
    _portRules = const [];
    _statusMessage = null;
    _power = widget.viewModel.powerFor(widget.instanceId);
    _savingHardware = false;
    _loading = true;
    unawaited(_loadAll());
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    widget.viewModel.removeListener(_workspaceChanged);
    _hostPortCtrl.dispose();
    _guestPortCtrl.dispose();
    _pfDescCtrl.dispose();
    super.dispose();
  }

  Future<void> _loadAll({bool background = false}) async {
    if (!mounted) return;
    final epoch = ++_loadEpoch;
    final vm = widget.viewModel;
    final id = widget.instanceId;
    final cachedHostInfo = _hostInfo;
    try {
      final results = await Future.wait([
        vm.getInstanceDetail(id),
        if (!background || cachedHostInfo == null)
          vm.getHostHardwareInfo()
        else
          Future.value(cachedHostInfo),
        vm.listPortForwards(id),
      ]);
      if (!mounted || epoch != _loadEpoch) return;
      final detail = results[0] as InstanceDetailData?;
      final hostInfo = results[1] as HostHardwareInfoData;
      final rules = results[2] as List<PortForwardRuleData>;
      final oldDetail = _detail;
      final editedHardware =
          oldDetail != null &&
          (_draftCpu != oldDetail.summary.cpuCores ||
              _draftRamMb != oldDetail.summary.ramMb ||
              _draftDiskGb != oldDetail.summary.diskGb ||
              _draftGpu != oldDetail.gpuAccelerationEnabled);
      setState(() {
        _detail = detail?.summary.id == id ? detail : null;
        _hostInfo = hostInfo;
        _portRules = rules;
        if (detail != null && (!background || !editedHardware)) {
          _draftCpu = detail.summary.cpuCores;
          _draftRamMb = detail.summary.ramMb;
          _draftDiskGb = detail.summary.diskGb;
          _draftGpu = detail.gpuAccelerationEnabled;
        }
        _loading = false;
      });
      if (_section == _DetailSection.hardware) unawaited(_readGraphics());
    } catch (e) {
      if (!mounted || epoch != _loadEpoch) return;
      setState(() {
        _loading = false;
        if (!background || _detail == null) {
          _statusMessage = workspaceFailureMessage('读取实例详情失败', e);
          _statusIsError = true;
        }
      });
    }
  }

  bool _isViewing(WorkstationViewModel vm, String id) =>
      mounted && identical(widget.viewModel, vm) && widget.instanceId == id;

  Future<void> _readGraphics() async {
    final id = widget.instanceId;
    final epoch = ++_graphicsEpoch;
    setState(() => _graphics = null);
    Map<String, dynamic>? result;
    try {
      result = await secondaryPages.invokeMapMethod<String, dynamic>(
        'hardware.gpu',
        id,
      );
    } on Exception {
      // Unknown capability must not enable an unverified backend.
    }
    if (!mounted || epoch != _graphicsEpoch || id != widget.instanceId) return;
    setState(() {
      _graphics = result?['id'] == id ? result : const {};
    });
  }

  void _setFeedback(String message, {bool isError = false}) {
    if (!mounted) return;
    setState(() {
      _statusMessage = message;
      _statusIsError = isError;
    });
  }

  Future<void> _saveHardware() async {
    final vm = widget.viewModel;
    final id = widget.instanceId;
    setState(() => _savingHardware = true);
    final res = await vm.updateInstanceHardware(
      instanceId: id,
      cpuCores: _draftCpu,
      ramMb: _draftRamMb,
      diskGb: _draftDiskGb,
      gpuAccelerationEnabled: switch (_graphics?['available']) {
        true => _draftGpu,
        false => false,
        _ => _detail?.gpuAccelerationEnabled ?? false,
      },
    );
    if (!_isViewing(vm, id)) return;
    setState(() => _savingHardware = false);
    _setFeedback(
      res.message ?? '硬件配额已处理',
      isError: res.status != CommandStatus.completed,
    );
    if (res.status == CommandStatus.completed) {
      await _loadAll();
    }
  }

  Future<void> _copySshCommand(String displayed) async {
    final vm = widget.viewModel;
    final id = widget.instanceId;
    final epoch = _loadEpoch;
    try {
      final (detail, rules) = await (
        vm.getInstanceDetail(id),
        vm.listPortForwards(id),
      ).wait;
      if (!_isViewing(vm, id) ||
          _section != _DetailSection.network ||
          epoch != _loadEpoch) {
        return;
      }
      if (detail == null ||
          detail.summary.id != id ||
          localSshAccess(detail, rules).command != displayed) {
        _setFeedback('SSH 转发已变化，请复查后再复制。', isError: true);
        await _loadAll(background: true);
        return;
      }
      await Clipboard.setData(ClipboardData(text: displayed));
      if (_isViewing(vm, id)) _setFeedback('已复制 SSH 命令');
    } catch (_) {
      // Record.wait wraps either failed read in ParallelWaitError.
      if (_isViewing(vm, id) &&
          _section == _DetailSection.network &&
          epoch == _loadEpoch) {
        _setFeedback('未能核对或复制 SSH 命令，请刷新监听状态。', isError: true);
      }
    }
  }

  Future<void> _addPortForward() async {
    final hostPort = int.tryParse(_hostPortCtrl.text.trim()) ?? -1;
    final guestPort = int.tryParse(_guestPortCtrl.text.trim()) ?? -1;
    final vm = widget.viewModel;
    final id = widget.instanceId;
    final isLan = _pfBindAddress == lanPortScope;
    if (isLan) {
      final confirmed = await confirmLanForward(context, _pfProtocol, hostPort, guestPort);
      if (!_isViewing(vm, id) || !confirmed) return;
    }
    final res = await vm.addPortForward(
      instanceId: id,
      protocol: _pfProtocol,
      hostPort: hostPort,
      guestPort: guestPort,
      description: _pfDescCtrl.text.trim(),
      bindAddress: _pfBindAddress,
      allowLanExposure: isLan,
    );
    if (!_isViewing(vm, id)) return;
    _setFeedback(
      res.message ?? '端口转发已处理',
      isError: res.status != CommandStatus.completed,
    );
    if (res.status == CommandStatus.completed) {
      _hostPortCtrl.clear();
      _guestPortCtrl.clear();
      _pfDescCtrl.clear();
      _pfBindAddress = '127.0.0.1';
      await _loadAll();
    }
  }

  bool get _maintaining =>
      widget.viewModel.tasks.maintenance(widget.instanceId)?.busy == true;

  Future<void> _confirmDelete() async {
    final detail = _detail;
    if (detail == null) return;
    final vm = widget.viewModel;
    final id = widget.instanceId;
    final workspaceStatus = _workspaceLifecycle.$1?.status;
    if (!detail.canDelete ||
        workspaceStatus == InstanceStatus.running ||
        workspaceStatus == InstanceStatus.preparing ||
        workspaceStatus == InstanceStatus.stopping) {
      _setFeedback('请先彻底关机后再删除该实例', isError: true);
      return;
    }
    final phrase = await OpticalConfirmDialog.show(
      context,
      title: '永久删除实例',
      message:
          '将永久删除「${disambiguatedInstanceLabel(detail.summary, vm.snapshot?.instances ?? const [])}」'
          '（ID：$id）的实例记录、系统盘、盘内个人文件及组件更新回退卷，无法撤销。请先核对独立备份。',
      confirmLabel: '确认删除',
      destructive: true,
      requiredPhrase: '确认删除',
    );
    if (phrase == null || !_isViewing(vm, id) || _maintaining) return;
    final res = await vm.deleteInstanceById(id, confirmPhrase: phrase);
    if (!_isViewing(vm, id)) return;
    if (res.status != CommandStatus.completed) {
      _setFeedback(res.message ?? '删除失败', isError: true);
    }
  }

  bool _isSparseUmlVolume(InstanceDetailData detail) =>
      detail.summary.engineId == 'user_mode_kernel' &&
      detail.rootVolumeFormat.contains('显式声明');

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final detail = _detail;
    final power = _power;

    final header = OpticalPageBar(
      backKey: const ValueKey('instance_detail_back_btn'),
      onBack: widget.onClose,
      title: detail?.summary.name ?? '实例详情',
      backLabel: widget.openOnServices ? '返回工作站' : '返回实例列表',
      subtitle: detail == null
          ? null
          : '${detail.summary.hostname} · ${detail.summary.engineLabel}',
      leading: detail == null
          ? null
          : DistroEmblemBadge(
              distroId: detail.summary.distroId,
              boxSize: 36,
              iconSize: 28,
              emphasized: true,
            ),
      bottom: CatalogFilterBar(
        children: [
          for (final tab in const [
            (_DetailSection.overview, '概览', 'overview'),
            (_DetailSection.hardware, '配额', 'hardware'),
            (_DetailSection.network, '服务与端口', 'network'),
            (_DetailSection.diagnostics, '诊断', 'diagnostics'),
          ])
            CatalogFilter(
              key: ValueKey('detail_tab_${tab.$3}'),
              label: tab.$2,
              selected: _section == tab.$1,
              onTap: () {
                setState(() => _section = tab.$1);
                if (_section == _DetailSection.hardware) {
                  unawaited(_readGraphics());
                }
              },
            ),
        ],
      ),
    );
    final body = _loading
        ? const Padding(
            padding: EdgeInsets.all(24),
            child: Center(child: prism.ActivityIndicator(semanticLabel: '加载中')),
          )
        : detail == null
        ? OpticalEmptyState(
            iconAsset: OrchestellaIconAssets.icSymWarning,
            title: '未找到指定实例',
            description: '实例可能已被删除或存储路径不可用。',
            actionLabel: '返回',
            onAction: widget.onClose,
          )
        : Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 880),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  if (_statusMessage != null) ...[
                    if (_statusIsError)
                      OpticalErrorBanner(
                        key: ValueKey(
                          power == null
                              ? 'detail_error_banner'
                              : 'detail_read_error',
                        ),
                        message: _statusMessage!,
                        onDismiss: () => setState(() => _statusMessage = null),
                      )
                    else
                      OpticalInfoBanner(
                        key: ValueKey(
                          power == null
                              ? 'detail_info_banner'
                              : 'detail_read_info',
                        ),
                        message: _statusMessage!,
                      ),
                    const SizedBox(height: 12),
                  ],
                  _buildHeaderActionCard(detail, theme),
                  const SizedBox(height: 12),
                  BackupBanner(
                    vm: widget.viewModel,
                    owner: _backupOwner,
                    instanceId: widget.instanceId,
                  ),
                  InstanceTasks(
                    vm: widget.viewModel,
                    guest: _workspaceLifecycle.$1 ?? detail.summary,
                  ),
                  switch (_section) {
                    _DetailSection.overview => _buildOverviewSection(
                      detail,
                      theme,
                    ),
                    _DetailSection.hardware => _buildHardwareSection(
                      detail,
                      theme,
                    ),
                    _DetailSection.network => _buildNetworkSection(
                      detail,
                      theme,
                    ),
                    _DetailSection.diagnostics => _buildDiagnosticsSection(
                      detail,
                      theme,
                    ),
                  },
                ],
              ),
            ),
          );
    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) widget.onClose();
      },
      child: Stack(
        fit: StackFit.expand,
        children: [
          OpticalWorkbenchBackdrop(
            mode: widget.viewModel.backdropMode,
            wallpaperBlurSigma: widget.viewModel.wallpaperBlurSigma,
          ),
          SafeArea(
            child: LayoutBuilder(
              builder: (context, box) {
                // Prism already subtracts the IME. Only pin both header rows
                // when the remaining viewport can still reveal a scaled field.
                final pin =
                    box.maxHeight >=
                    144 + 4 * MediaQuery.textScalerOf(context).scale(14);
                return Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    if (pin) header,
                    Expanded(
                      child: SingleChildScrollView(
                        key: const ValueKey('instance_detail_scroll_view'),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.stretch,
                          children: [
                            if (!pin) header,
                            if (power != null && power.message != null)
                              Padding(
                                padding: const EdgeInsets.fromLTRB(
                                  16,
                                  4,
                                  16,
                                  8,
                                ),
                                child: Center(
                                  child: ConstrainedBox(
                                    constraints: const BoxConstraints(
                                      maxWidth: 880,
                                    ),
                                    child:
                                        power.phase ==
                                            CommandFeedbackPhase.failure
                                        ? OpticalErrorBanner(
                                            key: const ValueKey(
                                              'detail_error_banner',
                                            ),
                                            message: power.message!,
                                            onDismiss: () => widget.viewModel
                                                .dismissCommand(power),
                                          )
                                        : OpticalInfoBanner(
                                            key: const ValueKey(
                                              'detail_info_banner',
                                            ),
                                            message: power.message!,
                                          ),
                                  ),
                                ),
                              ),
                            Padding(
                              padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                              child: body,
                            ),
                          ],
                        ),
                      ),
                    ),
                  ],
                );
              },
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildHeaderActionCard(
    InstanceDetailData detail,
    OpticalThemeData theme,
  ) {
    final vm = widget.viewModel;
    final summary = _workspaceLifecycle.$1 ?? detail.summary;
    final isRunning =
        summary.status == InstanceStatus.running && summary.canOpenTerminal;
    final reset = detail.canResetState && !isRunning && !summary.canLaunch;
    final maintaining = vm.tasks.maintenance(summary.id)?.busy == true;
    final pending = vm.snapshot?.pendingCommand?.instanceId == summary.id || maintaining;
    final canAct = !pending && (isRunning || summary.canLaunch || reset);
    final statusColor = theme.statusColor(summary.status);
    final primary = prism.FilledButton.icon(
      key: const ValueKey('detail_primary_action_btn'),
      style: SessionCommands.style(theme),
      onPressed: !canAct
          ? null
          : () async {
              setState(() => _statusMessage = null);
              final res = reset
                  ? await vm.resetInstanceStateById(summary.id)
                  : isRunning
                  ? await vm.openTerminalById(summary.id)
                  : await vm.startInstanceById(summary.id);
              if (!_isViewing(vm, summary.id)) return;
              if (reset ||
                  (isRunning && res.status != CommandStatus.completed)) {
                _setFeedback(
                  res.message ?? (reset ? '已复位，可以重新启动' : '未能打开终端'),
                  isError: res.status != CommandStatus.completed,
                );
              }
              if (!isRunning) await _loadAll();
            },
      icon: OrchestellaIcon(
        reset
            ? OrchestellaIconAssets.icOeRefresh
            : isRunning
            ? OrchestellaIconAssets.icSymTerminal
            : OrchestellaIconAssets.icSymRocket,
        size: 20,
        color: canAct ? theme.signalInk : theme.text,
      ),
      label: Text(
        pending
            ? '处理中…'
            : reset
            ? '复位实例状态'
            : isRunning
            ? '续接原生终端'
            : summary.canLaunch
            ? '启动实例'
            : instanceStatusLabel(summary.status),
        textAlign: TextAlign.center,
      ),
    );
    return OpticalSurfaceCard(
      heroHighlight: true,
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Wrap(
            alignment: WrapAlignment.spaceBetween,
            spacing: 12,
            runSpacing: 4,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              Text(
                '${instanceStatusGlyph(summary.status)} ${instanceStatusLabel(summary.status)}',
                style: Theme.of(context).textTheme.titleMedium?.copyWith(
                  fontSize: summary.status == InstanceStatus.stopped
                      ? 16
                      : null,
                  color: OpticalSurfaceCard.inkOnCard(
                    context,
                    statusColor,
                    hero: true,
                  ),
                ),
              ),
              Text(
                '${detail.defaultUser}  ·  ${detail.ipAddress}',
                style: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(color: theme.text),
              ),
            ],
          ),
          if (reset) ...[
            const SizedBox(height: 8),
            Text(
              '上次会话已中断。先复位状态，再启动实例。复位会保留磁盘数据。',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.text),
            ),
          ],
          const SizedBox(height: 16),
          ConstrainedBox(
            // Prism updates its pressed state synchronously in didUpdateWidget.
            // A new disabled state must not retain the press that started it.
            key: ValueKey(canAct),
            constraints: const BoxConstraints(minHeight: 48),
            child: primary,
          ),
          const SizedBox(height: 8),
          OpticalGrip(
            child: _DetailActions(
              children: [
                if (summary.canOpenDesktop)
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: TextButton.icon(
                      key: const ValueKey('detail_desktop_btn'),
                      onPressed: () async {
                        final res = await widget.viewModel.openDesktopById(
                          summary.id,
                        );
                        _setFeedback(
                          res.message ?? '桌面入口受策略门控',
                          isError: res.status != CommandStatus.completed,
                        );
                      },
                      style: TextButton.styleFrom(
                        padding: const EdgeInsets.symmetric(horizontal: 4),
                        shape: SessionCommands.shape(theme),
                      ),
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icSymDesktopWindows,
                        size: 18,
                        color: theme.text,
                      ),
                      label: Text('桌面', style: TextStyle(color: theme.text)),
                    ),
                  ),
                if (summary.canStop) ...[
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: TextButton.icon(
                      key: const ValueKey('detail_restart_btn'),
                      onPressed: () async {
                        setState(() => _statusMessage = null);
                        await vm.restartInstanceById(summary.id);
                      },
                      style: TextButton.styleFrom(
                        padding: const EdgeInsets.symmetric(horizontal: 4),
                        shape: SessionCommands.shape(theme),
                      ),
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icSymRestartAlt,
                        size: 18,
                        color: theme.text,
                      ),
                      label: Text('重启', style: TextStyle(color: theme.text)),
                    ),
                  ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: TextButton.icon(
                      key: const ValueKey('detail_stop_btn'),
                      onPressed: () async {
                        setState(() => _statusMessage = null);
                        await vm.stopInstanceById(summary.id);
                        if (!_isViewing(vm, summary.id)) return;
                        await _loadAll(background: true);
                      },
                      style: TextButton.styleFrom(
                        padding: const EdgeInsets.symmetric(horizontal: 4),
                        shape: SessionCommands.shape(theme),
                      ),
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icSymPowerSettingsNew,
                        size: 18,
                        color: theme.statusError,
                      ),
                      label: Text(
                        '停止',
                        style: TextStyle(color: theme.statusError),
                      ),
                    ),
                  ),
                ],
                ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48),
                  child: TextButton.icon(
                    key: const ValueKey('detail_backup_btn'),
                    onPressed: vm.backups.busy || maintaining
                        ? null
                        : () async {
                            if (!detail.canExportBackup) {
                              _setFeedback(
                                detail.exportBlockReason ?? '请先完全关机后再导出冷备份',
                                isError: true,
                              );
                              return;
                            }
                            await widget.viewModel.exportInstanceBackup(
                              summary.id,
                              owner: _backupOwner,
                            );
                          },
                    style: TextButton.styleFrom(
                      padding: const EdgeInsets.symmetric(horizontal: 4),
                      shape: SessionCommands.shape(theme),
                    ),
                    icon: OrchestellaIcon(
                      OrchestellaIconAssets.icOeBackup,
                      size: 18,
                      color: theme.text,
                    ),
                    label: Text('备份', style: TextStyle(color: theme.text)),
                  ),
                ),
                if (!summary.usesTerminalEditor)
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: TextButton.icon(
                      key: const ValueKey('detail_local_editor_btn'),
                      onPressed: maintaining ? null : () async {
                        final res = await widget.viewModel.openLocalEditor(
                          summary.id,
                        );
                        _setFeedback(
                          res.message ?? '已打开本地编辑器',
                          isError: res.status != CommandStatus.completed,
                        );
                      },
                      style: TextButton.styleFrom(
                        padding: const EdgeInsets.symmetric(horizontal: 4),
                        shape: SessionCommands.shape(theme),
                      ),
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icOeTools,
                        size: 18,
                        color: theme.text,
                      ),
                      label: Text('编辑器', style: TextStyle(color: theme.text)),
                    ),
                  ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildOverviewSection(
    InstanceDetailData detail,
    OpticalThemeData theme,
  ) {
    final hasCapacity = detail.diskCapacityBytes > 0;
    final hasHostAllocated = detail.diskPhysicalBytes >= 0;
    final known = hasHostAllocated && hasCapacity;
    final overQuota = known && detail.diskPhysicalBytes > detail.diskCapacityBytes;
    final usedRatio = known
        ? (detail.diskPhysicalBytes / detail.diskCapacityBytes).clamp(0.0, 1.0)
        : 0.0;
    final capacityLabel = hasCapacity
        ? capacityText(detail.diskCapacityBytes, gibDecimals: 2)
        : '未知';
    final allocatedLabel = hasHostAllocated
        ? capacityText(detail.diskPhysicalBytes, gibDecimals: 2)
        : '未知（宿主读取失败或溢出）';
    final allocatedSource = _isSparseUmlVolume(detail)
        ? '按宿主 st_blocks（512 B 块）统计'
        : '按宿主文件大小统计';
    final muted = OpticalSurfaceCard.inkOnCard(context, theme.textDim);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        OpticalSurfaceCard(
          flat: true,
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              CapacityRow(
                asset: OrchestellaIconAssets.icSymHardDisk,
                label: '根卷宿主占用',
                value: !known
                    ? '—'
                    : overQuota
                    ? '>100%'
                    : '${(usedRatio * 100).round()}%',
                // The segmented bar below already represents normal usage.
                fraction: overQuota ? usedRatio : null,
                detail: known
                    ? overQuota
                          ? '$allocatedLabel / $capacityLabel（超过虚拟逻辑容量）'
                          : '$allocatedLabel / $capacityLabel'
                    : !hasCapacity
                    ? '虚拟逻辑容量未知'
                    : '宿主已分配未知 · 虚拟容量 $capacityLabel',
              ),
              if (known && !overQuota) ...[
                const SizedBox(height: 10),
                StorageDistribution(
                  gibDecimals: 2,
                  onCard: true,
                  showSegmentPercent: false,
                  parts: [
                    (label: '宿主已分配', bytes: detail.diskPhysicalBytes),
                    (
                      label: '未分配配额',
                      bytes:
                          detail.diskCapacityBytes - detail.diskPhysicalBytes,
                    ),
                  ],
                ),
              ] else if (overQuota) ...[
                const SizedBox(height: 8),
                Text(
                  '宿主已分配空间超过虚拟逻辑容量，请检查根卷文件状态。',
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: OpticalSurfaceCard.inkOnCard(
                      context,
                      theme.statusError,
                    ),
                  ),
                ),
              ],
              const SizedBox(height: 10),
              _KeyValueRow(
                label: '虚拟逻辑容量',
                value: hasCapacity ? '$capacityLabel（只增不减上限）' : '未知',
              ),
              _KeyValueRow(
                label: '宿主已分配空间',
                value: hasHostAllocated
                    ? '$allocatedLabel（$allocatedSource）'
                    : allocatedLabel,
              ),
              const _KeyValueRow(
                label: '来宾内部可用空间',
                value: '未在宿主端采集，请在来宾终端运行 df -h / 查看',
              ),
              Padding(
                padding: const EdgeInsets.only(top: 2, bottom: 6),
                child: Text(
                  '说明：容量按二进制 GiB / MiB 换算；未分配配额不代表来宾内 df 可用空间。',
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: muted,
                  ),
                ),
              ),
              _KeyValueRow(label: '根卷格式', value: detail.rootVolumeFormat),
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: TextButton.icon(
                  key: const ValueKey('detail_login_btn'),
                  onPressed: () => showOpticalDialog<void>(
                    context: context,
                    builder: (_) => GuestLoginDialog(
                      instanceId: detail.summary.id,
                      hostname: detail.summary.hostname,
                      username: detail.defaultUser,
                    ),
                  ),
                  icon: const Icon(Icons.lock_outline_rounded),
                  label: const Text('实例登录信息'),
                ),
              ),
              _KeyValueRow(label: '已声明能力', value: detail.capabilitySummary),
              _KeyValueRow(label: '图形通道', value: detail.displayTransportLabel),
              _KeyValueRow(
                label: '端口转发规则',
                value: '${detail.portForwardCount} 条',
              ),
              OpticalDisclosure(
                embedded: true,
                icon: Icons.folder_outlined,
                title: '根卷路径',
                detail: detail.rootVolumePath,
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const OpticalSectionHeading(
                icon: Icons.layers_outlined,
                title: '实例管理',
              ),
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: OutlinedButton.icon(
                      key: const ValueKey('detail_clone_btn'),
                      onPressed: detail.canClone && !_maintaining
                          ? () async {
                              final res = await widget.viewModel
                                  .cloneInstanceById(widget.instanceId);
                              _setFeedback(
                                res.message ?? '已克隆实例',
                                isError: res.status != CommandStatus.completed,
                              );
                            }
                          : null,
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icSymContentCopy,
                        size: 16,
                        color: detail.canClone ? theme.text : theme.textDim,
                      ),
                      label: const Text('克隆实例'),
                    ),
                  ),
                  if (detail.canResetState && detail.summary.canLaunch)
                    ConstrainedBox(
                      constraints: const BoxConstraints(minHeight: 48),
                      child: TextButton.icon(
                        key: const ValueKey('detail_reset_state_btn'),
                        onPressed: () async {
                          final res = await widget.viewModel
                              .resetInstanceStateById(widget.instanceId);
                          if (!mounted) return;
                          _setFeedback(
                            res.message ?? '状态已复位',
                            isError: res.status != CommandStatus.completed,
                          );
                          await _loadAll();
                        },
                        icon: const Icon(Icons.refresh_rounded),
                        label: const Text('复位实例状态'),
                      ),
                    ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: FilledButton.icon(
                      key: const ValueKey('detail_delete_btn'),
                      onPressed: _maintaining ? null : _confirmDelete,
                      style: FilledButton.styleFrom(
                        backgroundColor: theme.statusError.withValues(
                          alpha: 0.16,
                        ),
                        foregroundColor: OpticalSurfaceCard.inkOnCard(
                          context,
                          theme.statusError,
                        ),
                      ),
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icSymDelete,
                        size: 16,
                        color: OpticalSurfaceCard.inkOnCard(
                          context,
                          theme.statusError,
                        ),
                      ),
                      label: const Text('永久删除实例'),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildHardwareSection(
    InstanceDetailData detail,
    OpticalThemeData theme,
  ) {
    final maxCores = (_hostInfo?.totalCores ?? 8).clamp(1, 8);
    final totalRam = _hostInfo?.totalRamMb ?? 0;
    final safeLimit = (_hostInfo?.maxSafeRamMb ?? 0).clamp(
      0,
      (totalRam - 2048).clamp(0, 16384),
    );
    final maxSafeRam = ((safeLimit ~/ 256) * 256).clamp(512, 16384);
    final minDisk = detail.summary.diskGb;
    final maxDisk = minDisk > 64 ? minDisk : 64;
    final withinLimits =
        _draftCpu >= 1 &&
        _draftCpu <= maxCores &&
        _draftRamMb >= 512 &&
        _draftRamMb <= safeLimit &&
        _draftDiskGb >= minDisk &&
        _draftDiskGb <= maxDisk;
    final gpuAvailable = _graphics?['available'] == true;

    return OpticalSurfaceCard(
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            'VM 硬件配额编辑器',
            style: Theme.of(context).textTheme.titleSmall
                ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
          ),
          const SizedBox(height: 6),
          if (!detail.canModifyHardware)
            Padding(
              padding: const EdgeInsets.only(bottom: 10),
              child: OpticalErrorBanner(
                key: const ValueKey('detail_hw_locked_banner'),
                message: detail.hardwareLockReason ?? '请先关机后再调整硬件配额',
              ),
            ),
          _QuotaSliderRow(
            label: 'vCPU 核数',
            valueLabel: '$_draftCpu 核（宿主上限 $maxCores 核）',
            value: _draftCpu.toDouble().clamp(1, maxCores.toDouble()),
            min: 1,
            max: maxCores.toDouble(),
            divisions: (maxCores - 1).clamp(1, 7),
            enabled: detail.canModifyHardware,
            onChanged: (v) =>
                setState(() => _draftCpu = v.round().clamp(1, maxCores)),
          ),
          const SizedBox(height: 8),
          _QuotaSliderRow(
            label: '内存配额',
            valueLabel: '$_draftRamMb MiB（安全上限 $safeLimit MiB）',
            value: _draftRamMb.toDouble().clamp(512, maxSafeRam.toDouble()),
            min: 512,
            max: maxSafeRam.toDouble(),
            divisions: ((maxSafeRam - 512) ~/ 256).clamp(1, 62),
            enabled: detail.canModifyHardware,
            onChanged: (v) => setState(() {
              _draftRamMb = ((v / 256).round() * 256).clamp(512, maxSafeRam);
            }),
          ),
          const SizedBox(height: 8),
          _QuotaSliderRow(
            label: '根卷虚拟逻辑容量（只增不减）',
            valueLabel: '$_draftDiskGb GiB（当前 $minDisk GiB）',
            value: _draftDiskGb.toDouble().clamp(
              minDisk.toDouble(),
              maxDisk.toDouble(),
            ),
            min: minDisk.toDouble(),
            max: maxDisk.toDouble(),
            divisions: (maxDisk - minDisk).clamp(1, 64),
            enabled: detail.canModifyHardware && minDisk < maxDisk,
            onChanged: (v) => setState(
              () => _draftDiskGb = v.round().clamp(minDisk, maxDisk),
            ),
          ),
          const SizedBox(height: 8),
          PreferenceSwitch(
            key: const ValueKey('detail_hw_gpu_switch'),
            title: Text(
              _graphics?['title'] as String? ?? 'GPU 加速',
              style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                color: OpticalSurfaceCard.inkOnCard(context, theme.text),
              ),
            ),
            subtitle: Text(
              _graphics == null
                  ? '正在检查图形能力…'
                  : _graphics?['detail'] as String? ?? '暂时无法确认图形能力，请重新打开配额页。',
              style: Theme.of(context).textTheme.bodySmall?.copyWith(
                color: OpticalSurfaceCard.inkOnCard(context, theme.textDim),
              ),
            ),
            value: gpuAvailable && _draftGpu,
            onChanged: detail.canModifyHardware && gpuAvailable
                ? (v) => setState(() => _draftGpu = v)
                : null,
          ),
          if (!withinLimits && detail.canModifyHardware)
            const OpticalErrorBanner(message: '当前配额超过可用范围，请调整后再保存。'),
          const SizedBox(height: 12),
          ConstrainedBox(
            constraints: const BoxConstraints(minHeight: 48),
            child: FilledButton(
              key: const ValueKey('detail_hw_save_btn'),
              onPressed:
                  detail.canModifyHardware && withinLimits && !_savingHardware && !_maintaining
                  ? _saveHardware
                  : null,
              style: FilledButton.styleFrom(
                backgroundColor: theme.primary,
                foregroundColor: theme.onPrimary,
              ),
              child: Text(_savingHardware ? '正在保存…' : '保存硬件配额'),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildNetworkSection(
    InstanceDetailData detail,
    OpticalThemeData theme,
  ) {
    final ssh = localSshAccess(detail, _portRules);
    final sshCmd = ssh.command;
    final instance = detail.summary;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (instance.distroId == 'debian' &&
            instance.status == InstanceStatus.running) ...[
          DockerEngineCard(
            key: ValueKey(instance.id),
            viewModel: widget.viewModel,
            instanceId: instance.id,
            instanceName: '${instance.name} · ${instance.hostname}',
            hideUnsupported: true,
            showServiceContainers: instance.engineId == 'user_mode_kernel',
          ),
          const SizedBox(height: 12),
        ],
        LanSshCard(instances: [detail.summary], preferredId: detail.summary.id),
        const SizedBox(height: 12),
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  OrchestellaIcon(
                    OrchestellaIconAssets.icOeSsh,
                    size: 18,
                    color: theme.primaryOnSurface,
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      '本机 SSH',
                      style: Theme.of(context).textTheme.titleSmall?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 10),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(12),
                decoration: BoxDecoration(
                  color: theme.terminalBg,
                  borderRadius: BorderRadius.circular(12),
                ),
                child: SelectableText(
                  sshCmd ?? ssh.hint,
                  key: const ValueKey('detail_ssh_command_text'),
                  style: TextStyle(
                    fontFamily: 'monospace',
                    color: theme.terminalFg,
                    fontSize: 13,
                  ),
                ),
              ),
              if (sshCmd != null) ...[
                const SizedBox(height: 8),
                Text(ssh.hint, style: Theme.of(context).textTheme.bodySmall),
              ],
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                children: [
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: OutlinedButton.icon(
                      key: const ValueKey('detail_copy_ssh_btn'),
                      onPressed: sshCmd == null
                          ? null
                          : () => _copySshCommand(sshCmd),
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icSymContentCopy,
                        size: 16,
                        color: theme.primary,
                      ),
                      label: Text(
                        '复制 SSH 命令',
                        style: TextStyle(color: theme.text),
                      ),
                    ),
                  ),
                  TextButton(
                    key: const ValueKey('detail_refresh_ports_btn'),
                    onPressed: () => _loadAll(background: true),
                    style: TextButton.styleFrom(
                      minimumSize: const Size(48, 48),
                    ),
                    child: const Text('刷新监听状态'),
                  ),
                ],
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  OrchestellaIcon(
                    OrchestellaIconAssets.icOePort,
                    size: 18,
                    color: theme.primaryOnSurface,
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      '端口转发（${_portRules.length}）',
                      style: Theme.of(context).textTheme.titleSmall?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 10),
              if (_portRules.isEmpty)
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 8),
                  child: Text(
                    '暂无端口转发规则。可添加宿主非特权端口（1024-65535）映射至 Guest 端口。',
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                      color: OpticalSurfaceCard.inkOnCard(
                        context,
                        theme.textDim,
                      ),
                    ),
                  ),
                )
              else
                for (final rule in _portRules) ...[
                  Container(
                    key: ValueKey('detail_pf_rule_${rule.id}'),
                    margin: const EdgeInsets.only(bottom: 8),
                    padding: const EdgeInsets.symmetric(
                      horizontal: 12,
                      vertical: 10,
                    ),
                    decoration: BoxDecoration(
                      color: theme.surfaceRaised,
                      borderRadius: BorderRadius.circular(12),
                    ),
                    child: Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                '${rule.canToggle || rule.usesLan ? rule.endpointLabel : '宿主'}:${rule.hostPort} → Guest:${rule.guestPort} (${rule.protocol.name.toUpperCase()})',
                                style: Theme.of(context).textTheme.labelLarge
                                    ?.copyWith(
                                      color: theme.text,
                                      fontFamily: 'monospace',
                                    ),
                              ),
                              const SizedBox(height: 2),
                              Text(
                                '${rule.description.isEmpty ? '自定义转发' : rule.description}'
                                '${rule.usesLan && rule.enabled ? ' · 局域网可访问' : ''}'
                                ' · ${rule.statusLabel}',
                                style: Theme.of(context).textTheme.bodySmall
                                    ?.copyWith(
                                      color: rule.usesLan && rule.enabled
                                          ? OpticalSurfaceCard.inkOnCard(
                                              context,
                                              theme.statusError,
                                            )
                                          : OpticalSurfaceCard.inkOnCard(
                                              context,
                                              theme.textDim,
                                            ),
                                    ),
                              ),
                            ],
                          ),
                        ),
                        Semantics(
                          label:
                              '启用或停用端口转发 ${rule.hostPort} 到 ${rule.guestPort}',
                          child: prism.Switch(
                            key: ValueKey('detail_pf_toggle_${rule.id}'),
                            value: rule.enabled,
                            onChanged: rule.canToggle
                                ? (v) async {
                                    final vm = widget.viewModel;
                                    final id = widget.instanceId;
                                    if (v && rule.usesLan) {
                                      final confirmed = await confirmLanForward(
                                        context,
                                        rule.protocol,
                                        rule.hostPort,
                                        rule.guestPort,
                                      );
                                      if (!_isViewing(vm, id) || !confirmed) return;
                                    }
                                    final res = await vm.togglePortForward(
                                      id,
                                      rule.id,
                                      v,
                                    );
                                    if (!_isViewing(vm, id)) return;
                                    _setFeedback(
                                      res.message ?? '已更新转发监听',
                                      isError:
                                          res.status != CommandStatus.completed,
                                    );
                                    await _loadAll();
                                  }
                                : null,
                          ),
                        ),
                        SizedBox(
                          width: 48,
                          height: 48,
                          child: IconButton(
                            key: ValueKey('detail_pf_delete_${rule.id}'),
                            tooltip: '删除规则',
                            onPressed: () async {
                              final vm = widget.viewModel;
                              final id = widget.instanceId;
                              final res = await vm.deletePortForward(
                                id,
                                rule.id,
                              );
                              if (!_isViewing(vm, id)) return;
                              _setFeedback(
                                res.message ?? '已删除规则',
                                isError: res.status != CommandStatus.completed,
                              );
                              await _loadAll();
                            },
                            icon: OrchestellaIcon(
                              OrchestellaIconAssets.icSymDelete,
                              size: 18,
                              color: theme.statusError,
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              const SizedBox(height: 8),
              Wrap(
                spacing: 12,
                runSpacing: 8,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  GlassChoices<PortProtocolValue>(
                    keyPrefix: 'detail_pf_protocol_',
                    items: const [
                      (PortProtocolValue.tcp, 'TCP'),
                      (PortProtocolValue.udp, 'UDP'),
                    ],
                    value: _pfProtocol,
                    onChanged: (next) => setState(() => _pfProtocol = next),
                  ),
                  GlassChoices<String>(
                    keyPrefix: 'detail_pf_bind_',
                    items: const [
                      ('127.0.0.1', '127.0.0.1 本机'),
                      (lanPortScope, '当前局域网'),
                    ],
                    value: _pfBindAddress == '0.0.0.0'
                        ? '0.0.0.0'
                        : '127.0.0.1',
                    onChanged: (next) => setState(() => _pfBindAddress = next),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  ConstrainedBox(
                    constraints: const BoxConstraints(
                      minWidth: 120,
                      maxWidth: 200,
                    ),
                    child: TextField(
                      key: const ValueKey('detail_pf_host_input'),
                      scrollPadding: _portScrollPadding,
                      controller: _hostPortCtrl,
                      keyboardType: TextInputType.number,
                      decoration: const InputDecoration(
                        labelText: '宿主端口 (1024+)',
                        border: OutlineInputBorder(),
                      ),
                    ),
                  ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(
                      minWidth: 120,
                      maxWidth: 200,
                    ),
                    child: TextField(
                      key: const ValueKey('detail_pf_guest_input'),
                      scrollPadding: _portScrollPadding,
                      controller: _guestPortCtrl,
                      keyboardType: TextInputType.number,
                      decoration: const InputDecoration(
                        labelText: 'Guest 端口',
                        border: OutlineInputBorder(),
                      ),
                    ),
                  ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(
                      minWidth: 140,
                      maxWidth: 240,
                    ),
                    child: TextField(
                      key: const ValueKey('detail_pf_desc_input'),
                      scrollPadding: _portScrollPadding,
                      controller: _pfDescCtrl,
                      decoration: const InputDecoration(
                        labelText: '用途备注（可选）',
                        border: OutlineInputBorder(),
                      ),
                    ),
                  ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: FilledButton(
                      key: const ValueKey('detail_pf_add_btn'),
                      onPressed: _addPortForward,
                      style: FilledButton.styleFrom(
                        backgroundColor: theme.primary,
                        foregroundColor: theme.onPrimary,
                      ),
                      child: const Text('添加转发'),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
      ],
    );
  }

  Future<void> _crashLogPath() async {
    final vm = widget.viewModel;
    final id = widget.instanceId;
    try {
      final path = await secondaryPages.invokeMethod<String>('crash.path', id);
      if (!mounted || !_isViewing(vm, id)) return;
      if (path == null) {
        _setFeedback('未记录单独的崩溃日志路径，请查看运行日志。');
        return;
      }
      final answer = await OpticalConfirmDialog.show(
        context,
        title: '崩溃日志路径',
        message: path,
        confirmLabel: '复制路径',
        cancelLabel: '关闭',
      );
      if (answer == null || !_isViewing(vm, id)) return;
      await Clipboard.setData(ClipboardData(text: path));
      if (_isViewing(vm, id)) _setFeedback('已复制日志路径');
    } on Exception {
      if (_isViewing(vm, id)) _setFeedback('未能获取或复制日志路径。', isError: true);
    }
  }

  Widget _buildDiagnosticsSection(
    InstanceDetailData detail,
    OpticalThemeData theme,
  ) {
    final summary = _workspaceLifecycle.$1 ?? detail.summary;
    final showArchRecovery =
        summary.distroId.toLowerCase() == 'arch' &&
        summary.engineId == 'user_mode_kernel';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (showArchRecovery) ...[
          ArchRecoveryCard(
            key: ValueKey('arch_recovery_${summary.id}'),
            instanceId: summary.id,
            instanceName: summary.name,
            isRunning: summary.status == InstanceStatus.running,
          ),
          const SizedBox(height: 12),
        ],
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              const OpticalSectionHeading(
                icon: Icons.monitor_heart_outlined,
                title: '诊断与支持',
              ),
              const SizedBox(height: 10),
              if (detail.crashSummary != null) ...[
                OpticalErrorBanner(message: '最近崩溃记录：${detail.crashSummary}'),
                ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48),
                  child: TextButton(
                    onPressed: _crashLogPath,
                    child: const Text('查看崩溃日志路径'),
                  ),
                ),
                const SizedBox(height: 10),
              ],
              if (detail.recoveryGuidance != null) ...[
                Text(
                  '恢复建议：${detail.recoveryGuidance}',
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: OpticalSurfaceCard.inkOnCard(context, theme.text),
                  ),
                ),
                const SizedBox(height: 10),
              ] else if (detail.crashSummary == null)
                Text(
                  '未发现启动回退或崩溃记录。',
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: OpticalSurfaceCard.inkOnCard(context, theme.textDim),
                  ),
                ),
              const SizedBox(height: 12),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: OutlinedButton.icon(
                      key: const ValueKey('detail_open_logs_btn'),
                      onPressed:
                          widget.onOpenLogs ??
                          () => widget.viewModel.openSettingsSubpage(
                            'logs',
                            instanceId: widget.instanceId,
                          ),
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icOeLog,
                        size: 16,
                        color: theme.primary,
                      ),
                      label: Text('查看运行日志', style: TextStyle(color: theme.text)),
                    ),
                  ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: OutlinedButton.icon(
                      key: const ValueKey('detail_open_guest_features_btn'),
                      onPressed:
                          widget.onOpenGuestFeatures ??
                          () => widget.viewModel.openSettingsSubpage(
                            'guest_features',
                            instanceId: widget.instanceId,
                          ),
                      icon: OrchestellaIcon(
                        OrchestellaGlyphs.features,
                        size: 16,
                        color: theme.primary,
                      ),
                      label: Text('访客增强特性', style: TextStyle(color: theme.text)),
                    ),
                  ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: OutlinedButton.icon(
                      key: const ValueKey('detail_open_compat_btn'),
                      onPressed:
                          widget.onOpenCompat ??
                          () => widget.viewModel.openSettingsSubpage('compat'),
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icOeShield,
                        size: 16,
                        color: theme.primary,
                      ),
                      label: Text('兼容性与引擎说明', style: TextStyle(color: theme.text)),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
      ],
    );
  }
}

class _KeyValueRow extends StatelessWidget {
  const _KeyValueRow({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final labelInk = OpticalSurfaceCard.inkOnCard(context, theme.textDim);
    final valueInk = OpticalSurfaceCard.inkOnCard(context, theme.text);
    final labelStyle = Theme.of(context).textTheme.titleSmall
        ?.copyWith(color: labelInk, fontWeight: FontWeight.w600);
    final valueStyle = Theme.of(context).textTheme.bodyMedium
        ?.copyWith(color: valueInk, fontWeight: FontWeight.w500);
    final textScale = MediaQuery.textScalerOf(context).scale(14) / 14;
    return LayoutBuilder(
      builder: (context, constraints) {
        if (constraints.maxWidth < 304 * textScale) {
          return Padding(
            padding: const EdgeInsets.symmetric(vertical: 4),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(label, style: labelStyle),
                const SizedBox(height: 2),
                Text(value, style: valueStyle),
              ],
            ),
          );
        }
        return Padding(
          padding: const EdgeInsets.symmetric(vertical: 4),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              SizedBox(
                width: (constraints.maxWidth * .36).clamp(112, 140),
                child: Text(label, style: labelStyle),
              ),
              Expanded(child: Text(value, style: valueStyle)),
            ],
          ),
        );
      },
    );
  }
}

class _QuotaSliderRow extends StatelessWidget {
  const _QuotaSliderRow({
    required this.label,
    required this.valueLabel,
    required this.value,
    required this.min,
    required this.max,
    required this.divisions,
    required this.enabled,
    required this.onChanged,
  });

  final String label;
  final String valueLabel;
  final double value;
  final double min;
  final double max;
  final int divisions;
  final bool enabled;
  final ValueChanged<double> onChanged;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Wrap(
          alignment: WrapAlignment.spaceBetween,
          spacing: 8,
          children: [
            Text(
              label,
              style: Theme.of(context).textTheme.labelMedium
                  ?.copyWith(color: theme.text, fontWeight: FontWeight.w600),
            ),
            Text(
              valueLabel,
              style: Theme.of(context).textTheme.bodySmall?.copyWith(
                color: OpticalSurfaceCard.inkOnCard(context, theme.primary),
              ),
            ),
          ],
        ),
        Semantics(
          label: '$label，$valueLabel',
          child: IntensitySlider(
            value: value.clamp(min, max),
            min: min,
            max: max <= min ? min + 1 : max,
            divisions: divisions,
            label: valueLabel,
            onChanged: enabled && max > min ? onChanged : null,
          ),
        ),
      ],
    );
  }
}

class _DetailActions extends StatelessWidget {
  const _DetailActions({required this.children});
  final List<Widget> children;
  @override
  Widget build(BuildContext context) {
    final scale = MediaQuery.textScalerOf(context).scale(14) / 14;
    return LayoutBuilder(
      builder: (context, box) {
        final slots = (box.maxWidth / (40 + 44 * scale)).floor().clamp(
          1,
          children.length,
        );
        final lines = (children.length / slots).ceil();
        final count = (children.length / lines).ceil();
        return Column(
          children: [
            for (var i = 0; i < children.length; i += count)
              Row(
                children: [
                  for (var column = 0; column < count; column++)
                    Expanded(
                      child: i + column < children.length
                          ? children[i + column]
                          : const SizedBox.shrink(),
                    ),
                ],
              ),
          ],
        );
      },
    );
  }
}
