import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';

import '../../../core/glass/optical_glass_host.dart';
import '../../../core/glass/optical_glass_tier.dart';
import '../../../core/theme/optical_tokens.dart';

class WorkstationDockItem {
  const WorkstationDockItem({
    required this.keyId,
    required this.label,
    required this.icon,
    required this.migratedToFlutter,
  });

  final String keyId;
  final String label;
  final IconData icon;
  final bool migratedToFlutter;
}

const List<WorkstationDockItem> kWorkstationDockItems = [
  WorkstationDockItem(
    keyId: 'workstation',
    label: '工作站',
    icon: Icons.space_dashboard_rounded,
    migratedToFlutter: true,
  ),
  WorkstationDockItem(
    keyId: 'instances',
    label: '实例',
    icon: Icons.dns_outlined,
    migratedToFlutter: false,
  ),
  WorkstationDockItem(
    keyId: 'hardware',
    label: '硬件',
    icon: Icons.memory_rounded,
    migratedToFlutter: false,
  ),
  WorkstationDockItem(
    keyId: 'distros',
    label: '发行版',
    icon: Icons.layers_outlined,
    migratedToFlutter: false,
  ),
  WorkstationDockItem(
    keyId: 'config',
    label: '配置',
    icon: Icons.tune_rounded,
    migratedToFlutter: false,
  ),
];

/// Floating bounded Liquid Glass navigation dock.
///
/// - Uses [OpticalGlassPane] for Full / Light / Solid three-tier rendering.
/// - Supports Tab, ArrowLeft/ArrowRight focus traversal, and exact single-fire
///   Enter/Space activation without double-triggering.
/// - Keeps >= 48dp hit targets and avoids label truncation at 320dp@200% by
///   switching to a scrollable horizontal dock strip when text scale expands.
class FloatingGlassDock extends StatefulWidget {
  const FloatingGlassDock({
    super.key,
    required this.activeKey,
    required this.onSelect,
    this.tierOverride,
    this.compact = false,
    this.onResolvedTier,
  });

  final String activeKey;
  final void Function(String routeKey) onSelect;
  final OpticalGlassTier? tierOverride;
  final bool compact;
  final void Function(OpticalGlassResolution resolution)? onResolvedTier;

  @override
  State<FloatingGlassDock> createState() => _FloatingGlassDockState();
}

class _FloatingGlassDockState extends State<FloatingGlassDock> {
  late final List<FocusNode> _focusNodes;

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
            ? SingleChildScrollView(
                scrollDirection: Axis.horizontal,
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    for (var i = 0; i < kWorkstationDockItems.length; i++) ...[
                      if (i > 0) const SizedBox(width: 4),
                      buildButton(i),
                    ],
                  ],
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
            borderRadius: BorderRadius.circular(widget.compact ? 22 : 26),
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

  @override
  Widget build(BuildContext context) {
    final theme = widget.theme;
    final fg = widget.selected ? theme.primary : theme.text;
    final bg = widget.selected
        ? theme.primary.withValues(alpha: theme.isDark ? 0.22 : 0.14)
        : Colors.transparent;

    return Semantics(
      button: true,
      selected: widget.selected,
      label: widget.item.migratedToFlutter
          ? widget.item.label
          : '${widget.item.label}（旧版页面）',
      child: Focus(
        focusNode: widget.focusNode,
        onFocusChange: (value) {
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
                vertical: widget.compact ? 6 : 8,
              ),
              decoration: BoxDecoration(
                color: bg,
                borderRadius: BorderRadius.circular(18),
                border: Border.all(
                  color: _focused
                      ? theme.focusRing
                      : widget.selected
                      ? theme.primary.withValues(alpha: 0.45)
                      : Colors.transparent,
                  width: _focused ? 2.0 : 1.0,
                ),
              ),
              child: widget.compact
                  ? Row(
                      mainAxisSize: MainAxisSize.min,
                      mainAxisAlignment: MainAxisAlignment.center,
                      children: [
                        Icon(widget.item.icon, size: 17, color: fg),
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
                        Icon(widget.item.icon, size: 19, color: fg),
                        const SizedBox(height: 2),
                        Text(
                          widget.item.label,
                          style: Theme.of(context).textTheme.labelSmall
                              ?.copyWith(
                                color: fg,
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
