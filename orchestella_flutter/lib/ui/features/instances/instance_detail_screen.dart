import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';

enum _DetailSection { overview, hardware, network, diagnostics }

/// Phase 2 Stage 2A — Full Instance Detail Screen replacing legacy
/// `InstanceDetailActivity`, with hardware quota editor, SSH/port-forward CRUD,
/// cold backup export, clone, state reset, and 2-step permanent delete.
class InstanceDetailScreen extends StatefulWidget {
  static const nativeFallbackError = '未能打开原生详情。你可以继续使用当前页面。';

  const InstanceDetailScreen({
    super.key,
    required this.instanceId,
    required this.viewModel,
    required this.onClose,
    this.onOpenLogs,
    this.onOpenGuestFeatures,
    this.onOpenCompat,
  });

  final String instanceId;
  final WorkstationViewModel viewModel;
  final VoidCallback onClose;
  final VoidCallback? onOpenLogs;
  final VoidCallback? onOpenGuestFeatures;
  final VoidCallback? onOpenCompat;

  @override
  State<InstanceDetailScreen> createState() => _InstanceDetailScreenState();
}

class _InstanceDetailScreenState extends State<InstanceDetailScreen> {
  _DetailSection _section = _DetailSection.overview;
  InstanceDetailData? _detail;
  HostHardwareInfoData? _hostInfo;
  List<PortForwardRuleData> _portRules = const <PortForwardRuleData>[];
  bool _loading = true;
  String? _statusMessage;
  bool _statusIsError = false;

  // Hardware editor draft state
  int _draftCpu = 2;
  int _draftRamMb = 2048;
  int _draftDiskGb = 8;
  bool _draftGpu = false;
  bool _savingHardware = false;

  // Port forward add form state
  final TextEditingController _hostPortCtrl = TextEditingController();
  final TextEditingController _guestPortCtrl = TextEditingController();
  final TextEditingController _pfDescCtrl = TextEditingController();

  @override
  void initState() {
    super.initState();
    _loadAll();
  }

  @override
  void dispose() {
    _hostPortCtrl.dispose();
    _guestPortCtrl.dispose();
    _pfDescCtrl.dispose();
    super.dispose();
  }

  Future<void> _loadAll() async {
    setState(() => _loading = true);
    try {
      final results = await Future.wait([
        widget.viewModel.getInstanceDetail(widget.instanceId),
        widget.viewModel.getHostHardwareInfo(),
        widget.viewModel.listPortForwards(widget.instanceId),
      ]);
      if (!mounted) return;
      final detail = results[0] as InstanceDetailData?;
      final hostInfo = results[1] as HostHardwareInfoData;
      final rules = results[2] as List<PortForwardRuleData>;
      setState(() {
        _detail = detail;
        _hostInfo = hostInfo;
        _portRules = rules;
        if (detail != null) {
          _draftCpu = detail.summary.cpuCores;
          _draftRamMb = detail.summary.ramMb;
          _draftDiskGb = detail.summary.diskGb;
          _draftGpu = detail.gpuAccelerationEnabled;
        }
        _loading = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _statusMessage = '读取实例详情失败：$e';
        _statusIsError = true;
      });
    }
  }

  void _setFeedback(String message, {bool isError = false}) {
    if (!mounted) return;
    setState(() {
      _statusMessage = message;
      _statusIsError = isError;
    });
  }

  Future<void> _openNativeDetail() async {
    final result = await widget.viewModel.openLegacyRoute(
      'instance_detail:${widget.instanceId}',
    );
    if (!mounted) return;
    if (result.status == CommandStatus.failed ||
        result.status == CommandStatus.rejected) {
      _setFeedback(InstanceDetailScreen.nativeFallbackError, isError: true);
    } else if (_statusMessage == InstanceDetailScreen.nativeFallbackError) {
      setState(() => _statusMessage = null);
    }
  }

  Future<void> _saveHardware() async {
    setState(() => _savingHardware = true);
    final res = await widget.viewModel.updateInstanceHardware(
      instanceId: widget.instanceId,
      cpuCores: _draftCpu,
      ramMb: _draftRamMb,
      diskGb: _draftDiskGb,
      gpuAccelerationEnabled: _draftGpu,
    );
    if (!mounted) return;
    setState(() => _savingHardware = false);
    _setFeedback(
      res.message ?? '硬件配额已处理',
      isError: res.status != CommandStatus.completed,
    );
    if (res.status == CommandStatus.completed) {
      await _loadAll();
    }
  }

