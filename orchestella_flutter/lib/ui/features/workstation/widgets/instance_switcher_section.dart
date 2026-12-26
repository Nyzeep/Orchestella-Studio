import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/icons/orchestella_icons.dart';
import '../../../core/surfaces/optical_surface_card.dart';
import '../../../core/theme/optical_tokens.dart';
import '../../instances/instance_catalog.dart';
import '../workstation_view_model.dart';

typedef UndoRecentHistory = Future<bool> Function();

/// A small, host-ordered deck. The searchable catalog owns the full history.
class InstanceSwitcherSection extends StatefulWidget {
  const InstanceSwitcherSection({
    super.key,
    required this.instances,
    required this.onSelectInstance,
    required this.onOpenAllInstances,
    required this.onCreateInstance,
    this.onClearRecent,
    this.hasOtherInstances = false,
    this.inline = false,
    this.allInstances,
  });

  final List<InstanceSummary> instances;
  final ValueChanged<String> onSelectInstance;
  final VoidCallback onOpenAllInstances;
  final VoidCallback onCreateInstance;
  final Future<UndoRecentHistory?> Function()? onClearRecent;
  final bool hasOtherInstances;
  final bool inline;
  final List<InstanceSummary>? allInstances;

  @override
  State<InstanceSwitcherSection> createState() =>
      _InstanceSwitcherSectionState();
}

