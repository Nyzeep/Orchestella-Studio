import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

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
    required this.migratedToFlutter,
  });

  final String keyId;
  final String label;
  final String iconAsset;
  final bool migratedToFlutter;
}

const List<WorkstationDockItem> kWorkstationDockItems = [
  WorkstationDockItem(
    keyId: 'workstation',
    label: '工作站',
    iconAsset: OrchestellaIconAssets.icSymDesktopWindows,
    migratedToFlutter: true,
  ),
  WorkstationDockItem(
    keyId: 'instances',
    label: '实例',
    iconAsset: OrchestellaIconAssets.icSymStorage,
    migratedToFlutter: true,
  ),
  WorkstationDockItem(
    keyId: 'hardware',
    label: '硬件',
    iconAsset: OrchestellaIconAssets.icSymMemory,
    migratedToFlutter: true,
  ),
  WorkstationDockItem(
    keyId: 'distros',
    label: '发行版',
    iconAsset: OrchestellaIconAssets.icSymGlobe,
    migratedToFlutter: true,
  ),
  WorkstationDockItem(
    keyId: 'config',
    label: '配置',
    iconAsset: OrchestellaIconAssets.icSymSettings,
    migratedToFlutter: true,
  ),
];

/// Floating bounded Liquid Glass navigation dock using Orchestella's synced
/// vector icons and authentic theme-tinted active pill styling (`after-v2` + `Ref-10`).
class FloatingGlassDock extends StatefulWidget {
  const FloatingGlassDock({
    super.key,
    required this.activeKey,
    required this.onSelect,
    this.tierOverride,
    this.compact = false,
    this.gpuRefractionEnabled = true,
    this.onResolvedTier,
  });

  final String activeKey;
  final void Function(String routeKey) onSelect;
  final OpticalGlassTier? tierOverride;
  final bool compact;
  final bool gpuRefractionEnabled;
  final void Function(OpticalGlassResolution resolution)? onResolvedTier;

  @override
  State<FloatingGlassDock> createState() => _FloatingGlassDockState();
}

class _FloatingGlassDockState extends State<FloatingGlassDock> {
  late final List<FocusNode> _focusNodes;
  final ScrollController _stripController = ScrollController();

  @override
  void initState() {
    super.initState();
    _focusNodes = List.generate(
      kWorkstationDockItems.length,
      (i) => FocusNode(debugLabel: 'dock_${kWorkstationDockItems[i].keyId}'),
    );
  }

  @override
  void dispose() {
    _stripController.dispose();
    for (final node in _focusNodes) {
      node.dispose();
    }
    super.dispose();
  }

  void _moveFocus(int currentIndex, int delta) {
    final next = (currentIndex + delta) % _focusNodes.length;
    final wrapped = next < 0 ? _focusNodes.length - 1 : next;
    _focusNodes[wrapped].requestFocus();
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final textScale = MediaQuery.textScalerOf(context).scale(1.0);

    return LayoutBuilder(
      builder: (context, constraints) {
        final useScrollStrip = constraints.maxWidth < 360 || textScale >= 1.45;
        final inlineCompact = widget.compact || textScale >= 1.5;
        final dockHorizontalPadding = inlineCompact ? 8.0 : 10.0;
        final dockVerticalPadding = inlineCompact ? 4.0 : 6.0;

        Widget buildButton(int index) {
          final item = kWorkstationDockItems[index];
          final selected = item.keyId == widget.activeKey;
          return _DockActionButton(
            key: ValueKey('dock_item_${item.keyId}'),
            focusNode: _focusNodes[index],
            item: item,
            selected: selected,
            compact: inlineCompact,
            theme: theme,
            onPressed: () => widget.onSelect(item.keyId),
            onArrowLeft: () => _moveFocus(index, -1),
            onArrowRight: () => _moveFocus(index, 1),
          );
        }

        final Widget rowContent = useScrollStrip
            ? RawScrollbar(
                key: const ValueKey('dock_scroll_hint'),
                controller: _stripController,
                thumbVisibility: true,
                trackVisibility: true,
                interactive: false,
                thickness: 3,
                radius: const Radius.circular(2),
                thumbColor: theme.textDim,
                trackColor: theme.surfaceRaised,
                scrollbarOrientation: ScrollbarOrientation.bottom,
                child: SingleChildScrollView(
                  controller: _stripController,
                  key: const ValueKey('dock_scroll_strip'),
                  scrollDirection: Axis.horizontal,
                  padding: const EdgeInsets.only(bottom: 5),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      for (
                        var i = 0;
                        i < kWorkstationDockItems.length;
                        i++
                      ) ...[
                        if (i > 0) const SizedBox(width: 4),
                        buildButton(i),
                      ],
                    ],
                  ),
                ),
              )
            : Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  for (var i = 0; i < kWorkstationDockItems.length; i++)
                    Expanded(child: buildButton(i)),
                ],
              );

        return ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 560),
          child: OpticalGlassPane(
            key: const ValueKey('floating_glass_dock_pane'),
            tierOverride: widget.tierOverride,
            refractionStrength: widget.gpuRefractionEnabled ? 12.0 : 0.0,
            dispersion: widget.gpuRefractionEnabled ? 0.45 : 0.0,
            borderRadius: BorderRadius.circular(widget.compact ? 22 : 28),
            padding: EdgeInsets.symmetric(
              horizontal: dockHorizontalPadding,
              vertical: dockVerticalPadding,
            ),
            onResolvedTier: widget.onResolvedTier,
            child: FocusTraversalGroup(
              policy: OrderedTraversalPolicy(),
              child: rowContent,
            ),
          ),
        );
      },
    );
  }
}