  Future<void> _addPortForward() async {
    final hostPort = int.tryParse(_hostPortCtrl.text.trim()) ?? -1;
    final guestPort = int.tryParse(_guestPortCtrl.text.trim()) ?? -1;
    final res = await widget.viewModel.addPortForward(
      instanceId: widget.instanceId,
      protocol: PortProtocolValue.tcp,
      hostPort: hostPort,
      guestPort: guestPort,
      description: _pfDescCtrl.text.trim(),
    );
    if (!mounted) return;
    _setFeedback(
      res.message ?? '端口转发已处理',
      isError: res.status != CommandStatus.completed,
    );
    if (res.status == CommandStatus.completed) {
      _hostPortCtrl.clear();
      _guestPortCtrl.clear();
      _pfDescCtrl.clear();
      await _loadAll();
    }
  }

  Future<void> _confirmDelete() async {
    final detail = _detail;
    if (detail == null) return;
    if (!detail.canDelete) {
      _setFeedback('请先彻底关机后再删除该实例', isError: true);
      return;
    }
    final phrase = await OpticalConfirmDialog.show(
      context,
      title: '永久删除实例',
      message:
          '将永久清除「${detail.summary.name}」的元数据与磁盘镜像（${detail.rootVolumePath}），此操作不可恢复。',
      confirmLabel: '确认删除',
      destructive: true,
      requiredPhrase: '确认删除',
    );
    if (phrase == null || !mounted) return;
    final res = await widget.viewModel.deleteInstanceById(
      widget.instanceId,
      confirmPhrase: phrase,
    );
    if (!mounted) return;
    if (res.status != CommandStatus.completed) {
      _setFeedback(res.message ?? '删除失败', isError: true);
    }
  }

