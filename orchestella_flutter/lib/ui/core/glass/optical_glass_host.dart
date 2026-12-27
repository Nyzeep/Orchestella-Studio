import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/services.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../theme/optical_tokens.dart';
import 'optical_glass_frame_gate.dart';
import 'optical_glass_tier.dart';

/// Device policy and frame admission only. Prism owns the shader and atlas.
class OrchestellaGlassHostController extends ChangeNotifier {
  OrchestellaGlassHostController({
    OpticalGlassTier requestedTier = OpticalGlassTier.full,
    this.forceShaderUnavailable = false,
    this.frameBudgetMs = 16.67,
    bool initialFrameBudgetDowngraded = false,
    bool initialPreferStandard = false,
    this.onDeviceCapDowngraded,
    int confirmationWindows = 3,
  }) : _requestedTier = requestedTier,
       _initialPreferStandard = initialPreferStandard,
       _preferStandard = initialPreferStandard,
       _frameGate = OpticalGlassFrameGate(
         frameBudgetMs: frameBudgetMs,
         initialDowngraded: initialFrameBudgetDowngraded,
         confirmationWindows: confirmationWindows,
       );

  final bool forceShaderUnavailable;
  final double frameBudgetMs;
  final VoidCallback? onDeviceCapDowngraded;
  final OpticalGlassFrameGate _frameGate;
  final bool _initialPreferStandard;

  bool _hotScrollActive = false;
  bool get hotScrollActive => _hotScrollActive;
  bool get frameBudgetDowngraded => _frameGate.isDowngraded;

  // Keep standard refraction after a slow burst instead of oscillating
  // between two optical qualities whenever the next window looks better.
  bool _preferStandard;
  bool get preferStandard => _preferStandard;
  OpticalGlassGateVerdict? get lastGateVerdict => _frameGate.lastVerdict;

  void recordFrameDurationMs(double frameDurationMs) {
    if (_disposed) return;
    final wasDowngraded = _frameGate.isDowngraded;
    final verdict = _frameGate.onFrame(frameDurationMs);
    if (!wasDowngraded && _frameGate.isDowngraded) {
      onDeviceCapDowngraded?.call();
      notifyListeners();
    } else if (!_preferStandard && verdict?.downgraded == true) {
      _preferStandard = true;
      notifyListeners();
    }
  }

  void recordFrameTimings(List<ui.FrameTiming> timings) {
    for (final timing in timings) {
      // Flutter pipelines build and raster on separate threads. totalSpan
      // measures latency (including vsync wait), not missed frame deadlines.
      final build = timing.buildDuration.inMicroseconds;
      final raster = timing.rasterDuration.inMicroseconds;
      recordFrameDurationMs((build > raster ? build : raster) / 1000.0);
    }
  }

  void setHotScrollActive(bool active) {
    if (_disposed) return;
    // Scroll state is diagnostic only. The Prism atlas remains active;
    // notifying the app-wide policy here rebuilt the shell twice per fling.
    _hotScrollActive = active;
  }

  void latchFrameBudgetDowngrade() {
    if (_disposed || _frameGate.isDowngraded) return;
    _frameGate.latchDowngrade();
    onDeviceCapDowngraded?.call();
    notifyListeners();
  }

  void resetFrameBudgetDowngrade() {
    if (_disposed) return;
    _frameGate.reset();
    _preferStandard = _initialPreferStandard;
    notifyListeners();
  }

  OpticalGlassTier _requestedTier;
  OpticalGlassTier get requestedTier => _requestedTier;

  bool _disposed = false;

  void setRequestedTier(OpticalGlassTier tier) {
    if (_requestedTier == tier) return;
    _requestedTier = tier;
    notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    super.dispose();
  }
}