class _DockActionButton extends StatefulWidget {
  const _DockActionButton({
    super.key,
    required this.focusNode,
    required this.item,
    required this.selected,
    required this.compact,
    required this.theme,
    required this.onPressed,
    required this.onArrowLeft,
    required this.onArrowRight,
  });

  final FocusNode focusNode;
  final WorkstationDockItem item;
  final bool selected;
  final bool compact;
  final OpticalThemeData theme;
  final VoidCallback onPressed;
  final VoidCallback onArrowLeft;
  final VoidCallback onArrowRight;

  @override
  State<_DockActionButton> createState() => _DockActionButtonState();
}

class _DockActionButtonState extends State<_DockActionButton> {
  bool _focused = false;

  void _reveal() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      final scroll = Scrollable.maybeOf(context, axis: Axis.horizontal);
      final box = context.findRenderObject();
      if (scroll != null && box != null && box.attached) {
        scroll.position.ensureVisible(
          box,
          alignment: 0.5,
          duration: Duration.zero,
        );
      }
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = widget.theme;
    // Matches after-v2 + Ref-10: refined primary pill in dark, crisp high-contrast anchor in light.
    final fg = widget.selected
        ? OpticalThemeData.legibleOn(
            theme.primary,
            theme.primaryContainer,
            minimum: 7.0,
          )
        : OpticalThemeData.legibleOn(
            theme.textDim,
            theme.surfaceFloating,
            minimum: 7.0,
          );
    final bg = widget.selected ? theme.primaryContainer : Colors.transparent;

    return Semantics(
      button: true,
      selected: widget.selected,
      enabled: true,
      excludeSemantics: true,
      onTap: widget.onPressed,
      onDidGainAccessibilityFocus: _reveal,
      label: widget.item.migratedToFlutter
          ? widget.item.label
          : '${widget.item.label}（旧版页面）',
      child: Focus(
        focusNode: widget.focusNode,
        onFocusChange: (value) {
          if (value) _reveal();
          if (_focused != value) {
            setState(() => _focused = value);
          }
        },
        onKeyEvent: (node, event) {
          if (event is! KeyDownEvent) return KeyEventResult.ignored;
          if (event.logicalKey == LogicalKeyboardKey.arrowLeft) {
            widget.onArrowLeft();
            return KeyEventResult.handled;
          }
          if (event.logicalKey == LogicalKeyboardKey.arrowRight) {
            widget.onArrowRight();
            return KeyEventResult.handled;
          }
          if (event.logicalKey == LogicalKeyboardKey.enter ||
              event.logicalKey == LogicalKeyboardKey.space) {
            widget.onPressed();
            return KeyEventResult.handled;
          }
          return KeyEventResult.ignored;
        },
        child: GestureDetector(
          behavior: HitTestBehavior.opaque,
          onTap: widget.onPressed,
          child: ConstrainedBox(
            constraints: const BoxConstraints(minWidth: 56, minHeight: 48),
            child: AnimatedContainer(
              duration: const Duration(milliseconds: 160),
              curve: Curves.easeOutCubic,
              padding: EdgeInsets.symmetric(
                horizontal: widget.compact ? 10 : 8,
                vertical: widget.compact ? 6 : 7,
              ),
              decoration: BoxDecoration(
                color: bg,
                borderRadius: BorderRadius.circular(20),
                border: Border.all(
                  color: _focused
                      ? theme.focusRing
                      : widget.selected
                      ? theme.primary.withValues(
                          alpha: theme.isDark ? 0.36 : 0.28,
                        )
                      : Colors.transparent,
                  width: _focused ? 2.0 : 1.0,
                ),
              ),
              child: widget.compact
                  ? Row(
                      mainAxisSize: MainAxisSize.min,
                      mainAxisAlignment: MainAxisAlignment.center,
                      children: [
                        OrchestellaIcon(
                          widget.item.iconAsset,
                          size: 17,
                          color: fg,
                        ),
                        const SizedBox(width: 5),
                        Text(
                          widget.item.label,
                          style: Theme.of(context).textTheme.labelMedium
                              ?.copyWith(
                                color: fg,
                                fontWeight: widget.selected
                                    ? FontWeight.w700
                                    : FontWeight.w500,
                              ),
                          softWrap: false,
                        ),
                      ],
                    )
                  : Column(
                      mainAxisSize: MainAxisSize.min,
                      mainAxisAlignment: MainAxisAlignment.center,
                      children: [
                        OrchestellaIcon(
                          widget.item.iconAsset,
                          size: 19,
                          color: fg,
                        ),
                        const SizedBox(height: 2),
                        Text(
                          widget.item.label,
                          style: Theme.of(context).textTheme.labelSmall
                              ?.copyWith(
                                color: fg,
                                fontSize: 12,
                                fontWeight: widget.selected
                                    ? FontWeight.w700
                                    : FontWeight.w500,
                              ),
                          softWrap: false,
                        ),
                      ],
                    ),
            ),
          ),
        ),
      ),
    );
  }
}
