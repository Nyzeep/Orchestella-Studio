import 'package:material_ui/material_ui.dart';

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/theme/optical_tokens.dart';
import '../workstation_view_model.dart';

/// Compact secondary instances list below the telemetry strip.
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
    return DecoratedBox(
      decoration: BoxDecoration(
        color: theme.surface,
        borderRadius: BorderRadius.circular(theme.cornerRadius - 2),
        border: Border.all(color: theme.rimBorder, width: 1),
      ),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            Row(
              children: [
                Expanded(
                  child: Text(
                    '切换其他实例',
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
                    child: Text(
                      '全部实例 →',
                      style: TextStyle(color: theme.primary),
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
      ),
    );
  }
}

class _InstanceRowTile extends StatelessWidget {
  const _InstanceRowTile({required this.instance, required this.onSelect});

  final InstanceSummary instance;
  final VoidCallback onSelect;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final statusColor = theme.statusColor(instance.status);
    final statusText = instanceStatusLabel(instance.status);
    final glyph = instanceStatusGlyph(instance.status);

    return Material(
      color: theme.surfaceRaised,
      borderRadius: BorderRadius.circular(12),
      child: InkWell(
        key: ValueKey('switch_instance_${instance.id}'),
        onTap: onSelect,
        borderRadius: BorderRadius.circular(12),
        focusColor: theme.focusRing.withValues(alpha: 0.25),
        child: ConstrainedBox(
          constraints: const BoxConstraints(minHeight: 48),
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
            child: Row(
              children: [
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
                          color: statusColor,
                          fontFeatures: const [FontFeature.tabularFigures()],
                        ),
                        softWrap: true,
                      ),
                    ],
                  ),
                ),
                const SizedBox(width: 8),
                Icon(Icons.chevron_right_rounded, color: theme.textDim),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
