import 'package:flutter/widgets.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../theme/optical_tokens.dart';
import 'dock_optics.dart';
import 'optical_glass_host.dart';

/// Prism samples only the bounds of an individual control. Gradients
/// supplying the data stay behind the pane, text and icons stay above it.
class ControlGlass extends StatelessWidget {
  const ControlGlass({
    super.key,
    required this.child,
    this.color,
    this.radius = 99,
    this.pressed = false,
    this.clear = false,
  });

  final Widget child;
  final Color? color;
  final double radius;
  final bool pressed, clear;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final corner = BorderRadius.circular(radius);
    if (clear && !OrchestellaGlassHost.admitsTrack(context)) return child;
    if (!OrchestellaGlassHost.admitsFrost(context)) {
      return DecoratedBox(
        decoration: BoxDecoration(
          color: color ?? theme.bubble,
          borderRadius: corner,
        ),
        child: child,
      );
    }
    final frost = OrchestellaGlassHost.usesFrost(context);
    final tint = color ?? theme.bubble;
    return prism.LiquidGlass(
      borderRadius: radius == 99 ? null : corner,
      style: clear
          ? prism.LiquidGlassStyle(
              tint: theme.text.withValues(alpha: .035),
              blur: 0,
              bevel: 3,
              refraction: frost ? 0 : 3,
              saturation: 1.08,
              rim: .31,
              rimWidth: .75,
              rimTail: .14,
              rimAdded: .15,
              endShade: .08,
            )
          : frost
          ? frostedStyle(theme, tint: tint.withValues(alpha: .9))
          : prism.LiquidGlassStyle(
              tint: tint.withValues(alpha: color == null ? .66 : .93),
              refraction: 12,
              bevel: 8,
              saturation: 1.3,
              blur: 2.5,
              rim: .42,
              rimWidth: 1,
              rimAdded: .22,
              rimTail: .22,
              rimFocus: .8,
              endShade: .08,
            ),
      pressed: pressed,
      child: child,
    );
  }
}

