import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

/// A fixed set of lazy tab slots. Never lay out a new copy of the outgoing
/// page, let it receive input, or capture it through another glass surface.
class WorkstationTabs extends StatefulWidget {
  const WorkstationTabs({
    super.key,
    required this.active,
    required this.revision,
    required this.still,
    required this.buildTab,
  });

  final String active;
  final Object revision;
  final bool still;
  final Widget Function() buildTab;

  @override
  State<WorkstationTabs> createState() => _WorkstationTabsState();
}

class _WorkstationTabsState extends State<WorkstationTabs> {
  static const _ids = [
    'workstation',
    'instances',
    'hardware',
    'distros',
    'config',
  ];
  final _tabs = <String, (Object, Widget)>{};

  @override
  Widget build(BuildContext context) {
    final id = widget.active;
    final active = _ids.contains(id) ? id : _ids.first;
    if (_tabs[active]?.$1 != widget.revision) {
      _tabs[active] = (widget.revision, widget.buildTab());
    }
    return WorkstationEntry(
      target: active,
      still: widget.still,
      child: Stack(
        fit: StackFit.expand,
        children: [
          for (final tab in _ids)
            if (_tabs[tab]?.$2 case final page?)
              Offstage(
                key: ValueKey('workstation_slot_$tab'),
                offstage: tab != active,
                child: TickerMode(
                  enabled: tab == active,
                  child: ExcludeFocus(
                    excluding: tab != active,
                    child: RepaintBoundary(child: page),
                  ),
                ),
              ),
        ],
      ),
    );
  }
}

/// Move directly to the selected surface on the first frame. Only the incoming
/// surface is painted. Rapid retargeting inherits the current entrance envelope
/// instead of flashing back to its initial value or queuing another animation.
class WorkstationEntry extends StatefulWidget {
  const WorkstationEntry({
    super.key,
    required this.target,
    required this.still,
    required this.child,
  });

  final Object? target;
  final bool still;
  final Widget child;

  @override
  State<WorkstationEntry> createState() => _WorkstationEntryState();
}

class _WorkstationEntryState extends State<WorkstationEntry>
    with SingleTickerProviderStateMixin {
  late final _progress = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 144),
    value: 1,
  );
  late final _opacity = _progress
      .drive(CurveTween(curve: Curves.easeOutCubic))
      .drive(Tween<double>(begin: .78, end: 1));

  @override
  void didUpdateWidget(WorkstationEntry oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.still) {
      if (!_progress.isCompleted) _progress.value = 1;
    } else if (oldWidget.target != widget.target && !_progress.isAnimating) {
      _progress.forward(from: 0);
    }
  }

  @override
  void dispose() {
    _progress.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) =>
      prism.LiquidGlassFade(opacity: _opacity, child: widget.child);
}
