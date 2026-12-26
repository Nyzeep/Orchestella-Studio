import 'dart:math' as math;

import 'package:flutter/foundation.dart' show listEquals;
import 'package:flutter/gestures.dart' show HorizontalDragGestureRecognizer;
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../theme/optical_tokens.dart';
import 'dock_optics.dart';

/// Keep preference values typed. Neither reordering options nor localizing
/// their labels should change the value written on release.
class GlassChoices<T> extends StatelessWidget {
  const GlassChoices({
    super.key,
    required this.items,
    required this.keyPrefix,
    required this.value,
    required this.onChanged,
    this.leading,
    this.refractionEnabled = true,
  });
  final List<(T, String)> items;
  final String keyPrefix;
  final T? value;
  final ValueChanged<T>? onChanged;
  final Widget Function(T, Color)? leading;
  final bool refractionEnabled;

  String _id(T id) => id is Enum ? id.name : id.toString();

  @override
  Widget build(BuildContext context) => TravelingGlassTabs(
    labels: [for (final item in items) item.$2],
    itemKeys: [for (final item in items) ValueKey('$keyPrefix${_id(item.$1)}')],
    selectedIndex: items.indexWhere((item) => item.$1 == value),
    enabled: onChanged != null,
    compact: true,
    refractionEnabled: refractionEnabled,
    leading: leading == null
        ? null
        : (index, color) => leading!(items[index].$1, color),
    onSelected: (index) => onChanged?.call(items[index].$1),
  );
}

/// The dock's press, lens and clipped-ink arrangement, with text or icons.
/// Only the lens moves. The labels and their semantic hit slots never travel.
class TravelingGlassTabs extends StatefulWidget {
  const TravelingGlassTabs({
    super.key,
    required this.labels,
    required this.selectedIndex,
    required this.onSelected,
    this.itemKeys,
    this.leading,
    this.enabled = true,
    this.compact = false,
    this.reduceMotion = false,
    this.refractionEnabled = true,
  }) : assert(itemKeys == null || itemKeys.length == labels.length);

  final List<String> labels;
  final List<Key?>? itemKeys;
  final int selectedIndex;
  final ValueChanged<int> onSelected;
  final Widget Function(int, Color)? leading;
  final bool enabled, compact, reduceMotion, refractionEnabled;

  @override
  State<TravelingGlassTabs> createState() => _TravelingGlassTabsState();
}

class _TravelingGlassTabsState extends State<TravelingGlassTabs> {
  // 4dp outer padding plus the dock's 4dp shoulder over each slot.
  static const _inset = 2 * DockOptics.padding;
  final _drag = ValueNotifier<double?>(null);
  final _scroll = ScrollController(keepScrollOffset: false);
  (int, double, double)? _revealed;
  (double, double)? _metrics;
  int? _pointer;
  bool _dragging = false;

  void _cancel() {
    if (!mounted) return;
    _pointer = null;
    _dragging = false;
    _drag.value = null;
  }

  @override
  void dispose() {
    _scroll.dispose();
    _drag.dispose();
    super.dispose();
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _metrics = null;
  }

  @override
  void didUpdateWidget(TravelingGlassTabs oldWidget) {
    super.didUpdateWidget(oldWidget);
    final relabeled = !listEquals(oldWidget.labels, widget.labels);
    if (relabeled ||
        oldWidget.compact != widget.compact ||
        (oldWidget.leading == null) != (widget.leading == null)) {
      _metrics = null;
    }
    if (relabeled ||
        oldWidget.selectedIndex != widget.selectedIndex ||
        !widget.enabled) {
      _cancel();
    }
  }

