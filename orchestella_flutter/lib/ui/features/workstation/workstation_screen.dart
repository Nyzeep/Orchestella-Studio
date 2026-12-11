import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../core/glass/optical_glass_host.dart';
import '../../core/glass/optical_glass_tier.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/motion/interruptible_detail_sheet.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../distros/create_instance_wizard_screen.dart';
import '../distros/distros_screen.dart';
import '../hardware/hardware_screen.dart';
import '../instances/instance_detail_screen.dart';
import '../instances/instances_screen.dart';
import '../settings/about_screen.dart';
import '../settings/compat_explanation_screen.dart';
import '../settings/guest_features_screen.dart';
import '../settings/log_viewer_screen.dart';
import '../settings/settings_screen.dart';
import '../settings/settings_sub_screen.dart';
import '../theme_studio/theme_studio_screen.dart';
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
    this.previewWallpaperAsset,
  });

  final WorkstationViewModel viewModel;
  final OrchestellaGlassHostController? glassHostController;
  final void Function(OpticalGlassResolution resolution)?
  onResolvedDockGlassTier;
  final String? previewWallpaperAsset;

  @override
  State<WorkstationScreen> createState() => _WorkstationScreenState();
}

class _WorkstationScreenState extends State<WorkstationScreen> {
  late final OrchestellaGlassHostController _hostController;
  late final bool _ownsHostController;
  final ScrollController _scrollController = ScrollController();
  final GlobalKey _viewportKey = GlobalKey(debugLabel: 'workstation_viewport');
  final GlobalKey _primaryDeckKey = GlobalKey(debugLabel: 'primary_deck_box');
  final GlobalKey _dockKey = GlobalKey(debugLabel: 'workstation_dock_bounds');
  final FocusScopeNode _tabBodyFocusScope = FocusScopeNode(
    debugLabel: 'workstation_tab_body_scope',
  );
  bool _primaryDeckVisible = true;
  bool _visibilityCheckScheduled = false;
  bool _hadOpenSubpage = false;
  FocusNode? _subpageTriggerFocus;
  FocusNode? _lastScrolledFocus;

  @override
  void initState() {
    super.initState();
    if (widget.glassHostController != null) {
      _hostController = widget.glassHostController!;
      _ownsHostController = false;
      if (widget.viewModel.glassFrameBudgetDowngraded &&
          !_hostController.frameBudgetDowngraded) {
        _hostController.latchFrameBudgetDowngrade();
      }
    } else {
      final refreshRate =
          WidgetsBinding.instance.platformDispatcher.implicitView?.display.refreshRate;
      _hostController = OrchestellaGlassHostController(
        requestedTier: widget.viewModel.requestedGlassTier,
        frameBudgetMs: refreshRate != null && refreshRate.isFinite && refreshRate > 0
            ? 1000 / refreshRate
            : 16.67,
        initialFrameBudgetDowngraded:
            widget.viewModel.glassFrameBudgetDowngraded,
        onDeviceCapDowngraded: widget.viewModel.recordGlassDeviceCapDowngrade,
      );
      _ownsHostController = true;
    }
    _hostController.addListener(_syncHostCapDowngrade);
    widget.viewModel.addListener(_syncGlassTier);
    _scrollController.addListener(_schedulePrimaryDeckVisibilityCheck);
    FocusManager.instance.addListener(_onPrimaryFocusChanged);
  }

  bool _isDescendantOf(FocusNode node, FocusScopeNode scope) {
    FocusNode? cur = node.parent;
    while (cur != null) {
      if (identical(cur, scope)) return true;
      cur = cur.parent;
    }
    return false;
  }