/// Keep the app's palette, a11y, and the bridge's existing preference model.
/// Prism provides the viewport, insets and all glass in one compositing pass.
class PrismWorkbench extends StatelessWidget {
  const PrismWorkbench({super.key, required this.body});
  final Widget body;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final media = MediaQuery.of(context);
    final bars = theme.isDark
        ? SystemUiOverlayStyle.light
        : SystemUiOverlayStyle.dark;
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: bars.copyWith(
        statusBarColor: Colors.transparent,
        systemNavigationBarColor: Colors.transparent,
        systemNavigationBarDividerColor: Colors.transparent,
        systemStatusBarContrastEnforced: false,
        systemNavigationBarContrastEnforced: false,
      ),
      // Native operation feedback still uses ScaffoldMessenger.
      child: Scaffold(
        backgroundColor: theme.background,
        resizeToAvoidBottomInset: false,
        // PrismScaffold wraps its entire body in a horizontal SafeArea.
        // Defer those insets to the controls inside each full-bleed backdrop.
        body: MediaQuery(
          data: media.copyWith(
            padding: media.padding.copyWith(left: 0, right: 0),
          ),
          child: prism.PrismScaffold(
            backgroundColor: theme.background,
            bar: const PreferredSize(
              preferredSize: Size.zero,
              child: SizedBox.shrink(),
            ),
            body: Builder(
              builder: (context) {
                final page = MediaQuery.of(context);
                return MediaQuery(
                  data: page.copyWith(
                    padding: page.padding.copyWith(
                      left: media.padding.left,
                      right: media.padding.right,
                    ),
                  ),
                  child: body,
                );
              },
            ),
          ),
        ),
      ),
    );
  }
}

class _GlassPolicy extends InheritedWidget {
  const _GlassPolicy({
    required this.controller,
    required this.resolution,
    required this.capturing,
    required super.child,
  });
  final OrchestellaGlassHostController controller;
  final OpticalGlassResolution resolution;
  final bool capturing;
  static _GlassPolicy? of(BuildContext context) =>
      context.dependOnInheritedWidgetOfExactType<_GlassPolicy>();

  @override
  bool updateShouldNotify(_GlassPolicy old) =>
      controller != old.controller ||
      capturing != old.capturing ||
      resolution.requestedTier != old.resolution.requestedTier ||
      resolution.effectiveTier != old.resolution.effectiveTier ||
      resolution.fallbackReason != old.resolution.fallbackReason;
}

class PrismGlassStage extends StatefulWidget {
  const PrismGlassStage({
    super.key,
    this.appBuilder,
    required this.controller,
    required this.reduceTransparency,
    required this.highContrast,
    required this.lowRamDevice,
    required this.child,
    this.autoAttachFrameMetrics = true,
    this.refractionEnabled = true,
  });

  final OrchestellaGlassHostController controller;
  final Widget child;
  final bool reduceTransparency, highContrast, lowRamDevice;
  final bool autoAttachFrameMetrics, refractionEnabled;
  final Widget Function(prism.LiquidGlassQuality?, Widget)? appBuilder;

  @override
  State<PrismGlassStage> createState() => _PrismGlassStageState();
}