/// The visible glass stays compact while the actual target remains 48 dp.
class GlassStepButton extends StatelessWidget {
  const GlassStepButton({
    super.key,
    required this.tooltip,
    required this.onPressed,
    required this.icon,
  });
  final String tooltip;
  final VoidCallback? onPressed;
  final Widget icon;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      button: true,
      label: tooltip,
      enabled: onPressed != null,
      excludeSemantics: true,
      onTap: onPressed,
      child: prism.ElasticPress(
        enabled: onPressed != null && !OpticalTheme.motionOff(context),
        maxGrowth: 2,
        maxPull: 1,
        child: prism.PressSurface(
          shape: prism.AppShape.full,
          tapTarget: const Size.square(48),
          fill: const Color(0x00000000),
          onPressed: onPressed,
          child: ControlGlass(
            child: SizedBox.square(
              dimension: 34,
              child: Center(
                child: IconTheme.merge(
                  data: IconThemeData(
                    size: 19,
                    color: onPressed == null ? theme.textDim : theme.text,
                  ),
                  child: icon,
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// Prism owns hit testing, divisions, labels, semantics and keyboard changes.
/// Both the rail and the glass use the same inset and reading direction.
class IntensitySlider extends StatefulWidget {
  const IntensitySlider({
    super.key,
    this.sliderKey,
    required this.value,
    this.min = 0,
    this.max = 1,
    required this.divisions,
    required this.onChanged,
    this.onChangeEnd,
    required this.label,
  });

  final Key? sliderKey;
  final double value, min, max;
  final int divisions;
  final String label;
  final ValueChanged<double>? onChanged;
  final ValueChanged<double>? onChangeEnd;

  @override
  State<IntensitySlider> createState() => _IntensitySliderState();
}

class _IntensitySliderState extends State<IntensitySlider> {
  int? _pointer;

  void _end(PointerEvent event) {
    if (event.pointer == _pointer) setState(() => _pointer = null);
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final plain = OpticalTheme.plainSurfacesOf(context);
    final amount = widget.max > widget.min
        ? ((widget.value - widget.min) / (widget.max - widget.min)).clamp(
            0.0,
            1.0,
          )
        : 0.0;
    final rail = _SpectrumTrack(theme, plain);
    final optics = DockOptics.of(context, enabled: widget.onChanged != null);
    final tint = rail.colorAt(amount);
    final rtl = Directionality.of(context) == TextDirection.rtl;
    // The listener observes lift only. The existing slider still owns
    // the gesture arena, keyboard, semantic range, preview and commit.
    return Listener(
      onPointerDown: (event) {
        if (optics.liquid && _pointer == null) {
          setState(() => _pointer = event.pointer);
        }
      },
      onPointerUp: _end,
      onPointerCancel: _end,
      child: TweenAnimationBuilder<double>(
        tween: Tween(end: optics.liquid && _pointer != null ? 1.0 : 0.0),
        curve: DockOptics.lift,
        duration: optics.liquid ? DockOptics.liftTime : Duration.zero,
        child: prism.Slider(
          key: widget.sliderKey,
          value: widget.value,
          min: widget.min,
          max: widget.max,
          divisions: widget.divisions,
          onChanged: widget.onChanged,
          onChangeEnd: widget.onChangeEnd,
          label: widget.label,
          shape: rail,
        ),
        builder: (context, t, slider) {
          final lift = optics.liquid ? t.clamp(0.0, 1.0) : 0.0;
          final inset = rail.thumbInset;
          final rise = DockOptics.growth * lift;
          return Stack(
            clipBehavior: Clip.none,
            children: [
              if (optics.liquid)
                Positioned.fill(
                  top: 7,
                  bottom: 7,
                  child: IgnorePointer(
                    child: LayoutBuilder(
                      builder: (_, box) => optics.rail(
                        Offset(
                          inset +
                              (box.maxWidth - 2 * inset) *
                                  (rtl ? 1 - amount : amount),
                          box.maxHeight / 2,
                        ),
                        lift,
                      ),
                    ),
                  ),
                ),
              slider!,
              Positioned.fill(
                child: IgnorePointer(
                  child: Align(
                    alignment: AlignmentDirectional(2 * amount - 1, 0),
                    child: SizedBox(
                      width: inset * 2,
                      height: 26,
                      child: optics.liquid
                          ? OverflowBox(
                              minWidth: 2 * (inset + rise),
                              maxWidth: 2 * (inset + rise),
                              minHeight: 26 + 2 * rise,
                              maxHeight: 26 + 2 * rise,
                              child: optics.marker(
                                lift,
                                key: const ValueKey('slider_thumb'),
                                child: Center(
                                  child: DecoratedBox(
                                    decoration: BoxDecoration(
                                      color: lift > 0
                                          ? optics.liftedInk
                                          : optics.selectedInk,
                                      borderRadius: BorderRadius.circular(2),
                                      boxShadow: [
                                        BoxShadow(
                                          color: tint.withValues(alpha: .55),
                                          blurRadius: 6,
                                        ),
                                      ],
                                    ),
                                    child: const SizedBox(width: 3, height: 12),
                                  ),
                                ),
                              ),
                            )
                          : DecoratedBox(
                              key: const ValueKey('slider_thumb'),
                              decoration: ShapeDecoration(
                                color: widget.onChanged == null
                                    ? theme.textDim
                                    : theme.text,
                                shape: prism.AppShape.full,
                              ),
                            ),
                    ),
                  ),
                ),
              ),
            ],
          );
        },
      ),
    );
  }
}

class _SpectrumTrack extends prism.SliderShape {
  _SpectrumTrack(this.theme, this.plain);
  final OpticalThemeData theme;
  final bool plain;

  @override
  double get height => 48;
  @override
  double get thumbInset => 17;

  late final List<Color> _colors = plain
      ? [theme.primaryOnSurface, theme.primaryOnSurface]
      : [
          theme.signal,
          const Color(0xff39c2ff),
          theme.positive,
          theme.caution,
          theme.critical,
        ];

  Color colorAt(double fraction) {
    final t = fraction * (_colors.length - 1);
    final i = t.floor();
    return Color.lerp(_colors[i], _colors[t.ceil()], t - i)!;
  }

  @override
  void paint(
    Canvas canvas,
    Size size, {
    required double value,
    required double activation,
    required bool enabled,
    required int? divisions,
    required TextDirection textDirection,
  }) {
    if (size.width <= thumbInset * 2) return;
    final top = size.height / 2;
    final w = size.width - thumbInset * 2;
    final rect = Rect.fromLTWH(thumbInset, top - 3, w, 6);
    const r = Radius.circular(4);
    canvas.save();
    if (textDirection == TextDirection.rtl) {
      canvas.translate(size.width, 0);
      canvas.scale(-1, 1);
    }
    canvas.drawRRect(
      RRect.fromRectAndRadius(rect, r),
      Paint()..color = theme.text.withValues(alpha: .17),
    );
    if (value > 0) {
      final live = RRect.fromRectAndRadius(
        Rect.fromLTWH(thumbInset, top - 3, w * value, 6),
        r,
      );
      final paint = Paint()..color = theme.textDim;
      if (enabled) {
        paint.shader = LinearGradient(colors: _colors).createShader(rect);
        if (!plain) {
          canvas.drawRRect(
            live,
            paint
              ..color = Color.fromRGBO(255, 255, 255, .52 + activation * .26)
              ..maskFilter = const MaskFilter.blur(BlurStyle.normal, 5),
          );
          paint
            ..maskFilter = null
            ..color = const Color(0xffffffff);
        }
      }
      canvas.drawRRect(live, paint);
    }
    canvas.restore();
  }
}

/// The row toggles on tap while the switch itself remains draggable.
class PreferenceSwitch extends StatelessWidget {
  const PreferenceSwitch({
    super.key,
    required this.title,
    this.subtitle,
    required this.value,
    required this.onChanged,
  });
  final Widget title;
  final Widget? subtitle;
  final bool value;
  final ValueChanged<bool>? onChanged;

  @override
  Widget build(BuildContext context) => MergeSemantics(
    child: prism.ListRow(
      padding: EdgeInsets.zero,
      minHeight: 52,
      title: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: onChanged == null ? null : () => onChanged!(!value),
        child: ConstrainedBox(
          constraints: const BoxConstraints(minHeight: 48),
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              DefaultTextStyle.merge(
                style: TextStyle(
                  fontWeight: FontWeight.w600,
                  color: OpticalTheme.of(context).text,
                ),
                child: title,
              ),
              if (subtitle != null)
                DefaultTextStyle.merge(
                  style: TextStyle(
                    fontSize: 12,
                    color: OpticalTheme.of(context).textDim,
                  ),
                  child: subtitle!,
                ),
            ],
          ),
        ),
      ),
      trailing: prism.Switch(value: value, onChanged: onChanged),
    ),
  );
}

/// The label may wrap independently of the 48dp touch target.
class PreferenceChoice extends StatelessWidget {
  const PreferenceChoice({
    super.key,
    required this.label,
    this.avatar,
    required this.selected,
    required this.onSelected,
  });
  final Widget label;
  final Widget? avatar;
  final bool selected;
  final ValueChanged<bool>? onSelected;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return prism.PressSurface(
      fill: selected ? theme.activeFill : theme.bubble,
      shape: prism.AppShape.full,
      tapTarget: const Size.square(48),
      minimum: const BoxConstraints(minWidth: 48, minHeight: 40),
      selected: selected,
      onPressed: onSelected == null ? null : () => onSelected!(!selected),
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
      child: DefaultTextStyle.merge(
        textAlign: TextAlign.center,
        style: TextStyle(
          fontSize: 13,
          height: 18 / 13,
          leadingDistribution: TextLeadingDistribution.even,
          fontWeight: FontWeight.w600,
          color: selected ? theme.activeInk : theme.bubbleInk,
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          mainAxisAlignment: MainAxisAlignment.center,
          spacing: 6,
          children: [
            ?avatar,
            Flexible(child: label),
          ],
        ),
      ),
    );
  }
}