  String _formatBytes(int bytes) {
    if (bytes <= 0) return '0 MB';
    final gb = bytes / (1024 * 1024 * 1024);
    if (gb >= 1.0) return '${gb.toStringAsFixed(2)} GB';
    final mb = bytes / (1024 * 1024);
    return '${mb.toStringAsFixed(0)} MB';
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final detail = _detail;

    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) widget.onClose();
      },
      child: Stack(
        fit: StackFit.expand,
        children: [
          OpticalWorkbenchBackdrop(mode: widget.viewModel.backdropMode),
          SafeArea(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                // Top App Bar
                Padding(
                  padding: const EdgeInsets.fromLTRB(8, 8, 12, 6),
                  child: Row(
                    children: [
                      SizedBox(
                        width: 48,
                        height: 48,
                        child: IconButton(
                          key: const ValueKey('instance_detail_back_btn'),
                          tooltip: '返回实例列表',
                          onPressed: widget.onClose,
                          icon: Icon(
                            Icons.arrow_back_rounded,
                            color: theme.text,
                          ),
                        ),
                      ),
                      if (detail != null) ...[
                        DistroEmblemBadge(
                          distroId: detail.summary.distroId,
                          boxSize: 36,
                          iconSize: 18,
                          emphasized: true,
                        ),
                        const SizedBox(width: 10),
                      ],
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Semantics(
                              header: true,
                              child: Text(
                                detail?.summary.name ?? '实例详情',
                                style: Theme.of(context).textTheme.titleMedium
                                    ?.copyWith(
                                      color: theme.text,
                                      fontWeight: FontWeight.w700,
                                    ),
                                softWrap: true,
                              ),
                            ),
                            if (detail != null)
                              Text(
                                '${detail.summary.hostname} · ${detail.summary.engineLabel}',
                                style: Theme.of(context).textTheme.bodySmall
                                    ?.copyWith(color: theme.textDim),
                                softWrap: true,
                              ),
                          ],
                        ),
                      ),
                      SizedBox(
                        width: 48,
                        height: 48,
                        child: IconButton(
                          key: const ValueKey('instance_detail_legacy_btn'),
                          tooltip: '打开旧版原生详情页（退路）',
                          onPressed: _openNativeDetail,
                          icon: OrchestellaIcon(
                            OrchestellaIconAssets.icOeTools,
                            size: 18,
                            color: theme.textDim,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),

                // Segmented section bar
                Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 16),
                  child: Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      for (final tab in const [
                        (_DetailSection.overview, '概览与卷', 'overview'),
                        (_DetailSection.hardware, '硬件配额', 'hardware'),
                        (_DetailSection.network, 'SSH 与端口', 'network'),
                        (_DetailSection.diagnostics, '诊断与兼容', 'diagnostics'),
                      ])
                        _DetailTabChip(
                          key: ValueKey('detail_tab_${tab.$3}'),
                          label: tab.$2,
                          selected: _section == tab.$1,
                          onTap: () => setState(() => _section = tab.$1),
                        ),
                    ],
                  ),
                ),

                const SizedBox(height: 10),

                Expanded(
                  child: _loading
                      ? const Center(child: CircularProgressIndicator())
                      : detail == null
                      ? Padding(
                          padding: const EdgeInsets.all(16),
                          child: OpticalEmptyState(
                            iconAsset: OrchestellaIconAssets.icSymWarning,
                            title: '未找到指定实例',
                            description: '实例可能已被删除或存储路径不可用。',
                            actionLabel: '返回',
                            onAction: widget.onClose,
                          ),
                        )
                      : SingleChildScrollView(
                          key: const ValueKey('instance_detail_scroll_view'),
                          padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                          child: Center(
                            child: ConstrainedBox(
                              constraints: const BoxConstraints(maxWidth: 880),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.stretch,
                                children: [
                                  if (_statusMessage != null) ...[
                                    if (_statusIsError)
                                      OpticalErrorBanner(
                                        key: const ValueKey(
                                          'detail_error_banner',
                                        ),
                                        message: _statusMessage!,
                                        onDismiss: () => setState(
                                          () => _statusMessage = null,
                                        ),
                                      )
                                    else
                                      OpticalInfoBanner(
                                        key: const ValueKey(
                                          'detail_info_banner',
                                        ),
                                        message: _statusMessage!,
                                      ),
                                    const SizedBox(height: 12),
                                  ],
                                  _buildHeaderActionCard(detail, theme),
                                  const SizedBox(height: 12),
                                  switch (_section) {
                                    _DetailSection.overview =>
                                      _buildOverviewSection(detail, theme),
                                    _DetailSection.hardware =>
                                      _buildHardwareSection(detail, theme),
                                    _DetailSection.network =>
                                      _buildNetworkSection(detail, theme),
                                    _DetailSection.diagnostics =>
                                      _buildDiagnosticsSection(detail, theme),
                                  },
                                ],
                              ),
                            ),
                          ),
                        ),
                ),
              ],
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
    final summary = detail.summary;
    final statusColor = theme.statusColor(summary.status);
    final isRunning = summary.status == InstanceStatus.running;
    return OpticalSurfaceCard(
      emphasized: true,
      heroHighlight: isRunning,
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Wrap(
            spacing: 8,
            runSpacing: 6,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 10,
                  vertical: 4,
                ),
                decoration: BoxDecoration(
                  color: Color.alphaBlend(
                    statusColor.withValues(alpha: 0.16),
                    theme.surfaceRaised,
                  ),
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(
                    color: statusColor.withValues(alpha: 0.45),
                  ),
                ),
                child: Text(
                  '${instanceStatusGlyph(summary.status)} ${instanceStatusLabel(summary.status)}',
                  style: Theme.of(context).textTheme.labelMedium?.copyWith(
                    color: OpticalThemeData.legibleOn(
                      statusColor,
                      Color.alphaBlend(
                        statusColor.withValues(alpha: 0.16),
                        theme.surfaceRaised,
                      ),
                    ),
                    fontWeight: FontWeight.w700,
                  ),
                ),
              ),
              Text(
                '用户: ${detail.defaultUser} · ${detail.ipAddress}',
                style: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(color: theme.textDim),
              ),
            ],
          ),
          const SizedBox(height: 14),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48, minWidth: 160),
                child: FilledButton.icon(
                  key: const ValueKey('detail_primary_action_btn'),
                  onPressed: () async {
                    if (isRunning && summary.canOpenTerminal) {
                      final res = await widget.viewModel.openTerminalById(
                        summary.id,
                      );
                      _setFeedback(
                        res.message ?? '已打开原生终端',
                        isError: res.status != CommandStatus.completed,
                      );
                    } else if (summary.canLaunch) {
                      final res = await widget.viewModel.startInstanceById(
                        summary.id,
                      );
                      _setFeedback(
                        res.message ?? '启动请求已提交',
                        isError:
                            res.status == CommandStatus.failed ||
                            res.status == CommandStatus.rejected,
                      );
                      await _loadAll();
                    }
                  },
                  style: FilledButton.styleFrom(
                    backgroundColor: theme.primary,
                    foregroundColor: theme.onPrimary,
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(14),
                    ),
                  ),
                  icon: OrchestellaIcon(
                    isRunning
                        ? OrchestellaIconAssets.icSymTerminal
                        : OrchestellaIconAssets.icSymPowerSettingsNew,
                    size: 16,
                    color: theme.onPrimary,
                  ),
                  label: Text(isRunning ? '续接原生终端' : '启动实例'),
                ),
              ),
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: OutlinedButton.icon(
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
                  style: OutlinedButton.styleFrom(
                    side: BorderSide(color: theme.rimBorder),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(14),
                    ),
                  ),
                  icon: OrchestellaIcon(
                    OrchestellaIconAssets.icSymDesktopWindows,
                    size: 16,
                    color: theme.text,
                  ),
                  label: Text('桌面', style: TextStyle(color: theme.text)),
                ),
              ),
              if (summary.canStop) ...[
                ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48),
                  child: OutlinedButton.icon(
                    key: const ValueKey('detail_restart_btn'),
                    onPressed: () async {
                      final res = await widget.viewModel.restartInstanceById(
                        summary.id,
                      );
                      _setFeedback(
                        res.message ?? '重启请求已提交',
                        isError:
                            res.status == CommandStatus.failed ||
                            res.status == CommandStatus.rejected,
                      );
                    },
                    style: OutlinedButton.styleFrom(
                      side: BorderSide(color: theme.rimBorder),
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(14),
                      ),
                    ),
                    icon: OrchestellaIcon(
                      OrchestellaIconAssets.icSymRestartAlt,
                      size: 16,
                      color: theme.text,
                    ),
                    label: Text('重启', style: TextStyle(color: theme.text)),
                  ),
                ),
                ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48),
                  child: OutlinedButton(
                    key: const ValueKey('detail_stop_btn'),
                    onPressed: () async {
                      final res = await widget.viewModel.stopInstanceById(
                        summary.id,
                      );
                      _setFeedback(
                        res.message ?? '停止请求已提交',
                        isError:
                            res.status == CommandStatus.failed ||
                            res.status == CommandStatus.rejected,
                      );
                      await _loadAll();
                    },
                    style: OutlinedButton.styleFrom(
                      side: BorderSide(
                        color: theme.statusError.withValues(alpha: 0.5),
                      ),
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(14),
                      ),
                    ),
                    child: Text(
                      '停止',
                      style: TextStyle(color: theme.statusError),
                    ),
                  ),
                ),
              ],
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: OutlinedButton.icon(
                  key: const ValueKey('detail_backup_btn'),
                  onPressed: () async {
                    if (!detail.canExportBackup) {
                      _setFeedback(
                        detail.exportBlockReason ?? '请先完全关机后再导出冷备份',
                        isError: true,
                      );
                      return;
                    }
                    final res = await widget.viewModel.exportInstanceBackup(
                      summary.id,
                    );
                    _setFeedback(
                      res.message ?? '已请求导出冷备份',
                      isError:
                          res.status == CommandStatus.failed ||
                          res.status == CommandStatus.rejected,
                    );
                  },
                  style: OutlinedButton.styleFrom(
                    side: BorderSide(color: theme.rimBorder),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(14),
                    ),
                  ),
                  icon: OrchestellaIcon(
                    OrchestellaIconAssets.icOeBackup,
                    size: 16,
                    color: theme.text,
                  ),
                  label: Text('备份导出', style: TextStyle(color: theme.text)),
                ),
              ),
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: OutlinedButton.icon(
                  key: const ValueKey('detail_local_editor_btn'),
                  onPressed: () async {
                    final res = await widget.viewModel.openLocalEditor(
                      summary.id,
                    );
                    _setFeedback(
                      res.message ?? '已打开本地编辑器',
                      isError: res.status != CommandStatus.completed,
                    );
                  },
                  style: OutlinedButton.styleFrom(
                    side: BorderSide(color: theme.rimBorder),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(14),
                    ),
                  ),
                  icon: OrchestellaIcon(
                    OrchestellaIconAssets.icOeTools,
                    size: 16,
                    color: theme.text,
                  ),
                  label: Text('本地编辑器', style: TextStyle(color: theme.text)),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _buildOverviewSection(
    InstanceDetailData detail,
    OpticalThemeData theme,
  ) {
    final usedRatio = detail.diskCapacityBytes > 0
        ? (detail.diskPhysicalBytes / detail.diskCapacityBytes).clamp(0.0, 1.0)
        : 0.0;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '根卷与存储状态',
                style: Theme.of(context).textTheme.titleSmall
                    ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 10),
              _KeyValueRow(label: '卷格式', value: detail.rootVolumeFormat),
              _KeyValueRow(
                label: '物理占用 / 逻辑容量',
                value:
                    '${_formatBytes(detail.diskPhysicalBytes)} / ${_formatBytes(detail.diskCapacityBytes)}',
              ),
              const SizedBox(height: 6),
              ClipRRect(
                borderRadius: BorderRadius.circular(6),
                child: LinearProgressIndicator(
                  value: usedRatio,
                  minHeight: 8,
                  semanticsLabel: '根卷物理占用比例',
                  semanticsValue: '${(usedRatio * 100).round()}%',
                  backgroundColor: theme.surfaceRaised,
                  color: theme.primary,
                ),
              ),
              const SizedBox(height: 10),
              _KeyValueRow(label: '已声明能力', value: detail.capabilitySummary),
              _KeyValueRow(label: '图形通道', value: detail.displayTransportLabel),
              _KeyValueRow(
                label: '端口转发规则',
                value: '${detail.portForwardCount} 条',
              ),
              _KeyValueRow(
                label: '根卷路径',
                value: detail.rootVolumePath,
                monospace: true,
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
              Text(
                '生命周期与危险区',
                style: Theme.of(context).textTheme.titleSmall?.copyWith(
                  color: theme.statusError,
                  fontWeight: FontWeight.w700,
                ),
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
                      onPressed: detail.canClone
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
                  if (detail.canResetState)
                    ConstrainedBox(
                      constraints: const BoxConstraints(minHeight: 48),
                      child: OutlinedButton.icon(
                        key: const ValueKey('detail_reset_state_btn'),
                        onPressed: () async {
                          final res = await widget.viewModel
                              .resetInstanceStateById(widget.instanceId);
                          _setFeedback(
                            res.message ?? '状态已复位',
                            isError: res.status != CommandStatus.completed,
                          );
                          await _loadAll();
                        },
                        icon: OrchestellaIcon(
                          OrchestellaIconAssets.icOeRefresh,
                          size: 16,
                          color: theme.statusBusy,
                        ),
                        label: Text(
                          '复位异常/死锁状态',
                          style: TextStyle(color: theme.statusBusy),
                        ),
                      ),
                    ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: FilledButton.icon(
                      key: const ValueKey('detail_delete_btn'),
                      onPressed: _confirmDelete,
                      style: FilledButton.styleFrom(
                        backgroundColor: theme.statusError.withValues(
                          alpha: 0.16,
                        ),
                        foregroundColor: theme.statusError,
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(14),
                          side: BorderSide(
                            color: theme.statusError.withValues(alpha: 0.5),
                          ),
                        ),
                      ),
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icSymDelete,
                        size: 16,
                        color: theme.statusError,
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
    final maxSafeRam = (_hostInfo?.maxSafeRamMb ?? 8192).clamp(1024, 16384);
    final minDisk = detail.summary.diskGb.clamp(2, 64);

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
            onChanged: (v) => setState(() => _draftCpu = v.round()),
          ),
          const SizedBox(height: 8),
          _QuotaSliderRow(
            label: '内存配额',
            valueLabel: '$_draftRamMb MB（安全上限 $maxSafeRam MB）',
            value: _draftRamMb.toDouble().clamp(512, maxSafeRam.toDouble()),
            min: 512,
            max: maxSafeRam.toDouble(),
            divisions: ((maxSafeRam - 512) ~/ 256).clamp(1, 40),
            enabled: detail.canModifyHardware,
            onChanged: (v) =>
                setState(() => _draftRamMb = (v / 256).round() * 256),
          ),
          const SizedBox(height: 8),
          _QuotaSliderRow(
            label: '根卷逻辑容量（只增不减）',
            valueLabel: '$_draftDiskGb GB（当前 $minDisk GB）',
            value: _draftDiskGb.toDouble().clamp(minDisk.toDouble(), 64),
            min: minDisk.toDouble(),
            max: 64,
            divisions: (64 - minDisk).clamp(1, 60),
            enabled: detail.canModifyHardware && minDisk < 64,
            onChanged: (v) => setState(() => _draftDiskGb = v.round()),
          ),
          const SizedBox(height: 8),
          SwitchListTile(
            key: const ValueKey('detail_hw_gpu_switch'),
            contentPadding: EdgeInsets.zero,
            title: Text(
              '启用 GPU / VirGL 加速偏好',
              style: Theme.of(context).textTheme.bodyMedium
                  ?.copyWith(color: theme.text),
            ),
            subtitle: Text(
              '受宿主运行策略与内核配置约束，将在下次启动时生效。',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.textDim),
            ),
            value: _draftGpu,
            onChanged: detail.canModifyHardware
                ? (v) => setState(() => _draftGpu = v)
                : null,
          ),
          const SizedBox(height: 12),
          ConstrainedBox(
            constraints: const BoxConstraints(minHeight: 48),
            child: FilledButton(
              key: const ValueKey('detail_hw_save_btn'),
              onPressed: detail.canModifyHardware && !_savingHardware
                  ? _saveHardware
                  : null,
              style: FilledButton.styleFrom(
                backgroundColor: theme.primary,
                foregroundColor: theme.onPrimary,
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(14),
                ),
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
    final sshCmd =
        detail.sshCommand ?? 'ssh -p 2222 ${detail.defaultUser}@127.0.0.1';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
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
                      'SSH 快速接入命令',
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
                  border: Border.all(color: theme.rimBorder),
                ),
                child: SelectableText(
                  sshCmd,
                  key: const ValueKey('detail_ssh_command_text'),
                  style: TextStyle(
                    fontFamily: 'monospace',
                    color: theme.terminalFg,
                    fontSize: 13,
                  ),
                ),
              ),
              const SizedBox(height: 10),
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: OutlinedButton.icon(
                  key: const ValueKey('detail_copy_ssh_btn'),
                  onPressed: () {
                    Clipboard.setData(ClipboardData(text: sshCmd));
                    _setFeedback('已复制 SSH 命令：$sshCmd');
                  },
                  icon: OrchestellaIcon(
                    OrchestellaIconAssets.icSymContentCopy,
                    size: 16,
                    color: theme.primary,
                  ),
                  label: Text('复制 SSH 命令', style: TextStyle(color: theme.text)),
                ),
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
                      '本机 TCP 端口转发（${_portRules.length}）',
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
                    style: Theme.of(context).textTheme.bodySmall
                        ?.copyWith(color: theme.textDim),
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
                      border: Border.all(color: theme.rimBorder),
                    ),
                    child: Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                '127.0.0.1:${rule.hostPort} → Guest:${rule.guestPort} (TCP)',
                                style: Theme.of(context).textTheme.labelLarge
                                    ?.copyWith(
                                      color: theme.text,
                                      fontFamily: 'monospace',
                                    ),
                              ),
                              const SizedBox(height: 2),
                              Text(
                                '${rule.description.isEmpty ? '自定义转发' : rule.description} · ${rule.statusLabel}',
                                style: Theme.of(context).textTheme.bodySmall
                                    ?.copyWith(color: theme.textDim),
                              ),
                            ],
                          ),
                        ),
                        Semantics(
                          label:
                              '启用或停用端口转发 ${rule.hostPort} 到 ${rule.guestPort}',
                          child: Switch(
                            key: ValueKey('detail_pf_toggle_${rule.id}'),
                            value: rule.enabled,
                            onChanged: rule.canToggle
                                ? (v) async {
                                    final res = await widget.viewModel
                                        .togglePortForward(
                                          widget.instanceId,
                                          rule.id,
                                          v,
                                        );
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
                              final res = await widget.viewModel
                                  .deletePortForward(
                                    widget.instanceId,
                                    rule.id,
                                  );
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
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(12),
                        ),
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

  Widget _buildDiagnosticsSection(
    InstanceDetailData detail,
    OpticalThemeData theme,
  ) {
    return OpticalSurfaceCard(
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            '诊断、日志与兼容直达',
            style: Theme.of(context).textTheme.titleSmall
                ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
          ),
          const SizedBox(height: 10),
          if (detail.crashSummary != null) ...[
            OpticalErrorBanner(message: '最近崩溃记录：${detail.crashSummary}'),
            const SizedBox(height: 10),
          ],
          if (detail.recoveryGuidance != null) ...[
            Text(
              '恢复建议：${detail.recoveryGuidance}',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.text),
            ),
            const SizedBox(height: 10),
          ] else
            Text(
              '未检测到异常启动回退或崩溃诊断记录。',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.textDim),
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
                      () => widget.viewModel.openLegacyRoute('config'),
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
                      () => widget.viewModel.openLegacyRoute('config'),
                  icon: OrchestellaIcon(
                    OrchestellaIconAssets.icSymRocket,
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
                      () => widget.viewModel.openLegacyRoute('config'),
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
    );
  }
}

