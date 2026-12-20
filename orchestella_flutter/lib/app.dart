import 'package:flutter/foundation.dart' show SynchronousFuture, kDebugMode;
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import 'data/bridge/orchestella_bridge.g.dart'
    show HostCapabilities, ThemeTokens;
import 'data/repositories/workspace_repository.dart';
import 'data/services/recent_history_store.dart';
import 'data/services/workspace_bridge_service.dart';
import 'ui/core/backdrop/workbench_backdrop.dart';
import 'ui/core/glass/optical_glass_frame_gate.dart';
import 'ui/core/glass/optical_glass_host.dart';
import 'ui/core/glass/optical_glass_tier.dart';
import 'ui/core/theme/optical_tokens.dart';
import 'ui/core/theme/workstation_theme_cross_fade.dart';
import 'ui/features/distros/install_wizard_screen.dart';
import 'ui/features/workstation/workstation_screen.dart';
import 'ui/features/workstation/workstation_view_model.dart';

class OrchestellaFlutterApp extends StatefulWidget {
  const OrchestellaFlutterApp({
    super.key,
    this.bridgeService,
    this.recentHistoryStore,
    this.glassHostController,
    this.glassCapPersistence,
    this.onResolvedDockGlassTier,
    this.previewWallpaperAsset,
  });

  final WorkspaceBridgeService? bridgeService;
  final RecentHistoryStore? recentHistoryStore;
  final OrchestellaGlassHostController? glassHostController;
  final GlassDeviceCapPersistence? glassCapPersistence;
  final void Function(OpticalGlassResolution resolution)?
  onResolvedDockGlassTier;
  final String? previewWallpaperAsset;

  @override
  State<OrchestellaFlutterApp> createState() => _OrchestellaFlutterAppState();
}

class _OrchestellaFlutterAppState extends State<OrchestellaFlutterApp> {
  late final WorkspaceRepository _repository;
  late final WorkstationViewModel _viewModel;
  late final OrchestellaGlassHostController _hostController;
  late final bool _ownsHostController;
  late final ValueNotifier<Record> _appearance;

  // Navigation, command feedback and catalog updates belong to the workstation.
  // Keep the app, Navigator and Prism's single capture host out of those builds.
  Record get _appearanceInputs => (
    _viewModel.opticalTheme,
    _viewModel.reduceMotion,
    _viewModel.requestedGlassTier,
    _viewModel.gpuRefractionEnabled,
    _viewModel.highContrast,
    _viewModel.reduceTransparency,
    _viewModel.lowRamDevice,
    _viewModel.backdropMode,
  );

  void _syncAppearance() => _appearance.value = _appearanceInputs;

  @override
  void initState() {
    super.initState();
    _repository = WorkspaceRepository(
      bridge: widget.bridgeService ?? PigeonWorkspaceBridgeService(),
    );
    _viewModel = WorkstationViewModel(
      repository: _repository,
      recentHistoryStore:
          widget.recentHistoryStore ??
          (widget.bridgeService == null
              ? const AndroidRecentHistoryStore()
              : null),
      glassCapPersistence: widget.glassCapPersistence,
    );
    if (widget.glassHostController != null) {
      _hostController = widget.glassHostController!;
      _ownsHostController = false;
      if (_viewModel.glassFrameBudgetDowngraded &&
          !_hostController.frameBudgetDowngraded) {
        _hostController.latchFrameBudgetDowngrade();
      }
    } else {
      final refreshRate = WidgetsBinding
          .instance
          .platformDispatcher
          .implicitView
          ?.display
          .refreshRate;
      // High-refresh displays (90/120Hz+) have an 8.3–11.1ms budget where
      // Prism's dual-slot ultra capture (full-DPR blur=0 + hazeBlur=15.6)
      // stalls scrolling and risks latching the permanent downgrade gate.
      // Starting in standard keeps full GPU refraction, rim and spring motion
      // on a single downsampled capture pass.
      final highRefresh =
          refreshRate != null && refreshRate.isFinite && refreshRate > 75;
      _hostController = OrchestellaGlassHostController(
        requestedTier: _viewModel.requestedGlassTier,
        frameBudgetMs:
            refreshRate != null && refreshRate.isFinite && refreshRate > 0
            ? 1000 / refreshRate
            : 16.67,
        initialFrameBudgetDowngraded: _viewModel.glassFrameBudgetDowngraded,
        initialPreferStandard: highRefresh,
        onDeviceCapDowngraded: _viewModel.recordGlassDeviceCapDowngrade,
      );
      _ownsHostController = true;
    }
    _appearance = ValueNotifier(_appearanceInputs);
    _viewModel.addListener(_syncAppearance);
    _viewModel.initialize();
  }