class _PrismGlassStageState extends State<PrismGlassStage>
    with WidgetsBindingObserver {
  bool _keyboard = false;
  // A timing verdict can land between pointer-down and pointer-up. Record
  // it immediately, but do not unmount a live gesture recognizer. Contrast,
  // IME and transparency protections always apply without waiting.
  final _inFlight = <int>{};
  void _begin(PointerDownEvent event) {
    if (!widget.controller.frameBudgetDowngraded) {
      _inFlight.add(event.pointer);
    }
  }

  void _end(PointerEvent event) {
    if (_inFlight.remove(event.pointer) &&
        _inFlight.isEmpty &&
        widget.controller.frameBudgetDowngraded &&
        mounted) {
      setState(() {});
    }
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    if (widget.autoAttachFrameMetrics) {
      SchedulerBinding.instance.addTimingsCallback(_timings);
    }
  }

  @override
  void didUpdateWidget(PrismGlassStage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.autoAttachFrameMetrics != oldWidget.autoAttachFrameMetrics) {
      if (widget.autoAttachFrameMetrics) {
        SchedulerBinding.instance.addTimingsCallback(_timings);
      } else {
        SchedulerBinding.instance.removeTimingsCallback(_timings);
      }
    }
  }

  void _timings(List<ui.FrameTiming> timings) {
    if (mounted && widget.controller.requestedTier != OpticalGlassTier.solid) {
      widget.controller.recordFrameTimings(timings);
    }
  }

  @override
  void didChangeMetrics() {
    if (!mounted) return;
    final visible = View.of(context).viewInsets.bottom > 0;
    if (_keyboard != visible) setState(() => _keyboard = visible);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    if (widget.autoAttachFrameMetrics) {
      SchedulerBinding.instance.removeTimingsCallback(_timings);
    }
    super.dispose();
  }

  bool _onScroll(ScrollNotification event) {
    if (event.depth != 0) return false;
    if (event is ScrollStartNotification ||
        event is UserScrollNotification &&
            event.direction != ScrollDirection.idle) {
      widget.controller.setHotScrollActive(true);
    } else if (event is ScrollEndNotification) {
      widget.controller.setHotScrollActive(false);
    }
    return false;
  }

  @override
  Widget build(BuildContext context) {
    final controller = widget.controller;
    final high = widget.highContrast || MediaQuery.highContrastOf(context);
    final keyboard =
        _keyboard ||
        MediaQuery.viewInsetsOf(context).bottom > 0 ||
        View.of(context).viewInsets.bottom > 0;
    final plain =
        widget.reduceTransparency ||
        (!high && OpticalTheme.plainSurfacesOf(context));
    final reduce = OpticalTheme.motionOff(context);
    return ListenableBuilder(
      listenable: controller,
      child: Listener(
        onPointerDown: _begin,
        onPointerUp: _end,
        onPointerCancel: _end,
        child: NotificationListener<ScrollNotification>(
          onNotification: _onScroll,
          child: widget.child,
        ),
      ),
      builder: (context, child) {
        final requested = controller.requestedTier;
        final budgetLimited =
            controller.frameBudgetDowngraded && _inFlight.isEmpty;
        final resolution = resolveOpticalGlassTier(
          requestedTier: requested,
          reduceTransparency: plain,
          highContrast: high,
          lowRamDevice: widget.lowRamDevice,
          shaderReady: !controller.forceShaderUnavailable,
          nestedInsideGlass: false,
          frameBudgetDowngraded: budgetLimited,
          hotPathActive: keyboard,
          hotPathReason: 'ime_window_fallback',
        );
        final full =
            resolution.effectiveTier == OpticalGlassTier.full &&
            widget.refractionEnabled;
        // Prism composites a bounded shared atlas. Switching the host off
        // on ScrollStart would discard it exactly while the backdrop moves:
        // both cards and the dock would turn into a flat tint until idle.
        final capturing =
            resolution.effectiveTier != OpticalGlassTier.solid &&
            !budgetLimited;
        final quality = full && !controller.preferStandard
            ? prism.LiquidGlassQuality.ultra
            : prism.LiquidGlassQuality.standard;
        return _GlassPolicy(
          controller: controller,
          resolution:
              !widget.refractionEnabled &&
                  resolution.effectiveTier == OpticalGlassTier.full
              ? OpticalGlassResolution(
                  requestedTier: requested,
                  effectiveTier: OpticalGlassTier.light,
                  fallbackReason: 'refraction_disabled',
                )
              : resolution,
          capturing: capturing,
          // PrismApp owns the only atlas, including navigator overlays.
          // Isolated widget previews without an app get a local host.
          child:
              widget.appBuilder?.call(capturing ? quality : null, child!) ??
              prism.LiquidGlassScope(
                enabled: full && !reduce,
                quality: quality,
                child: prism.LiquidGlassHost(enabled: capturing, child: child!),
              ),
        );
      },
    );
  }
}

