import 'package:prism_ui/icons/icons.dart';
import 'package:flutter/gestures.dart' show kPrimaryButton, kTouchSlop;
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../core/glass/optical_glass_host.dart';
import '../../../core/glass/optical_glass_tier.dart';
import '../../../core/icons/orchestella_icon_assets.g.dart';
import '../../../core/icons/orchestella_icons.dart';
import '../../../core/theme/optical_tokens.dart';

class WorkstationDockItem {
  const WorkstationDockItem({
    required this.keyId,
    required this.label,
    required this.iconAsset,
    required this.glyph,
  });

  final String keyId;
  final String label;
  final String iconAsset;
  final Glyph glyph;
}

const List<WorkstationDockItem> kWorkstationDockItems = [
  WorkstationDockItem(
    keyId: 'workstation',
    label: '工作站',
    glyph: Glyph([
      GlyphBox(2.8, 3.8, 21.2, 17, 3),
      GlyphPath('M8 20.4H16M12 17V20', role: GlyphRole.line),
      GlyphPath('M7 8L10 10.5L7 13M12 13H16', role: GlyphRole.detail),
    ]),
    iconAsset: OrchestellaIconAssets.icSymDesktopWindows,
  ),
  WorkstationDockItem(
    keyId: 'instances',
    label: '实例',
    glyph: Glyph([
      GlyphBox(3, 3.5, 21, 10.1, 2.6),
      GlyphBox(3, 13.9, 21, 20.5, 2.6),
      GlyphCircle(7.1, 6.8, 1.15, role: GlyphRole.detail, solid: true),
      GlyphCircle(7.1, 17.2, 1.15, role: GlyphRole.detail, solid: true),
    ]),
    iconAsset: OrchestellaIconAssets.icSymStorage,
  ),
  WorkstationDockItem(
    keyId: 'hardware',
    label: '硬件',
    glyph: Glyph([
      GlyphBox(5, 5, 19, 19, 3),
      GlyphBox(9, 9, 15, 15, 1.5, role: GlyphRole.detail),
      GlyphPath(
        'M9 2.5V5M15 2.5V5M9 19V21.5M15 19V21.5M2.5 9H5M2.5 15H5M19 9H21.5M19 15H21.5',
        role: GlyphRole.line,
      ),
    ]),
    iconAsset: OrchestellaIconAssets.icSymMemory,
  ),
  WorkstationDockItem(
    keyId: 'distros',
    label: '发行版',
    glyph: Glyph([
      GlyphCircle(12, 12, 9.1),
      GlyphOval(8.1, 2.9, 15.9, 21.1, role: GlyphRole.detail),
      GlyphPath('M2.8 12H21.2', role: GlyphRole.detail),
    ]),
    iconAsset: OrchestellaIconAssets.icSymGlobe,
  ),
  WorkstationDockItem(
    keyId: 'config',
    label: '配置',
    glyph: Glyph([
      GlyphPath('M3 7H21M3 17H21', role: GlyphRole.line),
      GlyphCircle(8, 7, 3.2),
      GlyphCircle(16, 17, 3.2),
      GlyphCircle(8, 7, 1.6, role: GlyphRole.detail, solid: true),
      GlyphCircle(16, 17, 1.6, role: GlyphRole.detail, solid: true),
    ]),
    iconAsset: OrchestellaIconAssets.icSymSettings,
  ),
];

/// The library owns hit testing, overscroll, refraction and spring motion.
class FloatingGlassDock extends StatelessWidget {
  const FloatingGlassDock({
    super.key,
    required this.activeKey,
    required this.onSelect,
    this.tierOverride,
    this.compact = false,
    this.vertical = false,
    this.reduceMotion = false,
    this.gpuRefractionEnabled = true,
    this.onResolvedTier,
  });

  final String activeKey;
  final ValueChanged<String> onSelect;
  final OpticalGlassTier? tierOverride;
  final bool compact, vertical, reduceMotion, gpuRefractionEnabled;
  final ValueChanged<OpticalGlassResolution>? onResolvedTier;

