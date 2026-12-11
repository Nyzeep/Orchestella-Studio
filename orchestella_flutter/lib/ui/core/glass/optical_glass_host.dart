import 'dart:async';
import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/scheduler.dart';

import '../theme/optical_tokens.dart';
import 'optical_glass_frame_gate.dart';
import 'optical_glass_tier.dart';

/// Shared host state exposed to bounded [OpticalGlassPane] overlays.
class OrchestellaGlassHostController extends ChangeNotifier {
  OrchestellaGlassHostController({
    OpticalGlassTier requestedTier = OpticalGlassTier.full,
    this.shaderAssetPath = 'shaders/optical_glass.frag',
    this.forceShaderUnavailable = false,
    this.frameBudgetMs = 16.67,
    bool initialFrameBudgetDowngraded = false,
    this.onDeviceCapDowngraded,
  }) : _requestedTier = requestedTier,
       _frameGate = OpticalGlassFrameGate(
         frameBudgetMs: frameBudgetMs,
         initialDowngraded: initialFrameBudgetDowngraded,
       );

  final String shaderAssetPath;
  final bool forceShaderUnavailable;
  final double frameBudgetMs;
  final VoidCallback? onDeviceCapDowngraded;
  final OpticalGlassFrameGate _frameGate;

  bool _hotScrollActive = false;
  bool get hotScrollActive => _hotScrollActive;
  bool get frameBudgetDowngraded => _frameGate.isDowngraded;
  OpticalGlassGateVerdict? get lastGateVerdict => _frameGate.lastVerdict;

  void recordFrameDurationMs(double frameDurationMs) {
    if (_disposed) return;
    final wasDowngraded = _frameGate.isDowngraded;
    _frameGate.onFrame(frameDurationMs);
    if (!wasDowngraded && _frameGate.isDowngraded) {
      _releaseBackdrop();
      onDeviceCapDowngraded?.call();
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
    if (_disposed || _hotScrollActive == active) return;
    _hotScrollActive = active;
    notifyListeners();
  }

  void latchFrameBudgetDowngrade() {
    if (_disposed || _frameGate.isDowngraded) return;
    _frameGate.latchDowngrade();
    _releaseBackdrop();
    onDeviceCapDowngraded?.call();
    notifyListeners();
  }

  void resetFrameBudgetDowngrade() {
    if (_disposed) return;
    _frameGate.reset();
    notifyListeners();
  }

  OpticalGlassTier _requestedTier;
  OpticalGlassTier get requestedTier => _requestedTier;

  ui.FragmentProgram? _program;
  ui.FragmentProgram? get program => forceShaderUnavailable ? null : _program;

  bool _shaderAttempted = false;
  bool get shaderReady => !forceShaderUnavailable && _program != null;

  ui.Image? _backdropImage;
  ui.Image? get backdropImage => _backdropImage;

  Size _backdropLogicalSize = Size.zero;
  Size get backdropLogicalSize => _backdropLogicalSize;

  double _capturePixelRatio = 0.5;
  double get capturePixelRatio => _capturePixelRatio;

  int _captureCount = 0;
  int get captureCount => _captureCount;

  int _contentVersion = 0;
  int get contentVersion => _contentVersion;

  bool _captureInFlight = false;
  bool _pendingRecapture = false;
  int _captureGeneration = 0;
  bool _disposed = false;

  void _invalidateCapture() {
    _captureGeneration++;
    _pendingRecapture = false;
  }

  void setRequestedTier(OpticalGlassTier tier) {
    if (_requestedTier == tier) return;
    _requestedTier = tier;
    if (tier != OpticalGlassTier.full) {
      _releaseBackdrop();
    }
    notifyListeners();
  }

  Future<void> ensureShaderLoaded() async {
    if (_shaderAttempted || forceShaderUnavailable || _disposed) return;
    _shaderAttempted = true;
    try {
      final loaded = await ui.FragmentProgram.fromAsset(shaderAssetPath);
      if (_disposed) return;
      _program = loaded;
      notifyListeners();
    } catch (_) {
      // Honest degradation: shaderReady stays false -> resolves to solid fallback.
      _program = null;
      if (!_disposed) {
        notifyListeners();
      }
    }
  }

  /// Marks backdrop content dirty so the next scheduled capture updates the
  /// downsampled texture. Idle frames never call this -> 0 captures at rest.
  void markBackdropDirty() {
    if (_disposed) return;
    _contentVersion++;
  }

  Future<void> captureBackdrop(
    GlobalKey boundaryKey, {
    double pixelRatio = 0.5,
  }) async {
    if (_disposed ||
        _requestedTier != OpticalGlassTier.full ||
        _frameGate.isDowngraded ||
        _hotScrollActive) {
      return;
    }
    if (_captureInFlight) {
      _pendingRecapture = true;
      return;
    }
    final context = boundaryKey.currentContext;
    if (context == null) return;
    final renderObject = context.findRenderObject();
    if (renderObject is! RenderRepaintBoundary || !renderObject.hasSize) {
      return;
    }
    if (renderObject.size.isEmpty) return;

    _captureInFlight = true;
    final generation = _captureGeneration;
    try {
      final image = await renderObject.toImage(pixelRatio: pixelRatio);
      if (_disposed ||
          generation != _captureGeneration ||
          _hotScrollActive ||
          !renderObject.attached) {
        image.dispose();
        return;
      }
      final previous = _backdropImage;
      _backdropImage = image;
      _backdropLogicalSize = renderObject.size;
      _capturePixelRatio = pixelRatio;
      _captureCount++;
      notifyListeners();
      if (previous != null) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          previous.dispose();
        });
      }
    } catch (_) {
      // Ignore transient capture errors during layout teardown.
    } finally {
      _captureInFlight = false;
      if (_pendingRecapture && !_disposed) {
        _pendingRecapture = false;
        unawaited(captureBackdrop(boundaryKey, pixelRatio: pixelRatio));
      }
    }
  }

  void _releaseBackdrop() {
    _invalidateCapture();
    _backdropImage?.dispose();
    _backdropImage = null;
  }

  @override
  void dispose() {
    _disposed = true;
    _releaseBackdrop();
    super.dispose();
  }
}