class _InstanceSwitcherSectionState extends State<InstanceSwitcherSection>
    with SingleTickerProviderStateMixin {
  static const _preview = WorkstationViewModel.recentPreviewLimit;
  Timer? _noticeTimer;
  ({String message, UndoRecentHistory? undo})? _notice;
  bool _saving = false;
  bool _expanded = false;
  late final AnimationController _fan = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 260),
    reverseDuration: const Duration(milliseconds: 190),
  );

  // Continue from the current value on reversal, even under rapid taps.
  void _toggle() {
    setState(() => _expanded = !_expanded);
    if (OpticalTheme.motionOff(context)) {
      _fan.value = _expanded ? 1 : 0;
    } else if (_expanded) {
      _fan.forward();
    } else {
      _fan.reverse();
    }
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    // Cached tabs outlive a visit; an old undo action must not.
    if (!TickerMode.valuesOf(context).enabled) {
      _noticeTimer?.cancel();
      _notice = null;
    }
    if (OpticalTheme.motionOff(context) && _fan.isAnimating) {
      _fan.value = _expanded ? 1 : 0;
    }
  }

  @override
  void didUpdateWidget(InstanceSwitcherSection oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.instances.length <= _preview && (_expanded || _fan.value != 0)) {
      _expanded = false;
      _fan.value = 0;
    }
  }

  @override
  void dispose() {
    _noticeTimer?.cancel();
    _fan.dispose();
    super.dispose();
  }

  // A SnackBar with an action persists by default. Keep this notice local to
  // its card and start its lifetime once per completed write, never on rebuild.
  void _showNotice(String message, {UndoRecentHistory? undo}) {
    if (!TickerMode.valuesOf(context).enabled) return;
    _noticeTimer?.cancel();
    setState(() => _notice = (message: message, undo: undo));
    final accessible = MediaQuery.accessibleNavigationOf(context);
    _noticeTimer = Timer(
      Duration(seconds: accessible ? 15 : 7),
      () => setState(() => _notice = null),
    );
  }

  Future<void> _clearRecent() async {
    if (_saving) return;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialog) => prism.AlertDialog(
        title: '清空最近记录？',
        destructive: true,
        actions: [
          prism.TextButton(
            key: const ValueKey('recent_clear_cancel_btn'),
            onPressed: () => Navigator.pop(dialog, false),
            child: const Text('取消'),
          ),
          prism.FilledButton(
            key: const ValueKey('recent_clear_confirm_btn'),
            onPressed: () => Navigator.pop(dialog, true),
            child: const Text('清空最近记录'),
          ),
        ],
        child: const Text('只清空工作站的最近使用记录，不会删除实例或磁盘，也不会停止运行中的会话。'),
      ),
    );
    if (!mounted || confirmed != true) return;
    final clear = widget.onClearRecent;
    if (clear == null || widget.instances.isEmpty || _saving) return;
    setState(() => _saving = true);
    final undo = await clear();
    if (!mounted) return;
    _saving = false;
    _showNotice(undo == null ? '未能保存，最近记录已保留' : '已清空最近记录', undo: undo);
  }

  Future<void> _restoreRecent() async {
    final undo = _notice?.undo;
    if (undo == null || _saving) return;
    _noticeTimer?.cancel();
    setState(() {
      _notice = null;
      _saving = true;
    });
    final saved = await undo();
    if (!mounted) return;
    setState(() => _saving = false);
    if (!saved) _showNotice('未能恢复最近记录');
  }

  Widget _tile(InstanceSummary item) => _InstanceTile(
    key: ValueKey(item.id),
    instance: item,
    displayName: disambiguatedInstanceLabel(
      item,
      widget.allInstances ?? widget.instances,
    ),
    grouped: widget.instances.length > _preview,
    inline: _inline,
    onSelect: () => widget.onSelectInstance(item.id),
  );

  bool get _inline =>
      widget.inline &&
      widget.instances.isNotEmpty &&
      widget.instances.length <= _preview &&
      _notice == null;

  Widget _rows(Iterable<InstanceSummary> entries) {
    final items = entries.toList(growable: false);
    return LayoutBuilder(
      builder: (context, box) {
        final scale = MediaQuery.textScalerOf(context).scale(15) / 15;
        if (box.maxWidth < 640 * scale) {
          return Column(children: [for (final item in items) _tile(item)]);
        }
        return Column(
          children: [
            for (var i = 0; i < items.length; i += 2)
              Row(
                spacing: 24,
                children: [
                  Expanded(child: _tile(items[i])),
                  Expanded(
                    child: i + 1 < items.length
                        ? _tile(items[i + 1])
                        : const SizedBox.shrink(),
                  ),
                ],
              ),
          ],
        );
      },
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final allInk = OpticalSurfaceCard.inkOnCard(context, theme.primary);
    final instances = widget.instances;
    final notice = _notice;
    final extra = instances.length - _preview;

    final title = instances.isEmpty && !widget.hasOtherInstances
        ? OutlinedButton.icon(
            key: const ValueKey('workstation_new_instance_btn'),
            onPressed: widget.onCreateInstance,
            icon: const Icon(Icons.add_rounded, size: 20),
            style: OutlinedButton.styleFrom(
              minimumSize: const Size(48, 48),
              padding: const EdgeInsets.symmetric(horizontal: 14),
            ),
            label: const Text('新建实例'),
          )
        : Semantics(
            header: true,
            child: Text(
              instances.isEmpty ? '暂无最近记录' : '最近实例',
              style: Theme.of(context).textTheme.titleMedium
                  ?.copyWith(color: theme.text, fontWeight: FontWeight.w600),
            ),
          );
    final all = TextButton.icon(
      key: const ValueKey('workstation_all_instances_btn'),
      onPressed: widget.onOpenAllInstances,
      style: TextButton.styleFrom(
        foregroundColor: allInk,
        minimumSize: const Size(48, 48),
        padding: const EdgeInsets.symmetric(horizontal: 6),
      ),
      iconAlignment: IconAlignment.end,
      icon: const Icon(Icons.arrow_forward_rounded, size: 17),
      label: Text(
        '查看全部',
        style: TextStyle(
          color: allInk,
          fontWeight: FontWeight.w500,
          fontSize: 13,
        ),
      ),
    );
    final clear = instances.isEmpty || widget.onClearRecent == null
        ? null
        : SizedBox.square(
            dimension: 48,
            child: IconButton(
              key: const ValueKey('recent_clear_btn'),
              tooltip: '清空最近记录',
              icon: const Icon(Icons.clear_all_rounded, size: 21),
              onPressed: _saving ? null : _clearRecent,
            ),
          );
    final toggle = extra <= 0
        ? null
        : Semantics(
            expanded: _expanded,
            button: true,
            child: TextButton.icon(
              key: const ValueKey('recent_expand_btn'),
              onPressed: _toggle,
              iconAlignment: IconAlignment.end,
              icon: RotationTransition(
                turns: _fan.drive(Tween<double>(begin: 0, end: .5)),
                child: const Icon(Icons.expand_more_rounded, size: 19),
              ),
              label: Text(_expanded ? '收起' : '展开 $extra 项'),
              style: TextButton.styleFrom(
                minimumSize: const Size(84, 48),
                padding: const EdgeInsets.symmetric(horizontal: 8),
                foregroundColor: allInk,
                textStyle: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(fontSize: 13, fontWeight: FontWeight.w500),
              ),
            ),
          );

    if (_inline) {
      return OpticalSurfaceCard(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
        child: Row(
          spacing: 12,
          children: [
            title,
            for (final item in instances) Expanded(child: _tile(item)),
            ?clear,
            all,
          ],
        ),
      );
    }
    return OpticalSurfaceCard(
      padding: instances.isEmpty
          ? const EdgeInsets.symmetric(horizontal: 16, vertical: 12)
          : const EdgeInsetsDirectional.fromSTEB(16, 8, 12, 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (notice != null)
            Wrap(
              key: const ValueKey('recent_clear_notice'),
              alignment: WrapAlignment.spaceBetween,
              crossAxisAlignment: WrapCrossAlignment.center,
              spacing: 6,
              children: [
                Semantics(
                  liveRegion: true,
                  child: Text(
                    notice.message,
                    style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                      color: OpticalSurfaceCard.inkOnCard(context, theme.text),
                    ),
                  ),
                ),
                if (notice.undo != null)
                  TextButton(
                    key: const ValueKey('recent_clear_undo_btn'),
                    onPressed: _restoreRecent,
                    style: TextButton.styleFrom(
                      foregroundColor: allInk,
                      minimumSize: const Size(48, 48),
                    ),
                    child: const Text('撤销'),
                  ),
                if (instances.isEmpty) all,
              ],
            ),
          if (notice == null || instances.isNotEmpty)
            LayoutBuilder(
              builder: (context, constraints) {
                final scale = MediaQuery.textScalerOf(context).scale(14) / 14;
                final free = constraints.maxWidth - (clear == null ? 0 : 52);
                final compact = toggle != null && free < 296 * scale;
                if (free < (toggle == null ? 224 : 240) * scale) {
                  // Keep related actions together even at 200% type.
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Wrap(
                        spacing: 4,
                        alignment: WrapAlignment.spaceBetween,
                        crossAxisAlignment: WrapCrossAlignment.center,
                        children: [title, ?toggle],
                      ),
                      Wrap(
                        spacing: 4,
                        alignment: WrapAlignment.end,
                        crossAxisAlignment: WrapCrossAlignment.center,
                        children: [?clear, all],
                      ),
                    ],
                  );
                }
                return Row(
                  spacing: 4,
                  children: [
                    title,
                    ?toggle,
                    const Spacer(),
                    ?clear,
                    if (compact)
                      IconButton(
                        key: const ValueKey('workstation_all_instances_btn'),
                        tooltip: '查看全部实例',
                        onPressed: widget.onOpenAllInstances,
                        icon: const Icon(Icons.arrow_forward_rounded, size: 20),
                      )
                    else
                      all,
                  ],
                );
              },
            ),
          if (extra <= 0)
            _rows(instances)
          else ...[
            const SizedBox(height: 4),
            // Keep the leading pair stable. Only the folded tail relayouts;
            // when shut it owns no hit targets, focus nodes or image decoders.
            _RecentStack(
              animation: _fan,
              depth: extra > 1 ? 2 : 1,
              front: _rows(instances.take(_preview)),
              tail: _rows(instances.skip(_preview)),
            ),
          ],
        ],
      ),
    );
  }
}