/// Prevents nested glass panes from double-sampling each other.
class OrchestellaGlassGroup extends InheritedWidget {
  const OrchestellaGlassGroup({
    super.key,
    required this.isInsideGlass,
    required super.child,
  });

  final bool isInsideGlass;

  static bool isNested(BuildContext context) =>
      context
          .dependOnInheritedWidgetOfExactType<OrchestellaGlassGroup>()
          ?.isInsideGlass ??
      false;

  @override
  bool updateShouldNotify(OrchestellaGlassGroup oldWidget) =>
      oldWidget.isInsideGlass != isInsideGlass;
}

/// Layout adapter shared with the live studio preview. It never reads pixels.
class OrchestellaGlassHost extends StatelessWidget {
  const OrchestellaGlassHost({
    super.key,
    required this.controller,
    required this.backdrop,
    required this.overlay,
    this.reduceTransparency = false,
    this.highContrast = false,
    this.lowRamDevice = false,
    this.sizeToOverlay = false,
    this.autoAttachFrameMetrics = true,
  });

  final OrchestellaGlassHostController controller;
  final Widget backdrop, overlay;
  final bool reduceTransparency, highContrast, lowRamDevice;
  final bool sizeToOverlay, autoAttachFrameMetrics;

  /// Shared level-0 group token for content-plane glass surfaces so nested
  /// widgets (e.g. [StorageDistribution]) batch onto the same capture pass
  /// as surrounding workstation cards while overlays still elevate above them.
  static final Object contentPlaneGlassGroup = Object();

  static void retryFrameBudget(BuildContext context) {
    context
        .getInheritedWidgetOfExactType<_GlassPolicy>()
        ?.controller
        .resetFrameBudgetDowngrade();
  }

  static bool usesFrost(BuildContext context) =>
      _GlassPolicy.of(context)?.resolution.effectiveTier ==
      OpticalGlassTier.light;

  static bool admitsTrack(BuildContext context) =>
      prism.LiquidGlassScope.of(context) && admitsFrost(context);

  static bool admitsFrost(BuildContext context) =>
      (_GlassPolicy.of(context)?.capturing ?? false) &&
      !OrchestellaGlassGroup.isNested(context);

  static bool samplesBackdrop(OpticalGlassResolution resolution) =>
      resolution.effectiveTier != OpticalGlassTier.solid &&
      resolution.fallbackReason != 'frame_budget_exceeded';

  static OpticalGlassResolution resolve(
    BuildContext context,
    OpticalGlassTier? override,
  ) {
    final policy = _GlassPolicy.of(context);
    final original = policy?.resolution;
    final tier = override ?? original?.requestedTier ?? OpticalGlassTier.solid;
    if (OrchestellaGlassGroup.isNested(context)) {
      return OpticalGlassResolution(
        requestedTier: tier,
        effectiveTier: OpticalGlassTier.solid,
        fallbackReason: 'nested_glass_prevented',
      );
    }
    if (original == null || tier == OpticalGlassTier.solid) {
      return OpticalGlassResolution(
        requestedTier: tier,
        effectiveTier: OpticalGlassTier.solid,
        fallbackReason: tier == OpticalGlassTier.solid ? null : 'no_glass_host',
      );
    }
    if (original.effectiveTier == OpticalGlassTier.solid) return original;
    final theme = OpticalTheme.of(context);
    final alpha = tier == OpticalGlassTier.full
        ? (theme.isDark ? .47 : .58)
        : (theme.isDark ? .71 : .79);
    if (!theme.supportsTranslucentGlass(glassAlpha: alpha)) {
      return OpticalGlassResolution(
        requestedTier: tier,
        effectiveTier: OpticalGlassTier.solid,
        fallbackReason: 'contrast_fallback',
      );
    }
    if (tier == OpticalGlassTier.light &&
        original.effectiveTier == OpticalGlassTier.full) {
      return const OpticalGlassResolution(
        requestedTier: OpticalGlassTier.light,
        effectiveTier: OpticalGlassTier.light,
        fallbackReason: null,
      );
    }
    return original;
  }

