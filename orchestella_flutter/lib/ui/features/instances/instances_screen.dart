import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/motion/optical_breathing_rim.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';

enum _InstanceFilter { all, running, stopped, abnormal }

/// Phase 2 Stage 2A — Full Instance management tab inside the single
/// [OrchestellaGlassHost] shell.
class InstancesScreen extends StatefulWidget {
  const InstancesScreen({
    super.key,
    required this.viewModel,
    required this.dockHeightReserve,
    required this.compact,
    required this.onCreateInstance,
  });

  final WorkstationViewModel viewModel;
  final double dockHeightReserve;
  final bool compact;
  final VoidCallback onCreateInstance;

  @override
  State<InstancesScreen> createState() => _InstancesScreenState();
}

class _InstancesScreenState extends State<InstancesScreen> {
  final TextEditingController _searchController = TextEditingController();
  String _query = '';
  _InstanceFilter _filter = _InstanceFilter.all;
  String? _bannerMessage;
  bool _bannerIsError = false;

  @override
  void dispose() {
    _searchController.dispose();
    super.dispose();
  }

  List<InstanceSummary> _filtered(List<InstanceSummary> source) {
    final q = _query.trim().toLowerCase();
    return source.where((item) {
      final matchesFilter = switch (_filter) {
        _InstanceFilter.all => true,
        _InstanceFilter.running =>
          item.status == InstanceStatus.running ||
              item.status == InstanceStatus.preparing,
        _InstanceFilter.stopped =>
          item.status == InstanceStatus.stopped ||
              item.status == InstanceStatus.suspended,
        _InstanceFilter.abnormal =>
          item.status == InstanceStatus.error ||
              item.status == InstanceStatus.disconnected ||
              item.status == InstanceStatus.unavailable,
      };
      if (!matchesFilter) return false;
      if (q.isEmpty) return true;
      return item.name.toLowerCase().contains(q) ||
          item.hostname.toLowerCase().contains(q) ||
          item.distroId.toLowerCase().contains(q) ||
          item.engineLabel.toLowerCase().contains(q);
    }).toList();
  }

  Future<void> _confirmAndDelete(InstanceSummary item) async {
    if (item.status == InstanceStatus.running ||
        item.status == InstanceStatus.preparing) {
      setState(() {
        _bannerMessage = '实例「${item.name}」正在运行，请先彻底关机后再删除。';
        _bannerIsError = true;
      });
      return;
    }
    final phrase = await OpticalConfirmDialog.show(
      context,
      title: '永久删除实例',
      message: '将永久删除「${item.name}」（${item.hostname}）及其根文件系统卷，无法撤销。',
      confirmLabel: '确认删除',
      destructive: true,
      requiredPhrase: '确认删除',
      phraseHint: '输入「确认删除」以确认',
    );
    if (phrase == null || !mounted) return;
    final res = await widget.viewModel.deleteInstanceById(
      item.id,
      confirmPhrase: phrase,
    );
    if (!mounted) return;
    setState(() {
      _bannerMessage =
          res.message ??
          (res.status == CommandStatus.completed ? '实例已删除' : '删除失败');
      _bannerIsError = res.status != CommandStatus.completed;
    });
  }

