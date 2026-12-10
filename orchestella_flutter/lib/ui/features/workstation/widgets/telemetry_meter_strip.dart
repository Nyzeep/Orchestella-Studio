import 'package:material_ui/material_ui.dart';

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/theme/optical_tokens.dart';

/// Compact instrument-style telemetry meter strip (CPU / RAM / Storage).
///
/// Explicitly renders unknown telemetry as `—` (`未采样`), never fabricating `0%`.
class TelemetryMeterStrip extends StatelessWidget {
  const TelemetryMeterStrip({super.key, required this.telemetry});

  final TelemetrySnapshot telemetry;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return DecoratedBox(
      key: const ValueKey('telemetry_meter_strip'),
      decoration: BoxDecoration(
        color: theme.surface,
        borderRadius: BorderRadius.circular(theme.cornerRadius - 2),
        border: Border.all(color: theme.rimBorder, width: 1),
      ),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 14),
        child: LayoutBuilder(
          builder: (context, constraints) {
            final textScale = MediaQuery.textScalerOf(context).scale(1.0);
            final stackVertically =
                constraints.maxWidth < 300 ||
                (constraints.maxWidth < 360 && textScale >= 1.5);

            final slots = [
              _TelemetrySlot(
                key: const ValueKey('telemetry_cpu_slot'),
                label: 'CPU 配额',
                valueText: telemetry.cpuKnown
                    ? '${telemetry.cpuAllocatedCores}/${telemetry.cpuHostCores} 核'
                    : '—',
                subText: telemetry.cpuKnown ? '已分配核心' : '未采样',
                fraction: telemetry.cpuKnown ? telemetry.cpuFraction : null,
                barColor: theme.primary,
              ),
              _TelemetrySlot(
                key: const ValueKey('telemetry_ram_slot'),
                label: '宿主内存',
                valueText: telemetry.ramKnown && telemetry.ramFraction != null
                    ? '${(telemetry.ramFraction! * 100).round()}%'
                    : '—',
                subText: telemetry.ramKnown
                    ? '${_formatBytes(telemetry.ramUsedBytes)} / ${_formatBytes(telemetry.ramTotalBytes)}'
                    : '未采样',
                fraction: telemetry.ramKnown ? telemetry.ramFraction : null,
                barColor: theme.statusRunning,
              ),
              _TelemetrySlot(
                key: const ValueKey('telemetry_storage_slot'),
                label: '存储空间',
                valueText:
                    telemetry.storageKnown && telemetry.storageFraction != null
                    ? '${(telemetry.storageFraction! * 100).round()}%'
                    : '—',
                subText: telemetry.storageKnown
                    ? '${_formatBytes(telemetry.storageUsedBytes)} / ${_formatBytes(telemetry.storageTotalBytes)}'
                    : '未采样',
                fraction: telemetry.storageKnown
                    ? telemetry.storageFraction
                    : null,
                barColor: theme.accent,
              ),
            ];

            if (stackVertically) {
              return Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  slots[0],
                  Divider(height: 16, color: theme.divider),
                  slots[1],
                  Divider(height: 16, color: theme.divider),
                  slots[2],
                ],
              );
            }

            return Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(child: slots[0]),
                const SizedBox(width: 12),
                Expanded(child: slots[1]),
                const SizedBox(width: 12),
                Expanded(child: slots[2]),
              ],
            );
          },
        ),
      ),
    );
  }

  static String _formatBytes(int bytes) {
    if (bytes <= 0) return '0 B';
    const gib = 1024 * 1024 * 1024;
    const mib = 1024 * 1024;
    if (bytes >= gib) {
      return '${(bytes / gib).toStringAsFixed(1)}G';
    }
    return '${(bytes / mib).round()}M';
  }
}

class _TelemetrySlot extends StatelessWidget {
  const _TelemetrySlot({
    super.key,
    required this.label,
    required this.valueText,
    required this.subText,
    required this.fraction,
    required this.barColor,
  });

  final String label;
  final String valueText;
  final String subText;
  final double? fraction;
  final Color barColor;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      label: '$label $valueText $subText',
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(
            label,
            style: Theme.of(context).textTheme.labelSmall
                ?.copyWith(color: theme.textDim, fontWeight: FontWeight.w600),
            softWrap: true,
          ),
          const SizedBox(height: 4),
          Text(
            valueText,
            style: Theme.of(context).textTheme.titleMedium?.copyWith(
              color: theme.text,
              fontWeight: FontWeight.w700,
              fontFeatures: const [FontFeature.tabularFigures()],
            ),
            softWrap: true,
          ),
          const SizedBox(height: 2),
          Text(
            subText,
            style: Theme.of(context).textTheme.bodySmall?.copyWith(
              color: theme.textDim,
              fontSize: 11,
              fontFeatures: const [FontFeature.tabularFigures()],
            ),
            softWrap: true,
          ),
          const SizedBox(height: 8),
          _SegmentedOpticalBar(
            fraction: fraction,
            activeColor: barColor,
            trackColor: theme.surfaceRaised,
          ),
        ],
      ),
    );
  }
}

class _SegmentedOpticalBar extends StatelessWidget {
  const _SegmentedOpticalBar({
    required this.fraction,
    required this.activeColor,
    required this.trackColor,
  });

  final double? fraction;
  final Color activeColor;
  final Color trackColor;

  @override
  Widget build(BuildContext context) {
    const segments = 10;
    final filled = fraction == null
        ? 0
        : (fraction!.clamp(0.0, 1.0) * segments).round();
    return Row(
      children: List.generate(segments, (index) {
        final isFilled = fraction != null && index < filled;
        return Expanded(
          child: Container(
            height: 4,
            margin: EdgeInsets.only(right: index == segments - 1 ? 0 : 2.5),
            decoration: BoxDecoration(
              color: isFilled ? activeColor : trackColor,
              borderRadius: BorderRadius.circular(2),
            ),
          ),
        );
      }),
    );
  }
}