  // Prism automatically frosts instead of refracting on non-Impeller backends.
  // Report the actual capability even though the same Prism widgets are used.
  static OpticalGlassResolution rendered(OpticalGlassResolution resolution) =>
      resolution.effectiveTier == OpticalGlassTier.full &&
          !ui.ImageFilter.isShaderFilterSupported
      ? OpticalGlassResolution(
          requestedTier: resolution.requestedTier,
          effectiveTier: OpticalGlassTier.light,
          fallbackReason: 'impeller_unavailable',
        )
      : resolution;

  @override
  Widget build(BuildContext context) {
    final stack = Stack(
      fit: sizeToOverlay ? StackFit.passthrough : StackFit.expand,
      children: [
        if (sizeToOverlay) Positioned.fill(child: backdrop) else backdrop,
        overlay,
      ],
    );
    if (_GlassPolicy.of(context) != null) return stack;
    return PrismGlassStage(
      controller: controller,
      reduceTransparency: reduceTransparency,
      highContrast: highContrast,
      lowRamDevice: lowRamDevice,
      autoAttachFrameMetrics: autoAttachFrameMetrics,
      child: stack,
    );
  }
}

prism.LiquidGlassStyle frostedStyle(OpticalThemeData theme, {Color? tint}) =>
    prism.LiquidGlassStyle(
      tint:
          tint ??
          theme.surfaceFloating.withValues(alpha: theme.isDark ? .71 : .79),
      blur: 10,
      refraction: 0,
      saturation: 1,
      rim: 0,
      hairline: 0,
      dispersion: 0,
    );

/// Static surfaces (frosted navigation, wide rails and detail sheets).
/// The portrait liquid dock provides its own pane and never nests here.
class OpticalGlassPane extends StatelessWidget {
  const OpticalGlassPane({
    super.key,
    required this.child,
    this.borderRadius = const BorderRadius.all(Radius.circular(24)),
    this.padding = EdgeInsets.zero,
    this.pill = false,
    this.tierOverride,
    this.onResolvedTier,
  });
  final Widget child;
  final BorderRadius borderRadius;
  final EdgeInsetsGeometry padding;
  final bool pill;
  final OpticalGlassTier? tierOverride;
  final ValueChanged<OpticalGlassResolution>? onResolvedTier;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final resolution = OrchestellaGlassHost.resolve(context, tierOverride);
    onResolvedTier?.call(OrchestellaGlassHost.rendered(resolution));
    final tier = resolution.effectiveTier;
    final content = Padding(
      padding: padding,
      child: OrchestellaGlassGroup(isInsideGlass: true, child: child),
    );
    if (!OrchestellaGlassHost.samplesBackdrop(resolution)) {
      return DecoratedBox(
        key: ValueKey(
          tier == OpticalGlassTier.solid ? 'optical_solid' : 'optical_satin',
        ),
        decoration: BoxDecoration(
          borderRadius: borderRadius,
          color: tier == OpticalGlassTier.solid
              ? theme.surfaceFloating
              : theme.surfaceFloating.withValues(alpha: .90),
        ),
        child: content,
      );
    }
    final frost = tier == OpticalGlassTier.light;
    return RepaintBoundary(
      child: prism.LiquidGlass(
        key: ValueKey(frost ? 'optical_frost' : 'optical_liquid'),
        borderRadius: borderRadius,
        style: frost
            ? frostedStyle(theme)
            : pill
            ? prism.LiquidGlassStyle.pill(prism.Theme.of(context).colorScheme)
                  .copyWith(blur: 6)
            : prism.LiquidGlassStyle.regular(
                prism.Theme.of(context).colorScheme,
              ),
        child: content,
      ),
    );
  }
}