  Future<void> _openActionMenu(InstanceSummary item) async {
    final action = await OpticalActionMenu.show(
      context,
      title: item.name,
      subtitle: '${item.hostname} · ${item.engineLabel}',
      actions: [
        OpticalMenuAction(
          id: 'detail',
          label: '打开实例详情与配额',
          iconAsset: OrchestellaIconAssets.icSymTune,
        ),
        OpticalMenuAction(
          id: 'select',
          label: '设为工作站当前焦点',
          iconAsset: OrchestellaIconAssets.icSymPin,
        ),
        if (item.canStop)
          OpticalMenuAction(
            id: 'stop',
            label: '正常关机',
            iconAsset: OrchestellaIconAssets.icSymPowerSettingsNew,
          ),
        OpticalMenuAction(
          id: 'clone',
          label: '克隆为新实例（需关机）',
          iconAsset: OrchestellaIconAssets.icSymContentCopy,
          enabled: item.status == InstanceStatus.stopped,
        ),
        OpticalMenuAction(
          id: 'backup',
          label: '导出冷备份归档（SAF）',
          iconAsset: OrchestellaIconAssets.icOeBackup,
          enabled:
              item.status == InstanceStatus.stopped ||
              item.status == InstanceStatus.error,
        ),
        OpticalMenuAction(
          id: 'delete',
          label: '永久删除实例',
          iconAsset: OrchestellaIconAssets.icSymDelete,
          destructive: true,
        ),
      ],
    );
    if (action == null || !mounted) return;
    switch (action) {
      case 'detail':
        widget.viewModel.openInstanceDetail(item.id);
      case 'select':
        await widget.viewModel.selectInstance(item.id);
        setState(() {
          _bannerMessage = '已将「${item.name}」设为当前焦点实例';
          _bannerIsError = false;
        });
      case 'stop':
        final res = await widget.viewModel.stopInstanceById(item.id);
        if (mounted) {
          setState(() {
            _bannerMessage = res.message ?? '已提交停止请求';
            _bannerIsError =
                res.status == CommandStatus.failed ||
                res.status == CommandStatus.rejected;
          });
        }
      case 'clone':
        final res = await widget.viewModel.cloneInstanceById(item.id);
        if (mounted) {
          setState(() {
            _bannerMessage = res.message ?? '克隆操作已提交';
            _bannerIsError = res.status != CommandStatus.completed;
          });
        }
      case 'backup':
        final res = await widget.viewModel.exportInstanceBackup(item.id);
        if (mounted) {
          setState(() {
            _bannerMessage = res.message ?? '已请求导出冷备份';
            _bannerIsError =
                res.status == CommandStatus.failed ||
                res.status == CommandStatus.rejected;
          });
        }
      case 'delete':
        await _confirmAndDelete(item);
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final vm = widget.viewModel;
    final allInstances = vm.snapshot?.instances ?? const <InstanceSummary>[];
    final filtered = _filtered(allInstances);
    final activeId = vm.activeInstance?.id;

    // Enforce single running glow rule: at most ONE card displays the running
    // breathing rim on screen (prefer active instance if running, else first running).
    String? glowingRunningId;
    for (final item in filtered) {
      if (item.status == InstanceStatus.running) {
        if (item.id == activeId) {
          glowingRunningId = item.id;
          break;
        }
        glowingRunningId ??= item.id;
      }
    }

    return CustomScrollView(
      key: const ValueKey('instances_scroll_view'),
      slivers: [
        SliverPadding(
          padding: EdgeInsets.fromLTRB(
            16,
            widget.compact ? 8 : 14,
            16,
            widget.dockHeightReserve + 18,
          ),
          sliver: SliverToBoxAdapter(
            child: Center(
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 960),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    _InstancesHeader(
                      totalCount: allInstances.length,
                      runningCount: vm.runningCount,
                      onCreateInstance: widget.onCreateInstance,
                      onRefresh: vm.refresh,
                    ),
                    const SizedBox(height: 12),
                    _SearchAndFilterBar(
                      controller: _searchController,
                      query: _query,
                      filter: _filter,
                      onQueryChanged: (v) => setState(() => _query = v),
                      onFilterChanged: (f) => setState(() => _filter = f),
                    ),
                    if (_bannerMessage != null) ...[
                      const SizedBox(height: 12),
                      if (_bannerIsError)
                        OpticalErrorBanner(
                          key: const ValueKey('instances_error_banner'),
                          message: _bannerMessage!,
                          onDismiss: () =>
                              setState(() => _bannerMessage = null),
                        )
                      else
                        OpticalSurfaceCard(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 14,
                            vertical: 10,
                          ),
                          child: Row(
                            children: [
                              OrchestellaIcon(
                                OrchestellaIconAssets.icSymInfo,
                                size: 18,
                                color: theme.primary,
                              ),
                              const SizedBox(width: 10),
                              Expanded(
                                child: Text(
                                  _bannerMessage!,
                                  style: Theme.of(context).textTheme.bodySmall
                                      ?.copyWith(color: theme.text),
                                ),
                              ),
                              SizedBox(
                                width: 48,
                                height: 48,
                                child: IconButton(
                                  tooltip: '关闭提示',
                                  onPressed: () =>
                                      setState(() => _bannerMessage = null),
                                  icon: Icon(
                                    Icons.close_rounded,
                                    size: 18,
                                    color: theme.textDim,
                                  ),
                                ),
                              ),
                            ],
                          ),
                        ),
                    ],
                    const SizedBox(height: 12),
                    if (allInstances.isEmpty)
                      OpticalEmptyState(
                        key: const ValueKey('instances_empty_state'),
                        iconAsset: OrchestellaIconAssets.icOeEngine,
                        title: '尚未创建 Linux 实例',
                        description: '前往发行版目录或启动四步创建向导，可优先复用本机离线根盘镜像快速装配。',
                        actionLabel: '新建 Linux 实例',
                        actionKey: const ValueKey('instances_empty_create_btn'),
                        onAction: widget.onCreateInstance,
                      )
                    else if (filtered.isEmpty)
                      OpticalEmptyState(
                        key: const ValueKey('instances_filter_empty_state'),
                        iconAsset: OrchestellaIconAssets.icSymInfo,
                        title: '没有匹配的实例',
                        description: '请调整搜索关键词或状态筛选条件。',
                        actionLabel: '重置筛选',
                        actionKey: const ValueKey('instances_reset_filter_btn'),
                        onAction: () {
                          _searchController.clear();
                          setState(() {
                            _query = '';
                            _filter = _InstanceFilter.all;
                          });
                        },
                      )
                    else
                      for (final item in filtered) ...[
                        _InstanceListCard(
                          key: ValueKey('instance_card_${item.id}'),
                          instance: item,
                          isActive: item.id == activeId,
                          showRunningGlow:
                              item.id == glowingRunningId &&
                              !vm.bridgeDisconnected,
                          reduceMotion: vm.reduceMotion,
                          onPrimaryAction: () async {
                            if (item.status == InstanceStatus.running &&
                                item.canOpenTerminal) {
                              await vm.openTerminalById(item.id);
                            } else if (item.canLaunch) {
                              final res = await vm.startInstanceById(item.id);
                              if (mounted) {
                                setState(() {
                                  _bannerMessage = res.message;
                                  _bannerIsError =
                                      res.status == CommandStatus.failed ||
                                      res.status == CommandStatus.rejected;
                                });
                              }
                            } else {
                              vm.openInstanceDetail(item.id);
                            }
                          },
                          onStop: item.canStop
                              ? () async {
                                  final res = await vm.stopInstanceById(
                                    item.id,
                                  );
                                  if (mounted) {
                                    setState(() {
                                      _bannerMessage = res.message;
                                      _bannerIsError =
                                          res.status == CommandStatus.failed ||
                                          res.status == CommandStatus.rejected;
                                    });
                                  }
                                }
                              : null,
                          onOpenDetail: () => vm.openInstanceDetail(item.id),
                          onOpenMenu: () => _openActionMenu(item),
                        ),
                        const SizedBox(height: 12),
                      ],
                  ],
                ),
              ),
            ),
          ),
        ),
      ],
    );
  }
}

