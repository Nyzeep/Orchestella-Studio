import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';

/// A single moving spectral highlight for the selected starting or running instance. Lives in an isolated [RepaintBoundary] so ticking never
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
  // Advance the narrow band at 24 steps/s regardless of device refresh rate.
  // Only the border repaints. The glass content stays in its own layer.
  final ValueNotifier<double> _wave = ValueNotifier<double>(0);
  bool _appResumed = true;
  int _paintNotifications = 0;

  bool get isAnimating => _controller.isAnimating;

  @visibleForTesting
  int get debugPaintNotificationCount => _paintNotifications;

  double _quantizedWave(double progress) => (progress * 120).floor() / 120;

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
      duration: const Duration(milliseconds: 5000),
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
        TickerMode.valuesOf(context).enabled &&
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

    if (size.isEmpty) return;
    final base = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.2
      ..color = Color.lerp(staticBorderColor, accentColor, .38)!;
    canvas.drawRRect(rrect, base);
    if (reduceMotion) return;

    // A continuous sweep around the complete rounded rectangle, without
    // brightness pulses or a blurred backdrop on every animation tick.
    final glow = SweepGradient(
      transform: GradientRotation(wave.value * 2 * math.pi),
      colors: [
        accentColor.withValues(alpha: 0),
        accentColor.withValues(alpha: .7),
        const Color(0xff70e8ef),
        const Color(0xff95adff),
        const Color(0xffe0bcff),
        const Color(0xffffa5ce),
        const Color(0xffffd294),
        accentColor.withValues(alpha: 0),
      ],
      stops: const [0, .12, .21, .32, .39, .46, .54, .68],
    ).createShader(rect);
    final light = Paint()
      ..style = PaintingStyle.stroke
      ..shader = glow;
    for (final (width, alpha) in const [(8.0, .08), (4.0, .15), (1.85, .98)]) {
      light
        ..strokeWidth = width
        ..color = Color.fromRGBO(255, 255, 255, alpha);
      canvas.drawRRect(rrect.deflate(.4), light);
    }
  }

  @override
  bool shouldRepaint(covariant _BreathingRimPainter oldDelegate) =>
      oldDelegate.isRunning != isRunning ||
      oldDelegate.reduceMotion != reduceMotion ||
      oldDelegate.accentColor != accentColor ||
      oldDelegate.staticBorderColor != staticBorderColor ||
      oldDelegate.borderRadius != borderRadius;
}
