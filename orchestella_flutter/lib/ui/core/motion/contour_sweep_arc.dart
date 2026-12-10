import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';

import '../../../data/repositories/workspace_repository.dart';

/// Traveling optical light arc around a primary rounded-rect control contour.
///
/// - [CommandFeedbackPhase.pending]: restrained sweep along perimeter (never
///   covers button text or focus ring, never fabricates a percentage).
/// - [CommandFeedbackPhase.success]: short 280ms settle pulse then stops.
/// - [CommandFeedbackPhase.failure] / [CommandFeedbackPhase.idle]: stops immediately.
/// - Respects [reduceMotion], system `disableAnimations`, and [AppLifecycleState].
class ContourSweepArc extends StatefulWidget {
  const ContourSweepArc({
    super.key,
    required this.phase,
    required this.arcColor,
    required this.successColor,
    required this.errorColor,
    required this.borderRadius,
    required this.child,
    this.reduceMotion = false,
  });

  final CommandFeedbackPhase phase;
  final Color arcColor;
  final Color successColor;
  final Color errorColor;
  final double borderRadius;
  final bool reduceMotion;
  final Widget child;

  @override
  State<ContourSweepArc> createState() => ContourSweepArcState();
}

@visibleForTesting
class ContourSweepArcState extends State<ContourSweepArc>
    with TickerProviderStateMixin, WidgetsBindingObserver {
  late final AnimationController _sweepController;
  late final AnimationController _settleController;
  bool _appResumed = true;

  bool get isSweeping => _sweepController.isAnimating;
  bool get isSettling => _settleController.isAnimating;
  double get sweepProgress => _sweepController.value;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _sweepController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 1400),
    );
    _settleController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 280),
    );
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _syncAnimations(previousPhase: null);
  }

  @override
  void didUpdateWidget(covariant ContourSweepArc oldWidget) {
    super.didUpdateWidget(oldWidget);
    _syncAnimations(previousPhase: oldWidget.phase);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    final nextResumed = state == AppLifecycleState.resumed;
    if (_appResumed != nextResumed) {
      _appResumed = nextResumed;
      _syncAnimations(previousPhase: widget.phase);
    }
  }

  void _syncAnimations({required CommandFeedbackPhase? previousPhase}) {
    final disableAnim =
        widget.reduceMotion ||
        (MediaQuery.maybeDisableAnimationsOf(context) ?? false);

    if (!_appResumed || disableAnim) {
      _sweepController.stop();
      _settleController.stop();
      _sweepController.value = 0.0;
      _settleController.value = 0.0;
      return;
    }

    switch (widget.phase) {
      case CommandFeedbackPhase.pending:
        _settleController.stop();
        _settleController.value = 0.0;
        if (!_sweepController.isAnimating) {
          _sweepController.repeat();
        }
      case CommandFeedbackPhase.success:
        _sweepController.stop();
        if (previousPhase != CommandFeedbackPhase.success) {
          _settleController.forward(from: 0.0);
        }
      case CommandFeedbackPhase.failure:
      case CommandFeedbackPhase.idle:
        _sweepController.stop();
        _sweepController.value = 0.0;
        _settleController.stop();
        _settleController.value = 0.0;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _sweepController.dispose();
    _settleController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final disableAnim =
        widget.reduceMotion ||
        (MediaQuery.maybeDisableAnimationsOf(context) ?? false);
    return Stack(
      clipBehavior: Clip.none,
      children: [
        widget.child,
        Positioned(
          left: -1.5,
          right: -1.5,
          top: -1.5,
          bottom: -1.5,
          child: IgnorePointer(
            child: RepaintBoundary(
              child: CustomPaint(
                painter: _ContourSweepPainter(
                  sweepAnimation: _sweepController,
                  settleAnimation: _settleController,
                  phase: widget.phase,
                  reduceMotion: disableAnim,
                  arcColor: widget.arcColor,
                  successColor: widget.successColor,
                  errorColor: widget.errorColor,
                  borderRadius: widget.borderRadius + 1.5,
                ),
              ),
            ),
          ),
        ),
      ],
    );
  }
}

class _ContourSweepPainter extends CustomPainter {
  _ContourSweepPainter({
    required this.sweepAnimation,
    required this.settleAnimation,
    required this.phase,
    required this.reduceMotion,
    required this.arcColor,
    required this.successColor,
    required this.errorColor,
    required this.borderRadius,
  }) : super(repaint: Listenable.merge([sweepAnimation, settleAnimation]));

  final Animation<double> sweepAnimation;
  final Animation<double> settleAnimation;
  final CommandFeedbackPhase phase;
  final bool reduceMotion;
  final Color arcColor;
  final Color successColor;
  final Color errorColor;
  final double borderRadius;

  @override
  void paint(Canvas canvas, Size size) {
    if (phase == CommandFeedbackPhase.idle) return;
    final rect = Offset.zero & size;
    final rrect = RRect.fromRectAndRadius(
      rect.deflate(1.2),
      Radius.circular(borderRadius),
    );

    if (phase == CommandFeedbackPhase.failure) {
      final errPaint = Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.8
        ..color = errorColor.withValues(alpha: 0.85);
      canvas.drawRRect(rrect, errPaint);
      return;
    }

    if (phase == CommandFeedbackPhase.success) {
      final fade = reduceMotion ? 0.65 : (1.0 - settleAnimation.value);
      if (fade <= 0.01) return;
      final okPaint = Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 2.0
        ..color = successColor.withValues(alpha: fade * 0.9);
      canvas.drawRRect(rrect, okPaint);
      return;
    }

    // Pending phase: either static indicator in reduced motion, or traveling arc.
    if (reduceMotion) {
      final staticPending = Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.8
        ..color = arcColor.withValues(alpha: 0.72);
      canvas.drawRRect(rrect, staticPending);
      return;
    }

    final path = Path()..addRRect(rrect);
    final metrics = path.computeMetrics().toList();
    if (metrics.isEmpty) return;
    final metric = metrics.first;
    final total = metric.length;
    if (total <= 0) return;

    final arcLen = total * 0.24;
    final start = sweepAnimation.value * total;
    final end = start + arcLen;

    final paint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 2.4
      ..strokeCap = StrokeCap.round
      ..color = arcColor.withValues(alpha: 0.92);

    if (end <= total) {
      canvas.drawPath(metric.extractPath(start, end), paint);
    } else {
      canvas.drawPath(metric.extractPath(start, total), paint);
      canvas.drawPath(metric.extractPath(0, end - total), paint);
    }

    // Soft leading glow dot at arc head (restrained, non-RGB).
    final headPos = end % total;
    final ui.Tangent? tangent = metric.getTangentForOffset(headPos);
    if (tangent != null) {
      final headPaint = Paint()
        ..color = Colors.white.withValues(alpha: 0.88)
        ..maskFilter = const MaskFilter.blur(BlurStyle.normal, 2.5);
      canvas.drawCircle(tangent.position, 2.0, headPaint);
    }
  }

  @override
  bool shouldRepaint(covariant _ContourSweepPainter oldDelegate) =>
      oldDelegate.phase != phase ||
      oldDelegate.reduceMotion != reduceMotion ||
      oldDelegate.arcColor != arcColor ||
      oldDelegate.successColor != successColor ||
      oldDelegate.errorColor != errorColor ||
      oldDelegate.borderRadius != borderRadius;
}
