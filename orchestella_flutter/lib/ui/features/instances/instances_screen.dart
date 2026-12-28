import 'package:flutter/rendering.dart' show RenderSliver;
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/motion/optical_breathing_rim.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/catalog_view.dart';
import '../shared/backup_banner.dart';
import '../shared/session_commands.dart';
import '../shared/compat_lab_entry.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../shared/section_masthead.dart';
import '../workstation/workstation_view_model.dart';

import 'instance_catalog.dart';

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
  InstanceCatalog get _catalog => widget.viewModel.catalog;
  late final _searchController = TextEditingController(text: _catalog.query);
  final _searchFocus = FocusNode();
  late final _scroll = ScrollController(
    initialScrollOffset: _catalog.offset,
    keepScrollOffset: false,
  )..addListener(_savePosition);
  String? _bannerMessage;
  final _backupOwner = Object();
  bool _bannerIsError = false;
  final _stopReceipts = <String, CommandResult>{};
  final _stopErrors = <String, String>{};

  @override
  void didUpdateWidget(InstancesScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!identical(widget.viewModel, oldWidget.viewModel)) {
      _stopReceipts.clear();
      _stopErrors.clear();
      return;
    }
    _reconcileStops();
  }

  void _reconcileStops() {
    if (_stopReceipts.isEmpty && _stopErrors.isEmpty) return;
    final vm = widget.viewModel;
    final guests = vm.snapshot?.instances ?? const <InstanceSummary>[];
    bool finished(String id) => !guests.any(
      (item) =>
          item.id == id &&
          item.status != InstanceStatus.stopped &&
          item.status != InstanceStatus.suspended,
    );
    _stopErrors.removeWhere((id, _) => finished(id));
    _stopReceipts.removeWhere((id, receipt) {
      final message = vm.takeStopFailure(receipt.requestId);
      if (finished(id)) return true;
      if (message == null) return false;
      _stopErrors[id] = message;
      return true;
    });
  }

  Future<void> _stop(String id) async {
    final vm = widget.viewModel;
    final reply = await vm.stopInstanceById(id);
    if (!mounted ||
        !identical(vm, widget.viewModel) ||
        reply.status == CommandStatus.deduplicated) {
      return;
    }
    setState(() {
      _stopErrors.remove(id);
      _stopReceipts.remove(id);
      _bannerMessage = null;
      if (reply.status == CommandStatus.accepted) {
        _stopReceipts[id] = reply;
        _reconcileStops();
      } else if (reply.status == CommandStatus.completed) {
        _bannerIsError = false;
        _bannerMessage = reply.message ?? '实例已停止';
      } else {
        _stopErrors[id] = reply.message ?? '停止实例失败，请刷新后核对。';
      }
    });
  }

  Widget? _stopNotice(InstanceSummary item) {
    final id = item.id;
    final error = _stopErrors[id];
    if (error != null) {
      return OpticalErrorBanner(
        key: ValueKey('instance_stop_error_$id'),
        message: error,
        onDismiss: () => setState(() => _stopErrors.remove(id)),
      );
    }
    final receipt = _stopReceipts[id];
    if (receipt == null || !item.canStop) return null;
    return OpticalInfoBanner(
      key: ValueKey('instance_stop_pending_$id'),
      message: receipt.message ?? '正在等待实例停止结果',
    );
  }

  void _savePosition() {
    if (_scroll.hasClients) {
      _catalog.offset = _scroll.offset.clamp(
        0.0,
        _scroll.position.maxScrollExtent,
      );
    }
  }

  @override
  void dispose() {
    _searchController.dispose();
    _searchFocus.dispose();
    _scroll.dispose();
    super.dispose();
  }

  void _change(VoidCallback edit) {
    setState(edit);
    if (!_scroll.hasClients) return;
    // In a short IME window the masthead can be taller than the remaining
    // viewport. Reset to the pinned search, not above it, on typing or clear.
    final pinned =
        _searchFocus.hasFocus && View.of(context).viewInsets.bottom > 0
        ? _searchFocus.context?.findAncestorRenderObjectOfType<RenderSliver>()
        : null;
    final start = (pinned?.constraints.precedingScrollExtent ?? 0.0).clamp(
      0.0,
      _scroll.position.maxScrollExtent,
    );
    if (_scroll.offset != start) _scroll.jumpTo(start);
  }

  void _reset() {
    _searchController.clear();
    _change(_catalog.reset);
    _searchFocus.unfocus();
  }

  Future<void> _options() async {
    _searchFocus.unfocus();
    final t = OpticalTheme.of(context);
    final catalog = _catalog;
    final choices = catalog.distros;
    await showModalBottomSheet<void>(
      context: context,
      useSafeArea: true,
      showDragHandle: true,
      isScrollControlled: true,
      backgroundColor: t.surface,
      builder: (sheet) {
        Widget option(
          String key,
          String title,
          bool selected,
          VoidCallback onSelect,
        ) {
          return ListTile(
            key: ValueKey(key),
            selected: selected,
            selectedColor: t.primaryOnSurface,
            title: Text(title, maxLines: 2, overflow: TextOverflow.ellipsis),
            trailing: selected ? const Icon(Icons.check_rounded) : null,
            onTap: () {
              Navigator.pop(sheet);
              if (mounted) _change(onSelect);
            },
          );
        }

        Widget heading(String label) => Semantics(
          header: true,
          child: Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 4),
            child: Text(
              label,
              style: Theme.of(context).textTheme.titleMedium
                  ?.copyWith(color: t.textDim, fontWeight: FontWeight.w600),
            ),
          ),
        );
        return SafeArea(
          top: false,
          child: ConstrainedBox(
            constraints: BoxConstraints(
              maxHeight: MediaQuery.sizeOf(sheet).height * .73,
            ),
            child: ListView(
              shrinkWrap: true,
              padding: const EdgeInsets.symmetric(horizontal: 10),
              children: [
                heading('排序'),
                option(
                  'instances_sort_default',
                  '默认顺序',
                  !catalog.byName,
                  () => catalog.byName = false,
                ),
                option(
                  'instances_sort_name',
                  '按名称排序',
                  catalog.byName,
                  () => catalog.byName = true,
                ),
                const Divider(),
                heading('发行版'),
                option(
                  'instances_distro_all',
                  '全部发行版',
                  catalog.distro == null,
                  () => catalog.distro = null,
                ),
                for (final id in choices)
                  option(
                    'instances_distro_$id',
                    _distroName(id),
                    catalog.distro == id,
                    () => catalog.distro = id,
                  ),
              ],
            ),
          ),
        );
      },
    );
  }

  String _distroName(String id) {
    final name = DistroIcon.displayNameFor(id);
    return name == 'Linux' ? id : name;
  }

  Widget _search(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final selected = _catalog.hasOptions;
    return CallbackShortcuts(
      bindings: {
        const SingleActivator(LogicalKeyboardKey.escape): () {
          if (_searchController.text.isNotEmpty) {
            _searchController.clear();
            _change(() => _catalog.query = '');
          } else {
            _searchFocus.unfocus();
          }
        },
      },
      child: CatalogSearch(
        fieldKey: const ValueKey('instances_search_field'),
        clearKey: const ValueKey('instances_clear_search_btn'),
        focusNode: _searchFocus,
        controller: _searchController,
        hint: '搜索实例名称或主机名',
        onQueryChanged: (v) => _change(() => _catalog.query = v),
        filters: const [],
        trailing: Tooltip(
          message: '发行版与排序',
          child: Semantics(
            button: true,
            selected: selected,
            child: InkWell(
              key: const ValueKey('instances_options_btn'),
              customBorder: const CircleBorder(),
              onTap: _options,
              child: SizedBox.square(
                dimension: 48,
                child: Center(
                  child: DecoratedBox(
                    decoration: BoxDecoration(
                      color: selected ? theme.activeFill : null,
                      shape: BoxShape.circle,
                    ),
                    child: Padding(
                      padding: const EdgeInsets.all(8),
                      child: OrchestellaIcon(
                        OrchestellaIconAssets.icSymTune,
                        size: 20,
                        color: selected ? theme.activeInk : theme.bubbleInk,
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }

  Future<void> _confirmAndDelete(InstanceSummary item) async {
    if (item.status == InstanceStatus.running ||
        item.status == InstanceStatus.preparing) {
      final label = disambiguatedInstanceLabel(
        item,
        widget.viewModel.snapshot?.instances ?? const <InstanceSummary>[],
      );
      setState(() {
        _bannerMessage = '实例「$label」正在运行，请先彻底关机后再删除。';
        _bannerIsError = true;
      });
      return;
    }
    final phrase = await OpticalConfirmDialog.show(
      context,
      title: '永久删除实例',
      message:
          '将永久删除「${item.name}」（${item.hostname}，ID：${item.id}）及其根文件系统卷，无法撤销。',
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
      subtitle: '${item.hostname} · ${item.engineLabel} · ${item.id}',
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
              !widget.viewModel.backups.busy &&
              (item.status == InstanceStatus.stopped ||
                  item.status == InstanceStatus.error),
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
        final result = await widget.viewModel.selectInstance(item.id);
        if (!mounted) return;
        final label = disambiguatedInstanceLabel(
          item,
          widget.viewModel.snapshot?.instances ?? const <InstanceSummary>[],
        );
        setState(() {
          _bannerIsError =
              result.status == CommandStatus.failed ||
              result.status == CommandStatus.rejected;
          _bannerMessage = _bannerIsError
              ? '未能切换实例，请刷新后重试。'
              : '已将「$label」设为当前焦点实例';
        });
      case 'stop':
        await _stop(item.id);
      case 'clone':
        final res = await widget.viewModel.cloneInstanceById(item.id);
        if (mounted) {
          setState(() {
            _bannerMessage = res.message ?? '克隆操作已提交';
            _bannerIsError = res.status != CommandStatus.completed;
          });
        }
      case 'backup':
        await widget.viewModel.exportInstanceBackup(
          item.id,
          owner: _backupOwner,
        );
      case 'delete':
        await _confirmAndDelete(item);
    }
  }

  @override
  Widget build(BuildContext context) => LayoutBuilder(builder: _buildCatalog);

  Widget _buildCatalog(BuildContext context, BoxConstraints box) {
    final vm = widget.viewModel;
    final allInstances = vm.snapshot?.instances ?? const <InstanceSummary>[];
    final filtered = _catalog.results(allInstances);
    final activeId = vm.activeInstance?.id;

    // Enforce single running glow rule: at most ONE card displays the running
    // breathing rim on screen (prefer active instance if running, else first running).
    String? glowingRunningId;
    for (final item in filtered) {
      if (item.status == InstanceStatus.running ||
          item.status == InstanceStatus.preparing) {
        if (item.id == activeId) {
          glowingRunningId = item.id;
          break;
        }
        glowingRunningId ??= item.id;
      }
    }

    // A tall persistent toolbar can obscure results on short screens or
    // with enlarged text. Keep search pinned but let the filters scroll
    // with the summary in those cases.
    final inline =
        widget.compact &&
        View.of(context).viewInsets.bottom == 0 &&
        CatalogToolbar.fits(context, box.maxWidth - 48);
    final pinFilters =
        inline ||
        (!widget.compact &&
            MediaQuery.sizeOf(context).height >= 540 &&
            MediaQuery.textScalerOf(context).scale(13) <= 17);
    final filters = Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        CatalogFilterBar(
          children: [
            for (final f in const [
              (InstanceFilter.all, '全部', 'all'),
              (InstanceFilter.running, '运行中', 'running'),
              (InstanceFilter.stopped, '已停止', 'stopped'),
              (InstanceFilter.abnormal, '异常', 'abnormal'),
            ])
              CatalogFilter(
                key: ValueKey('instances_filter_${f.$3}'),
                label: f.$2,
                selected: _catalog.status == f.$1,
                onTap: () => _change(() => _catalog.status = f.$1),
              ),
          ],
        ),
        if (allInstances.isNotEmpty &&
            (_catalog.query.isNotEmpty ||
                _catalog.hasOptions ||
                _catalog.status != InstanceFilter.all))
          Wrap(
            spacing: 6,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              Semantics(
                liveRegion: true,
                child: Text(
                  '找到 ${filtered.length} 个实例',
                  key: const ValueKey('instances_result_count'),
                  style: Theme.of(context).textTheme.labelLarge?.copyWith(
                    fontWeight: FontWeight.w600,
                    color: OpticalSurfaceCard.inkOnCard(
                      context,
                      OpticalTheme.of(context).text,
                    ),
                  ),
                ),
              ),
              if (_catalog.distro case final id?)
                InputChip(
                  label: Text(
                    _distroName(id),
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                  onDeleted: () => _change(() => _catalog.distro = null),
                  deleteButtonTooltipMessage: '取消发行版筛选',
                ),
              if (_catalog.byName)
                InputChip(
                  label: const Text('按名称'),
                  onDeleted: () => _change(() => _catalog.byName = false),
                  deleteButtonTooltipMessage: '恢复默认顺序',
                ),
            ],
          ),
      ],
    );
    return CatalogView(
      scrollKey: const ValueKey('instances_scroll_view'),
      controller: _scroll,
      beforeSearch: Column(
        key: const ValueKey('instance_overview_panel'),
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 12,
        children: [
          _InstancesHeader(
            compact: widget.compact,
            totalCount: allInstances.length,
            runningCount: vm.runningCount,
            onCreateInstance: widget.onCreateInstance,
            onRefresh: vm.refresh,
          ),
          if (!pinFilters)
            OpticalSurfaceCard(
              padding: const EdgeInsets.all(8),
              child: filters,
            ),
        ],
      ),
      pinnedSearch: OpticalSurfaceCard(
        key: const ValueKey('instance_search_panel'),
        padding: const EdgeInsets.all(8),
        child: CatalogToolbar(
          inline: inline,
          search: _search(context),
          filters: pinFilters ? filters : null,
        ),
      ),
      compact: widget.compact,
      dockHeightReserve: widget.dockHeightReserve,
      header: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          BackupBanner(vm: vm, owner: _backupOwner, allowAnyInstance: true),
          if (_catalog.query.isEmpty &&
              _catalog.status == InstanceFilter.all &&
              _catalog.distro == null)
            const CompatLabEntry(standalone: true),
          if (_bannerMessage != null) ...[
            const SizedBox(height: 12),
            if (_bannerIsError)
              OpticalErrorBanner(
                key: const ValueKey('instances_error_banner'),
                message: _bannerMessage!,
                onDismiss: () => setState(() => _bannerMessage = null),
              )
            else
              OpticalInfoBanner(
                message: _bannerMessage!,
                onDismiss: () => setState(() => _bannerMessage = null),
              ),
          ],
          const SizedBox(height: 4),
          if (allInstances.isEmpty)
            OpticalEmptyState(
              key: const ValueKey('instances_empty_state'),
              iconAsset: OrchestellaIconAssets.icOeEngine,
              title: '尚未创建 Linux 实例',
              description: '选择发行版来创建实例。已缓存的镜像可以直接复用。',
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
              onAction: _reset,
            ),
        ],
      ),
      itemCount: filtered.length,
      itemBuilder: (context, index) {
        final item = filtered[index];
        return _InstanceListCard(
          key: ValueKey('instance_card_${item.id}'),
          instance: item,
          distinguish: _catalog.disambiguate(item),
          isActive: item.id == activeId,
          showRunningGlow:
              item.id == glowingRunningId && !vm.bridgeDisconnected,
          reduceMotion: vm.reduceMotion,
          onPrimaryAction: () async {
            if (item.status == InstanceStatus.running && item.canOpenTerminal) {
              await vm.openTerminalById(item.id);
            } else if (item.canLaunch) {
              final res = await vm.startInstanceById(item.id);
              if (mounted) {
                setState(() {
                  _bannerIsError =
                      res.status == CommandStatus.failed ||
                      res.status == CommandStatus.rejected;
                  _bannerMessage = _bannerIsError ? res.message : null;
                });
              }
            } else {
              vm.openInstanceDetail(item.id);
            }
          },
          onStop: item.canStop ? () => _stop(item.id) : null,
          stopNotice: _stopNotice(item),
          onOpenDetail: () => vm.openInstanceDetail(item.id),
          onOpenMenu: () => _openActionMenu(item),
        );
      },
    );
  }
}

class _InstancesHeader extends StatelessWidget {
  const _InstancesHeader({
    required this.totalCount,
    required this.runningCount,
    required this.onCreateInstance,
    required this.compact,
    required this.onRefresh,
  });

  final bool compact;
  final int totalCount;
  final int runningCount;
  final VoidCallback onCreateInstance;
  final VoidCallback onRefresh;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return SectionMasthead(
      title: '实例管理',
      compact: compact,
      subtitle: '$totalCount 个实例  ·  $runningCount 运行中',
      action: Wrap(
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
                backgroundColor: theme.signal,
                foregroundColor: theme.signalInk,
                minimumSize: const Size(80, 48),
                padding: const EdgeInsets.symmetric(horizontal: 16),
                shape: SessionCommands.shape(theme),
              ),
              icon: const Icon(Icons.add_rounded, size: 21),
              label: const Text('新建'),
            ),
          ),
        ],
      ),
    );
  }
}