  void _onPrimaryFocusChanged() {
    if (!mounted || widget.viewModel.hasOpenSubpage) return;
    final focus = FocusManager.instance.primaryFocus;
    if (focus == null ||
        identical(focus, _lastScrolledFocus) ||
        !_isDescendantOf(focus, _tabBodyFocusScope)) {
      return;
    }
    _lastScrolledFocus = focus;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !focus.hasPrimaryFocus) return;
      final focusCtx = focus.context;
      if (focusCtx == null) return;
      final focusRo = focusCtx.findRenderObject();
      final dockRo = _dockKey.currentContext?.findRenderObject();
      if (focusRo is! RenderBox || dockRo is! RenderBox) return;
      if (!focusRo.attached || !dockRo.attached) return;
      if (!focusRo.hasSize || !dockRo.hasSize) return;
      final scrollable = Scrollable.maybeOf(focusCtx);
      if (scrollable == null) return;
      final focusedBottom = focusRo
          .localToGlobal(Offset(0, focusRo.size.height))
          .dy;
      final dockTop = dockRo.localToGlobal(Offset.zero).dy;
      const clearance = 8.0;
      if (focusedBottom > dockTop - clearance) {
        final overlap = focusedBottom - (dockTop - clearance);
        final next = (scrollable.position.pixels + overlap).clamp(
          scrollable.position.minScrollExtent,
          scrollable.position.maxScrollExtent,
        );
        if ((next - scrollable.position.pixels).abs() > 0.5) {
          scrollable.position.jumpTo(next);
        }
      }
    });
  }

  void _syncHostCapDowngrade() {
    if (_hostController.frameBudgetDowngraded &&
        !widget.viewModel.glassFrameBudgetDowngraded) {
      widget.viewModel.recordGlassDeviceCapDowngrade();
    }
  }

  void _syncGlassTier() {
    _hostController.setRequestedTier(widget.viewModel.requestedGlassTier);
    final hasSubpage = widget.viewModel.hasOpenSubpage;
    if (hasSubpage && !_hadOpenSubpage) {
      _subpageTriggerFocus = FocusManager.instance.primaryFocus;
    } else if (!hasSubpage && _hadOpenSubpage) {
      final restore = _subpageTriggerFocus;
      _subpageTriggerFocus = null;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (restore != null &&
            restore.context != null &&
            restore.canRequestFocus) {
          restore.requestFocus();
        }
      });
    }
    _hadOpenSubpage = hasSubpage;
  }

  void _closeActiveSubpage() {
    final vm = widget.viewModel;
    if (vm.themeStudioOpen) {
      vm.closeThemeStudio();
    } else if (vm.wizardOpen) {
      vm.closeWizard();
    } else if (vm.settingsSubpage != null) {
      vm.closeSettingsSubpage();
    } else if (vm.detailInstanceId != null) {
      vm.closeInstanceDetail();
    }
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
    if (!deckRo.attached || !viewportRo.attached) return;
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
    FocusManager.instance.removeListener(_onPrimaryFocusChanged);
    _tabBodyFocusScope.dispose();
    _hostController.removeListener(_syncHostCapDowngrade);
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
          preferPlainSurfaces: vm.highContrast || vm.reduceTransparency,
          artworkVisible: vm.backdropMode == OpticalBackdropMode.wallpaper,
          child: PopScope(
            canPop: !vm.detailSheetOpen && !vm.hasOpenSubpage,
            onPopInvokedWithResult: (didPop, _) {
              if (!didPop) {
                if (vm.themeStudioOpen) {
                  vm.closeThemeStudio();
                } else if (vm.wizardOpen) {
                  vm.closeWizard();
                } else if (vm.settingsSubpage != null) {
                  vm.closeSettingsSubpage();
                } else if (vm.detailInstanceId != null) {
                  vm.closeInstanceDetail();
                } else if (vm.detailSheetOpen) {
                  vm.closeDetailSheet();
                }
              }
            },
            child: Scaffold(
              backgroundColor: theme.background,
              body: vm.hasOpenSubpage
                  ? Shortcuts(
                      shortcuts: const <ShortcutActivator, Intent>{
                        SingleActivator(LogicalKeyboardKey.escape):
                            DismissIntent(),
                      },
                      child: Actions(
                        actions: <Type, Action<Intent>>{
                          DismissIntent: CallbackAction<DismissIntent>(
                            onInvoke: (_) {
                              _closeActiveSubpage();
                              return null;
                            },
                          ),
                        },
                        child: FocusScope(
                          autofocus: true,
                          child: vm.themeStudioOpen
                              ? ThemeStudioScreen(
                                  key: const ValueKey(
                                    'workstation_theme_studio_screen',
                                  ),
                                  viewModel: vm,
                                  onClose: vm.closeThemeStudio,
                                  previewWallpaperAsset:
                                      widget.previewWallpaperAsset,
                                )
                              : vm.wizardOpen
                              ? CreateInstanceWizardScreen(
                                  key: const ValueKey(
                                    'create_instance_wizard_screen',
                                  ),
                                  viewModel: vm,
                                  initialDistroId: vm.wizardInitialDistroId,
                                  onClose: vm.closeWizard,
                                )
                              : vm.settingsSubpage != null
                              ? switch (vm.settingsSubpage) {
                                  'system' => SettingsSubScreen(
                                    key: const ValueKey('settings_sub_screen'),
                                    viewModel: vm,
                                    onClose: vm.closeSettingsSubpage,
                                  ),
                                  'guest_features' => GuestFeaturesScreen(
                                    key: const ValueKey(
                                      'guest_features_screen',
                                    ),
                                    viewModel: vm,
                                    onClose: vm.closeSettingsSubpage,
                                  ),
                                  'compat' => CompatExplanationScreen(
                                    key: const ValueKey(
                                      'compat_explanation_screen',
                                    ),
                                    viewModel: vm,
                                    onClose: vm.closeSettingsSubpage,
                                  ),
                                  'logs' => LogViewerScreen(
                                    key: const ValueKey('log_viewer_screen'),
                                    viewModel: vm,
                                    onClose: vm.closeSettingsSubpage,
                                  ),
                                  _ => AboutScreen(
                                    key: const ValueKey('about_screen'),
                                    viewModel: vm,
                                    onClose: vm.closeSettingsSubpage,
                                  ),
                                }
                              : InstanceDetailScreen(
                                  key: ValueKey(
                                    'instance_detail_${vm.detailInstanceId}',
                                  ),
                                  instanceId: vm.detailInstanceId!,
                                  viewModel: vm,
                                  onClose: vm.closeInstanceDetail,
                                  onOpenLogs: () =>
                                      vm.openSettingsSubpage('logs'),
                                  onOpenGuestFeatures: () =>
                                      vm.openSettingsSubpage('guest_features'),
                                  onOpenCompat: () =>
                                      vm.openSettingsSubpage('compat'),
                                ),
                        ),
                      ),
                    )
                  : LayoutBuilder(
                      key: _viewportKey,
                      builder: (context, constraints) {
                        final safePadding = MediaQuery.paddingOf(context);
                        final isShortLandscape =
                            constraints.maxHeight <= 440 &&
                            constraints.maxWidth >= 520;
                        final isWide = constraints.maxWidth >= 600;
                        final textScale = MediaQuery.textScalerOf(context)
                            .scale(1.0);
                        final dockHeightReserve =
                            (isShortLandscape
                                ? 68.0
                                : (textScale >= 1.5 ? 76.0 : 88.0)) +
                            safePadding.bottom;

                        final contentVersion = (
                          snap?.version,
                          vm.backdropMode,
                          vm.activeTab,
                          vm.wallpaperBlurSigma.round(),
                        );

                        final Widget tabBody = switch (vm.activeTab) {
                          'instances' => InstancesScreen(
                            key: const ValueKey('shell_instances_screen'),
                            viewModel: vm,
                            dockHeightReserve: dockHeightReserve,
                            compact: isShortLandscape,
                            onCreateInstance: vm.openWizard,
                          ),
                          'hardware' => HardwareScreen(
                            key: const ValueKey('shell_hardware_screen'),
                            viewModel: vm,
                            dockHeightReserve: dockHeightReserve,
                            compact: isShortLandscape,
                          ),
                          'distros' => DistrosScreen(
                            key: const ValueKey('shell_distros_screen'),
                            viewModel: vm,
                            dockHeightReserve: dockHeightReserve,
                            compact: isShortLandscape,
                          ),
                          'config' => SettingsScreen(
                            key: const ValueKey('shell_settings_screen'),
                            viewModel: vm,
                            dockHeightReserve: dockHeightReserve,
                            compact: isShortLandscape,
                          ),
                          _ => CustomScrollView(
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
                                            activeEngineLabel:
                                                active?.engineLabel,
                                            isConnected: !vm.bridgeDisconnected,
                                            isRefreshing: vm.loading,
                                            compact: isShortLandscape,
                                            onRefresh: vm.refresh,
                                            onOpenThemeStudio:
                                                vm.openThemeStudio,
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
                                          ] else if (snap?.lastError !=
                                              null) ...[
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
                                                isShortLandscape ||
                                                    textScale >= 1.6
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
                                                    hostConnected:
                                                        !vm.bridgeDisconnected,
                                                    desktopEntryAllowed:
                                                        snap
                                                            ?.capabilities
                                                            .supportsDesktopPublicEntry ??
                                                        false,
                                                    isTrulyRunning: vm
                                                        .isActiveInstanceTrulyRunning,
                                                    isVisible:
                                                        _primaryDeckVisible,
                                                    compact: isShortLandscape,
                                                    commandFeedback:
                                                        vm.commandFeedback,
                                                    reduceMotion:
                                                        vm.reduceMotion,
                                                    onPrimaryAction:
                                                        vm.triggerPrimaryAction,
                                                    onStopAction:
                                                        vm.stopActiveInstance,
                                                    onDesktopAction:
                                                        vm.openActiveDesktop,
                                                    onInspectDetails:
                                                        vm.openDetailSheet,
                                                    onCreateInstance:
                                                        vm.openWizard,
                                                  ),
                                                ),
                                                const SizedBox(width: 14),
                                                Expanded(
                                                  flex: 5,
                                                  child: Column(
                                                    crossAxisAlignment:
                                                        CrossAxisAlignment
                                                            .stretch,
                                                    children: [
                                                      TelemetryMeterStrip(
                                                        telemetry:
                                                            snap?.telemetry ??
                                                            _unknownTelemetry(),
                                                      ),
                                                      const SizedBox(
                                                        height: 12,
                                                      ),
                                                      InstanceSwitcherSection(
                                                        instances: vm
                                                            .secondaryInstances,
                                                        onSelectInstance:
                                                            vm.selectInstance,
                                                        onOpenAllInstances:
                                                            () => vm.selectTab(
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
                                              hostConnected:
                                                  !vm.bridgeDisconnected,
                                              desktopEntryAllowed:
                                                  snap
                                                      ?.capabilities
                                                      .supportsDesktopPublicEntry ??
                                                  false,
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
                                              onCreateInstance: vm.openWizard,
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
                                              onSelectInstance:
                                                  vm.selectInstance,
                                              onOpenAllInstances: () =>
                                                  vm.selectTab('instances'),
                                            ),
                                          ],
                                          if (snap?.recommendationLabel !=
                                              null) ...[
                                            const SizedBox(height: 12),
                                            _RecommendationFooterCard(
                                              title: snap!.recommendationLabel!,
                                              detail:
                                                  snap.recommendationDetail ??
                                                  '',
                                            ),
                                          ],
                                        ],
                                      ),
                                    ),
                                  ),
                                ),
                              ),
                            ],
                          ),
                        };

                        final backdropContent = ExcludeFocus(
                          excluding: vm.detailSheetOpen,
                          child: FocusTraversalOrder(
                            order: const NumericFocusOrder(1),
                            child: Stack(
                              fit: StackFit.expand,
                              children: [
                                OpticalWorkbenchBackdrop(
                                  mode: vm.backdropMode,
                                  wallpaperBlurSigma: vm.wallpaperBlurSigma,
                                  previewWallpaperAsset:
                                      widget.previewWallpaperAsset,
                                ),
                                SafeArea(
                                  bottom: false,
                                  child: FocusScope(
                                    node: _tabBodyFocusScope,
                                    child: tabBody,
                                  ),
                                ),
                              ],
                            ),
                          ),
                        );

                        final overlayChrome = Stack(
                          children: [
                            ExcludeFocus(
                              excluding: vm.detailSheetOpen,
                              child: FocusTraversalOrder(
                                order: const NumericFocusOrder(2),
                                child: IgnorePointer(
                                  ignoring: vm.detailSheetOpen,
                                  child: AnimatedOpacity(
                                    duration: const Duration(milliseconds: 160),
                                    opacity: vm.detailSheetOpen ? 0.0 : 1.0,
                                    child: SafeArea(
                                      top: false,
                                      child: Align(
                                        alignment: Alignment.bottomCenter,
                                        child: Padding(
                                            padding: EdgeInsets.fromLTRB(
                                              14,
                                              0,
                                              14,
                                              isShortLandscape ? 6 : 12,
                                            ),
                                            child: KeyedSubtree(
                                              key: _dockKey,
                                              child: FloatingGlassDock(
                                            key: const ValueKey(
                                              'workstation_floating_dock',
                                            ),
                                            activeKey: vm.activeTab,
                                            compact: isShortLandscape,
                                            gpuRefractionEnabled:
                                                vm.gpuRefractionEnabled,
                                            onResolvedTier:
                                                widget.onResolvedDockGlassTier,
                                            onSelect: (routeKey) {
                                              if (routeKey == 'workstation') {
                                                if (vm.activeTab ==
                                                    'workstation') {
                                                  vm.refresh();
                                                } else {
                                                  vm.selectTab('workstation');
                                                }
                                              } else if (routeKey ==
                                                      'instances' ||
                                                  routeKey == 'hardware' ||
                                                  routeKey == 'distros' ||
                                                  routeKey == 'config') {
                                                vm.selectTab(routeKey);
                                              } else {
                                                vm.openLegacyRoute(routeKey);
                                              }
                                            },
                                            ),
                                          ),
                                        ),
                                      ),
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
                                key: ValueKey((active?.id, vm.detailSheetOpen)),
                                instance: active,
                                onClose: vm.closeDetailSheet,
                                onOpenFullDetail: active == null
                                    ? null
                                    : () => vm.openInstanceDetail(active.id),
                                onOpenLegacyDetail: active == null
                                    ? null
                                    : () => vm.openLegacyRoute(
                                        'instance_detail:${active.id}',
                                      ),
                              ),
                            ),
                          ],
                        );

                        return FocusTraversalGroup(
                          policy: OrderedTraversalPolicy(),
                          child: OrchestellaGlassHost(
                            controller: _hostController,
                            contentVersion: contentVersion,
                            reduceTransparency: vm.reduceTransparency,
                            highContrast: vm.highContrast,
                            lowRamDevice: vm.lowRamDevice,
                            backdrop: backdropContent,
                            overlay: overlayChrome,
                          ),
                        );
                      },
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
    return Semantics(
      container: true,
      liveRegion: true,
      child: DecoratedBox(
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
              OrchestellaIcon(
                OrchestellaIconAssets.icSymWarning,
                size: 20,
                color: theme.statusError,
              ),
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
    return OpticalSurfaceCard(
      borderRadius: theme.cornerRadius - 4,
      hasBackdropArtwork: theme.hasWallpaper,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Padding(
            padding: const EdgeInsets.only(top: 2),
            child: OrchestellaIcon(
              OrchestellaIconAssets.icSymInfo,
              size: 16,
              color: OpticalSurfaceCard.inkOnCard(context, theme.primary),
            ),
          ),
          const SizedBox(width: 10),
          Expanded(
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
                  const SizedBox(height: 3),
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
        ],
      ),
    );
  }
}

class _InstanceDetailOverlayCard extends StatefulWidget {
  const _InstanceDetailOverlayCard({
    super.key,
    required this.instance,
    required this.onClose,
    required this.onOpenFullDetail,
    required this.onOpenLegacyDetail,
  });

  final InstanceSummary? instance;
  final VoidCallback onClose;
  final VoidCallback? onOpenFullDetail;
  final Future<CommandResult> Function()? onOpenLegacyDetail;

  @override
  State<_InstanceDetailOverlayCard> createState() =>
      _InstanceDetailOverlayCardState();
}

class _InstanceDetailOverlayCardState
    extends State<_InstanceDetailOverlayCard> {
  bool _routeFailed = false;
  bool _opening = false;

  Future<void> _openNativeDetail() async {
    final open = widget.onOpenLegacyDetail;
    if (open == null || _opening) return;
    setState(() => _opening = true);
    final result = await open();
    if (!mounted) return;
    setState(() {
      _opening = false;
      _routeFailed =
          result.status == CommandStatus.failed ||
          result.status == CommandStatus.rejected;
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final item = widget.instance;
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
                  if (item != null) ...[
                    DistroEmblemBadge(
                      distroId: item.distroId,
                      boxSize: 38,
                      iconSize: 20,
                      emphasized: true,
                    ),
                    const SizedBox(width: 12),
                  ],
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
                      onPressed: widget.onClose,
                      icon: Icon(Icons.close_rounded, color: theme.text),
                    ),
                  ),
                ],
              ),
              if (item != null) ...[
                const SizedBox(height: 6),
                Semantics(
                  liveRegion: _routeFailed,
                  child: Text(
                    _routeFailed
                        ? InstanceDetailScreen.nativeFallbackError
                        : 'ID: ${item.id} · 引擎: ${item.engineLabel}',
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                      color: _routeFailed ? theme.statusError : theme.textDim,
                    ),
                  ),
                ),
                const SizedBox(height: 6),
                Text(
                  '状态: ${instanceStatusLabel(item.status)}'
                  '${item.statusDetail != null ? ' — ${item.statusDetail}' : ''}',
                  style: Theme.of(context).textTheme.bodyMedium
                      ?.copyWith(color: theme.text),
                ),
                const SizedBox(height: 14),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    if (widget.onOpenFullDetail != null)
                      ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 48),
                        child: FilledButton(
                          key: const ValueKey('detail_sheet_open_flutter_btn'),
                          onPressed: widget.onOpenFullDetail,
                          style: FilledButton.styleFrom(
                            backgroundColor: theme.primary,
                            foregroundColor: theme.onPrimary,
                          ),
                          child: const Text('打开完整实例管理页'),
                        ),
                      ),
                    if (widget.onOpenLegacyDetail != null)
                      ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 48),
                        child: OutlinedButton(
                          key: const ValueKey('detail_sheet_open_native_btn'),
                          onPressed: _opening ? null : _openNativeDetail,
                          style: OutlinedButton.styleFrom(
                            foregroundColor: theme.primaryOnSurface,
                            side: BorderSide(color: theme.controlBorder),
                          ),
                          child: const Text('旧版原生详情（退路）'),
                        ),
                      ),
                  ],
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }
}