class _DetailTabChip extends StatefulWidget {
  const _DetailTabChip({
    super.key,
    required this.label,
    required this.selected,
    required this.onTap,
  });

  final String label;
  final bool selected;
  final VoidCallback onTap;

  @override
  State<_DetailTabChip> createState() => _DetailTabChipState();
}

class _DetailTabChipState extends State<_DetailTabChip> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      button: true,
      selected: widget.selected,
      child: Material(
        color: widget.selected ? theme.primaryContainer : theme.surface,
        borderRadius: BorderRadius.circular(14),
        child: InkWell(
          borderRadius: BorderRadius.circular(14),
          onTap: widget.onTap,
          onFocusChange: (v) {
            if (_focused != v) setState(() => _focused = v);
          },
          focusColor: theme.focusRing.withValues(alpha: 0.14),
          child: Container(
            constraints: const BoxConstraints(minHeight: 48),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(14),
              border: Border.all(
                color: _focused
                    ? theme.focusRing
                    : widget.selected
                    ? theme.primary.withValues(alpha: 0.45)
                    : theme.controlBorder,
                width: _focused ? 2.0 : 1.0,
              ),
            ),
            child: Center(
              widthFactor: 1.0,
              child: Text(
                widget.label,
                style: Theme.of(context).textTheme.labelMedium?.copyWith(
                  color: widget.selected
                      ? theme.primaryOnContainer
                      : theme.textDim,
                  fontWeight: widget.selected
                      ? FontWeight.w700
                      : FontWeight.w500,
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _KeyValueRow extends StatelessWidget {
  const _KeyValueRow({
    required this.label,
    required this.value,
    this.monospace = false,
  });

  final String label;
  final String value;
  final bool monospace;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final textScale = MediaQuery.textScalerOf(context).scale(1.0);
    return LayoutBuilder(
      builder: (context, constraints) {
        if (textScale >= 1.5 || constraints.maxWidth < 340) {
          return Padding(
            padding: const EdgeInsets.symmetric(vertical: 4),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  label,
                  style: Theme.of(context).textTheme.bodySmall
                      ?.copyWith(color: theme.textDim),
                ),
                const SizedBox(height: 2),
                Text(
                  value,
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: theme.text,
                    fontFamily: monospace ? 'monospace' : null,
                  ),
                ),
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
                width: 118,
                child: Text(
                  label,
                  style: Theme.of(context).textTheme.bodySmall
                      ?.copyWith(color: theme.textDim),
                ),
              ),
              Expanded(
                child: Text(
                  value,
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: theme.text,
                    fontFamily: monospace ? 'monospace' : null,
                  ),
                ),
              ),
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
          label: label,
          child: Slider(
            value: value.clamp(min, max),
            min: min,
            max: max <= min ? min + 1 : max,
            divisions: divisions,
            semanticFormatterCallback: (_) => valueLabel,
            onChanged: enabled && max > min ? onChanged : null,
          ),
        ),
      ],
    );
  }
}