class _InstanceListCard extends StatelessWidget {
  const _InstanceListCard({
    super.key,
    required this.instance,
    required this.distinguish,
    required this.isActive,
    required this.showRunningGlow,
    required this.reduceMotion,
    required this.onPrimaryAction,
    required this.onStop,
    required this.stopNotice,
    required this.onOpenDetail,
    required this.onOpenMenu,
  });

  final InstanceSummary instance;
  final bool distinguish;
  final bool isActive;
  final bool showRunningGlow;
  final bool reduceMotion;
  final VoidCallback onPrimaryAction;
  final VoidCallback? onStop;
  final Widget? stopNotice;
  final VoidCallback onOpenDetail;
  final VoidCallback onOpenMenu;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final statusColor = theme.statusColor(instance.status);
    final isRunning =
        instance.status == InstanceStatus.running && instance.canOpenTerminal;
    Color ink(Color color) => OpticalSurfaceCard.inkOnCard(context, color);

    final mainInk = isActive ? theme.signalInk : theme.tonalInk;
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
      // The catalog remains a lazy list. Its selected row shares the rim
      // and a lightweight material; never capture a separate texture per row.
      flat: true,
      emphasized: isActive,
      backgroundColor: isActive
          ? Color.alphaBlend(
              theme.signal.withValues(alpha: .075),
              theme.effectiveCardSurface(),
            )
          : null,
      hasBackdropArtwork: theme.hasWallpaper,
      padding: const EdgeInsets.symmetric(horizontal: 13, vertical: 9),
      child: Column(
        mainAxisAlignment: MainAxisAlignment.spaceBetween,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 7,
        children: [
          Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  DistroEmblemBadge(
                    distroId: instance.distroId,
                    boxSize: 40,
                    iconSize: 36,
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
                              maxLines: 2,
                              overflow: TextOverflow.ellipsis,
                              style: Theme.of(context).textTheme.titleMedium
                                  ?.copyWith(
                                    color: theme.text,
                                    fontSize: 16,
                                    fontWeight: FontWeight.w600,
                                  ),
                            ),
                            if (isActive)
                              Text(
                                '当前',
                                style: Theme.of(context).textTheme.labelMedium
                                    ?.copyWith(
                                      color: ink(theme.primary),
                                      fontWeight: FontWeight.w600,
                                    ),
                              ),
                          ],
                        ),
                        const SizedBox(height: 3),
                        Text(
                          '${instance.hostname}  ·  ${instance.engineLabel}',
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                          style: Theme.of(context).textTheme.bodySmall
                              ?.copyWith(color: theme.textDim),
                        ),
                        if (distinguish)
                          Text(
                            'ID · ${instance.id}',
                            key: ValueKey('instance_identity_${instance.id}'),
                            style: Theme.of(context).textTheme.bodySmall
                                ?.copyWith(color: ink(theme.textDim)),
                          ),
                      ],
                    ),
                  ),
                  SizedBox(
                    width: 48,
                    height: 48,
                    child: IconButton(
                      key: ValueKey('instance_more_${instance.id}'),
                      tooltip: '更多操作：${instance.name}（${instance.hostname}）',
                      onPressed: onOpenMenu,
                      icon: Icon(
                        Icons.more_horiz_rounded,
                        color: theme.textDim,
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 3),
              Wrap(
                spacing: 8,
                runSpacing: 6,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  Text(
                    '${instanceStatusGlyph(instance.status)} ${instanceStatusLabel(instance.status)}',
                    style: Theme.of(context).textTheme.labelMedium?.copyWith(
                      color: ink(statusColor),
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                  Text(
                    '${instance.cpuCores} vCPU  ·  ${(instance.ramMb / 1024).toStringAsFixed(1)}\u00A0GiB  ·  ${instance.diskGb}\u00A0GiB',
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                      color: ink(theme.textDim),
                      fontFeatures: const [FontFeature.tabularFigures()],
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
            ],
          ),
          ?stopNotice,
          SessionCommands(
            primary: prism.FilledButton.icon(
              key: ValueKey('instance_primary_${instance.id}'),
              onPressed: onPrimaryAction,
              style: SessionCommands.style(theme, active: isActive),
              icon: OrchestellaIcon(primaryIcon, size: 20, color: mainInk),
              label: Text(primaryLabel, textAlign: TextAlign.center),
            ),
            tools: [
              SessionTool(
                key: ValueKey('instance_detail_btn_${instance.id}'),
                label: '详情',
                hint: '查看 ${instance.name} 详情',
                asset: OrchestellaIconAssets.icSymInfo,
                onPressed: onOpenDetail,
              ),
              if (onStop != null)
                SessionTool(
                  key: ValueKey('instance_stop_btn_${instance.id}'),
                  label: '停止',
                  hint: '停止 ${instance.name}',
                  destructive: true,
                  asset: OrchestellaIconAssets.icSymPowerSettingsNew,
                  onPressed: onStop,
                ),
            ],
          ),
        ],
      ),
    );

    if (!showRunningGlow) return card;
    return OpticalBreathingRim(
      isRunning: true,
      reduceMotion: reduceMotion || OpticalTheme.motionOff(context),
      borderRadius: theme.cardCornerRadius,
      accentColor: instance.status == InstanceStatus.preparing
          ? theme.signal
          : theme.statusRunning,
      staticBorderColor: theme.rimBorder,
      child: card,
    );
  }
}
