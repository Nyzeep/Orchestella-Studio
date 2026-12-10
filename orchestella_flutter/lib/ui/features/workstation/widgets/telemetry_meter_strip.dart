import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/icons/orchestella_icon_assets.g.dart';
import '../../../core/icons/orchestella_icons.dart';
import '../../../core/surfaces/optical_surface_card.dart';
import '../../../core/theme/optical_tokens.dart';

/// Precision horizontal telemetry instrument band combining Orchestella
/// `after-v2` (12-segment micro-capsule LED bars + circular storage gauge)
/// with `Ref-01/06/07/08` un-boxed tabular rhythm & hairline dividers.
///
/// Explicitly renders unknown telemetry as `—` (`未采样`), never fabricating `0%`.
class TelemetryMeterStrip extends StatelessWidget {
  const TelemetryMeterStrip({super.key, required this.telemetry});

  final TelemetrySnapshot telemetry;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final anyKnown =
        telemetry.cpuKnown || telemetry.ramKnown || telemetry.storageKnown;

    return OpticalSurfaceCard(
      key: const ValueKey('telemetry_meter_strip'),
      borderRadius: theme.cornerRadius - 2,
      hasBackdropArtwork: theme.hasWallpaper,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 14),
      child: LayoutBuilder(
        builder: (context, constraints) {
          final textScale = MediaQuery.textScalerOf(context).scale(1.0);
          final stackVertically =
              constraints.maxWidth < 300 ||
              (constraints.maxWidth < 360 && textScale >= 1.5);

          final cpuSlot = _TelemetrySlot(
            key: const ValueKey('telemetry_cpu_slot'),
            iconAsset: OrchestellaIconAssets.icSymBolt,
            label: 'CPU 配额',
            valueText: telemetry.cpuKnown
                ? '${telemetry.cpuAllocatedCores}/${telemetry.cpuHostCores} 核'
                : '—',
            subText: telemetry.cpuKnown ? '已分配核心' : '未采样',
            fraction: telemetry.cpuKnown ? telemetry.cpuFraction : null,
            barColor: theme.primary,
          );
          final ramSlot = _TelemetrySlot(
            key: const ValueKey('telemetry_ram_slot'),
            iconAsset: OrchestellaIconAssets.icSymMemory,
            label: '宿主内存',
            valueText: telemetry.ramKnown && telemetry.ramFraction != null
                ? '${(telemetry.ramFraction! * 100).round()}%'
                : '—',
            subText: telemetry.ramKnown
                ? '${_formatBytes(telemetry.ramUsedBytes)} / ${_formatBytes(telemetry.ramTotalBytes)}'
                : '未采样',
            fraction: telemetry.ramKnown ? telemetry.ramFraction : null,
            barColor: theme.accent,
          );
          final storageSlot = _TelemetrySlot(
            key: const ValueKey('telemetry_storage_slot'),
            iconAsset: OrchestellaIconAssets.icSymStorage,
            label: '存储空间',
            valueText:
                telemetry.storageKnown && telemetry.storageFraction != null
                ? '${(telemetry.storageFraction! * 100).round()}%'
                : '—',
            subText: telemetry.storageKnown
                ? '${_formatBytes(telemetry.storageUsedBytes)} / ${_formatBytes(telemetry.storageTotalBytes)}'
                : '未采样',
            fraction: telemetry.storageKnown ? telemetry.storageFraction : null,
            barColor: theme.primary,
            trailingRing: !stackVertically && telemetry.storageKnown
                ? _CompactStorageRing(
                    fraction: telemetry.storageFraction ?? 0.0,
                    activeColor: theme.primary,
                    trackColor: theme.surfaceRaised,
                  )
                : null,
          );

          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      '系统遥测',
                      style: Theme.of(context).textTheme.labelMedium?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                  ),
                  Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 8,
                      vertical: 2,
                    ),
                    decoration: BoxDecoration(
                      color: theme.surfaceRaised,
                      borderRadius: BorderRadius.circular(999),
                    ),
                    child: Text(
                      anyKnown ? '每 3 秒采样' : '等待采样',
                      style: Theme.of(context).textTheme.labelSmall?.copyWith(
                        color: OpticalThemeData.legibleOn(
                          theme.textDim,
                          theme.surfaceRaised,
                        ),
                        fontSize: 10.5,
                        fontFeatures: const [FontFeature.tabularFigures()],
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 12),
              if (stackVertically) ...[
                cpuSlot,
                Divider(height: 16, thickness: 1, color: theme.divider),
                ramSlot,
                Divider(height: 16, thickness: 1, color: theme.divider),
                storageSlot,
              ] else
                IntrinsicHeight(
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Expanded(child: cpuSlot),
                      VerticalDivider(
                        width: 18,
                        thickness: 1,
                        color: theme.divider,
                      ),
                      Expanded(child: ramSlot),
                      VerticalDivider(
                        width: 18,
                        thickness: 1,
                        color: theme.divider,
                      ),
                      Expanded(child: storageSlot),
                    ],
                  ),
                ),
            ],
          );
        },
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
    required this.iconAsset,
    required this.label,
    required this.valueText,
    required this.subText,
    required this.fraction,
    required this.barColor,
    this.trailingRing,
  });

  final String iconAsset;
  final String label;
  final String valueText;
  final String subText;
  final double? fraction;
  final Color barColor;
  final Widget? trailingRing;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      excludeSemantics: true,
      label: '$label $valueText $subText',
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Row(
            children: [
              OrchestellaIcon(iconAsset, size: 13, color: barColor),
              const SizedBox(width: 4),
              Expanded(
                child: Text(
                  label,
                  style: Theme.of(context).textTheme.labelSmall?.copyWith(
                    color: OpticalSurfaceCard.inkOnCard(context, theme.textDim),
                    fontWeight: FontWeight.w600,
                  ),
                  softWrap: true,
                ),
              ),
            ],
          ),
          const SizedBox(height: 6),
          Row(
            crossAxisAlignment: CrossAxisAlignment.center,
            children: [
              Expanded(
                child: Text(
                  valueText,
                  style: Theme.of(context).textTheme.titleMedium?.copyWith(
                    color: theme.text,
                    fontWeight: FontWeight.w700,
                    fontSize: 18,
                    letterSpacing: -0.3,
                    fontFeatures: const [FontFeature.tabularFigures()],
                  ),
                  softWrap: true,
                ),
              ),
              if (trailingRing != null) ...[
                const SizedBox(width: 4),
                trailingRing!,
              ],
            ],
          ),
          const SizedBox(height: 2),
          Text(
            subText,
            style: Theme.of(context).textTheme.bodySmall?.copyWith(
              color: OpticalSurfaceCard.inkOnCard(context, theme.textDim),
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
    final exactFill = fraction == null
        ? 0.0
        : fraction!.clamp(0.0, 1.0) * segments;
    final fullCells = exactFill.floor();
    final partial = exactFill - fullCells;

    return Row(
      children: List.generate(segments, (index) {
        final Color cellColor;
        if (fraction == null) {
          cellColor = trackColor;
        } else if (index < fullCells) {
          cellColor = activeColor;
        } else if (index == fullCells && partial >= 0.15) {
          cellColor = Color.lerp(
            trackColor,
            activeColor,
            partial.clamp(0.28, 1.0),
          )!;
        } else {
          cellColor = trackColor;
        }
        return Expanded(
          child: Container(
            height: 4.5,
            margin: EdgeInsets.only(right: index == segments - 1 ? 0 : 2.5),
            decoration: BoxDecoration(
              color: cellColor,
              borderRadius: BorderRadius.circular(3),
            ),
          ),
        );
      }),
    );
  }
}

