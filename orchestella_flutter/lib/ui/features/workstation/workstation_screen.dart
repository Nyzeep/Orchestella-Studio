import 'dart:async';

import 'package:flutter/semantics.dart' show OrdinalSortKey;
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/debug_ui_signals.dart';
import '../../core/glass/optical_glass_host.dart';
import '../../core/glass/optical_glass_tier.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/motion/interruptible_detail_sheet.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/equal_height_row.dart';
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
import '../shared/storage_distribution.dart';
import '../theme_studio/theme_studio_screen.dart';
import 'widgets/floating_glass_dock.dart';
import 'widgets/instance_switcher_section.dart';
import 'widgets/primary_instance_deck.dart';
import 'widgets/project_tasks.dart';
import 'widgets/resource_activity.dart';
import 'widgets/telemetry_meter_strip.dart';
import 'widgets/workstation_status_ribbon.dart';
import 'widgets/workstation_transitions.dart';
import 'workstation_view_model.dart';

/// The five workstation tabs and their detail routes.
class WorkstationScreen extends StatefulWidget {
  const WorkstationScreen({
    super.key,
    required this.viewModel,
    required this.glassHostController,
    this.onResolvedDockGlassTier,
    this.previewWallpaperAsset,
  });

  final WorkstationViewModel viewModel;
  final OrchestellaGlassHostController glassHostController;
  final void Function(OpticalGlassResolution resolution)?
  onResolvedDockGlassTier;
  final String? previewWallpaperAsset;

  @override
  State<WorkstationScreen> createState() => _WorkstationScreenState();
}

class _WorkstationScreenState extends State<WorkstationScreen> {
  OrchestellaGlassHostController get _hostController =>
      widget.glassHostController;
  final ScrollController _scrollController = ScrollController();
  final _resource = ValueNotifier<ResourceKind?>(null);
  String? _cpuInstance;
  final GlobalKey _viewportKey = GlobalKey(debugLabel: 'workstation_viewport');
  final GlobalKey _primaryDeckKey = GlobalKey(debugLabel: 'primary_deck_box');
  final GlobalKey _dockKey = GlobalKey(debugLabel: 'workstation_dock_bounds');
  final FocusScopeNode _tabBodyFocusScope = FocusScopeNode(
    debugLabel: 'workstation_tab_body_scope',
  );
  final ValueNotifier<bool> _primaryDeckVisible = ValueNotifier<bool>(true);
  bool _visibilityCheckScheduled = false;
  bool _hadOpenSubpage = false;
  String _previousTab = 'workstation';
  int _contentRevision = 0;
  int _catalogReset = 0;
  Widget? _tabShell;
  final _movingTabScrolls = <ScrollableState>{};
  FocusNode? _subpageTriggerFocus;
  FocusNode? _lastScrolledFocus;
  String? _terminalPage;
  bool _leavingTerminalPage = false;
  late final AppLifecycleListener _lifecycle;

  Future<void> _refreshOnResume() async {
    if (!mounted) return;
    widget.viewModel.expireSuccesses();
    unawaited(widget.viewModel.refresh());
    if (widget.viewModel.hasOpenSubpage) return;
    try {
      await widget.viewModel.getAppSettings();
    } on Exception {
      // The previously verified settings remain usable while the host resumes.
    }
  }

  Future<void> _openTerminalPage() async {
    const entry = MethodChannel('orchestella/workspace_entry/v1');
    try {
      final route = await entry.invokeListMethod<String?>('initial');
      if (!mounted || route == null || route.length != 2) return;
      final vm = widget.viewModel;
      final page = route.first;
      final id = route.last;
      if (vm.hasOpenSubpage || vm.detailSheetOpen) return;
      if (page == 'instance_detail' && id != null && id.isNotEmpty) {
        vm.openInstanceDetail(id);
        return;
      }
      if (page != 'system' &&
          !(page == 'guest_features' && id != null && id.isNotEmpty)) {
        return;
      }
      _terminalPage = page;
      vm.openSettingsSubpage(page!, instanceId: id);
    } on MissingPluginException {
      // A stand-alone Flutter session has no Android terminal to return to.
    } on PlatformException {
      // Leave the normal workstation available.
    }
  }

  void _closeSettings() {
    if (_leavingTerminalPage) return;
    if (_terminalPage != null &&
        widget.viewModel.settingsSubpage == _terminalPage) {
      _leavingTerminalPage = true;
      SystemNavigator.pop();
      return;
    }
    widget.viewModel.closeSettingsSubpage();
  }