class _InstancesHeader extends StatelessWidget {
  const _InstancesHeader({
    required this.totalCount,
    required this.runningCount,
    required this.onCreateInstance,
    required this.onRefresh,
  });

  final int totalCount;
  final int runningCount;
  final VoidCallback onCreateInstance;
  final VoidCallback onRefresh;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Wrap(
      alignment: WrapAlignment.spaceBetween,
      crossAxisAlignment: WrapCrossAlignment.center,
      spacing: 10,
      runSpacing: 8,
      children: [
        Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(
              '实例管理',
              style: Theme.of(context).textTheme.headlineSmall
                  ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
            ),
            const SizedBox(height: 2),
            Text(
              '共 $totalCount 台 · 运行中 $runningCount 台',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.textDim),
            ),
          ],
        ),
        Wrap(
          spacing: 8,
          runSpacing: 8,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            SizedBox(
              width: 48,
              height: 48,
              child: IconButton(
                key: const ValueKey('instances_refresh_btn'),
                tooltip: '刷新实例列表',
                onPressed: onRefresh,
                icon: OrchestellaIcon(
                  OrchestellaIconAssets.icOeRefresh,
                  size: 19,
                  color: theme.text,
                ),
              ),
            ),
            ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 48),
              child: FilledButton.icon(
                key: const ValueKey('instances_create_btn'),
                onPressed: onCreateInstance,
                style: FilledButton.styleFrom(
                  backgroundColor: theme.primary,
                  foregroundColor: theme.onPrimary,
                  padding: const EdgeInsets.symmetric(horizontal: 16),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(14),
                  ),
                ),
                icon: OrchestellaIcon(
                  OrchestellaIconAssets.icSymRocket,
                  size: 16,
                  color: theme.onPrimary,
                ),
                label: const Text('新建实例'),
              ),
            ),
          ],
        ),
      ],
    );
  }
}

class _SearchAndFilterBar extends StatelessWidget {
  const _SearchAndFilterBar({
    required this.controller,
    required this.query,
    required this.filter,
    required this.onQueryChanged,
    required this.onFilterChanged,
  });

