import 'package:material_ui/material_ui.dart';

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/icons/orchestella_icons.dart';
import '../../../core/surfaces/optical_surface_card.dart';
import '../../../core/theme/optical_tokens.dart';
import '../workstation_view_model.dart';

/// Secondary instances switcher with authentic distro vector badges per row.
/// Other running instances display static indicators (single-glow discipline).
class InstanceSwitcherSection extends StatelessWidget {
  const InstanceSwitcherSection({
    super.key,
    required this.instances,
    required this.onSelectInstance,
    required this.onOpenAllInstances,
  });

  final List<InstanceSummary> instances;
  final void Function(String instanceId) onSelectInstance;
  final VoidCallback onOpenAllInstances;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return OpticalSurfaceCard(
      borderRadius: theme.cornerRadius - 2,
      hasBackdropArtwork: theme.hasWallpaper,
      padding: const EdgeInsets.fromLTRB(16, 10, 16, 14),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  '最近实例',
                  style: Theme.of(context).textTheme.titleSmall?.copyWith(
                    color: theme.text,
                    fontWeight: FontWeight.w700,
                  ),
                  softWrap: true,
                ),
              ),
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: TextButton(
                  key: const ValueKey('workstation_all_instances_btn'),
                  onPressed: onOpenAllInstances,
                  style: TextButton.styleFrom(
                    foregroundColor: OpticalSurfaceCard.inkOnCard(
                      context,
                      theme.primary,
                    ),
                    padding: const EdgeInsets.symmetric(horizontal: 10),
                  ),
                  child: Text(
                    '查看全部 →',
                    style: Theme.of(context).textTheme.labelLarge?.copyWith(
                      color: OpticalSurfaceCard.inkOnCard(
                        context,
                        theme.primary,
                      ),
                      fontWeight: FontWeight.w600,
                      decoration: TextDecoration.none,
                    ),
                  ),
                ),
              ),
            ],
          ),
          if (instances.isEmpty)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 8),
              child: Text(
                '暂无更多可切换实例',
                style: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(color: theme.textDim),
              ),
            )
          else
            for (var i = 0; i < instances.length; i++) ...[
              if (i > 0) const SizedBox(height: 8),
              _InstanceRowTile(
                instance: instances[i],
                onSelect: () => onSelectInstance(instances[i].id),
              ),
            ],
        ],
      ),
    );
  }
}

class _InstanceRowTile extends StatefulWidget {
  const _InstanceRowTile({required this.instance, required this.onSelect});

  final InstanceSummary instance;
  final VoidCallback onSelect;

  @override
  State<_InstanceRowTile> createState() => _InstanceRowTileState();
}

class _InstanceRowTileState extends State<_InstanceRowTile> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final instance = widget.instance;
    final theme = OpticalTheme.of(context);
    final statusColor = theme.statusColor(instance.status);
    final statusText = instanceStatusLabel(instance.status);
    final glyph = instanceStatusGlyph(instance.status);

    return MergeSemantics(
      child: Material(
        color: theme.surfaceLow,
        borderRadius: BorderRadius.circular(14),
        child: InkWell(
          key: ValueKey('switch_instance_${instance.id}'),
          onTap: widget.onSelect,
          onFocusChange: (v) {
            if (_focused != v) setState(() => _focused = v);
          },
          borderRadius: BorderRadius.circular(14),
          focusColor: theme.focusRing.withValues(alpha: 0.14),
          child: Container(
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(14),
              border: Border.all(
                color: _focused ? theme.focusRing : theme.controlBorder,
                width: _focused ? 2.0 : 0.8,
              ),
            ),
            constraints: const BoxConstraints(minHeight: 54),
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
            child: Row(
              children: [
                DistroEmblemBadge(
                  key: ValueKey('switcher_distro_${instance.id}'),
                  distroId: instance.distroId,
                  boxSize: 38,
                  iconSize: 20,
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(
                        instance.name,
                        style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                          color: theme.text,
                          fontWeight: FontWeight.w600,
                        ),
                        softWrap: true,
                      ),
                      const SizedBox(height: 2),
                      Text(
                        '$glyph $statusText · ${instance.engineLabel} · ${instance.cpuCores} vCPU',
                        style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: OpticalThemeData.legibleOn(
                            statusColor,
                            theme.surfaceLow,
                          ),
                          fontFeatures: const [FontFeature.tabularFigures()],
                        ),
                        softWrap: true,
                      ),
                    ],
                  ),
                ),
                const SizedBox(width: 6),
                ExcludeSemantics(
                  child: Icon(
                    Icons.chevron_right_rounded,
                    size: 20,
                    color: theme.textDim,
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
