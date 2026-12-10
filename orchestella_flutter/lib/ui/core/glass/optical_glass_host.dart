import 'dart:async';
import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';
import 'package:flutter/rendering.dart';

import '../theme/optical_tokens.dart';
import 'optical_glass_tier.dart';

/// Shared host state exposed to bounded [OpticalGlassPane] overlays.
class OrchestellaGlassHostController extends ChangeNotifier {
  OrchestellaGlassHostController({
    OpticalGlassTier requestedTier = OpticalGlassTier.full,
    this.shaderAssetPath = 'shaders/optical_glass.frag',
    this.forceShaderUnavailable = false,
  }) : _requestedTier = requestedTier;

  final String shaderAssetPath;
  final bool forceShaderUnavailable;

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
  bool _disposed = false;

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
    if (_disposed || _requestedTier != OpticalGlassTier.full) return;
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
    try {
      final image = await renderObject.toImage(pixelRatio: pixelRatio);
      if (_disposed) {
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
    required super.child,
  }) : super(notifier: controller);

  final OrchestellaGlassHostController controller;
  final GlobalKey hostBoundaryKey;
  final bool reduceTransparency;
  final bool highContrast;
  final bool lowRamDevice;

  static _GlassHostInherited? maybeOf(BuildContext context) =>
      context.dependOnInheritedWidgetOfExactType<_GlassHostInherited>();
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
  });

  final OrchestellaGlassHostController controller;
  final Widget backdrop;
  final Widget overlay;
  final int contentVersion;
  final bool reduceTransparency;
  final bool highContrast;
  final bool lowRamDevice;
  final double capturePixelRatio;

  @override
  State<OrchestellaGlassHost> createState() => _OrchestellaGlassHostState();
}

class _OrchestellaGlassHostState extends State<OrchestellaGlassHost> {
  final GlobalKey _backdropKey = GlobalKey(
    debugLabel: 'optical_glass_backdrop',
  );
  bool _captureScheduled = false;
  int _lastCapturedVersion = -1;
  double _lastScrollPixels = 0;
  bool _mediaHighContrast = false;

  @override
  void initState() {
    super.initState();
    widget.controller.addListener(_onControllerChanged);
    unawaited(widget.controller.ensureShaderLoaded());
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final nextHighContrast = MediaQuery.highContrastOf(context);
    final changed = _mediaHighContrast != nextHighContrast;
    _mediaHighContrast = nextHighContrast;
    if (changed || _lastCapturedVersion == -1) {
      _scheduleCaptureIfNeeded(force: true);
    }
  }

  @override
  void didUpdateWidget(covariant OrchestellaGlassHost oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.controller != widget.controller) {
      oldWidget.controller.removeListener(_onControllerChanged);
      widget.controller.addListener(_onControllerChanged);
      unawaited(widget.controller.ensureShaderLoaded());
      _scheduleCaptureIfNeeded(force: true);
    }
    if (oldWidget.contentVersion != widget.contentVersion ||
        oldWidget.reduceTransparency != widget.reduceTransparency ||
        oldWidget.highContrast != widget.highContrast ||
        oldWidget.lowRamDevice != widget.lowRamDevice) {
      _scheduleCaptureIfNeeded(force: true);
    }
  }

  void _onControllerChanged() {
    if (widget.controller.requestedTier == OpticalGlassTier.full &&
        widget.controller.shaderReady &&
        widget.controller.backdropImage == null) {
      _scheduleCaptureIfNeeded(force: true);
    }
  }

  bool get _shouldCapture =>
      widget.controller.requestedTier == OpticalGlassTier.full &&
      !widget.reduceTransparency &&
      !widget.highContrast &&
      !_mediaHighContrast &&
      !widget.lowRamDevice;

  void _scheduleCaptureIfNeeded({bool force = false}) {
    if (!_shouldCapture || _captureScheduled) return;
    if (!force && _lastCapturedVersion == widget.contentVersion) return;
    _captureScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _captureScheduled = false;
      if (!mounted || !_shouldCapture) return;
      _lastCapturedVersion = widget.contentVersion;
      unawaited(
        widget.controller.captureBackdrop(
          _backdropKey,
          pixelRatio: widget.capturePixelRatio,
        ),
      );
    });
  }

  bool _onScrollNotification(ScrollNotification notification) {
    if (!_shouldCapture) return false;
    if (notification is ScrollUpdateNotification ||
        notification is ScrollEndNotification) {
      final pixels = notification.metrics.pixels;
      // Snap updates to >= 1.5 logical px steps so tiny sub-pixel drift does not shimmer.
      if ((pixels - _lastScrollPixels).abs() >= 1.5 ||
          notification is ScrollEndNotification) {
        _lastScrollPixels = pixels;
        widget.controller.markBackdropDirty();
        _scheduleCaptureIfNeeded(force: true);
      }
    }
    return false;
  }

  @override
  void dispose() {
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
      child: Stack(
        fit: StackFit.expand,
        children: [
          NotificationListener<SizeChangedLayoutNotification>(
            onNotification: (_) {
              if (_shouldCapture) {
                widget.controller.markBackdropDirty();
                _scheduleCaptureIfNeeded(force: true);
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
            child: content,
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