  final TextEditingController controller;
  final String query;
  final _InstanceFilter filter;
  final ValueChanged<String> onQueryChanged;
  final ValueChanged<_InstanceFilter> onFilterChanged;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    const chips = [
      (_InstanceFilter.all, '全部', 'filter_all'),
      (_InstanceFilter.running, '运行中', 'filter_running'),
      (_InstanceFilter.stopped, '已停止', 'filter_stopped'),
      (_InstanceFilter.abnormal, '异常', 'filter_abnormal'),
    ];
    return OpticalSurfaceCard(
      padding: const EdgeInsets.all(12),
      hasBackdropArtwork: theme.hasWallpaper,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          TextField(
            key: const ValueKey('instances_search_field'),
            controller: controller,
            onChanged: onQueryChanged,
            decoration: InputDecoration(
              hintText: '搜索实例名、主机名或发行版…',
              prefixIcon: Icon(Icons.search_rounded, color: theme.textDim),
              suffixIcon: query.isNotEmpty
                  ? IconButton(
                      tooltip: '清空搜索',
                      onPressed: () {
                        controller.clear();
                        onQueryChanged('');
                      },
                      icon: Icon(Icons.close_rounded, color: theme.textDim),
                    )
                  : null,
              filled: true,
              fillColor: theme.surfaceRaised,
              isDense: true,
              border: OutlineInputBorder(
                borderRadius: BorderRadius.circular(12),
                borderSide: BorderSide(color: theme.rimBorder),
              ),
              enabledBorder: OutlineInputBorder(
                borderRadius: BorderRadius.circular(12),
                borderSide: BorderSide(color: theme.rimBorder),
              ),
            ),
          ),
          const SizedBox(height: 10),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              for (final chip in chips)
                _FilterChipButton(
                  key: ValueKey('instances_${chip.$3}'),
                  label: chip.$2,
                  selected: filter == chip.$1,
                  onTap: () => onFilterChanged(chip.$1),
                ),
            ],
          ),
        ],
      ),
    );
  }
}

class _FilterChipButton extends StatelessWidget {
  const _FilterChipButton({
    super.key,
    required this.label,
    required this.selected,
    required this.onTap,
  });

