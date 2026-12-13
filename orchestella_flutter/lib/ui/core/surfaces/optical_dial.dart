import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';

import '../glass/optical_glass_host.dart';
import '../glass/prism_controls.dart';
import '../theme/optical_tokens.dart';

/// A bounded reading. Only the painter interpolates, while numbers and
/// accessibility labels always reflect the latest sample.
class OpticalDial extends StatelessWidget {
  const OpticalDial({
    super.key,
    required this.fraction,
    required this.child,
    this.color,
    this.track,
  });

  final double? fraction;
  final Widget child;
  final Color? color;
  final Color? track;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final ink = color ?? theme.primaryOnSurface;
    final rest =
        track ??
        ink.withValues(
          alpha: OpticalTheme.plainSurfacesOf(context) ? .38 : .22,
        );
    final sample = fraction;
    final glass =
        sample != null &&
        sample.isFinite &&
        OrchestellaGlassHost.admitsTrack(context);
    return RepaintBoundary(
      child: TweenAnimationBuilder<double>(
        tween: Tween(
          end: sample == null || !sample.isFinite
              ? 0.0
              : sample.clamp(0.0, 1.0),
        ),
        duration: OpticalTheme.motionOff(context)
            ? Duration.zero
            : const Duration(milliseconds: 260),
        curve: Curves.easeOutCubic,
        child: Center(
          child: !glass
              ? child
              : FractionallySizedBox(
                  widthFactor: .69,
                  heightFactor: .69,
                  child: ControlGlass(
                    color: Color.alphaBlend(
                      ink.withValues(alpha: .055),
                      theme.surfaceLow,
                    ),
                    child: Center(child: child),
                  ),
                ),
        ),
        builder: (context, value, content) => CustomPaint(
          painter: _DialPainter(
            sample == null || !sample.isFinite ? null : value,
            ink,
            rest,
          ),
          child: content,
        ),
      ),
    );
  }
}

/// Clockwise from twelve o'clock. A missing reading has no track.
class _DialPainter extends CustomPainter {
  const _DialPainter(this.fraction, this.ink, this.track);

  final double? fraction;
  final Color ink;
  final Color track;

  @override
  void paint(Canvas canvas, Size size) {
    final active = fraction;
    if (active == null || size.shortestSide < 8) return;
    final side = size.shortestSide;
    final width = (side * .084).clamp(2.0, 8.0);
    final circle = Rect.fromCircle(
      center: size.center(Offset.zero),
      radius: side * .43,
    );
    final paint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = width
      ..strokeCap = StrokeCap.round
      ..color = track;
    canvas.drawOval(circle, paint);
    if (active <= 0) return;
    const start = -math.pi / 2;
    final sweep = active * 2 * math.pi;
    canvas.drawArc(
      circle,
      start,
      sweep,
      false,
      paint
        ..color = ink.withValues(alpha: .18)
        ..strokeWidth = width + 3,
    );
    canvas.drawArc(
      circle,
      start,
      sweep,
      false,
      paint
        ..color = ink
        ..strokeWidth = width,
    );
  }

  @override
  bool shouldRepaint(_DialPainter old) =>
      old.fraction != fraction || old.ink != ink || old.track != track;
}

/// A softly lit meter for live values. Glow and gradient share the progress
/// clip, so the unallocated part of a resource never appears filled.
class OpticalMeter extends StatelessWidget {
  const OpticalMeter({
    super.key,
    required this.fraction,
    required this.label,
    this.color,
  });
  final double fraction;
  final String label;
  final Color? color;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final active = fraction.clamp(0.0, 1.0);
    final plain = OpticalTheme.plainSurfacesOf(context);
    final start = color ?? theme.primary;
    final end = plain ? start : Color.lerp(start, Colors.white, .22)!;
    final origin = plain
        ? start
        : Color.lerp(
            start,
            active >= .90
                ? theme.caution
                : active >= .75
                ? theme.positive
                : const Color(0xff00ddbb),
            .52,
          )!;
    final glass = OrchestellaGlassHost.admitsTrack(context);
    final light = theme.isDark && !theme.pureBlack && !plain;
    return Semantics(
      label: label,
      value: '${(active * 100).round()}%',
      child: RepaintBoundary(
        child: Container(
          height: 8,
          alignment: AlignmentDirectional.centerStart,
          decoration: ShapeDecoration(
            shape: const StadiumBorder(),
            color: theme.text.withValues(alpha: .10),
          ),
          child: TweenAnimationBuilder<double>(
            tween: Tween(end: active),
            duration: OpticalTheme.motionOff(context)
                ? Duration.zero
                : const Duration(milliseconds: 260),
            curve: Curves.easeOutCubic,
            builder: (context, value, child) => FractionallySizedBox(
              widthFactor: value,
              heightFactor: 1,
              child: value == 0
                  ? null
                  : Stack(
                      fit: StackFit.expand,
                      children: [
                        child!,
                        if (glass && value > .04)
                          const IgnorePointer(
                            child: ControlGlass(
                              key: ValueKey('prism_progress'),
                              clear: true,
                              child: SizedBox.expand(),
                            ),
                          ),
                      ],
                    ),
            ),
            child: DecoratedBox(
              decoration: ShapeDecoration(
                shape: const StadiumBorder(),
                gradient: LinearGradient(
                  begin: AlignmentDirectional.centerStart,
                  end: AlignmentDirectional.centerEnd,
                  colors: [
                    origin,
                    start,
                    end,
                    light ? Color.lerp(end, Colors.white, .54)! : end,
                  ],
                  stops: const [0, .58, .95, 1],
                ),
                shadows: light
                    ? [
                        BoxShadow(
                          color: start.withValues(alpha: .46),
                          blurRadius: 9,
                        ),
                        BoxShadow(
                          color: end.withValues(alpha: .18),
                          spreadRadius: .75,
                        ),
                      ]
                    : null,
              ),
            ),
          ),
        ),
      ),
    );
  }
}