class _GlassHostInherited
    extends InheritedNotifier<OrchestellaGlassHostController> {
  const _GlassHostInherited({
    required this.controller,
    required this.hostBoundaryKey,
    required this.reduceTransparency,
    required this.highContrast,
    required this.lowRamDevice,
    required this.imeVisible,
    required super.child,
  }) : super(notifier: controller);

  final OrchestellaGlassHostController controller;
  final GlobalKey hostBoundaryKey;
  final bool reduceTransparency;
  final bool highContrast;
  final bool lowRamDevice;
  final bool imeVisible;

  static _GlassHostInherited? maybeOf(BuildContext context) =>
      context.dependOnInheritedWidgetOfExactType<_GlassHostInherited>();

  @override
  bool updateShouldNotify(covariant _GlassHostInherited oldWidget) =>
      super.updateShouldNotify(oldWidget) ||
      reduceTransparency != oldWidget.reduceTransparency ||
      highContrast != oldWidget.highContrast ||
      lowRamDevice != oldWidget.lowRamDevice ||
      imeVisible != oldWidget.imeVisible;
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

/// Bounded backdrop capture host for Orchestella glass chrome.
///
/// Wraps [backdrop] inside a dedicated [RepaintBoundary] and places [overlay]
/// above it. Captures happen ONLY when [contentVersion] changes or the
/// scrollable backdrop emits scroll updates — an idle page performs 0 captures.
class OrchestellaGlassHost extends StatefulWidget {
  const OrchestellaGlassHost({
    super.key,
    required this.controller,
    required this.backdrop,
    required this.overlay,
    this.contentVersion = 0,
    this.reduceTransparency = false,
    this.highContrast = false,
    this.lowRamDevice = false,
    this.capturePixelRatio = 0.5,
    this.autoAttachFrameMetrics = true,
  });

  final OrchestellaGlassHostController controller;
  final Widget backdrop;
  final Widget overlay;
  final Object contentVersion;
  final bool reduceTransparency;
  final bool highContrast;
  final bool lowRamDevice;
  final double capturePixelRatio;
  final bool autoAttachFrameMetrics;

  @override
  State<OrchestellaGlassHost> createState() => _OrchestellaGlassHostState();
}

class _OrchestellaGlassHostState extends State<OrchestellaGlassHost>
    with WidgetsBindingObserver {
  final GlobalKey _backdropKey = GlobalKey(
    debugLabel: 'optical_glass_backdrop',
  );
  bool _captureScheduled = false;
  // The dock animates for 160 ms. Reuse the last texture during that window.
  static const _settleDelay = Duration(milliseconds: 180);
  Timer? _settleTimer;
  bool _hasRequestedCapture = false;
  double _lastScrollPixels = 0;
  bool _mediaHighContrast = false;
  bool _imeVisible = false;
  bool _timingsAttached = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    widget.controller.addListener(_onControllerChanged);
    _attachTimingsIfNeeded();
    unawaited(widget.controller.ensureShaderLoaded());
  }

  @override
  void didChangeMetrics() {
    if (!mounted) return;
    final windowBottomInset = View.maybeOf(context)?.viewInsets.bottom ?? 0.0;
    final mediaBottomInset =
        MediaQuery.maybeViewInsetsOf(context)?.bottom ?? 0.0;
    final nextImeVisible = windowBottomInset > 0 || mediaBottomInset > 0;
    if (_imeVisible != nextImeVisible) {
      setState(() {
        _imeVisible = nextImeVisible;
      });
      if (_shouldCapture) {
        _scheduleCaptureIfNeeded();
      }
    }
  }

  void _attachTimingsIfNeeded() {
    if (!widget.autoAttachFrameMetrics || _timingsAttached) return;
    _timingsAttached = true;
    SchedulerBinding.instance.addTimingsCallback(_onFrameTimings);
  }

  void _detachTimingsIfNeeded() {
    if (!_timingsAttached) return;
    _timingsAttached = false;
    SchedulerBinding.instance.removeTimingsCallback(_onFrameTimings);
  }

  void _onFrameTimings(List<ui.FrameTiming> timings) {
    if (!mounted) return;
    widget.controller.recordFrameTimings(timings);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final nextHighContrast = MediaQuery.highContrastOf(context);
    final windowBottomInset = View.maybeOf(context)?.viewInsets.bottom ?? 0.0;
    final nextImeVisible =
        MediaQuery.viewInsetsOf(context).bottom > 0 || windowBottomInset > 0;
    final changed =
        _mediaHighContrast != nextHighContrast || _imeVisible != nextImeVisible;
    _mediaHighContrast = nextHighContrast;
    _imeVisible = nextImeVisible;
    if (changed || !_hasRequestedCapture) {
      _scheduleCaptureIfNeeded();
    }
  }

  @override
  void didUpdateWidget(covariant OrchestellaGlassHost oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.controller != widget.controller) {
      _settleTimer?.cancel();
      _settleTimer = null;
      oldWidget.controller._invalidateCapture();
      oldWidget.controller.removeListener(_onControllerChanged);
      widget.controller.addListener(_onControllerChanged);
      unawaited(widget.controller.ensureShaderLoaded());
      _scheduleCaptureIfNeeded();
    } else if (oldWidget.contentVersion != widget.contentVersion) {
      _settleTimer?.cancel();
      _settleTimer = null;
      widget.controller._invalidateCapture();
      if (_shouldCapture) {
        _settleTimer = Timer(_settleDelay, () {
          _settleTimer = null;
          if (!mounted || !_shouldCapture) return;
          _scheduleCaptureIfNeeded();
          // A post-frame callback alone cannot wake an idle scheduler.
          SchedulerBinding.instance.ensureVisualUpdate();
        });
      }
    }
    if (oldWidget.autoAttachFrameMetrics != widget.autoAttachFrameMetrics) {
      if (widget.autoAttachFrameMetrics) {
        _attachTimingsIfNeeded();
      } else {
        _detachTimingsIfNeeded();
      }
    }
    if (oldWidget.reduceTransparency != widget.reduceTransparency ||
        oldWidget.highContrast != widget.highContrast ||
        oldWidget.lowRamDevice != widget.lowRamDevice ||
        oldWidget.capturePixelRatio != widget.capturePixelRatio) {
      _scheduleCaptureIfNeeded();
    }
  }

  void _onControllerChanged() {
    if (_shouldCapture &&
        widget.controller.shaderReady &&
        widget.controller.backdropImage == null) {
      _scheduleCaptureIfNeeded();
    }
  }

  bool get _shouldCapture =>
      widget.controller.requestedTier == OpticalGlassTier.full &&
      !widget.controller.frameBudgetDowngraded &&
      !widget.controller.hotScrollActive &&
      !widget.reduceTransparency &&
      !widget.highContrast &&
      !_mediaHighContrast &&
      !_imeVisible &&
      !widget.lowRamDevice;

  void _scheduleCaptureIfNeeded() {
    if (!_shouldCapture || _captureScheduled || _settleTimer != null) return;
    _captureScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _captureScheduled = false;
      if (!mounted || !_shouldCapture || _settleTimer != null) return;
      _hasRequestedCapture = true;
      unawaited(
        widget.controller.captureBackdrop(
          _backdropKey,
          pixelRatio: widget.capturePixelRatio,
        ),
      );
    });
  }

  bool _onScrollNotification(ScrollNotification notification) {
    if (notification is ScrollStartNotification &&
        notification.dragDetails != null) {
      widget.controller.setHotScrollActive(true);
      return false;
    }
    if (notification is UserScrollNotification) {
      if (notification.direction != ScrollDirection.idle) {
        widget.controller.setHotScrollActive(true);
      }
      // Keep hot-scroll active across UserScroll(idle) because finger lift may
      // enter ballistic fling ScrollUpdates; clear only on ScrollEndNotification.
      return false;
    }
    if (notification is ScrollEndNotification) {
      if (widget.controller.hotScrollActive) {
        widget.controller.setHotScrollActive(false);
      }
      if (!_shouldCapture) return false;
      _lastScrollPixels = notification.metrics.pixels;
      widget.controller.markBackdropDirty();
      _scheduleCaptureIfNeeded();
      return false;
    }
    if (!_shouldCapture) return false;
    if (notification is ScrollUpdateNotification) {
      final pixels = notification.metrics.pixels;
      // Snap updates to >= 1.5 logical px steps so tiny sub-pixel drift does not shimmer.
      if ((pixels - _lastScrollPixels).abs() >= 1.5) {
        _lastScrollPixels = pixels;
        widget.controller.markBackdropDirty();
        _scheduleCaptureIfNeeded();
      }
    }
    return false;
  }

  @override
  void dispose() {
    _settleTimer?.cancel();
    widget.controller._invalidateCapture();
    WidgetsBinding.instance.removeObserver(this);
    _detachTimingsIfNeeded();
    widget.controller.removeListener(_onControllerChanged);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final mediaHighContrast = MediaQuery.highContrastOf(context);
    final effectiveHighContrast = widget.highContrast || mediaHighContrast;

    return _GlassHostInherited(
      controller: widget.controller,
      hostBoundaryKey: _backdropKey,
      reduceTransparency: widget.reduceTransparency,
      highContrast: effectiveHighContrast,
      lowRamDevice: widget.lowRamDevice,
      imeVisible: _imeVisible,
      child: Stack(
        fit: StackFit.expand,
        children: [
          NotificationListener<SizeChangedLayoutNotification>(
            onNotification: (_) {
              if (_shouldCapture) {
                widget.controller.markBackdropDirty();
                _scheduleCaptureIfNeeded();
              }
              return false;
            },
            child: NotificationListener<ScrollNotification>(
              onNotification: _onScrollNotification,
              child: SizeChangedLayoutNotifier(
                child: RepaintBoundary(
                  key: _backdropKey,
                  child: widget.backdrop,
                ),
              ),
            ),
          ),
          widget.overlay,
        ],
      ),
    );
  }
}