  static final _destinations = [
    for (final item in kWorkstationDockItems)
      prism.NavigationDockDestination(glyph: item.glyph, label: item.label),
  ];

  @override
  Widget build(BuildContext context) {
    final resolution = OrchestellaGlassHost.resolve(context, tierOverride);
    onResolvedTier?.call(OrchestellaGlassHost.rendered(resolution));
    final current = kWorkstationDockItems.indexWhere(
      (item) => item.keyId == activeKey,
    );
    void select(int index) => onSelect(kWorkstationDockItems[index].keyId);
    final still = reduceMotion || OpticalTheme.motionOff(context);
    final liquid =
        gpuRefractionEnabled &&
        resolution.effectiveTier == OpticalGlassTier.full &&
        prism.LiquidGlassScope.of(context);
    const pane = ValueKey('floating_glass_dock_pane');
    // The package's spring cannot be disabled. Keep the static rail and
    // accessibility fallbacks independent of a phone's orientation.
    final compactFallback =
        compact &&
        (!liquid || MediaQuery.orientationOf(context) == Orientation.portrait);
    if (vertical || still || compactFallback) {
      final horizontal = compact && !vertical;
      final sampled =
          horizontal && OrchestellaGlassHost.samplesBackdrop(resolution);
      final bar = OpticalGlassPane(
        key: pane,
        tierOverride: tierOverride,
        pill: sampled && liquid,
        padding: const EdgeInsets.all(4),
        borderRadius: BorderRadius.circular(28),
        child: _StationaryDestinations(
          vertical: vertical,
          compact: compact,
          translucentSelection: sampled,
          current: current,
          onSelect: select,
        ),
      );
      if (!horizontal) return bar;
      return ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 560),
        child: bar,
      );
    }
    return Shortcuts(
      shortcuts: const {
        SingleActivator(LogicalKeyboardKey.arrowLeft): DirectionalFocusIntent(
          TraversalDirection.left,
        ),
        SingleActivator(LogicalKeyboardKey.arrowRight): DirectionalFocusIntent(
          TraversalDirection.right,
        ),
      },
      child: prism.LiquidGlassScope(
        enabled: liquid,
        quality: prism.LiquidGlassQuality.standard,
        child: ConstrainedBox(
          key: pane,
          constraints: const BoxConstraints(maxWidth: 560),
          child: LayoutBuilder(
            builder: (context, box) {
              // Prism 0.1.3 has an 84 dp minimum lens. At 396 dp its five
              // pitches are 76 dp, with a 4 dp shoulder on either side.
              // Fit the WHOLE Prism bar (including its hit-test transform),
              // not a second marker over the library spring.
              const barWidth = 396.0;
              const dockWidth = barWidth + 42;
              final dock = prism.NavigationDock(
                destinations: _destinations,
                selectedIndex: current,
                onSelected: select,
              );
              if (box.maxWidth >= dockWidth) {
                if (!compact) return dock;
                // Keep Prism's 8 dp shadow and full-size hit targets. Only
                // its empty bottom margin overflows; the shell provides the
                // bottom safe inset and gap on short screens.
                return SizedBox(
                  height: prism.NavigationDock.heightOf(context) + 8,
                  child: OverflowBox(
                    alignment: Alignment.topCenter,
                    maxHeight: double.infinity,
                    child: dock,
                  ),
                );
              }
              if (box.maxWidth >= 390) {
                return FittedBox(
                  fit: BoxFit.scaleDown,
                  child: SizedBox(width: dockWidth, child: dock),
                );
              }
              final edge = box.maxWidth < 334 ? 0.0 : 16.0;
              final width = box.maxWidth - 2 * edge;
              if (width < 251) {
                return _StationaryDestinations(
                  vertical: false,
                  compact: true,
                  current: current,
                  onSelect: select,
                );
              }
              final scale = width / barWidth;
              final height = prism.NavigationDock.heightOf(context);
              final text = MediaQuery.textScalerOf(context).scale(10);
              return Padding(
                padding: EdgeInsets.fromLTRB(edge, 8, edge, edge),
                child: RepaintBoundary(
                  child: SizedBox(
                    width: width,
                    height: height,
                    child: FittedBox(
                      fit: BoxFit.contain,
                      child: SizedBox(
                        width: barWidth,
                        height: height / scale,
                        child: MediaQuery.withClampedTextScaling(
                          minScaleFactor: text / (10 * scale),
                          child: prism.FloatingNavigationBar(
                            destinations: _destinations,
                            selectedIndex: current,
                            onSelected: select,
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              );
            },
          ),
        ),
      ),
    );
  }
}

class _StationaryDestinations extends StatefulWidget {
  const _StationaryDestinations({
    required this.vertical,
    required this.compact,
    this.translucentSelection = false,
    required this.current,
    required this.onSelect,
  });
  final bool vertical, compact, translucentSelection;
  final int current;
  final ValueChanged<int> onSelect;

  @override
  State<_StationaryDestinations> createState() =>
      _StationaryDestinationsState();
}

class _StationaryDestinationsState extends State<_StationaryDestinations> {
  final _nodes = [
    for (final item in kWorkstationDockItems)
      FocusNode(debugLabel: 'dock_${item.keyId}'),
  ];
  int? _preview;
  int? _dragPointer;

  double _origin = 0;

  double _axis(Offset point) => widget.vertical ? point.dy : point.dx;

  void _finish(int pointer, {required bool commit}) {
    if (_dragPointer != pointer) return;
    _dragPointer = null;
    final index = _preview;
    if (index == null) return;
    setState(() => _preview = null);
    if (commit && index != widget.current) widget.onSelect(index);
  }

  @override
  void dispose() {
    for (final node in _nodes) {
      node.dispose();
    }
    super.dispose();
  }

  KeyEventResult _keys(int index, KeyEvent event) {
    if (event is KeyUpEvent) return KeyEventResult.ignored;
    final key = event.logicalKey;
    if (key == LogicalKeyboardKey.enter || key == LogicalKeyboardKey.space) {
      if (event is KeyDownEvent) widget.onSelect(index);
      return KeyEventResult.handled;
    }
    final forward = widget.vertical
        ? LogicalKeyboardKey.arrowDown
        : LogicalKeyboardKey.arrowRight;
    final previous = widget.vertical
        ? LogicalKeyboardKey.arrowUp
        : LogicalKeyboardKey.arrowLeft;
    if (key != forward && key != previous) return KeyEventResult.ignored;
    final rtl =
        !widget.vertical && Directionality.of(context) == TextDirection.rtl;
    _nodes[(index + ((key == forward) != rtl ? 1 : -1)) % _nodes.length]
        .requestFocus();
    return KeyEventResult.handled;
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final selected = _preview ?? widget.current;
    final activeFill = widget.translucentSelection
        ? Color.alphaBlend(
            theme.signal.withValues(alpha: theme.isDark ? .16 : .12),
            theme.activeFill.withValues(alpha: .48),
          )
        : theme.activeFill;
    final activeInk = widget.translucentSelection
        ? OpticalThemeData.legibleOn(
            theme.signal,
            Color.alphaBlend(activeFill, theme.surfaceFloating),
            minimum: 6,
          )
        : theme.activeInk;
    return Listener(
      // A drag recognizer also ends when the system cancels an accepted
      // drag. Only a real pointer-up may change the selected page.
      onPointerDown: (event) {
        if (_dragPointer != null || event.buttons & kPrimaryButton == 0) return;
        _dragPointer = event.pointer;
        _origin = _axis(event.localPosition);
      },
      onPointerMove: (event) {
        if (_dragPointer != event.pointer) return;
        final position = _axis(event.localPosition);
        if (_preview == null && (position - _origin).abs() <= kTouchSlop) {
          return;
        }
        final size = context.size!;
        final extent = widget.vertical ? size.height : size.width;
        final cell = (position / extent * _nodes.length).floor().clamp(
          0,
          _nodes.length - 1,
        );
        final rtl =
            !widget.vertical && Directionality.of(context) == TextDirection.rtl;
        final index = rtl ? _nodes.length - 1 - cell : cell;
        if (index != _preview) setState(() => _preview = index);
      },
      onPointerUp: (event) => _finish(event.pointer, commit: true),
      onPointerCancel: (event) => _finish(event.pointer, commit: false),
      child: GestureDetector(
        onVerticalDragUpdate: widget.vertical ? (_) {} : null,
        onHorizontalDragUpdate: widget.vertical ? null : (_) {},
        child: Flex(
          direction: widget.vertical ? Axis.vertical : Axis.horizontal,
          mainAxisSize: MainAxisSize.min,
          children: [
            for (final (index, item) in kWorkstationDockItems.indexed)
              Flexible(
                fit: widget.vertical ? FlexFit.loose : FlexFit.tight,
                child: Semantics(
                  container: true,
                  label: item.label,
                  button: true,
                  selected: selected == index,
                  excludeSemantics: true,
                  onTap: () => widget.onSelect(index),
                  child: Focus(
                    focusNode: _nodes[index],
                    onKeyEvent: (_, event) => _keys(index, event),
                    onFocusChange: (_) {
                      if (mounted) setState(() {});
                    },
                    child: ExcludeFocus(
                      child: prism.PressSurface(
                        key: ValueKey('dock_item_${item.keyId}'),
                        fill: selected == index
                            ? activeFill
                            : Colors.transparent,
                        shape: prism.AppShape.full,
                        side: _nodes[index].hasFocus
                            ? BorderSide(color: theme.focusRing, width: 2)
                            : selected == index && widget.translucentSelection
                            ? BorderSide(
                                color: activeInk.withValues(alpha: .28),
                              )
                            : BorderSide.none,
                        tapTarget: const Size.square(48),
                        minimum: const BoxConstraints(
                          minWidth: 48,
                          minHeight: 48,
                        ),
                        selected: selected == index,
                        onPressed: () => widget.onSelect(index),
                        child: _DestinationLabel(
                          item: item,
                          compact: widget.compact,
                          vertical: widget.vertical,
                          selected: selected == index,
                          ink: selected == index ? activeInk : theme.text,
                        ),
                      ),
                    ),
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

class _DestinationLabel extends StatelessWidget {
  const _DestinationLabel({
    required this.item,
    required this.compact,
    required this.vertical,
    required this.selected,
    required this.ink,
  });

  final WorkstationDockItem item;
  final bool compact, vertical, selected;
  final Color ink;

  @override
  Widget build(BuildContext context) {
    final icon = OrchestellaIcon(item.iconAsset, size: 21, color: ink);
    final theme = OpticalTheme.of(context);
    final label = Text(
      item.label,
      style: Theme.of(context).textTheme.labelMedium?.copyWith(
        fontSize: compact ? 14 : 13,
        fontWeight: FontWeight.w700,
        color: selected && !compact
            ? OpticalThemeData.legibleOn(
                theme.text,
                theme.activeFill,
                minimum: 15,
              )
            : ink,
      ),
      maxLines: compact ? null : 1,
    );
    if (!compact) {
      return Column(mainAxisSize: MainAxisSize.min, children: [icon, label]);
    }
    if (vertical) return icon;
    return LayoutBuilder(
      builder: (context, box) {
        // The longest label has three CJK glyphs. Switch all five cells
        // together, retaining full-size icons, semantics and touch targets.
        final glyph = MediaQuery.textScalerOf(context).scale(14);
        if (box.maxWidth < 21 + 6 + 3 * glyph + 16) return icon;
        return Row(
          mainAxisAlignment: MainAxisAlignment.center,
          spacing: 6,
          children: [icon, label],
        );
      },
    );
  }
}