  @override
  void initState() {
    super.initState();
    _hostController.addListener(_syncHostCapDowngrade);
    widget.viewModel.addListener(_syncGlassTier);
    _scrollController.addListener(_schedulePrimaryDeckVisibilityCheck);
    FocusManager.instance.addListener(_onPrimaryFocusChanged);
    _lifecycle = AppLifecycleListener(
      onPause: () {
        widget.viewModel.expireSuccesses();
        unawaited(widget.viewModel.tasks.leaveProject());
      },
      onResume: _refreshOnResume,
    );
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) _openTerminalPage();
    });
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
      final focusRect = focusRo.localToGlobal(Offset.zero) & focusRo.size;
      final dockRect = dockRo.localToGlobal(Offset.zero) & dockRo.size;
      if (focusRect.right <= dockRect.left ||
          focusRect.left >= dockRect.right) {
        return;
      }
      final focusedBottom = focusRect.bottom;
      final dockTop = dockRect.top;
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

  bool _trackTabScroll(ScrollNotification event) {
    if (event is! ScrollStartNotification && event is! ScrollEndNotification) {
      return false;
    }
    final scroll = event.context?.findAncestorStateOfType<ScrollableState>();
    if (scroll != null) {
      if (event is ScrollStartNotification) {
        _movingTabScrolls.add(scroll);
      } else {
        _movingTabScrolls.remove(scroll);
      }
    }
    return false;
  }

  void _finishOutgoingScrolls() {
    // A muted ticker would leave animateTo's Future pending until the tab is
    // revisited. End only this tab's active scrolls at their current pixels.
    for (final scroll in _movingTabScrolls.toList(growable: false)) {
      if (!scroll.mounted) continue;
      final p = scroll.position;
      if (p.isScrollingNotifier.value &&
          p.hasPixels &&
          p.hasContentDimensions) {
        p.jumpTo(p.pixels.clamp(p.minScrollExtent, p.maxScrollExtent));
      }
    }
    _movingTabScrolls.clear();
  }

  void _syncGlassTier() {
    _hostController.setRequestedTier(widget.viewModel.requestedGlassTier);
    final hasSubpage = widget.viewModel.hasOpenSubpage;
    // Only a pure tab switch can reuse the page's previous widget unchanged.
    // Commands, snapshots and subpage edits invalidate inactive slots lazily.
    if (_previousTab == widget.viewModel.activeTab || _hadOpenSubpage) {
      _contentRevision++;
    }
    if (hasSubpage != _hadOpenSubpage ||
        _previousTab != widget.viewModel.activeTab) {
      unawaited(widget.viewModel.tasks.leaveProject());
      if (!_hadOpenSubpage) _finishOutgoingScrolls();
      _hostController.setHotScrollActive(false);
      if (_previousTab != widget.viewModel.activeTab) _resource.value = null;
      _previousTab = widget.viewModel.activeTab;
    }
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
    final layout = widget.viewModel.dashboardLayout;
    if ((_resource.value == ResourceKind.storage
            ? !layout.isVisible('Storage') && !layout.isVisible('Metrics')
            : !layout.isVisible('Metrics')) ||
        (_resource.value == ResourceKind.cpu &&
            widget.viewModel.activeInstance?.id != _cpuInstance)) {
      _resource.value = null;
    }
    if (widget.viewModel.isActiveInstanceTrulyRunning) {
      _schedulePrimaryDeckVisibilityCheck();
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
      _closeSettings();
    } else if (vm.detailInstanceId != null) {
      vm.closeInstanceDetail();
    }
  }

  void _schedulePrimaryDeckVisibilityCheck() {
    if (_visibilityCheckScheduled ||
        !mounted ||
        !widget.viewModel.isActiveInstanceTrulyRunning) {
      return;
    }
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
    if (_primaryDeckVisible.value != visible && mounted) {
      _primaryDeckVisible.value = visible;
    }
  }

  @override
  void dispose() {
    _lifecycle.dispose();
    FocusManager.instance.removeListener(_onPrimaryFocusChanged);
    _tabBodyFocusScope.dispose();
    _hostController.removeListener(_syncHostCapDowngrade);
    _scrollController.removeListener(_schedulePrimaryDeckVisibilityCheck);
    _primaryDeckVisible.dispose();
    _resource.dispose();
    _scrollController.dispose();
    widget.viewModel.removeListener(_syncGlassTier);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.viewModel,
      builder: (context, _) {
        final vm = widget.viewModel;
        final active = vm.activeInstance;
        final still =
            vm.reduceMotion || MediaQuery.disableAnimationsOf(context);
        final subpage = vm.hasOpenSubpage;
        if (!subpage) _tabShell = _tabs(vm, active, still);
        return PopScope(
          canPop: !vm.detailSheetOpen && !vm.hasOpenSubpage,
          onPopInvokedWithResult: (didPop, _) {
            if (!didPop) {
              if (vm.themeStudioOpen) {
                vm.closeThemeStudio();
              } else if (vm.wizardOpen) {
                vm.closeWizard();
              } else if (vm.settingsSubpage != null) {
                _closeSettings();
              } else if (vm.detailInstanceId != null) {
                vm.closeInstanceDetail();
              } else if (vm.detailSheetOpen) {
                vm.closeDetailSheet();
              }
            }
          },
          child: PrismWorkbench(
            body: WorkstationEntry(
              target: (
                vm.themeStudioOpen,
                vm.wizardOpen,
                vm.settingsSubpage,
                vm.detailInstanceId,
              ),
              still: still,
              child: Stack(
                fit: StackFit.expand,
                children: [
                  Visibility(
                    visible: !subpage,
                    maintainState: true,
                    child: _tabShell ?? const SizedBox.shrink(),
                  ),
                  if (subpage)
                    Shortcuts(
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
                              // Keep the existing creation flow's separate sizing contract.
                              ? MediaQuery.withClampedTextScaling(
                                  maxScaleFactor: 1.3,
                                  child: CreateInstanceWizardScreen(
                                    key: const ValueKey(
                                      'create_instance_wizard_screen',
                                    ),
                                    viewModel: vm,
                                    initialDistroId: vm.wizardInitialDistroId,
                                    previewWallpaperAsset:
                                        widget.previewWallpaperAsset,
                                    onClose: vm.closeWizard,
                                  ),
                                )
                              : vm.settingsSubpage != null
                              ? switch (vm.settingsSubpage) {
                                  'tasks' => TaskCenter(vm: vm),
                                  'system' => SettingsSubScreen(
                                    key: const ValueKey('settings_sub_screen'),
                                    viewModel: vm,
                                    onClose: _closeSettings,
                                  ),
                                  'guest_features' || 'editor_services' => GuestFeaturesScreen(
                                    showEditorFirst: vm.settingsSubpage == 'editor_services',
                                    key: const ValueKey(
                                      'guest_features_screen',
                                    ),
                                    viewModel: vm,
                                    instanceId: vm.settingsInstanceId,
                                    onReturnToTerminal:
                                        _terminalPage == 'guest_features'
                                        ? _closeSettings
                                        : null,
                                    onClose: _closeSettings,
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
                                    instanceId: vm.settingsInstanceId,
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
                                  openOnServices: vm.openOnServices,
                                  viewModel: vm,
                                  onClose: vm.closeInstanceDetail,
                                  onOpenCompat: () =>
                                      vm.openSettingsSubpage('compat'),
                                ),
                        ),
                      ),
                    ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }

  Widget _tabs(
    WorkstationViewModel vm,
    InstanceSummary? active,
    bool still,
  ) => LayoutBuilder(
    key: _viewportKey,
    builder: (context, constraints) {
      final safePadding = MediaQuery.paddingOf(context);
      final textScale = MediaQuery.textScalerOf(context).scale(14) / 14;
      final availableWidth = constraints.maxWidth - safePadding.horizontal;
      final availableHeight = constraints.maxHeight - safePadding.vertical;
      final isShortLandscape =
          availableHeight <= 440 && availableWidth > availableHeight;
      final rail =
          !isShortLandscape &&
          MediaQuery.sizeOf(context).shortestSide >= 600 &&
          availableWidth >= 780;
      final railInset = rail ? 92.0 : 0.0;
      final compactDock =
          isShortLandscape ||
          (rail ? textScale > 1.6 : availableWidth - 32 < 5 * 40 * textScale);
      // Both halves must fit after the page margins and the center gutter.
      final contentWidth = (availableWidth - railInset - 32).clamp(0.0, 960.0);
      final isWide =
          contentWidth - 16 >= 2 * TelemetryMeterStrip.minimumRowWidth(context);
      final inlineHistory = isShortLandscape && contentWidth >= 690 * textScale;
      // Prism already resizes its body above the IME. Leave the remaining
      // height for the focused field, including when the window is very short.
      final hideDock =
          isShortLandscape && View.of(context).viewInsets.bottom > 0;
      final underlap =
          isShortLandscape &&
          !rail &&
          !still &&
          OrchestellaGlassHost.samplesBackdrop(
            OrchestellaGlassHost.resolve(context, null),
          );
      // With stacked meters the first row of readings can fall behind the
      // lens. Reserve Prism's bottom margin too: in narrow split windows the
      // fitted dock retains it. Wide overviews still scroll behind the glass.
      final stackedMeters =
          vm.activeTab == 'workstation' && isShortLandscape && !isWide;
      const shortDockGap = 6.0;
      final shortReserve = !underlap
          ? 72.0
          : stackedMeters
          ? prism.NavigationDock.insetOf(context) + shortDockGap
          : prism.NavigationDock.heightOf(context) + 24;
      final stationaryInset = switch ((rail || hideDock, underlap)) {
        (true, _) => 0.0,
        (false, true) when stackedMeters => safePadding.bottom + shortReserve,
        (false, false) when still || compactDock =>
          safePadding.bottom + (isShortLandscape ? 62.0 : 84.0),
        _ => 0.0,
      };
      final overviewHeight = inlineHistory
          ? availableHeight + safePadding.bottom
          : stackedMeters
          ? availableHeight + safePadding.bottom - stationaryInset
          : 0.0;
      final dockHeightReserve =
          safePadding.bottom +
          (rail || hideDock
              ? 0.0
              : isShortLandscape
              ? shortReserve
              : 108.0) -
          stationaryInset;

      Widget buildTab() => switch (vm.activeTab) {
        'instances' => KeyedSubtree(
          key: ValueKey(_catalogReset),
          child: InstancesScreen(
            key: const ValueKey('shell_instances_screen'),
            viewModel: vm,
            dockHeightReserve: dockHeightReserve,
            compact: isShortLandscape,
            onCreateInstance: vm.openWizard,
          ),
        ),
        'hardware' => KeyedSubtree(
          key: ValueKey((active?.id, vm.showConnections)),
          child: HardwareScreen(
            key: const ValueKey('shell_hardware_screen'),
            viewModel: vm,
            dockHeightReserve: dockHeightReserve,
            compact: isShortLandscape,
          ),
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
        _ => Builder(
          builder: (context) {
            final scroll = CustomScrollView(
              key: const ValueKey('workstation_scroll_view'),
              controller: _scrollController,
              slivers: [
                SliverPadding(
                  padding: EdgeInsets.fromLTRB(
                    16,
                    isShortLandscape ? 0 : 8,
                    16,
                    dockHeightReserve + 16,
                  ),
                  sliver: SliverToBoxAdapter(
                    child: Center(
                      child: ConstrainedBox(
                        constraints: const BoxConstraints(maxWidth: 960),
                        child: _buildDashboard(
                          context,
                          vm,
                          isWide: isWide,
                          compact: isShortLandscape,
                          inlineHistory: inlineHistory,
                          overviewHeight: overviewHeight,
                        ),
                      ),
                    ),
                  ),
                ),
              ],
            );
            if (!isShortLandscape) return scroll;
            return RawScrollbar(
              controller: _scrollController,
              thumbVisibility: true,
              interactive: false,
              thickness: 3,
              radius: const Radius.circular(3),
              crossAxisMargin: 5,
              mainAxisMargin: 8,
              thumbColor: OpticalTheme.of(context).textDim
                  .withValues(alpha: .52),
              child: scroll,
            );
          },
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
                previewWallpaperAsset: widget.previewWallpaperAsset,
              ),
              SafeArea(
                bottom: false,
                child: FocusScope(
                  node: _tabBodyFocusScope,
                  child: Padding(
                    padding: EdgeInsetsDirectional.only(
                      start: railInset,
                      bottom: stationaryInset,
                    ),
                    child: NotificationListener<ScrollNotification>(
                      onNotification: _trackTabScroll,
                      // Keep all content-plane glass panes on level 0 so
                      // adjacent controls share one capture pass while the
                      // floating dock and overlays still elevate above them.
                      child: prism.LiquidGlassGroup(
                        shared: OrchestellaGlassHost.contentPlaneGlassGroup,
                        child: WorkstationTabs(
                          active: vm.activeTab,
                          still: still,
                          revision: (
                            _contentRevision,
                            isWide,
                            isShortLandscape,
                            inlineHistory,
                            overviewHeight,
                            dockHeightReserve,
                            stationaryInset,
                            vm.showConnections,
                            vm.dashboardLayout,
                          ),
                          buildTab: buildTab,
                        ),
                      ),
                    ),
                  ),
                ),
              ),
            ],
          ),
        ),
      );

      final overlayChrome = Stack(
        children: [
          if (!rail &&
              !hideDock &&
              !underlap &&
              !vm.detailSheetOpen &&
              vm.activeTab == 'workstation')
            Positioned(
              left: 0,
              right: 0,
              bottom: 0,
              height: safePadding.bottom + (isShortLandscape ? 62 : 84),
              child: IgnorePointer(
                child: DecoratedBox(
                  decoration: BoxDecoration(
                    gradient: LinearGradient(
                      begin: Alignment.topCenter,
                      end: Alignment.bottomCenter,
                      stops: const [0, .35, 1],
                      colors: [
                        vm.opticalTheme.fieldEnd.withValues(alpha: 0),
                        vm.opticalTheme.fieldEnd.withValues(alpha: .64),
                        vm.opticalTheme.fieldEnd,
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ExcludeFocus(
            excluding: vm.detailSheetOpen || hideDock,
            child: FocusTraversalOrder(
              order: const NumericFocusOrder(2),
              child: IgnorePointer(
                ignoring: vm.detailSheetOpen || hideDock,
                child: AnimatedOpacity(
                  duration: hideDock || still
                      ? Duration.zero
                      : const Duration(milliseconds: 160),
                  opacity: vm.detailSheetOpen || hideDock ? 0.0 : 1.0,
                  child: SafeArea(
                    top: rail,
                    child: Align(
                      alignment: rail
                          ? AlignmentDirectional.centerStart
                          : Alignment.bottomCenter,
                      child: Padding(
                        padding: EdgeInsets.fromLTRB(
                          rail ||
                                  isShortLandscape ||
                                  vm.reduceMotion ||
                                  availableWidth < 334
                              ? 12
                              : 0,
                          0,
                          rail ||
                                  isShortLandscape ||
                                  vm.reduceMotion ||
                                  availableWidth < 334
                              ? 12
                              : 0,
                          rail
                              ? 0
                              : isShortLandscape
                              ? shortDockGap
                              : vm.reduceMotion || availableWidth < 334
                              ? 12
                              : 0,
                        ),
                        child: KeyedSubtree(
                          key: _dockKey,
                          child: FloatingGlassDock(
                            key: const ValueKey('workstation_floating_dock'),
                            activeKey: vm.activeTab,
                            vertical: rail,
                            compact: compactDock,
                            reduceMotion: vm.reduceMotion,
                            gpuRefractionEnabled: vm.gpuRefractionEnabled,
                            onResolvedTier: widget.onResolvedDockGlassTier,
                            onSelect: (routeKey) {
                              if (routeKey == 'workstation') {
                                if (vm.activeTab == 'workstation') {
                                  vm.refresh();
                                } else {
                                  vm.selectTab('workstation');
                                }
                              } else if (routeKey == 'instances' ||
                                  routeKey == 'hardware' ||
                                  routeKey == 'distros' ||
                                  routeKey == 'config') {
                                vm.selectTab(routeKey);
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
              key: ValueKey((vm.sheetInstance?.id, vm.detailSheetOpen)),
              instance: vm.sheetInstance,
              desktopEntryAllowed:
                  vm.snapshot?.capabilities.supportsDesktopPublicEntry ?? false,
              connected: !vm.bridgeDisconnected,
              onClose: vm.closeDetailSheet,
              onOpenFullDetail: vm.openSheetInstanceDetail,
            ),
          ),
        ],
      );

      return CallbackShortcuts(
        bindings: {
          if (vm.activeTab == 'workstation' && !vm.detailSheetOpen)
            const SingleActivator(LogicalKeyboardKey.keyJ, control: true, shift: true):
                () => vm.openSettingsSubpage('tasks'),
          if (vm.activeTab == 'workstation' &&
              !vm.detailSheetOpen &&
              !vm.bridgeDisconnected &&
              active != null &&
              vm.snapshot?.pendingCommand?.instanceId != active.id &&
              vm.tasks.status(active.id)?.project?.editable == true)
            const SingleActivator(LogicalKeyboardKey.keyO, control: true, shift: true):
                () => vm.tasks.openProject(active),
        },
        child: Focus(
          autofocus: true,
          skipTraversal: true,
          child: FocusTraversalGroup(
            policy: OrderedTraversalPolicy(),
            child: OrchestellaGlassHost(
              controller: _hostController,
              reduceTransparency: vm.reduceTransparency,
              highContrast: vm.highContrast,
              lowRamDevice: vm.lowRamDevice,
              backdrop: backdropContent,
              overlay: overlayChrome,
            ),
          ),
        ),
      );
    },
  );

  Future<void> _openTools(BuildContext context) async {
    final vm = widget.viewModel;
    final destination = await OpticalActionMenu.show(
      context,
      title: '工作站工具',
      actions: const [
        OpticalMenuAction(
          id: 'tasks',
          label: '任务中心',
          iconAsset: OrchestellaIconAssets.icOeLog,
        ),
        OpticalMenuAction(
          id: 'create',
          label: '新建实例',
          iconAsset: OrchestellaIconAssets.icSymStorage,
        ),
        OpticalMenuAction(
          id: 'connections',
          label: 'SSH 连接与端口转发',
          iconAsset: OrchestellaIconAssets.icOeSsh,
        ),
        OpticalMenuAction(
          id: 'logs',
          label: '诊断日志',
          iconAsset: OrchestellaIconAssets.icOeLog,
        ),
        OpticalMenuAction(
          id: 'system',
          label: '系统与镜像源设置',
          iconAsset: OrchestellaIconAssets.icSymSettings,
        ),
        OpticalMenuAction(
          id: 'about',
          label: '关于与版本',
          iconAsset: OrchestellaIconAssets.icSymInfo,
        ),
      ],
    );
    if (!mounted || destination == null) return;
    switch (destination) {
      case 'create':
        vm.openWizard();
      case 'connections':
        vm.openConnections();
      default:
        vm.openSettingsSubpage(destination);
    }
  }

  Widget _buildDashboard(
    BuildContext context,
    WorkstationViewModel vm, {
    required bool isWide,
    required bool compact,
    required bool inlineHistory,
    required double overviewHeight,
  }) {
    final snap = vm.snapshot;
    final layout = vm.dashboardLayout;
    final primaryVisible = layout.isVisible('Primary');
    final error = vm.dashboardError(primaryVisible: primaryVisible);
    final errorBanner = vm.bridgeDisconnected && vm.connectionError != null
        ? _ErrorBanner(
            key: const ValueKey('bridge_disconnected_banner'),
            message: vm.connectionError!,
            onRetry: vm.refresh,
          )
        : error != null
        ? _ErrorBanner(
            key: const ValueKey('host_error_banner'),
            message: error.message,
            onRetry: vm.refresh,
          )
        : null;
    final toolbar = WorkstationStatusRibbon(
      instanceCount: snap?.instances.length ?? 0,
      runningCount: vm.runningCount,
      isConnected: !vm.bridgeDisconnected,
      isRefreshing: vm.loading,
      compact: compact,
      onRefresh: vm.refresh,
      onOpenThemeStudio: vm.openThemeStudio,
      onOpenTools: () => _openTools(context),
    );

    final deck = PrimaryInstanceDeck(
      key: _primaryDeckKey,
      header: primaryVisible ? errorBanner : null,
      instance: vm.activeInstance,
      instanceLabel: vm.activeInstanceLabel,
      hostConnected: !vm.bridgeDisconnected,
      desktopEntryAllowed:
          snap?.capabilities.supportsDesktopPublicEntry ?? false,
      isTrulyRunning: vm.isActiveInstanceTrulyRunning,
      isVisible: !vm.detailSheetOpen,
      isVisibleListenable: _primaryDeckVisible,
      compact: compact,
      commandFeedback: vm.commandFeedback,
      reduceMotion: vm.reduceMotion,
      onPrimaryAction: vm.triggerPrimaryAction,
      onStopAction: vm.stopActiveInstance,
      onDesktopAction: vm.openActiveDesktop,
      onInspectDetails: vm.openDetailSheet,
      onOpenServices: (id) => vm.openInstanceDetail(id, services: true),
      onCreateInstance: vm.openWizard,
    );
    // Keep the user's ordering when another card separates the two readings.
    // Adjacent readings share the same strip and a single storage dial.
    final storage = layout.isVisible('Storage');
    final combined =
        storage &&
        layout.isVisible('Metrics') &&
        (layout.order.indexOf('Storage') - layout.order.indexOf('Metrics'))
                .abs() ==
            1;
    Widget meters({
      bool storageOnly = false,
      bool besideSession = false,
    }) => ValueListenableBuilder(
      valueListenable: vm.telemetryChanges,
      builder: (context, reading, _) => ValueListenableBuilder(
        valueListenable: _resource,
        builder: (context, selection, _) {
          final ownSelection = selection == ResourceKind.storage
              ? storageOnly || combined || !storage
              : !storageOnly;
          // PopScopes stay registered offstage. Only the visible layer should
          // consume Back, even if an outer handler already closed a subpage.
          final handlesBack =
              ownSelection &&
              selection != null &&
              !vm.detailSheetOpen &&
              TickerMode.valuesOf(context).enabled;
          return PopScope(
            canPop: !handlesBack,
            onPopInvokedWithResult: (didPop, _) {
              if (!didPop && handlesBack) _resource.value = null;
            },
            child: TelemetryMeterStrip(
              telemetry: reading ?? _unknownTelemetry(),
              instanceName: vm.activeInstanceLabel,
              selection: ownSelection ? selection : null,
              storageOnly: storageOnly,
              besideSession: besideSession,
              showStorageDial: combined || storageOnly,
              onSelect: (next) {
                if (next == ResourceKind.cpu) {
                  _cpuInstance = vm.activeInstance?.id;
                }
                _resource.value = next;
              },
              showStorageDistribution: storage,
            ),
          );
        },
      ),
    );
    bool hasActivity(TelemetrySnapshot? reading) =>
        reading != null &&
        (reading.ramKnown ||
            reading.storageKnown ||
            vm.history.samples.any(
              (s) => s != null && (s.ramKnown || s.storageKnown),
            ));
    final activityChart = ValueListenableBuilder(
      valueListenable: vm.telemetryChanges,
      builder: (context, reading, _) {
        if (reading == null || !hasActivity(reading)) {
          return const SizedBox.shrink();
        }
        return ValueListenableBuilder(
          valueListenable: _resource,
          builder: (context, selection, _) => ResourceActivity(
            history: vm.history.samples,
            current: reading,
            selection: selection,
            onSelect: (kind) => _resource.value = kind,
          ),
        );
      },
    );
    final recommendationNote = snap?.recommendationLabel == null
        ? null
        : _RecommendationNote(
            title: snap!.recommendationLabel!,
            detail: snap.recommendationDetail ?? '',
          );
    final switcher = vm.activeInstance == null
        ? null
        : InstanceSwitcherSection(
            key: ValueKey(vm.activeInstance!.id),
            inline: inlineHistory,
            instances: vm.recentInstances,
            allInstances: snap?.instances,
            onSelectInstance: _selectInstance,
            hasOtherInstances: (snap?.instances.length ?? 0) > 1,
            onClearRecent: vm.clearRecentHistory,
            onOpenAllInstances: () {
              // View all starts unfiltered; switching tabs simply resumes.
              vm.catalog.reset();
              _catalogReset++;
              _contentRevision++;
              vm.selectTab('instances');
            },
            onCreateInstance: vm.openWizard,
          );
    // Keep the same reading order on narrow and wide displays, and isolate
    // each dashboard section's PictureLayer so Prism only replays overlapping
    // sections during scroll and preserves cached bands on telemetry ticks.
    var orderIndex = 1.0;
    Widget section(Widget child) {
      final index = orderIndex;
      orderIndex += 1.0;
      return RepaintBoundary(
        child: Semantics(
          container: true,
          sortKey: OrdinalSortKey(index),
          child: FocusTraversalOrder(
            order: NumericFocusOrder(index),
            child: FocusTraversalGroup(child: child),
          ),
        ),
      );
    }

    Widget? buildCardWidget(String id) => switch (id) {
      'Primary' => deck,
      'Storage' => meters(storageOnly: true),
      'Metrics' => meters(),
      'Recent' =>
        switcher == null
            ? null
            : KeyedSubtree(
                key: const ValueKey('workstation_history_section'),
                child: switcher,
              ),
      _ => null,
    };

    final visibleCards = <String>[
      for (final id in layout.visibleOrder)
        if ((id != 'Recent' || switcher != null) &&
            !(combined && id == 'Storage'))
          id,
    ];
    final bodyChildren = <Widget>[section(toolbar)];
    Column overview(double spacing) => Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      spacing: spacing,
      children: List.of(bodyChildren),
    );
    if (ProjectTasks.visible(vm, compact: compact)) {
      // Keep the deck's focus and semantics nodes when this optional row
      // appears or disappears between the toolbar and the instance actions.
      bodyChildren.add(
        KeyedSubtree(
          key: const ValueKey('workstation_task_section'),
          child: section(ProjectTasks(vm: vm)),
        ),
      );
    }
    if (!primaryVisible && errorBanner != null) {
      bodyChildren.add(section(errorBanner));
    }
    if (visibleCards.isEmpty) {
      bodyChildren.add(
        section(
          _AllCardsHiddenRecoveryCard(
            key: const ValueKey('workstation_all_cards_hidden_card'),
            activeInstance: vm.activeInstance,
            allCardsHidden: layout.isAllHidden,
            onRestoreAll: vm.restoreDashboardLayout,
            onOpenLayoutSettings: () => vm.openSettingsSubpage('system'),
            onPrimaryAction: vm.triggerPrimaryAction,
            onOpenAllInstances: () => vm.selectTab('instances'),
          ),
        ),
      );
    } else {
      if (!primaryVisible) {
        bodyChildren.add(
          section(
            _HiddenPrimaryEntryBar(
              key: const ValueKey('workstation_hidden_primary_entry'),
              activeInstance: vm.activeInstance,
              onPrimaryAction: vm.triggerPrimaryAction,
              onOpenAllInstances: () => vm.selectTab('instances'),
              onOpenLayoutSettings: () => vm.openSettingsSubpage('system'),
            ),
          ),
        );
      }
      var i = 0;
      while (i < visibleCards.length) {
        final id = visibleCards[i];
        // A short instance name leaves just enough space to clip the meter
        // heading in half. Start the next section at the fold instead.
        if (!isWide &&
            overviewHeight > 8 &&
            i == 1 &&
            visibleCards.first == 'Primary' &&
            (id == 'Storage' || id == 'Metrics')) {
          final session = overview(8);
          bodyChildren
            ..clear()
            ..add(
              ConstrainedBox(
                constraints: BoxConstraints(minHeight: overviewHeight - 8),
                child: session,
              ),
            );
        }
        if (isWide &&
            id == 'Primary' &&
            i + 1 < visibleCards.length &&
            (visibleCards[i + 1] == 'Storage' ||
                visibleCards[i + 1] == 'Metrics')) {
          final session = section(deck);
          final readings = section(
            meters(
              storageOnly: visibleCards[i + 1] == 'Storage',
              besideSession: true,
            ),
          );
          bodyChildren.add(
            ValueListenableBuilder(
              valueListenable: _resource,
              builder: (context, selection, _) {
                // A drilled-in report can grow to several screens. Keep the
                // session actions at the top when the overview is expanded.
                if (selection == null) {
                  return EqualHeightRow(children: [session, readings]);
                }
                return Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  spacing: 16,
                  children: [
                    Expanded(child: session),
                    Expanded(child: readings),
                  ],
                );
              },
            ),
          );
          i += 2;
          continue;
        }
        final card = buildCardWidget(id);
        if (card != null) {
          bodyChildren.add(section(card));
        }
        i++;
      }
      if (layout.isVisible('Metrics')) {
        // A short overview can fit the session and both recent targets.
        // Start the chart controls below the fold at rest, while preserving
        // a single continuous scroll plane behind the glass.
        if (inlineHistory &&
            overviewHeight > 8 &&
            visibleCards.last == 'Recent') {
          final summary = overview(6);
          bodyChildren
            ..clear()
            ..add(
              ValueListenableBuilder(
                valueListenable: vm.telemetryChanges,
                builder: (context, reading, child) => ConstrainedBox(
                  constraints: BoxConstraints(
                    minHeight: hasActivity(reading) ? overviewHeight - 8 : 0,
                  ),
                  child: child,
                ),
                child: summary,
              ),
            );
        }
        bodyChildren.add(section(activityChart));
      }
    }
    if (recommendationNote != null) {
      bodyChildren.add(section(recommendationNote));
    }

    return FocusTraversalGroup(
      policy: OrderedTraversalPolicy(),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: compact ? 8 : 12,
        children: bodyChildren,
      ),
    );
  }

  Future<void> _selectInstance(String id) async {
    final vm = widget.viewModel;
    final result = await vm.selectInstance(id);
    if (!mounted || vm.activeTab != 'workstation' || vm.hasOpenSubpage) return;
    if (result.status == CommandStatus.failed ||
        result.status == CommandStatus.rejected) {
      ScaffoldMessenger.of(context)
          .showSnackBar(const SnackBar(content: Text('未能切换实例，请刷新后重试。')));
      return;
    }
    if (vm.activeInstance?.id != id || !_scrollController.hasClients) return;
    if (vm.reduceMotion || MediaQuery.disableAnimationsOf(context)) {
      _scrollController.jumpTo(0);
    } else {
      await _scrollController.animateTo(
        0,
        duration: const Duration(milliseconds: 260),
        curve: Curves.easeOutCubic,
      );
    }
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
    debugMarkBanner(
      context,
      key == const ValueKey('bridge_disconnected_banner')
          ? DebugUiSignal.bridgeBanner
          : DebugUiSignal.hostBanner,
    );
    final theme = OpticalTheme.of(context);
    return Semantics(
      container: true,
      liveRegion: true,
      child: DecoratedBox(
        decoration: BoxDecoration(
          color: theme.statusError.withValues(alpha: 0.14),
          borderRadius: BorderRadius.circular(theme.cardCornerRadius),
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

class _RecommendationNote extends StatelessWidget {
  const _RecommendationNote({required this.title, required this.detail});

  final String title;
  final String detail;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    if (detail.trim().isNotEmpty) {
      return OpticalDisclosure(
        key: const ValueKey('workstation_recommendation'),
        embedded: true,
        title: title,
        detail: detail,
        icon: Icons.lightbulb_outline_rounded,
      );
    }
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 8),
      child: Text(
        title,
        style: Theme.of(context).textTheme.labelLarge
            ?.copyWith(color: theme.text),
      ),
    );
  }
}

class _InstanceDetailOverlayCard extends StatelessWidget {
  const _InstanceDetailOverlayCard({
    super.key,
    required this.instance,
    required this.desktopEntryAllowed,
    required this.connected,
    required this.onClose,
    required this.onOpenFullDetail,
  });

  final InstanceSummary? instance;
  final bool desktopEntryAllowed;
  final bool connected;
  final VoidCallback onClose;
  final VoidCallback? onOpenFullDetail;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final item = instance;
    final detailStyle = Theme.of(context).textTheme.bodyMedium
        ?.copyWith(color: theme.text, fontWeight: FontWeight.w500);
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 540),
        child: OpticalGlassPane(
          tierOverride: OpticalGlassTier.solid,
          borderRadius: BorderRadius.circular(theme.cardCornerRadius),
          padding: const EdgeInsets.all(16),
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
                      iconSize: 30,
                      emphasized: true,
                    ),
                    const SizedBox(width: 12),
                  ],
                  Expanded(
                    child: Text(
                      item?.name ?? '实例详情',
                      style: Theme.of(context).textTheme.titleMedium
                          ?.copyWith(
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
                Flexible(
                  child: SingleChildScrollView(
                    primary: false,
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        const SizedBox(height: 6),
                        Text(
                          '${item.hostname}  ·  ${item.engineLabel}',
                          style: Theme.of(context).textTheme.bodySmall
                              ?.copyWith(color: theme.textDim),
                        ),
                        const SizedBox(height: 6),
                        Text(
                          '${item.cpuCores} vCPU · 内存 ${capacityText(item.ramMb << 20)} · 磁盘 ${item.diskGb} GiB',
                          key: const ValueKey('detail_sheet_specs'),
                          style: detailStyle,
                        ),
                        const SizedBox(height: 6),
                        Text(
                          !connected
                              ? '等待主机连接'
                              : !desktopEntryAllowed
                              ? '桌面入口未开放'
                              : item.canOpenDesktop
                              ? '桌面可用'
                              : '桌面暂不可用',
                          style: detailStyle,
                        ),
                        const SizedBox(height: 6),
                        Text(
                          '状态 · ${instanceStatusLabel(item.status)}'
                          '${item.statusDetail != null ? ' — ${item.statusDetail}' : ''}',
                          style: detailStyle,
                        ),
                      ],
                    ),
                  ),
                ),
                if (onOpenFullDetail != null) ...[
                  const SizedBox(height: 10),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 48),
                        child: FilledButton(
                          key: const ValueKey(
                            'detail_sheet_open_flutter_btn',
                          ),
                          onPressed: onOpenFullDetail,
                          style: FilledButton.styleFrom(
                            backgroundColor: theme.primary,
                            foregroundColor: theme.onPrimary,
                          ),
                          child: const Text('管理实例'),
                        ),
                      ),
                    ],
                  ),
                ],
              ],
            ],
          ),
        ),
      ),
    );
  }
}

class _HiddenPrimaryEntryBar extends StatelessWidget {
  const _HiddenPrimaryEntryBar({
    super.key,
    required this.activeInstance,
    required this.onPrimaryAction,
    required this.onOpenAllInstances,
    required this.onOpenLayoutSettings,
  });

  final InstanceSummary? activeInstance;
  final VoidCallback onPrimaryAction;
  final VoidCallback onOpenAllInstances;
  final VoidCallback onOpenLayoutSettings;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final type = Theme.of(context).textTheme;
    final instance = activeInstance;
    final actionLabel = instance == null
        ? '新建实例'
        : instance.status == InstanceStatus.running
        ? '打开终端'
        : '启动实例';
    return OpticalSurfaceCard(
      flat: true,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 8,
        children: [
          Text(
            instance == null
                ? '主焦点卡片已隐藏 · 当前暂无实例'
                : '当前实例：${instance.name}（${instanceStatusLabel(instance.status)}）',
            style: type.bodyMedium?.copyWith(
              color: OpticalSurfaceCard.inkOnCard(context, theme.text),
              fontWeight: FontWeight.w600,
            ),
          ),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              ConstrainedBox(
                constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
                child: FilledButton(
                  key: const ValueKey('workstation_hidden_primary_action_btn'),
                  onPressed: onPrimaryAction,
                  child: Text(actionLabel),
                ),
              ),
              ConstrainedBox(
                constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
                child: OutlinedButton(
                  key: const ValueKey('workstation_hidden_primary_list_btn'),
                  onPressed: onOpenAllInstances,
                  child: const Text('全部实例'),
                ),
              ),
              ConstrainedBox(
                constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
                child: TextButton(
                  onPressed: onOpenLayoutSettings,
                  child: const Text('布局设置'),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

class _AllCardsHiddenRecoveryCard extends StatelessWidget {
  const _AllCardsHiddenRecoveryCard({
    super.key,
    required this.activeInstance,
    required this.allCardsHidden,
    required this.onRestoreAll,
    required this.onOpenLayoutSettings,
    required this.onPrimaryAction,
    required this.onOpenAllInstances,
  });

  final InstanceSummary? activeInstance;
  final bool allCardsHidden;
  final VoidCallback onRestoreAll;
  final VoidCallback onOpenLayoutSettings;
  final VoidCallback onPrimaryAction;
  final VoidCallback onOpenAllInstances;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final type = Theme.of(context).textTheme;
    return OpticalSurfaceCard(
      padding: const EdgeInsets.all(18),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 10,
        children: [
          Text(
            allCardsHidden ? '工作站卡片已全部隐藏' : '当前无可见工作站卡片',
            style: type.titleMedium?.copyWith(
              color: OpticalSurfaceCard.inkOnCard(context, theme.text),
              fontWeight: FontWeight.w700,
            ),
          ),
          Text(
            allCardsHidden
                ? '你可以一键恢复全部工作站卡片，或前往系统设置自定义排序与显隐。'
                : '其余卡片已隐藏且当前尚未创建实例，可恢复卡片或立即新建实例。',
            style: type.bodySmall?.copyWith(
              color: OpticalSurfaceCard.inkOnCard(context, theme.textDim),
            ),
          ),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              ConstrainedBox(
                constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
                child: FilledButton(
                  key: const ValueKey('workstation_restore_layout_btn'),
                  onPressed: onRestoreAll,
                  child: const Text('恢复全部卡片'),
                ),
              ),
              ConstrainedBox(
                constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
                child: OutlinedButton(
                  key: const ValueKey('workstation_open_layout_settings_btn'),
                  onPressed: onOpenLayoutSettings,
                  child: const Text('自定义布局'),
                ),
              ),
              ConstrainedBox(
                constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
                child: TextButton(
                  onPressed: activeInstance == null
                      ? onPrimaryAction
                      : onOpenAllInstances,
                  child: Text(activeInstance == null ? '新建实例' : '全部实例'),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }
}
