import 'dart:math' as math;

import 'package:flutter/physics.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/hct/hct.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../theme/optical_tokens.dart';
import 'optical_glass_host.dart';

/// Material contract of Prism's FloatingNavigationBar. Its private lens is
/// tied to a glyph + label destination and pointer-up navigation. Share the
/// actual Prism pill and lens shaders here without giving a settings gesture
/// navigation semantics, a fling, or a second glass host.
class DockOptics {
  DockOptics._(this.colors, this.liquid, this.plain, this.theme);

  static final Map<Record, DockOptics> _cache = <Record, DockOptics>{};

  factory DockOptics.of(BuildContext context, {required bool enabled}) {
    final theme = OpticalTheme.of(context);
    final plain = OpticalTheme.plainSurfacesOf(context);
    final liquid =
        enabled &&
        OpticalTheme.brilliantOf(context) &&
        !OpticalTheme.motionOff(context) &&
        prism.LiquidGlassScope.of(context) &&
        !OrchestellaGlassGroup.isNested(context) &&
        !OrchestellaGlassHost.usesFrost(context);
    final colors = prism.Theme.of(context).colorScheme;
    final key = (
      colors.brightness,
      colors.primary.toARGB32(),
      colors.onPrimary.toARGB32(),
      colors.secondary.toARGB32(),
      colors.surface.toARGB32(),
      colors.surfaceBright.toARGB32(),
      colors.surfaceContainerLowest.toARGB32(),
      colors.surfaceContainerLow.toARGB32(),
      colors.surfaceContainer.toARGB32(),
      colors.surfaceContainerHigh.toARGB32(),
      colors.surfaceContainerHighest.toARGB32(),
      colors.onSurfaceVariant.toARGB32(),
      colors.shadow.toARGB32(),
      theme.bubble.toARGB32(),
      theme.bubbleInk.toARGB32(),
      theme.isDark,
      liquid,
      plain,
    );
    final cached = _cache[key];
    if (cached != null) return cached;
    if (_cache.length >= 16) _cache.clear();
    return _cache[key] = DockOptics._(colors, liquid, plain, theme);
  }

  final prism.ColorScheme colors;
  final bool liquid, plain;
  final OpticalThemeData theme;

  static const padding = 4.0;
  static const growth = 8.0;
  static const liftTime = Duration(milliseconds: 250);
  static const travelTime = Duration(milliseconds: 400);
  static final travel = _DockSpring(travelTime, .15);
  static final lift = _DockSpring(liftTime, 0);

  late final _level = prism.SurfaceLevel.floatingOf(colors);
  late final _pill = prism.LiquidGlassStyle.pill(colors);
  late final _lens = prism.LiquidGlassStyle.lens(colors);
  late final Color _platter = _selectionColor();

  Color _selectionColor() {
    if (plain) return colors.primary;
    if (!liquid) return _level.next.colorOf(colors);
    final secondary = Hct.fromInt(colors.secondary.toARGB32());
    final tone = colors.brightness == Brightness.dark ? 4.0 : 90.0;
    return Color(Hct.from(secondary.hue, secondary.chroma, tone).toInt())
        .withValues(alpha: .85);
  }

  late final Color _track = _level.colorOf(colors);
  late final Color outsideInk = OpticalThemeData.legibleOn(
    plain ? theme.bubbleInk : colors.onSurfaceVariant,
    plain ? theme.bubble : _track,
    minimum: 8,
  );
  // Correct only low-contrast accents. Unlike navigation glyphs, small
  // preference labels need a full text-contrast budget on the actual platter.
  late final Color selectedInk = _selectedInk(5);
  late final Color compactSelectedInk = _selectedInk(7);

  Color _selectedInk(double minimum) => plain
      ? colors.onPrimary
      : OpticalThemeData.legibleOn(
          colors.primary,
          Color.alphaBlend(_platter, _track),
          minimum: minimum,
        );
  late final Color liftedInk = _liftedInk();

  Color _liftedInk() {
    final gain = prism.LiquidGlassStyle.lensContent(colors).brightness;
    final c = selectedInk;
    return Color.from(
      alpha: c.a,
      red: math.min(c.r * gain, 1),
      green: math.min(c.g * gain, 1),
      blue: math.min(c.b * gain, 1),
    );
  }

  Widget rail(Offset center, double lift) {
    if (!liquid) {
      return DecoratedBox(
        decoration: ShapeDecoration(
          shape: prism.AppShape.full,
          color: plain ? theme.bubble : _level.colorOf(colors),
          shadows: plain ? null : prism.dockShadows(colors),
        ),
      );
    }
    return prism.LiquidGlass(
      key: const ValueKey('dock_control_pill'),
      style: _pill,
      glow: lift <= 0
          ? prism.LiquidGlassGlow.none
          : prism.LiquidGlassGlow(
              center: center,
              reach: 28 * (1 + 3 * (1 - lift)),
              strength: .06 * lift * lift,
              wash: .7,
            ),
    );
  }

  /// The shader must see the actual rail, not an opaque primary-color
  /// rectangle. Shadows sit outside the ink mask, never inside its clip.
  Widget marker(double lift, {Key? key, required Widget child}) {
    final raised = liquid && lift > 0;
    return DecoratedBox(
      key: key,
      decoration: ShapeDecoration(
        shape: prism.AppShape.full,
        color: raised
            ? _platter.withValues(alpha: _platter.a * (1 - lift))
            : _platter,
      ),
      child: Stack(
        fit: StackFit.expand,
        clipBehavior: Clip.none,
        children: [
          if (raised)
            prism.LiquidGlassGroup(
              child: prism.LiquidGlass(
                key: const ValueKey('dock_control_lens'),
                style: _lens.scale(lift),
                shadows: [
                  BoxShadow(
                    color: colors.shadow.withValues(
                      alpha: .055 * (theme.isDark ? 3 : 1) * lift,
                    ),
                    blurRadius: 5,
                    offset: const Offset(0, 8),
                  ),
                ],
              ),
            ),
          child,
        ],
      ),
    );
  }
}

/// Evaluate the same physical curve as the dock on a bounded implicit clock.
/// Pointer drags bypass the clock so ink and slot never lag behind a finger.
class _DockSpring extends Curve {
  _DockSpring(Duration duration, double bounce)
    : seconds = duration.inMicroseconds / Duration.microsecondsPerSecond,
      simulation = SpringSimulation(
        SpringDescription.withDurationAndBounce(
          duration: duration,
          bounce: bounce,
        ),
        0,
        1,
        0,
      );

  final double seconds;
  final SpringSimulation simulation;

  @override
  double transformInternal(double t) => simulation.x(t * seconds);
}