  final String label;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Material(
      color: selected ? theme.primaryContainer : theme.surfaceRaised,
      borderRadius: BorderRadius.circular(12),
      child: InkWell(
        borderRadius: BorderRadius.circular(12),
        onTap: onTap,
        child: ConstrainedBox(
          constraints: const BoxConstraints(minHeight: 48, minWidth: 64),
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            child: Center(
              widthFactor: 1.0,
              child: Text(
                label,
                style: Theme.of(context).textTheme.labelMedium?.copyWith(
                  color: selected ? theme.primary : theme.textDim,
                  fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _InstanceListCard extends StatelessWidget {
  const _InstanceListCard({
    super.key,
    required this.instance,
    required this.isActive,
    required this.showRunningGlow,
    required this.reduceMotion,
    required this.onPrimaryAction,
    required this.onStop,
    required this.onOpenDetail,
    required this.onOpenMenu,
  });

  final InstanceSummary instance;
  final bool isActive;
  final bool showRunningGlow;
  final bool reduceMotion;
  final VoidCallback onPrimaryAction;
  final VoidCallback? onStop;
  final VoidCallback onOpenDetail;
  final VoidCallback onOpenMenu;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final statusColor = theme.statusColor(instance.status);
    final isRunning = instance.status == InstanceStatus.running;
    final primaryLabel = isRunning
        ? '续接原生终端'
        : instance.canLaunch
        ? '启动实例'
        : '检查状态';
    final primaryIcon = isRunning
        ? OrchestellaIconAssets.icSymTerminal
        : instance.canLaunch
        ? OrchestellaIconAssets.icSymPowerSettingsNew
        : OrchestellaIconAssets.icSymTune;

    final card = OpticalSurfaceCard(
      emphasized: isActive,
      heroHighlight: showRunningGlow,
      hasBackdropArtwork: theme.hasWallpaper,
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              DistroEmblemBadge(
                distroId: instance.distroId,
                boxSize: 44,
                iconSize: 22,
                emphasized: isActive || isRunning,
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Wrap(
                      spacing: 6,
                      runSpacing: 4,
                      crossAxisAlignment: WrapCrossAlignment.center,
                      children: [
                        Text(
                          instance.name,
                          style: Theme.of(context).textTheme.titleMedium
                              ?.copyWith(
                                color: theme.text,
                                fontWeight: FontWeight.w700,
                              ),
                        ),
                        if (isActive)
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 8,
                              vertical: 2,
                            ),
                            decoration: BoxDecoration(
                              color: theme.primaryContainer,
                              borderRadius: BorderRadius.circular(8),
                            ),
                            child: Text(
                              '当前焦点',
                              style: Theme.of(context).textTheme.labelSmall
                                  ?.copyWith(
                                    color: theme.primary,
                                    fontWeight: FontWeight.w700,
                                  ),
                            ),
                          ),
                      ],
                    ),
                    const SizedBox(height: 3),
                    Text(
                      '${instance.hostname} · ${instance.engineLabel} · '
                      '${instance.cpuCores}C / ${(instance.ramMb / 1024).toStringAsFixed(1)} GB / ${instance.diskGb} GB',
                      style: Theme.of(context).textTheme.bodySmall
                          ?.copyWith(color: theme.textDim),
                    ),
                  ],
                ),
              ),
              SizedBox(
                width: 48,
                height: 48,
                child: IconButton(
                  key: ValueKey('instance_more_${instance.id}'),
                  tooltip: '更多操作',
                  onPressed: onOpenMenu,
                  icon: Icon(Icons.more_vert_rounded, color: theme.textDim),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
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
                  color: statusColor.withValues(alpha: 0.14),
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(
                    color: statusColor.withValues(alpha: 0.42),
                  ),
                ),
                child: Text(
                  '${instanceStatusGlyph(instance.status)} ${instanceStatusLabel(instance.status)}',
                  style: Theme.of(context).textTheme.labelSmall?.copyWith(
                    color: statusColor,
                    fontWeight: FontWeight.w700,
                  ),
                ),
              ),
              if (instance.statusDetail != null &&
                  instance.statusDetail!.isNotEmpty)
                Text(
                  instance.statusDetail!,
                  style: Theme.of(context).textTheme.bodySmall
                      ?.copyWith(color: theme.textDim),
                ),
            ],
          ),
          const SizedBox(height: 12),
          // Asymmetric button hierarchy: single balanced row on >=320dp normal scale,
          // wrapping cleanly at 200% accessibility text scale (all targets >=48dp).
          LayoutBuilder(
            builder: (context, box) {
              final textScale = MediaQuery.textScalerOf(context).scale(1.0);
              final singleRow = box.maxWidth >= 300 && textScale < 1.4;
              final primaryButton = ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48, minWidth: 140),
                child: FilledButton.icon(
                  key: ValueKey('instance_primary_${instance.id}'),
                  onPressed: onPrimaryAction,
                  style: FilledButton.styleFrom(
                    backgroundColor: theme.primary,
                    foregroundColor: theme.onPrimary,
                    padding: const EdgeInsets.symmetric(horizontal: 14),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(14),
                    ),
                  ),
                  icon: OrchestellaIcon(
                    primaryIcon,
                    size: 16,
                    color: theme.onPrimary,
                  ),
                  label: Text(primaryLabel),
                ),
              );
              final detailButton = ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: OutlinedButton(
                  key: ValueKey('instance_detail_btn_${instance.id}'),
                  onPressed: onOpenDetail,
                  style: OutlinedButton.styleFrom(
                    padding: const EdgeInsets.symmetric(horizontal: 12),
                    side: BorderSide(color: theme.rimBorder),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(14),
                    ),
                  ),
                  child: Text('详情', style: TextStyle(color: theme.text)),
                ),
              );
              final stopButton = onStop != null
                  ? ConstrainedBox(
                      constraints: const BoxConstraints(
                        minHeight: 48,
                        minWidth: 64,
                      ),
                      child: OutlinedButton(
                        key: ValueKey('instance_stop_btn_${instance.id}'),
                        onPressed: onStop,
                        style: OutlinedButton.styleFrom(
                          padding: const EdgeInsets.symmetric(horizontal: 12),
                          side: BorderSide(
                            color: theme.statusError.withValues(alpha: 0.45),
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
                    )
                  : null;

              if (singleRow) {
                return Row(
                  children: [
                    Expanded(child: primaryButton),
                    const SizedBox(width: 8),
                    detailButton,
                    if (stopButton != null) ...[
                      const SizedBox(width: 8),
                      stopButton,
                    ],
                  ],
                );
              }
              return Wrap(
                spacing: 8,
                runSpacing: 8,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [primaryButton, detailButton, ?stopButton],
              );
            },
          ),
        ],
      ),
    );

    return OpticalBreathingRim(
      isRunning: showRunningGlow,
      reduceMotion: reduceMotion,
      borderRadius: theme.cornerRadius,
      accentColor: theme.statusRunning,
      staticBorderColor: theme.rimBorder,
      child: card,
    );
  }
}