/// Two solid, inset silhouettes, not additional painted or tappable rows.
class _RecentStack extends StatelessWidget {
  const _RecentStack({
    required this.animation,
    required this.depth,
    required this.front,
    required this.tail,
  });

  final Animation<double> animation;
  final int depth;
  final Widget front;
  final Widget tail;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final plain = OpticalTheme.plainSurfacesOf(context);
    final radius = BorderRadius.circular(theme.cardCornerRadius);
    return AnimatedBuilder(
      animation: animation,
      child: tail,
      builder: (context, extraRows) {
        final t = Curves.easeOutCubic.transform(animation.value);
        final folded = 1 - t;
        final reveal = animation.isCompleted;
        return Padding(
          padding: EdgeInsets.only(bottom: plain ? 0 : 5 * depth * folded),
          child: DecoratedBox(
            decoration: BoxDecoration(
              borderRadius: radius,
              boxShadow: [
                if (!plain && folded > 0)
                  for (var i = depth; i >= 1; i--)
                    BoxShadow(
                      color: Color.lerp(
                        theme.surface,
                        theme.primary,
                        i == 1 ? .17 : .09,
                      )!,
                      spreadRadius: -10.0 * i,
                      offset: Offset(0, (10 + 5 * folded) * i),
                    ),
              ],
            ),
            child: Material(
              color: theme.surface,
              borderRadius: radius,
              child: Column(
                children: [
                  front,
                  if (t > 0)
                    ExcludeFocus(
                      excluding: !reveal,
                      child: ExcludeSemantics(
                        excluding: !reveal,
                        child: IgnorePointer(
                          ignoring: !reveal,
                          child: ClipRect(
                            child: Align(
                              alignment: Alignment.topCenter,
                              heightFactor: t,
                              child: Transform.translate(
                                offset: Offset(0, -12 * folded),
                                child: Transform.scale(
                                  alignment: Alignment.topCenter,
                                  scale: 1 - .035 * folded,
                                  child: extraRows,
                                ),
                              ),
                            ),
                          ),
                        ),
                      ),
                    ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }
}

class _InstanceTile extends StatefulWidget {
  const _InstanceTile({
    super.key,
    required this.instance,
    required this.displayName,
    required this.onSelect,
    required this.grouped,
    required this.inline,
  });

  final InstanceSummary instance;
  final String displayName;
  final VoidCallback onSelect;

  final bool grouped;
  final bool inline;

  @override
  State<_InstanceTile> createState() => _InstanceTileState();
}

class _InstanceTileState extends State<_InstanceTile> {
  bool _pressed = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final instance = widget.instance;
    final onSelect = widget.onSelect;
    Color ink(Color color) => widget.grouped
        ? OpticalThemeData.legibleOn(color, theme.surface)
        : OpticalSurfaceCard.inkOnCard(context, color);
    final radius = BorderRadius.circular(theme.cornerRadius);
    final icon = DistroEmblemBadge(
      key: ValueKey('switcher_distro_${instance.id}'),
      distroId: instance.distroId,
      boxSize: 32,
      iconSize: 28,
    );
    final arrow = ExcludeSemantics(
      child: Icon(
        Icons.arrow_forward_ios_rounded,
        size: 15,
        color: theme.textDim,
      ),
    );
    final info = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          widget.displayName,
          maxLines: 2,
          overflow: TextOverflow.ellipsis,
          style: Theme.of(context).textTheme.bodyMedium?.copyWith(
            color: ink(theme.text),
            fontWeight: FontWeight.w600,
            fontSize: 15,
          ),
        ),
        const SizedBox(height: 4),
        Text.rich(
          TextSpan(
            children: [
              TextSpan(
                text: instanceStatusLabel(instance.status),
                style: TextStyle(
                  color: ink(theme.statusColor(instance.status)),
                  fontWeight: FontWeight.w600,
                ),
              ),
              TextSpan(text: '  ·  ${instance.engineLabel}'),
            ],
          ),
          maxLines: 2,
          overflow: TextOverflow.ellipsis,
          style: Theme.of(context).textTheme.bodySmall
              ?.copyWith(color: ink(theme.textDim), fontSize: 12),
        ),
      ],
    );
    return Semantics(
      button: true,
      label:
          '切换到 ${widget.displayName}，${instanceStatusLabel(instance.status)}，'
          '${instance.engineLabel}，${instance.cpuCores} vCPU',
      excludeSemantics: true,
      onTap: onSelect,
      child: Material(
        type: MaterialType.transparency,
        borderRadius: radius,
        child: InkWell(
          key: ValueKey('switch_instance_${instance.id}'),
          onTap: onSelect,
          borderRadius: radius,
          focusColor: theme.focusRing.withValues(alpha: .24),
          onHighlightChanged: (value) {
            if (mounted && _pressed != value) setState(() => _pressed = value);
          },
          child: AnimatedScale(
            scale: _pressed && !OpticalTheme.motionOff(context) ? .98 : 1,
            curve: Curves.easeOutCubic,
            duration: OpticalTheme.motionOff(context)
                ? Duration.zero
                : const Duration(milliseconds: 140),
            child: Container(
              constraints: const BoxConstraints(minHeight: 48),
              padding: EdgeInsets.symmetric(
                vertical: widget.inline ? 4 : 8,
                horizontal: widget.grouped ? 4 : 0,
              ),
              child: Row(
                spacing: widget.inline ? 8 : 12,
                children: [
                  icon,
                  Expanded(child: info),
                  if (!widget.inline) arrow,
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