  @override
  void dispose() {
    _viewModel.removeListener(_syncAppearance);
    _appearance.dispose();
    if (_ownsHostController) _hostController.dispose();
    _viewModel.dispose();
    _repository.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final vm = _viewModel;
    return ValueListenableBuilder(
      valueListenable: _appearance,
      child: WorkstationScreen(
        viewModel: vm,
        glassHostController: _hostController,
        onResolvedDockGlassTier: widget.onResolvedDockGlassTier,
        previewWallpaperAsset: widget.previewWallpaperAsset,
      ),
      builder: (_, _, workstation) => _PrismFrame(
        optical: vm.opticalTheme,
        controller: _hostController,
        reduceMotion: vm.reduceMotion,
        requestedGlassTier: vm.requestedGlassTier,
        gpuRefractionEnabled: vm.gpuRefractionEnabled,
        highContrast: vm.highContrast,
        reduceTransparency: vm.reduceTransparency,
        lowRamDevice: vm.lowRamDevice,
        artworkVisible: vm.backdropMode == OpticalBackdropMode.wallpaper,
        maxTextScale: 1.30,
        child: workstation!,
      ),
    );
  }
}

/// A second engine shares the Prism frame but never boots the workstation,
/// subscribes to telemetry, or registers workspace commands.
class OrchestellaInstallApp extends StatefulWidget {
  const OrchestellaInstallApp({super.key, this.tokens, this.capabilities});

  final ThemeTokens? tokens;
  final HostCapabilities? capabilities;

  @override
  State<OrchestellaInstallApp> createState() => _OrchestellaInstallAppState();
}

class _OrchestellaInstallAppState extends State<OrchestellaInstallApp> {
  late final _optical = widget.tokens == null
      ? OpticalThemeData.darkDefault()
      : OpticalThemeData.fromTokens(widget.tokens!);
  late final _tier = widget.tokens == null
      ? OpticalGlassTier.solid
      : tierFromBridge(widget.tokens!.glassTier);
  late final _host = _createHost();

  OrchestellaGlassHostController _createHost() {
    final rate = WidgetsBinding
        .instance
        .platformDispatcher
        .implicitView
        ?.display
        .refreshRate;
    return OrchestellaGlassHostController(
      requestedTier: _tier,
      frameBudgetMs: rate != null && rate.isFinite && rate > 0
          ? 1000 / rate
          : 16.67,
      initialPreferStandard: rate != null && rate > 75,
    );
  }

  @override
  void dispose() {
    _host.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => _PrismFrame(
    optical: _optical,
    controller: _host,
    reduceMotion: widget.capabilities?.reduceMotion ?? true,
    requestedGlassTier: _tier,
    gpuRefractionEnabled: true,
    highContrast: widget.capabilities?.highContrast ?? false,
    reduceTransparency: widget.capabilities?.reduceTransparency ?? true,
    lowRamDevice: widget.capabilities?.lowRamDevice ?? false,
    artworkVisible: _optical.hasWallpaper,
    maxTextScale: 2,
    child: const InstallWizardScreen(),
  );
}

class _PrismFrame extends StatefulWidget {
  const _PrismFrame({
    required this.optical,
    required this.controller,
    required this.reduceMotion,
    required this.requestedGlassTier,
    required this.gpuRefractionEnabled,
    required this.highContrast,
    required this.reduceTransparency,
    required this.lowRamDevice,
    required this.artworkVisible,
    required this.maxTextScale,
    required this.child,
  });

  final OpticalThemeData optical;
  final OrchestellaGlassHostController controller;
  final OpticalGlassTier requestedGlassTier;
  final bool reduceMotion, gpuRefractionEnabled, highContrast;
  final bool reduceTransparency, lowRamDevice, artworkVisible;
  final double maxTextScale;
  final Widget child;

  @override
  State<_PrismFrame> createState() => _PrismFrameState();
}

class _PrismFrameState extends State<_PrismFrame> {
  Record? _materialInputs;
  late ThemeData _materialTheme;

  // Keep only the latest palette. Rebuilding its state-property closures
  // would otherwise restart AnimatedTheme on every opacity/scrim slider tick.
  // OpticalTheme still receives the full, current set of tokens via the VM.
  ThemeData _materialFor(OpticalThemeData colors) {
    final inputs = (
      colors.isDark,
      colors.pureBlack,
      colors.fontFamily,
      colors.background,
      colors.surface,
      colors.surfaceRaised,
      colors.primary,
      colors.accent,
      colors.text,
      colors.textDim,
      colors.focusRing,
      colors.cornerRadius,
    );
    if (_materialInputs != inputs) {
      _materialTheme = colors.toMaterialTheme();
      _materialInputs = inputs;
    }
    return _materialTheme;
  }