class _CompactStorageRing extends StatelessWidget {
  const _CompactStorageRing({
    required this.fraction,
    required this.activeColor,
    required this.trackColor,
  });

  final double fraction;
  final Color activeColor;
  final Color trackColor;

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      width: 26,
      height: 26,
      child: CustomPaint(
        painter: _RingGaugePainter(
          fraction: fraction.clamp(0.0, 1.0),
          activeColor: activeColor,
          trackColor: trackColor,
        ),
      ),
    );
  }
}

class _RingGaugePainter extends CustomPainter {
  const _RingGaugePainter({
    required this.fraction,
    required this.activeColor,
    required this.trackColor,
  });

  final double fraction;
  final Color activeColor;
  final Color trackColor;

  @override
  void paint(Canvas canvas, Size size) {
    final center = Offset(size.width / 2, size.height / 2);
    final radius = math.min(size.width, size.height) / 2 - 2.2;
    const stroke = 3.2;

    canvas.drawCircle(
      center,
      radius,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = stroke
        ..color = trackColor,
    );

    if (fraction > 0.005) {
      canvas.drawArc(
        Rect.fromCircle(center: center, radius: radius),
        -math.pi / 2,
        math.pi * 2 * fraction,
        false,
        Paint()
          ..style = PaintingStyle.stroke
          ..strokeWidth = stroke
          ..strokeCap = StrokeCap.round
          ..color = activeColor,
      );
    }
  }

  @override
  bool shouldRepaint(covariant _RingGaugePainter oldDelegate) =>
      oldDelegate.fraction != fraction ||
      oldDelegate.activeColor != activeColor ||
      oldDelegate.trackColor != trackColor;
}