  // A long localized row may open on its last option (e.g. a distro deep
  // link). Reveal it in this axis only, never scroll the whole form to it.
  void _reveal(int index, double pitch, double viewport) {
    final spec = (index, pitch, viewport);
    if (_revealed == spec || index < 0) return;
    _revealed = spec;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || _revealed != spec || !_scroll.hasClients) return;
      final first = pitch * index;
      final last = first + pitch + 2 * _inset;
      final offset = _scroll.offset;
      if (first >= offset && last <= offset + viewport) return;
      _scroll.jumpTo(
        (first + (pitch - viewport) / 2 + _inset).clamp(
          0.0,
          _scroll.position.maxScrollExtent,
        ),
      );
    });
  }

  @override
  Widget build(BuildContext context) {
    final labels = widget.labels;
    if (labels.isEmpty) return const SizedBox.shrink();
    final still = widget.reduceMotion || OpticalTheme.motionOff(context);
    final optics = DockOptics.of(
      context,
      enabled: widget.enabled && !still && widget.refractionEnabled,
    );
    final liquid = optics.liquid;
    final direction = Directionality.of(context);
    final scaler = MediaQuery.textScalerOf(context);
    final style =
        (widget.compact
                ? prism.AppTextStyle.footnote
                : prism.AppTextStyle.subheadline)
            .of(context, emphasized: true)
            .copyWith(
              inherit: false,
              fontSize: widget.compact ? 14 : null,
              fontWeight: FontWeight.w700,
              locale: OpticalThemeData.uiLocale,
              leadingDistribution: TextLeadingDistribution.even,
            );
    final activeInk =
        widget.compact ? optics.compactSelectedInk : optics.selectedInk;
    final count = labels.length;
    final index = widget.selectedIndex;
    // A new telemetry sample or filter result doesn't change label geometry.
    (double, double) measureTrack() {
      final iconSpace = widget.leading == null ? 0.0 : 24.0;
      var minimumWidth = 48.0;
      var height = widget.compact ? 48.0 : 56.0;
      for (final label in labels.toSet()) {
        final measure = TextPainter(
          text: TextSpan(text: label, style: style),
          textDirection: direction,
          textScaler: scaler,
        )..layout();
        minimumWidth = math.max(
          minimumWidth,
          measure.width.ceilToDouble() + iconSpace + 12,
        );
        height = math.max(height, measure.height + 18);
        measure.dispose();
      }
      return (minimumWidth, height);
    }

    final (minimumWidth, height) = _metrics ??= measureTrack();
    final minTrack = minimumWidth * count + 2 * _inset;
    return LayoutBuilder(
      builder: (context, constraints) {
        final viewport = constraints.hasBoundedWidth
            ? constraints.maxWidth
            : minTrack;
        final narrow = viewport < minTrack;
        final width = math.max(viewport, minTrack);
        final pitch = (width - 2 * _inset) / count;
        if (narrow) {
          _reveal(index, pitch, viewport);
        } else {
          _revealed = null;
        }
        final rtl = direction == TextDirection.rtl;
        double slot(Offset local) {
          final x = rtl ? width - local.dx : local.dx;
          return ((x - _inset) / pitch - .5).clamp(0.0, count - 1.0);
        }

        void move(Offset local) {
          if (_pointer == null || !mounted) return;
          _dragging = true;
          _drag.value = slot(local);
        }

        void activate(int next) {
          if (widget.enabled && next != widget.selectedIndex) {
            widget.onSelected(next);
          }
        }

        void commit(DragEndDetails _) {
          if (!_dragging || !mounted) return;
          final target = _drag.value?.round();
          _cancel();
          if (target != null) activate(target);
        }

        Widget label(int i, Color color, {bool inside = false}) {
          final textStyle = style.copyWith(color: color);
          final title = inside
              ? RichText(
                  textAlign: TextAlign.center,
                  locale: OpticalThemeData.uiLocale,
                  textScaler: scaler,
                  softWrap: false,
                  maxLines: 1,
                  text: TextSpan(text: labels[i], style: textStyle),
                )
              : Text(
                  labels[i],
                  textAlign: TextAlign.center,
                  locale: OpticalThemeData.uiLocale,
                  textScaler: scaler,
                  softWrap: false,
                  maxLines: 1,
                  style: textStyle,
                );
          return Center(
            child: widget.leading == null
                ? title
                : Row(
                    mainAxisSize: MainAxisSize.min,
                    spacing: 6,
                    children: [
                      SizedBox.square(
                        dimension: 18,
                        child: Center(child: widget.leading!(i, color)),
                      ),
                      Flexible(child: title),
                    ],
                  ),
          );
        }

        Widget row(Widget Function(int) item) => Row(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [for (var i = 0; i < count; i++) Expanded(child: item(i))],
        );

        Widget slots(Widget Function(int) item) => Padding(
          padding: const EdgeInsets.symmetric(horizontal: _inset),
          child: row(item),
        );

        final outside = slots(
          (i) => prism.PressSurface(
            fill: const Color(0x00000000),
            shape: prism.AppShape.full,
            look: prism.PressLook.none,
            childFills: true,
            onPressed: widget.enabled ? () => activate(i) : null,
            child: label(i, optics.outsideInk),
          ),
        );
        final inside = List.generate(
          count,
          (i) => label(i, activeInk, inside: true),
        );
        final raisedInk = liquid
            ? List.generate(
                count,
                (i) => label(i, optics.liftedInk, inside: true),
              )
            : inside;

        Widget paint(double position, double lift) {
          final rise = DockOptics.growth * lift;
          final start = DockOptics.padding + pitch * position - rise;
          final top = DockOptics.padding - rise;
          final span = pitch + 2 * (DockOptics.padding + rise);
          final box = Rect.fromLTWH(
            rtl ? width - start - span : start,
            top,
            span,
            height - 2 * top,
          );
          final selected = position >= 0;
          final foreground = lift > 0 ? raisedInk : inside;
          return Stack(
            fit: StackFit.expand,
            clipBehavior: Clip.none,
            children: [
              optics.rail(box.center, lift),
              // The outside copy must not show through a clear raised lens.
              _TrackInk(
                clipper: selected ? _OutsideLens(box) : null,
                child: outside,
              ),
              if (selected)
                PositionedDirectional(
                  start: start,
                  top: top,
                  bottom: top,
                  width: span,
                  child: IgnorePointer(
                    child: optics.marker(
                      lift,
                      key: const ValueKey('glass_tabs_marker'),
                      child: ClipPath(
                        key: const ValueKey('glass_tabs_ink_clip'),
                        clipper: const ShapeBorderClipper(
                          shape: prism.AppShape.full,
                        ),
                        child: Stack(
                          clipBehavior: Clip.none,
                          children: [
                            // Undo translation before magnifying each label in
                            // place. Its center always coincides with its hit slot.
                            PositionedDirectional(
                              start: _inset - start,
                              top: -top,
                              width: pitch * count,
                              height: height,
                              child: row(
                                (i) => Transform.scale(
                                  scale: 1 + .16 * lift,
                                  child: foreground[i],
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
            ],
          );
        }

        final track = SizedBox(
          width: width,
          height: height,
          child: Stack(
            clipBehavior: Clip.none,
            fit: StackFit.expand,
            children: [
              ExcludeFocus(
                child: ExcludeSemantics(
                  child: ValueListenableBuilder<double?>(
                    valueListenable: _drag,
                    builder: (context, preview, _) {
                      final target = preview ?? index.toDouble();
                      return TweenAnimationBuilder<double>(
                        tween: Tween(end: target),
                        duration: still || _dragging || target < 0 || index < 0
                            ? Duration.zero
                            : DockOptics.travelTime,
                        curve: DockOptics.travel,
                        builder: (context, position, _) {
                          final lifted =
                              liquid &&
                              target >= 0 &&
                              (preview != null ||
                                  (position - target).abs() > .04);
                          return TweenAnimationBuilder<double>(
                            tween: Tween(end: lifted ? 1.0 : 0.0),
                            duration: liquid
                                ? DockOptics.liftTime
                                : Duration.zero,
                            curve: DockOptics.lift,
                            builder: (context, lift, _) => paint(
                              target < 0
                                  ? -1
                                  : position.clamp(0.0, count - 1.0),
                              liquid && target >= 0 ? lift.clamp(0.0, 1.0) : 0,
                            ),
                          );
                        },
                      );
                    },
                  ),
                ),
              ),
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: _inset),
                child: row(
                  (i) => _SegmentSlot(
                    key: widget.itemKeys?[i],
                    label: labels[i],
                    enabled: widget.enabled,
                    selected: i == index,
                    onActivate: () => activate(i),
                  ),
                ),
              ),
            ],
          ),
        );
        // Always leave enough rail to initiate scrolling at high text scales.
        bool slides(Offset point) =>
            !narrow || (pitch <= viewport - 48 && slot(point).round() == index);
        final interactive = prism.ElasticPress(
          enabled: liquid && !narrow,
          pullPastEdges: true,
          child: Listener(
            onPointerDown: (event) {
              if (!widget.enabled ||
                  _pointer != null ||
                  !slides(event.localPosition)) {
                return;
              }
              _pointer = event.pointer;
              if (liquid) {
                _drag.value = slot(event.localPosition).roundToDouble();
              }
            },
            onPointerCancel: (event) {
              if (event.pointer == _pointer) _cancel();
            },
            onPointerUp: (event) {
              if (event.pointer == _pointer && !_dragging) _cancel();
            },
            child: RawGestureDetector(
              behavior: HitTestBehavior.opaque,
              excludeFromSemantics: true,
              gestures: {
                _SlideGesture:
                    GestureRecognizerFactoryWithHandlers<_SlideGesture>(
                      _SlideGesture.new,
                      (gesture) {
                        gesture.accepts = (point) =>
                            widget.enabled && slides(point);
                        gesture.onStart = (details) =>
                            move(details.localPosition);
                        gesture.onUpdate = (details) =>
                            move(details.localPosition);
                        gesture.onCancel = _cancel;
                        gesture.onEnd = commit;
                      },
                    ),
              },
              child: track,
            ),
          ),
        );
        return narrow
            ? SingleChildScrollView(
                controller: _scroll,
                scrollDirection: Axis.horizontal,
                child: interactive,
              )
            : interactive;
      },
    );
  }
}

// Only clip paint. A moving lens must never cut holes in the press targets.
class _TrackInk extends ClipPath {
  const _TrackInk({required super.clipper, required super.child});

  @override
  RenderClipPath createRenderObject(BuildContext context) =>
      _InkClip(clipper: clipper);
}

class _InkClip extends RenderClipPath {
  _InkClip({super.clipper});

  @override
  bool hitTest(BoxHitTestResult result, {required Offset position}) =>
      size.contains(position) && hitTestChildren(result, position: position);
}

class _OutsideLens extends CustomClipper<Path> {
  const _OutsideLens(this.box);
  final Rect box;

  @override
  Path getClip(Size size) => Path.combine(
    PathOperation.difference,
    Path()..addRect(Offset.zero & size),
    prism.AppShape.full.getOuterPath(box),
  );

  @override
  bool shouldReclip(_OutsideLens oldClipper) => oldClipper.box != box;
}

/// On an overflowing strip, slide the selected lens or scroll from the
/// unselected rail. Let the surrounding vertical scroll win vertical drags.
class _SlideGesture extends HorizontalDragGestureRecognizer {
  late bool Function(Offset) accepts;
  @override
  bool isPointerAllowed(PointerEvent event) =>
      accepts(event.localPosition) && super.isPointerAllowed(event);
}

/// A translucent hit-test anchor. Pointer input continues to Prism underneath;
/// keyboard and assistive activation dispatch the same value, exactly once.
class _SegmentSlot extends StatefulWidget {
  const _SegmentSlot({
    super.key,
    required this.label,
    required this.selected,
    required this.onActivate,
    required this.enabled,
  });

  final String label;
  final bool selected, enabled;
  final VoidCallback onActivate;

  @override
  State<_SegmentSlot> createState() => _SegmentSlotState();
}

class _SegmentSlotState extends State<_SegmentSlot> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) => Listener(
    behavior: HitTestBehavior.translucent,
    child: Semantics(
      container: true,
      label: widget.label,
      button: true,
      enabled: widget.enabled,
      focusable: widget.enabled,
      focused: _focused,
      selected: widget.selected,
      inMutuallyExclusiveGroup: true,
      onTap: widget.enabled ? widget.onActivate : null,
      child: Focus(
        includeSemantics: false,
        canRequestFocus: widget.enabled,
        onFocusChange: (focused) {
          setState(() => _focused = focused);
          if (focused) Scrollable.ensureVisible(context);
        },
        onKeyEvent: (node, event) {
          if (event is! KeyDownEvent) return KeyEventResult.ignored;
          if (event.logicalKey == LogicalKeyboardKey.enter ||
              event.logicalKey == LogicalKeyboardKey.space) {
            widget.onActivate();
            return KeyEventResult.handled;
          }
          if (event.logicalKey == LogicalKeyboardKey.arrowLeft ||
              event.logicalKey == LogicalKeyboardKey.arrowRight) {
            node.focusInDirection(
              event.logicalKey == LogicalKeyboardKey.arrowLeft
                  ? TraversalDirection.left
                  : TraversalDirection.right,
            );
            return KeyEventResult.handled;
          }
          return KeyEventResult.ignored;
        },
        child: IgnorePointer(
          child: _focused
              ? DecoratedBox(
                  decoration: ShapeDecoration(
                    shape: prism.AppShape.full.copyWith(
                      side: prism.focusRingSide(
                        prism.Theme.of(context).colorScheme,
                      ),
                    ),
                  ),
                )
              : const SizedBox.expand(),
        ),
      ),
    ),
  );
}
