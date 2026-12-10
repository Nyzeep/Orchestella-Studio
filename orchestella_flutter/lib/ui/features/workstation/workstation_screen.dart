import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/glass/optical_glass_host.dart';
import '../../core/glass/optical_glass_tier.dart';
import '../../core/motion/interruptible_detail_sheet.dart';
import '../../core/theme/optical_tokens.dart';
import 'widgets/floating_glass_dock.dart';
import 'widgets/instance_switcher_section.dart';
import 'widgets/primary_instance_deck.dart';
import 'widgets/telemetry_meter_strip.dart';
import 'widgets/workstation_status_ribbon.dart';
import 'workstation_view_model.dart';

/// Precision Optical Workbench main Workstation screen.
class WorkstationScreen extends StatefulWidget {
  const WorkstationScreen({
    super.key,
    required this.viewModel,
    this.glassHostController,
    this.onResolvedDockGlassTier,
  });

  final WorkstationViewModel viewModel;
  final OrchestellaGlassHostController? glassHostController;
  final void Function(OpticalGlassResolution resolution)?
  onResolvedDockGlassTier;

  @override
  State<WorkstationScreen> createState() => _WorkstationScreenState();
}

class _WorkstationScreenState extends State<WorkstationScreen> {
  late final OrchestellaGlassHostController _hostController;
  late final bool _ownsHostController;
  final ScrollController _scrollController = ScrollController();
  final GlobalKey _viewportKey = GlobalKey(debugLabel: 'workstation_viewport');
  final GlobalKey _primaryDeckKey = GlobalKey(debugLabel: 'primary_deck_box');
  bool _primaryDeckVisible = true;
  bool _visibilityCheckScheduled = false;

  @override
  void initState() {
    super.initState();
    if (widget.glassHostController != null) {
      _hostController = widget.glassHostController!;
      _ownsHostController = false;
    } else {
      _hostController = OrchestellaGlassHostController(
        requestedTier: widget.viewModel.requestedGlassTier,
      );
      _ownsHostController = true;
    }
    widget.viewModel.addListener(_syncGlassTier);
    _scrollController.addListener(_schedulePrimaryDeckVisibilityCheck);
  }

  void _syncGlassTier() {
    _hostController.setRequestedTier(widget.viewModel.requestedGlassTier);
  }