/// Bounded three-tier glass surface for floating navigation, floating controls,
/// and modal overlays. Never applied to content cards, terminal, or desktop canvas.
class OpticalGlassPane extends StatefulWidget {
  const OpticalGlassPane({
    super.key,
    required this.child,
    this.borderRadius = const BorderRadius.all(Radius.circular(24)),
    this.padding = EdgeInsets.zero,
    this.tierOverride,
    this.refractionStrength = 12.0,
    this.dispersion = 0.45,
    this.frostRadius = 2.4,
    this.onResolvedTier,
  });

  final Widget child;
  final BorderRadius borderRadius;
  final EdgeInsetsGeometry padding;
  final OpticalGlassTier? tierOverride;
  final double refractionStrength;
  final double dispersion;
  final double frostRadius;
  final void Function(OpticalGlassResolution resolution)? onResolvedTier;

  @override
  State<OpticalGlassPane> createState() => _OpticalGlassPaneState();
}

class _OpticalGlassPaneState extends State<OpticalGlassPane> {
  final GlobalKey _paneKey = GlobalKey(debugLabel: 'optical_glass_pane');
  Rect _paneRectInHost = Rect.zero;
  OpticalGlassResolution? _lastReported;

  void _syncPaneRect(_GlassHostInherited? host) {
    if (host == null) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      final paneRo = _paneKey.currentContext?.findRenderObject();
      final hostRo = host.hostBoundaryKey.currentContext?.findRenderObject();
      if (paneRo is! RenderBox || hostRo is! RenderBox) return;
      if (!paneRo.attached || !hostRo.attached) return;
      if (!paneRo.hasSize || !hostRo.hasSize) return;
      final topLeft = paneRo.localToGlobal(Offset.zero, ancestor: hostRo);
      final next = topLeft & paneRo.size;
      if ((next.left - _paneRectInHost.left).abs() > 0.5 ||
          (next.top - _paneRectInHost.top).abs() > 0.5 ||
          (next.width - _paneRectInHost.width).abs() > 0.5 ||
          (next.height - _paneRectInHost.height).abs() > 0.5) {
        setState(() {
          _paneRectInHost = next;
        });
      }
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final host = _GlassHostInherited.maybeOf(context);
    final nested = OrchestellaGlassGroup.isNested(context);
    final requested =
        widget.tierOverride ??
        host?.controller.requestedTier ??
        OpticalGlassTier.solid;
    final shaderAndBackdropReady =
        host != null &&
        host.controller.shaderReady &&
        host.controller.backdropImage != null;

    final double? tierAlpha = switch (requested) {
      OpticalGlassTier.full => theme.isDark ? 0.56 : 0.64,
      OpticalGlassTier.light => theme.isDark ? 0.76 : 0.80,
      OpticalGlassTier.solid => null,
    };
    final contrastFallback =
        tierAlpha != null &&
        !theme.supportsTranslucentGlass(glassAlpha: tierAlpha);

    final windowBottomInset = View.maybeOf(context)?.viewInsets.bottom ?? 0.0;
    final imeVisible =
        host?.imeVisible ??
        (MediaQuery.viewInsetsOf(context).bottom > 0 || windowBottomInset > 0);
    final hotScrollActive = host?.controller.hotScrollActive ?? false;
    final hotPathActive = imeVisible || hotScrollActive;
    final hotPathReason = imeVisible
        ? 'ime_window_fallback'
        : (hotScrollActive ? 'hot_scroll_fallback' : null);

    final resolution = resolveOpticalGlassTier(
      requestedTier: requested,
      reduceTransparency:
          (host?.reduceTransparency ?? false) ||
          (!(host?.highContrast ?? MediaQuery.highContrastOf(context)) &&
              OpticalTheme.plainSurfacesOf(context)),
      highContrast: host?.highContrast ?? MediaQuery.highContrastOf(context),
      lowRamDevice: host?.lowRamDevice ?? false,
      shaderReady: shaderAndBackdropReady,
      nestedInsideGlass: nested,
      frameBudgetDowngraded: host?.controller.frameBudgetDowngraded ?? false,
      hotPathActive: hotPathActive,
      hotPathReason: hotPathReason,
      contrastFallback: contrastFallback,
    );

    if (_lastReported?.effectiveTier != resolution.effectiveTier ||
        _lastReported?.fallbackReason != resolution.fallbackReason) {
      _lastReported = resolution;
      widget.onResolvedTier?.call(resolution);
    }

    if (resolution.effectiveTier == OpticalGlassTier.full) {
      _syncPaneRect(host);
    }

    final content = Padding(
      padding: widget.padding,
      child: OrchestellaGlassGroup(isInsideGlass: true, child: widget.child),
    );

    final radius = widget.borderRadius.topLeft.x;

    Widget surface;
    switch (resolution.effectiveTier) {
      case OpticalGlassTier.full:
        final program = host!.controller.program!;
        final backdrop = host.controller.backdropImage!;
        final ratio = host.controller.capturePixelRatio;
        final rectPx = Rect.fromLTWH(
          _paneRectInHost.left * ratio,
          _paneRectInHost.top * ratio,
          (_paneRectInHost.width > 0 ? _paneRectInHost.width : 100) * ratio,
          (_paneRectInHost.height > 0 ? _paneRectInHost.height : 56) * ratio,
        );
        surface = RepaintBoundary(
          child: CustomPaint(
            painter: _OpticalGlassShaderPainter(
              program: program,
              backdrop: backdrop,
              paneRectPx: rectPx,
              radius: radius,
              refraction: widget.refractionStrength,
              dispersion: widget.dispersion,
              frost: widget.frostRadius,
              isDark: theme.isDark,
              tint: theme.surfaceFloating.withValues(
                alpha: theme.isDark ? 0.56 : 0.64,
              ),
              rimColor: theme.isDark
                  ? Colors.white.withValues(alpha: 0.42)
                  : Colors.white.withValues(alpha: 0.78),
            ),
            // Dock selection and press animations must not repaint the
            // fragment shader while the sampled backdrop is unchanged.
            child: RepaintBoundary(child: content),
          ),
        );
      case OpticalGlassTier.light:
        surface = ClipRRect(
          borderRadius: widget.borderRadius,
          child: BackdropFilter(
            filter: ui.ImageFilter.blur(sigmaX: 10, sigmaY: 10),
            child: DecoratedBox(
              decoration: BoxDecoration(
                color: theme.surfaceFloating.withValues(
                  alpha: theme.isDark ? 0.76 : 0.80,
                ),
                borderRadius: widget.borderRadius,
                border: Border.all(
                  color: theme.isDark
                      ? Colors.white.withValues(alpha: 0.18)
                      : const Color(0xFF0F172A).withValues(alpha: 0.14),
                  width: 1.0,
                ),
              ),
              child: content,
            ),
          ),
        );
      case OpticalGlassTier.solid:
        surface = DecoratedBox(
          decoration: BoxDecoration(
            color: theme.surfaceFloating,
            borderRadius: widget.borderRadius,
            border: Border.all(color: theme.rimBorder, width: 1.2),
            boxShadow: [
              BoxShadow(
                color: Colors.black.withValues(
                  alpha: theme.isDark ? 0.36 : 0.10,
                ),
                blurRadius: 16,
                offset: const Offset(0, 6),
              ),
            ],
          ),
          child: content,
        );
    }

    return KeyedSubtree(
      key: _paneKey,
      child: MetaData(metaData: resolution, child: surface),
    );
  }
}

