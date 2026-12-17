// Adapted from prism_ui 0.1.3 lib/theme_cross_fade.dart by chen08209.
// The original is licensed under GPL-3.0; see NOTICE-prism-ui.md and LICENSE.

import 'dart:ui' as ui show Image, PictureRasterizationException;

import 'package:flutter/rendering.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

/// Changes the workspace theme immediately. When a prior frame can be captured
/// safely, fade that frame out over the new one without rebuilding the UI.
class WorkstationThemeCrossFade extends StatefulWidget {
  const WorkstationThemeCrossFade({
    super.key,
    required this.theme,
    required this.animationsDisabled,
    required this.child,
  });

  final prism.ThemeData theme;
  final bool animationsDisabled;
  final Widget child;

  @override
  State<WorkstationThemeCrossFade> createState() =>
      _WorkstationThemeCrossFadeState();
}

class _WorkstationThemeCrossFadeState extends State<WorkstationThemeCrossFade>
    with SingleTickerProviderStateMixin {
  late final _progress = AnimationController(
    vsync: this,
    duration: prism.kThemeAnimationDuration,
  )..addStatusListener(_onStatus);
  final _boundary = GlobalKey();
  ui.Image? _snapshot;
  Size? _snapshotSize;

  @override
  void didUpdateWidget(WorkstationThemeCrossFade oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.theme != oldWidget.theme) {
      _capturePreviousFrame();
    } else if (widget.animationsDisabled && !oldWidget.animationsDisabled) {
      _progress.stop();
      _drop();
    }
  }

  void _capturePreviousFrame() {
    final lifecycle = WidgetsBinding.instance.lifecycleState;
    final boundary = _boundary.currentContext?.findRenderObject();
    final canAnimate =
        !widget.animationsDisabled &&
        lifecycle != AppLifecycleState.hidden &&
        lifecycle != AppLifecycleState.paused &&
        lifecycle != AppLifecycleState.detached;
    final image = canAnimate && boundary is _RenderThemeFade
        ? boundary.capture(MediaQuery.devicePixelRatioOf(context))
        : null;

    _progress.stop();
    _drop();
    if (image != null && boundary is _RenderThemeFade) {
      _snapshot = image;
      _snapshotSize = boundary.size;
      _progress.forward(from: 0);
    }
  }

  void _onStatus(AnimationStatus status) {
    if (status == AnimationStatus.completed) {
      setState(_drop);
    }
  }

  void _drop() {
    _snapshot?.dispose();
    _snapshot = null;
    _snapshotSize = null;
  }

  @override
  void dispose() {
    _progress.dispose();
    _drop();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => _ThemeFadeBoundary(
    key: _boundary,
    snapshot: _snapshot,
    snapshotSize: _snapshotSize,
    progress: _progress,
    child: RepaintBoundary(child: widget.child),
  );
}

class _ThemeFadeBoundary extends SingleChildRenderObjectWidget {
  const _ThemeFadeBoundary({
    required super.key,
    required this.snapshot,
    required this.snapshotSize,
    required this.progress,
    required super.child,
  });

  final ui.Image? snapshot;
  final Size? snapshotSize;
  final Animation<double> progress;

  @override
  _RenderThemeFade createRenderObject(BuildContext context) =>
      _RenderThemeFade(progress)..updateSnapshot(snapshot, snapshotSize);

  @override
  void updateRenderObject(BuildContext context, _RenderThemeFade renderObject) {
    renderObject.updateSnapshot(snapshot, snapshotSize);
  }
}

class _RenderThemeFade extends RenderProxyBox {
  _RenderThemeFade(this._progress);

  final Animation<double> _progress;
  ui.Image? _snapshot;
  Size? _snapshotSize;
  Size? _lastPaintedSize;

  @override
  bool get isRepaintBoundary => true;

  void updateSnapshot(ui.Image? value, Size? logicalSize) {
    if (identical(value, _snapshot) && logicalSize == _snapshotSize) return;
    _snapshot = value;
    _snapshotSize = logicalSize;
    markNeedsPaint();
  }

  ui.Image? capture(double pixelRatio) {
    final snapshotLayer = layer;
    if (!attached ||
        !hasSize ||
        snapshotLayer is! OffsetLayer ||
        !snapshotLayer.attached ||
        _lastPaintedSize != size ||
        !size.isFinite ||
        size.isEmpty ||
        !pixelRatio.isFinite ||
        pixelRatio <= 0) {
      return null;
    }
    final width = size.width * pixelRatio;
    final height = size.height * pixelRatio;
    // OffsetLayer rounds up before passing signed pixel dimensions to dart:ui.
    const maxDimension = 0x7FFFFFFF;
    if (!width.isFinite ||
        !height.isFinite ||
        width <= 0 ||
        height <= 0 ||
        width > maxDimension ||
        height > maxDimension) {
      return null;
    }
    try {
      return snapshotLayer.toImageSync(
        Offset.zero & size,
        pixelRatio: pixelRatio,
      );
    } on ui.PictureRasterizationException {
      // A transition is optional; a renderer without a usable snapshot can
      // still paint the new theme normally.
      return null;
    }
  }

  @override
  void attach(PipelineOwner owner) {
    super.attach(owner);
    _progress.addListener(markNeedsPaint);
  }

  @override
  void detach() {
    _lastPaintedSize = null;
    _progress.removeListener(markNeedsPaint);
    super.detach();
  }

  @override
  void paint(PaintingContext context, Offset offset) {
    super.paint(context, offset);
    _lastPaintedSize = size;
    final image = _snapshot;
    final weight = 1 - _progress.value;
    if (image == null || weight <= 0 || size != _snapshotSize) return;
    final rect = offset & size;
    final fade = Color.fromRGBO(0, 0, 0, weight);
    // Preserve translucent pixels, as in Prism's original crossfade.
    context.canvas
      ..drawRect(
        rect,
        Paint()
          ..blendMode = BlendMode.dstOut
          ..color = fade,
      )
      ..drawImageRect(
        image,
        Rect.fromLTWH(0, 0, image.width.toDouble(), image.height.toDouble()),
        rect,
        Paint()
          ..blendMode = BlendMode.plus
          ..color = fade
          ..filterQuality = FilterQuality.low,
      );
  }
}