  void _schedulePrimaryDeckVisibilityCheck() {
    if (_visibilityCheckScheduled || !mounted) return;
    _visibilityCheckScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _visibilityCheckScheduled = false;
      if (!mounted) return;
      _updatePrimaryDeckVisibility();
    });
  }

  void _updatePrimaryDeckVisibility() {
    final deckRo = _primaryDeckKey.currentContext?.findRenderObject();
    final viewportRo = _viewportKey.currentContext?.findRenderObject();
    if (deckRo is! RenderBox || viewportRo is! RenderBox) return;
    if (!deckRo.hasSize || !viewportRo.hasSize) return;
    final topLeft = deckRo.localToGlobal(Offset.zero, ancestor: viewportRo);
    final deckRect = topLeft & deckRo.size;
    final viewportRect = Offset.zero & viewportRo.size;
    final visible =
        deckRect.bottom > viewportRect.top + 4 &&
        deckRect.top < viewportRect.bottom - 4;
    if (_primaryDeckVisible != visible && mounted) {
      setState(() {
        _primaryDeckVisible = visible;
      });
    }
  }

  @override
  void dispose() {
    _scrollController.removeListener(_schedulePrimaryDeckVisibilityCheck);
    _scrollController.dispose();
    widget.viewModel.removeListener(_syncGlassTier);
    if (_ownsHostController) {
      _hostController.dispose();
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.viewModel,
      builder: (context, _) {
        final vm = widget.viewModel;
        final snap = vm.snapshot;
        final theme = vm.opticalTheme;
        final active = vm.activeInstance;

        return OpticalTheme(
          data: theme,
          child: PopScope(
            canPop: !vm.detailSheetOpen,
            onPopInvokedWithResult: (didPop, _) {
              if (!didPop && vm.detailSheetOpen) {
                vm.closeDetailSheet();
              }
            },
            child: Scaffold(
              backgroundColor: theme.background,
              body: SafeArea(
                child: LayoutBuilder(
                  key: _viewportKey,
                  builder: (context, constraints) {
                    final isShortLandscape =
                        constraints.maxHeight <= 440 &&
                        constraints.maxWidth >= 520;
                    final isWide = constraints.maxWidth >= 600;
                    final textScale = MediaQuery.textScalerOf(context)
                        .scale(1.0);
                    final dockHeightReserve = isShortLandscape
                        ? 68.0
                        : (textScale >= 1.5 ? 76.0 : 88.0);

                    final contentVersion = snap?.version ?? 0;

                    final backdropContent = CustomScrollView(
                      key: const ValueKey('workstation_scroll_view'),
                      controller: _scrollController,
                      slivers: [
                        SliverPadding(
                          padding: EdgeInsets.fromLTRB(
                            16,
                            isShortLandscape || textScale >= 1.6 ? 8 : 14,
                            16,
                            dockHeightReserve + 16,
                          ),
                          sliver: SliverToBoxAdapter(
                            child: Center(
                              child: ConstrainedBox(
                                constraints: const BoxConstraints(
                                  maxWidth: 960,
                                ),
                                child: Column(
                                  crossAxisAlignment:
                                      CrossAxisAlignment.stretch,
                                  children: [
                                    WorkstationStatusRibbon(
                                      instanceCount:
                                          snap?.instances.length ?? 0,
                                      runningCount: vm.runningCount,
                                      activeEngineLabel: active?.engineLabel,
                                      isConnected: !vm.bridgeDisconnected,
                                      isRefreshing: vm.loading,
                                      compact: isShortLandscape,
                                      onRefresh: vm.refresh,
                                      onOpenLegacyShell: () =>
                                          vm.openLegacyRoute(
                                            'legacy_workstation',
                                          ),
                                    ),
                                    if (vm.bridgeDisconnected &&
                                        vm.connectionError != null) ...[
                                      const SizedBox(height: 12),
                                      _ErrorBanner(
                                        key: const ValueKey(
                                          'bridge_disconnected_banner',
                                        ),
                                        message: vm.connectionError!,
                                        onRetry: vm.refresh,
                                      ),
                                    ] else if (snap?.lastError != null) ...[
                                      const SizedBox(height: 12),
                                      _ErrorBanner(
                                        key: const ValueKey(
                                          'host_error_banner',
                                        ),
                                        message: snap!.lastError!.message,
                                        onRetry: vm.refresh,
                                      ),
                                    ],
                                    SizedBox(
                                      height:
                                          isShortLandscape || textScale >= 1.6
                                          ? 8
                                          : 14,
                                    ),
                                    if (isWide)
                                      Row(
                                        crossAxisAlignment:
                                            CrossAxisAlignment.start,
                                        children: [
                                          Expanded(
                                            flex: 6,
                                            child: PrimaryInstanceDeck(
                                              key: _primaryDeckKey,
                                              instance: active,
                                              isTrulyRunning: vm
                                                  .isActiveInstanceTrulyRunning,
                                              isVisible: _primaryDeckVisible,
                                              compact: isShortLandscape,
                                              commandFeedback:
                                                  vm.commandFeedback,
                                              reduceMotion: vm.reduceMotion,
                                              onPrimaryAction:
                                                  vm.triggerPrimaryAction,
                                              onStopAction:
                                                  vm.stopActiveInstance,
                                              onDesktopAction:
                                                  vm.openActiveDesktop,
                                              onInspectDetails:
                                                  vm.openDetailSheet,
                                              onCreateInstance: () =>
                                                  vm.openLegacyRoute('distros'),
                                            ),
                                          ),
                                          const SizedBox(width: 14),
                                          Expanded(
                                            flex: 5,
                                            child: Column(
                                              crossAxisAlignment:
                                                  CrossAxisAlignment.stretch,
                                              children: [
                                                TelemetryMeterStrip(
                                                  telemetry:
                                                      snap?.telemetry ??
                                                      _unknownTelemetry(),
                                                ),
                                                const SizedBox(height: 12),
                                                InstanceSwitcherSection(
                                                  instances:
                                                      vm.secondaryInstances,
                                                  onSelectInstance:
                                                      vm.selectInstance,
                                                  onOpenAllInstances: () =>
                                                      vm.openLegacyRoute(
                                                        'instances',
                                                      ),
                                                ),
                                              ],
                                            ),
                                          ),
                                        ],
                                      )
                                    else ...[
                                      PrimaryInstanceDeck(
                                        key: _primaryDeckKey,
                                        instance: active,
                                        isTrulyRunning:
                                            vm.isActiveInstanceTrulyRunning,
                                        isVisible: _primaryDeckVisible,
                                        compact: isShortLandscape,
                                        commandFeedback: vm.commandFeedback,
                                        reduceMotion: vm.reduceMotion,
                                        onPrimaryAction:
                                            vm.triggerPrimaryAction,
                                        onStopAction: vm.stopActiveInstance,
                                        onDesktopAction: vm.openActiveDesktop,
                                        onInspectDetails: vm.openDetailSheet,
                                        onCreateInstance: () =>
                                            vm.openLegacyRoute('distros'),
                                      ),
                                      const SizedBox(height: 12),
                                      TelemetryMeterStrip(
                                        telemetry:
                                            snap?.telemetry ??
                                            _unknownTelemetry(),
                                      ),
                                      const SizedBox(height: 12),
                                      InstanceSwitcherSection(
                                        instances: vm.secondaryInstances,
                                        onSelectInstance: vm.selectInstance,
                                        onOpenAllInstances: () =>
                                            vm.openLegacyRoute('instances'),
                                      ),
                                    ],
                                    if (snap?.recommendationLabel != null) ...[
                                      const SizedBox(height: 12),
                                      _RecommendationFooterCard(
                                        title: snap!.recommendationLabel!,
                                        detail: snap.recommendationDetail ?? '',
                                      ),
                                    ],
                                  ],
                                ),
                              ),
                            ),
                          ),
                        ),
                      ],
                    );

                    final overlayChrome = Stack(
                      children: [
                        IgnorePointer(
                          ignoring: vm.detailSheetOpen,
                          child: AnimatedOpacity(
                            duration: const Duration(milliseconds: 160),
                            opacity: vm.detailSheetOpen ? 0.0 : 1.0,
                            child: Align(
                              alignment: Alignment.bottomCenter,
                              child: Padding(
                                padding: EdgeInsets.fromLTRB(
                                  14,
                                  0,
                                  14,
                                  isShortLandscape ? 6 : 12,
                                ),
                                child: FloatingGlassDock(
                                  key: const ValueKey(
                                    'workstation_floating_dock',
                                  ),
                                  activeKey: 'workstation',
                                  compact: isShortLandscape,
                                  onResolvedTier:
                                      widget.onResolvedDockGlassTier,
                                  onSelect: (routeKey) {
                                    if (routeKey == 'workstation') {
                                      vm.refresh();
                                    } else {
                                      vm.openLegacyRoute(routeKey);
                                    }
                                  },
                                ),
                              ),
                            ),
                          ),
                        ),
                        InterruptibleDetailSheet(
                          key: const ValueKey('workstation_detail_sheet'),
                          isOpen: vm.detailSheetOpen,
                          reduceMotion: vm.reduceMotion,
                          onDismiss: vm.closeDetailSheet,
                          child: _InstanceDetailOverlayCard(
                            instance: active,
                            onClose: vm.closeDetailSheet,
                            onOpenLegacyDetail: active == null
                                ? null
                                : () => vm.openLegacyRoute(
                                    'instance_detail:${active.id}',
                                  ),
                          ),
                        ),
                      ],
                    );

                    return OrchestellaGlassHost(
                      controller: _hostController,
                      contentVersion: contentVersion,
                      reduceTransparency: vm.reduceTransparency,
                      highContrast: vm.highContrast,
                      lowRamDevice: vm.lowRamDevice,
                      backdrop: backdropContent,
                      overlay: overlayChrome,
                    );
                  },
                ),
              ),
            ),
          ),
        );
      },
    );
  }

  TelemetrySnapshot _unknownTelemetry() => TelemetrySnapshot(
    cpuKnown: false,
    cpuHostCores: 0,
    cpuAllocatedCores: 0,
    ramKnown: false,
    ramUsedBytes: 0,
    ramTotalBytes: 0,
    storageKnown: false,
    storageUsedBytes: 0,
    storageTotalBytes: 0,
    sampledAtEpochMs: 0,
  );
}