  @override
  Widget build(BuildContext context) {
    final optical = widget.optical;
    final systemDisablesAnimations = MediaQuery.disableAnimationsOf(context);
    final still = widget.reduceMotion || systemDisablesAnimations;
    final full =
        widget.requestedGlassTier == OpticalGlassTier.full &&
        widget.gpuRefractionEnabled;
    return OpticalTheme(
      data: optical,
      reduceMotion: still,
      preferPlainSurfaces: widget.highContrast || widget.reduceTransparency,
      plateTransmission: widget.requestedGlassTier != OpticalGlassTier.solid,
      frosted: !full,
      artworkVisible: widget.artworkVisible,
      child: PrismGlassStage(
        controller: widget.controller,
        // JIT compilation and debugger pauses are not GPU measurements.
        // Keep the actual performance gate in profile and release builds.
        autoAttachFrameMetrics: !kDebugMode,
        reduceTransparency: widget.reduceTransparency,
        highContrast: widget.highContrast,
        lowRamDevice: widget.lowRamDevice,
        refractionEnabled: widget.gpuRefractionEnabled,
        appBuilder: (quality, home) {
          // Prism 0.1.3 snapshots before its boundary has a usable size.
          // Disable only that internal crossfade, and restore the real
          // motion preference below its wrapper for pages and controls.
          return MediaQuery(
            data: MediaQuery.of(context).copyWith(disableAnimations: true),
            child: prism.PrismApp(
              debugShowCheckedModeBanner: false,
              title: 'Orchestella',
              theme: optical.prismTheme,
              liquidGlass: quality,
              textScale: MediaQuery.textScalerOf(context).scale(14) / 14,
              maxTextScale: widget.maxTextScale,
              localizationsDelegates: const [
                _PrismStringsDelegate(),
                DefaultMaterialLocalizations.delegate,
              ],
              builder: (context, child) => MediaQuery(
                data: MediaQuery.of(context)
                    .copyWith(disableAnimations: systemDisablesAnimations),
                child: WorkstationThemeCrossFade(
                  theme: optical.prismTheme,
                  animationsDisabled: still,
                  child: prism.ViewScope(
                    size: MediaQuery.sizeOf(context),
                    isMobile: MediaQuery.sizeOf(context).width < 780,
                    child: prism.LiquidGlassScope(
                      enabled: quality != null && full && !still,
                      quality: quality ?? prism.LiquidGlassQuality.standard,
                      child: prism.ButtonTheme(
                        data: optical.prismButtons,
                        // Native forms, license viewer and error snackbars
                        // still need the Flutter form theme and a messenger.
                        child: AnimatedTheme(
                          data: _materialFor(optical),
                          duration: still
                              ? Duration.zero
                              : const Duration(milliseconds: 240),
                          curve: Curves.easeOutCubic,
                          child: ScaffoldMessenger(child: child!),
                        ),
                      ),
                    ),
                  ),
                ),
              ),
              // Prism's animated card route needs a second snapshot host.
              // This single-page shell already animates its own sections.
              onGenerateRoute: (settings) =>
                  settings.name == Navigator.defaultRouteName
                  ? PageRouteBuilder<void>(
                      settings: settings,
                      transitionDuration: Duration.zero,
                      reverseTransitionDuration: Duration.zero,
                      pageBuilder: (_, _, _) => home,
                    )
                  : null,
            ),
          );
        },
        child: widget.child,
      ),
    );
  }
}

class _PrismStringsDelegate
    extends LocalizationsDelegate<prism.UiLocalizations> {
  const _PrismStringsDelegate();
  @override
  bool isSupported(Locale locale) => true;
  @override
  Future<prism.UiLocalizations> load(Locale locale) =>
      SynchronousFuture<prism.UiLocalizations>(_PrismStrings());
  @override
  bool shouldReload(_PrismStringsDelegate old) => false;
}

class _PrismStrings implements prism.UiLocalizations {
  @override
  String get back => '返回';
  @override
  String get cancel => '取消';
  @override
  String get clearSearch => '清除搜索';
  @override
  String get close => '关闭';
  @override
  String get copy => '复制';
  @override
  String get cut => '剪切';
  @override
  String get dialog => '对话框';
  @override
  String get hidePassword => '隐藏密码';
  @override
  String get more => '更多';
  @override
  String get noSearchResults => '未找到结果';
  @override
  String get paste => '粘贴';
  @override
  String get reset => '重置';
  @override
  String get select => '选择';
  @override
  String get search => '搜索';
  @override
  String get selectAll => '全选';
  @override
  String get showLess => '收起';
  @override
  String get showMore => '展开';
  @override
  String get showPassword => '显示密码';
  @override
  String get sort => '排序';
  @override
  String get submit => '提交';
}
