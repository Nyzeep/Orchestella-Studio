import 'dart:math' as math;

import 'package:flutter/gestures.dart' show EagerGestureRecognizer;
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../core/glass/optical_glass_host.dart';
import '../../../core/glass/prism_controls.dart';
import '../../../core/theme/optical_tokens.dart';

/// Drag previews stay within the wheel. Only a finished gesture writes
/// to Android, so an interrupted drag leaves the saved palette untouched.
class AccentWheel extends StatefulWidget {
  const AccentWheel({
    super.key,
    required this.color,
    required this.onCommit,
    this.keyPrefix = 'accent',
    this.semanticsLabel = '强调色色相',
    this.minLightness = .30,
    this.maxLightness = .78,
  });
  final Color color;
  final ValueChanged<Color> onCommit;
  final String keyPrefix;
  final String semanticsLabel;
  final double minLightness;
  final double maxLightness;

  @override
  State<AccentWheel> createState() => _AccentWheelState();
}

class _AccentWheelState extends State<AccentWheel> {
  static const _extent = 124.0;
  static const _center = Offset(_extent / 2, _extent / 2);
  static const _radius = 47.0;
  static const _turn = 2 * math.pi;
  static const _step = 5;
  double? _preview;
  int? _pointer;
  bool _focused = false;

  // Only hue and text change during a drag. Retain the spectrum display
  // list and the two Prism button subtrees until the base color changes.
  late HSLColor _base = HSLColor.fromColor(widget.color);
  late Widget _ring = _buildRing();
  late final Widget _steps = Row(
    mainAxisSize: MainAxisSize.min,
    children: [
      GlassStepButton(
        key: ValueKey('${widget.keyPrefix}_hue_down'),
        tooltip: '色相减少 5 度',
        onPressed: () => _adjust(-_step),
        icon: const Icon(Icons.remove_rounded),
      ),
      GlassStepButton(
        key: ValueKey('${widget.keyPrefix}_hue_up'),
        tooltip: '色相增加 5 度',
        onPressed: () => _adjust(_step),
        icon: const Icon(Icons.add_rounded),
      ),
    ],
  );

  Widget _buildRing() => RepaintBoundary(
    child: DecoratedBox(
      decoration: BoxDecoration(
        shape: BoxShape.circle,
        gradient: SweepGradient(
          transform: const GradientRotation(-math.pi / 2),
          colors: [for (int i = 0; i <= 12; i++) _fromHue(i * 30.0)],
        ),
      ),
      child: const SizedBox.square(dimension: 108),
    ),
  );

