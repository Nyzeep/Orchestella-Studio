import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';

/// Restrained low-amplitude breathing rim strictly bound to a real running,
/// selected instance. Lives in an isolated [RepaintBoundary] so ticking never
/// rebuilds or repaints the rest of the workstation.
///
/// Immediately halts ticking when:
/// - [isRunning] becomes false (stopped / disconnected / unavailable / error)
/// - [isVisible] becomes false (scrolled offscreen / occluded)
/// - [reduceMotion] or system `disableAnimations` is true
/// - App transitions out of [AppLifecycleState.resumed]
class OpticalBreathingRim extends StatefulWidget {
  const OpticalBreathingRim({
    super.key,
    required this.isRunning,
    required this.accentColor,
    required this.staticBorderColor,
    required this.borderRadius,
    required this.child,
    this.isVisible = true,
    this.reduceMotion = false,
  });

  final bool isRunning;
  final Color accentColor;
  final Color staticBorderColor;
  final double borderRadius;
  final bool isVisible;
  final bool reduceMotion;
  final Widget child;

  @override
  State<OpticalBreathingRim> createState() => OpticalBreathingRimState();
}

@visibleForTesting
class OpticalBreathingRimState extends State<OpticalBreathingRim>
    with SingleTickerProviderStateMixin, WidgetsBindingObserver {
  late final AnimationController _controller;
  // Quantize the slow 3.2s breathing cosine to 1% alpha steps so idle running
  // sessions repaint ~20 times/sec instead of forcing 120Hz glass atlas passes.
  final ValueNotifier<double> _wave = ValueNotifier<double>(0.24);
  bool _appResumed = true;
  int _paintNotifications = 0;

  bool get isAnimating => _controller.isAnimating;

  @visibleForTesting
  int get debugPaintNotificationCount => _paintNotifications;

  double _quantizedWave(double progress) {
    final raw = 0.24 + 0.32 * (0.5 - 0.5 * math.cos(progress * math.pi * 2));
    return (raw * 100.0).round() / 100.0;
  }

  void _syncWave() {
    final next = _quantizedWave(_controller.value);
    if (_wave.value != next) {
      _paintNotifications++;
      _wave.value = next;
    }
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _controller = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 3200),
    )..addListener(_syncWave);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _syncTicker();
  }

  @override
  void didUpdateWidget(covariant OpticalBreathingRim oldWidget) {
    super.didUpdateWidget(oldWidget);
    _syncTicker();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    final nextResumed = state == AppLifecycleState.resumed;
    if (_appResumed != nextResumed) {
      _appResumed = nextResumed;
      _syncTicker();
    }
  }

  void _syncTicker() {
    final systemDisable = MediaQuery.maybeDisableAnimationsOf(context) ?? false;
    final shouldAnimate =
        widget.isRunning &&
        widget.isVisible &&
        !widget.reduceMotion &&
        !systemDisable &&
        _appResumed;
    if (shouldAnimate) {
      if (!_controller.isAnimating) {
        _controller.repeat();
      }
    } else {
      if (_controller.isAnimating) {
        _controller.stop();
      }
      if (!widget.isRunning || widget.reduceMotion || systemDisable) {
        _controller.value = 0.0;
      }
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _controller.removeListener(_syncWave);
    _controller.dispose();
    _wave.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Stack(
      children: [
        widget.child,
        Positioned.fill(
          child: IgnorePointer(
            child: RepaintBoundary(
              child: CustomPaint(
                painter: _BreathingRimPainter(
                  wave: _wave,
                  isRunning: widget.isRunning,
                  reduceMotion:
                      widget.reduceMotion ||
                      (MediaQuery.maybeDisableAnimationsOf(context) ?? false),
                  accentColor: widget.accentColor,
                  staticBorderColor: widget.staticBorderColor,
                  borderRadius: widget.borderRadius,
                ),
              ),
            ),
          ),
        ),
      ],
    );
  }
}

class _BreathingRimPainter extends CustomPainter {
  _BreathingRimPainter({
    required this.wave,
    required this.isRunning,
    required this.reduceMotion,
    required this.accentColor,
    required this.staticBorderColor,
    required this.borderRadius,
  }) : super(repaint: wave);

  final ValueNotifier<double> wave;
  final bool isRunning;
  final bool reduceMotion;
  final Color accentColor;
  final Color staticBorderColor;
  final double borderRadius;

  @override
  void paint(Canvas canvas, Size size) {
    final rect = Offset.zero & size;
    final rrect = RRect.fromRectAndRadius(
      rect.deflate(0.75),
      Radius.circular(borderRadius),
    );

    if (!isRunning) {
      final staticPaint = Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.0
        ..color = staticBorderColor;
      canvas.drawRRect(rrect, staticPaint);
      return;
    }

    // Restrained breathing curve: 0.24 .. 0.56 opacity, never full-card strobe.
    final alpha = reduceMotion ? 0.42 : wave.value;

    final rimPaint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.4
      ..shader = LinearGradient(
        begin: Alignment.topLeft,
        end: Alignment.bottomRight,
        colors: [
          accentColor.withValues(alpha: alpha),
          accentColor.withValues(alpha: alpha * 0.35),
          staticBorderColor,
        ],
      ).createShader(rect);
    canvas.drawRRect(rrect, rimPaint);

    // Subtle top edge optical catchlight (1.5px).
    final topCatch = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.5
      ..strokeCap = StrokeCap.round
      ..shader =
          LinearGradient(
            colors: [
              accentColor.withValues(alpha: 0.0),
              accentColor.withValues(alpha: (alpha + 0.18).clamp(0.0, 0.78)),
              accentColor.withValues(alpha: 0.0),
            ],
          ).createShader(
            Rect.fromLTWH(borderRadius, 0, size.width - borderRadius * 2, 2),
          );
    canvas.drawLine(
      Offset(borderRadius + 6, 1.0),
      Offset(math.max(borderRadius + 6, size.width - borderRadius - 6), 1.0),
      topCatch,
    );
  }

  @override
  bool shouldRepaint(covariant _BreathingRimPainter oldDelegate) =>
      oldDelegate.isRunning != isRunning ||
      oldDelegate.reduceMotion != reduceMotion ||
      oldDelegate.accentColor != accentColor ||
      oldDelegate.staticBorderColor != staticBorderColor ||
      oldDelegate.borderRadius != borderRadius;
}