class _OpticalGlassShaderPainter extends CustomPainter {
  _OpticalGlassShaderPainter({
    required this.program,
    required this.backdrop,
    required this.paneRectPx,
    required this.radius,
    required this.refraction,
    required this.dispersion,
    required this.frost,
    required this.isDark,
    required this.tint,
    required this.rimColor,
  });

  final ui.FragmentProgram program;
  final ui.Image backdrop;
  final Rect paneRectPx;
  final double radius;
  final double refraction;
  final double dispersion;
  final double frost;
  final bool isDark;
  final Color tint;
  final Color rimColor;

  @override
  void paint(Canvas canvas, Size size) {
    final shader = program.fragmentShader();
    shader
      ..setFloat(0, size.width)
      ..setFloat(1, size.height)
      ..setFloat(2, paneRectPx.left)
      ..setFloat(3, paneRectPx.top)
      ..setFloat(4, paneRectPx.width)
      ..setFloat(5, paneRectPx.height)
      ..setFloat(6, backdrop.width.toDouble())
      ..setFloat(7, backdrop.height.toDouble())
      ..setFloat(8, radius)
      ..setFloat(9, refraction)
      ..setFloat(10, dispersion)
      ..setFloat(11, frost)
      ..setFloat(12, isDark ? 1.0 : 0.0)
      ..setFloat(13, tint.r)
      ..setFloat(14, tint.g)
      ..setFloat(15, tint.b)
      ..setFloat(16, tint.a)
      ..setFloat(17, rimColor.r)
      ..setFloat(18, rimColor.g)
      ..setFloat(19, rimColor.b)
      ..setFloat(20, rimColor.a)
      ..setImageSampler(0, backdrop);

    final paint = Paint()..shader = shader;
    canvas.drawRect(Offset.zero & size, paint);
  }

  @override
  bool shouldRepaint(covariant _OpticalGlassShaderPainter oldDelegate) =>
      oldDelegate.backdrop != backdrop ||
      oldDelegate.paneRectPx != paneRectPx ||
      oldDelegate.radius != radius ||
      oldDelegate.refraction != refraction ||
      oldDelegate.dispersion != dispersion ||
      oldDelegate.frost != frost ||
      oldDelegate.isDark != isDark ||
      oldDelegate.tint != tint ||
      oldDelegate.rimColor != rimColor;
}