  @override
  void didUpdateWidget(AccentWheel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.color != oldWidget.color) {
      _base = HSLColor.fromColor(widget.color);
      _ring = _buildRing();
    }
  }

  // Converting a 5-degree step back from 8-bit RGB can lose a degree.
  // Keep the exact angle only while Android confirms that specific color.
  (int, double)? _lastChoice;
  double get _hue {
    if (_preview != null) return _preview!;
    final choice = _lastChoice;
    if (choice != null && widget.color.toARGB32() == choice.$1) {
      return choice.$2;
    }
    return _base.hue.roundToDouble() % 360;
  }

  void _saveHue(double hue) {
    final color = _fromHue(hue);
    setState(() {
      _lastChoice = (color.toARGB32(), hue % 360);
      _preview = null;
    });
    widget.onCommit(color);
  }

  Color _fromHue(double hue) {
    final hsl = _base;
    // Give greys a visible starting chroma when the user turns the dial.
    return HSLColor.fromAHSL(
      1,
      hue % 360,
      hsl.saturation < .05 ? .62 : hsl.saturation,
      hsl.lightness.clamp(widget.minLightness, widget.maxLightness),
    ).toColor();
  }

  void _move(Offset point) {
    final vector = point - _center;
    if (vector.distance < 17) return;
    final next = ((vector.direction / _turn + .25) * 360).roundToDouble() % 360;
    if (_preview != next) setState(() => _preview = next);
  }

  void _commit() {
    final hue = _preview;
    if (hue == null) return;
    _saveHue(hue);
  }

  void _adjust(int degrees) => _saveHue(_hue + degrees);

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final type = Theme.of(context).textTheme;
    final color = _preview == null ? widget.color : _fromHue(_hue);
    final angle = _hue / 360 * _turn - math.pi / 2;
    final center = _center + Offset.fromDirection(angle, _radius);
    final value = '${_hue.round() % 360}°';
    final hex =
        '#${(color.toARGB32() & 0xffffff).toRadixString(16).padLeft(6, '0').toUpperCase()}';
    final wheel = Semantics(
      key: ValueKey('${widget.keyPrefix}_wheel'),
      label: widget.semanticsLabel,
      value: '$value，$hex',
      slider: true,
      excludeSemantics: true,
      increasedValue: '${(_hue.round() + _step) % 360}°',
      decreasedValue: '${(_hue.round() - _step) % 360}°',
      onIncrease: () => _adjust(_step),
      onDecrease: () => _adjust(-_step),
      child: FocusableActionDetector(
        onShowFocusHighlight: (v) => setState(() => _focused = v),
        shortcuts: const {
          SingleActivator(LogicalKeyboardKey.arrowLeft): _HueStep(-_step),
          SingleActivator(LogicalKeyboardKey.arrowRight): _HueStep(_step),
          SingleActivator(LogicalKeyboardKey.arrowDown): _HueStep(-_step),
          SingleActivator(LogicalKeyboardKey.arrowUp): _HueStep(_step),
        },
        actions: {
          _HueStep: CallbackAction<_HueStep>(
            onInvoke: (intent) {
              _adjust(intent.degrees);
              return null;
            },
          ),
        },
        // A vertical movement on the rim belongs to the wheel. The centre
        // stays available to the studio scroll view.
        child: Listener(
          onPointerDown: (d) {
            if (_pointer != null || !_RimGesture.onRim(d.localPosition)) return;
            _pointer = d.pointer;
            _move(d.localPosition);
          },
          onPointerMove: (d) {
            if (_pointer == d.pointer) _move(d.localPosition);
          },
          onPointerUp: (d) {
            if (_pointer != d.pointer) return;
            _pointer = null;
            _commit();
          },
          onPointerCancel: (d) {
            if (_pointer != d.pointer) return;
            _pointer = null;
            setState(() => _preview = null);
          },
          child: RawGestureDetector(
            behavior: HitTestBehavior.opaque,
            gestures: {
              _RimGesture: GestureRecognizerFactoryWithHandlers<_RimGesture>(
                _RimGesture.new,
                (_) {},
              ),
            },
            child: SizedBox.square(
              dimension: _extent,
              child: Stack(
                alignment: Alignment.center,
                children: [
                  if (_focused)
                    DecoratedBox(
                      decoration: BoxDecoration(
                        border: Border.all(color: theme.focusRing, width: 2),
                        shape: BoxShape.circle,
                      ),
                      child: const SizedBox.expand(),
                    ),
                  _ring,
                  DecoratedBox(
                    decoration: BoxDecoration(
                      color: theme.surface,
                      shape: BoxShape.circle,
                    ),
                    child: SizedBox.square(
                      dimension: 80,
                      child: Center(
                        child: SizedBox(
                          width: 64,
                          child: FittedBox(
                            fit: BoxFit.scaleDown,
                            child: Text(value, style: type.titleLarge),
                          ),
                        ),
                      ),
                    ),
                  ),
                  Positioned(
                    left: center.dx - 14,
                    top: center.dy - 14,
                    child: IgnorePointer(
                      child: SizedBox.square(
                        dimension: 28,
                        child: OrchestellaGlassHost.admitsTrack(context)
                            ? prism.LiquidGlass(
                                style: prism.LiquidGlassStyle.lens(
                                  prism.Theme.of(context).colorScheme,
                                ),
                                pressed: _preview != null,
                                shadows: [
                                  BoxShadow(
                                    color: color.withValues(alpha: .54),
                                    blurRadius: 10,
                                  ),
                                ],
                                child: Center(child: _Swatch(color)),
                              )
                            : Center(child: _Swatch(color)),
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
    final controls = Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        Text('色相', style: type.labelMedium?.copyWith(color: theme.textDim)),
        const SizedBox(height: 4),
        Text(
          hex,
          key: ValueKey('${widget.keyPrefix}_wheel_hex'),
          style: type.titleMedium?.copyWith(
            color: OpticalThemeData.legibleOn(color, theme.surface),
          ),
        ),
        _steps,
      ],
    );
    return RepaintBoundary(
      child: LayoutBuilder(
        builder: (context, box) {
          if (box.maxWidth <
              _extent + 108 * MediaQuery.textScalerOf(context).scale(1)) {
            return Center(child: Column(children: [wheel, controls]));
          }
          return Row(
            children: [
              SizedBox(width: _extent, child: wheel),
              Expanded(child: controls),
            ],
          );
        },
      ),
    );
  }
}

class _RimGesture extends EagerGestureRecognizer {
  static bool onRim(Offset local) {
    final distance = (local - _AccentWheelState._center).distance;
    return distance >= 25 && distance <= _AccentWheelState._extent / 2;
  }

  @override
  bool isPointerAllowed(PointerDownEvent event) =>
      onRim(event.localPosition) && super.isPointerAllowed(event);
}

class _HueStep extends Intent {
  const _HueStep(this.degrees);
  final int degrees;
}

class _Swatch extends StatelessWidget {
  const _Swatch(this.color);
  final Color color;
  @override
  Widget build(BuildContext context) => DecoratedBox(
    decoration: BoxDecoration(
      shape: BoxShape.circle,
      color: color,
      border: Border.all(color: Colors.white, width: 2.5),
      boxShadow: const [BoxShadow(color: Color(0x77000000), blurRadius: 4)],
    ),
    child: const SizedBox.square(dimension: 16),
  );
}