class _ErrorBanner extends StatelessWidget {
  const _ErrorBanner({super.key, required this.message, required this.onRetry});

  final String message;
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return DecoratedBox(
      decoration: BoxDecoration(
        color: theme.statusError.withValues(alpha: 0.14),
        borderRadius: BorderRadius.circular(14),
        border: Border.all(
          color: theme.statusError.withValues(alpha: 0.55),
          width: 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
        child: Row(
          children: [
            Icon(Icons.error_outline_rounded, color: theme.statusError),
            const SizedBox(width: 10),
            Expanded(
              child: Text(
                message,
                style: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(color: theme.text),
                softWrap: true,
              ),
            ),
            ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 48),
              child: TextButton(
                onPressed: onRetry,
                child: Text('重试', style: TextStyle(color: theme.statusError)),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _RecommendationFooterCard extends StatelessWidget {
  const _RecommendationFooterCard({required this.title, required this.detail});

  final String title;
  final String detail;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return DecoratedBox(
      decoration: BoxDecoration(
        color: theme.surface,
        borderRadius: BorderRadius.circular(theme.cornerRadius - 4),
        border: Border.all(color: theme.rimBorder, width: 1),
      ),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              title,
              style: Theme.of(context).textTheme.labelLarge
                  ?.copyWith(color: theme.text),
              softWrap: true,
            ),
            if (detail.isNotEmpty) ...[
              const SizedBox(height: 4),
              Text(
                detail,
                style: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(color: theme.textDim),
                softWrap: true,
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _InstanceDetailOverlayCard extends StatelessWidget {
  const _InstanceDetailOverlayCard({
    required this.instance,
    required this.onClose,
    required this.onOpenLegacyDetail,
  });

  final InstanceSummary? instance;
  final VoidCallback onClose;
  final VoidCallback? onOpenLegacyDetail;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final item = instance;
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 540),
        child: OpticalGlassPane(
          tierOverride: OpticalGlassTier.solid,
          borderRadius: BorderRadius.circular(24),
          padding: const EdgeInsets.all(20),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      item?.name ?? '实例详情',
                      style: Theme.of(context).textTheme.titleMedium?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                  ),
                  SizedBox(
                    width: 48,
                    height: 48,
                    child: IconButton(
                      key: const ValueKey('detail_sheet_close_btn'),
                      tooltip: '关闭详情弹层',
                      onPressed: onClose,
                      icon: Icon(Icons.close_rounded, color: theme.text),
                    ),
                  ),
                ],
              ),
              if (item != null) ...[
                const SizedBox(height: 6),
                Text(
                  'ID: ${item.id} · 引擎: ${item.engineLabel}',
                  style: Theme.of(context).textTheme.bodySmall
                      ?.copyWith(color: theme.textDim),
                ),
                const SizedBox(height: 6),
                Text(
                  '状态: ${instanceStatusLabel(item.status)}'
                  '${item.statusDetail != null ? ' — ${item.statusDetail}' : ''}',
                  style: Theme.of(context).textTheme.bodyMedium
                      ?.copyWith(color: theme.text),
                ),
                const SizedBox(height: 14),
                if (onOpenLegacyDetail != null)
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: OutlinedButton(
                      key: const ValueKey('detail_sheet_open_native_btn'),
                      onPressed: onOpenLegacyDetail,
                      child: const Text('打开完整实例管理页（旧版退路）'),
                    ),
                  ),
              ],
            ],
          ),
        ),
      ),
    );
  }
}
