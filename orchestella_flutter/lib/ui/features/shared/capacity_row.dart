import 'package:material_ui/material_ui.dart';

import '../../core/icons/orchestella_icons.dart';
import '../../core/surfaces/optical_dial.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';

/// One scale for resources in the session, hardware, image and disk views.
/// Whole units are discrete. A continuous rail is reserved for byte ratios.
class CapacityRow extends StatelessWidget {
  const CapacityRow({
    super.key,
    required this.asset,
    required this.label,
    required this.value,
    required this.detail,
    this.fraction,
    this.units,
    this.hero = false,
    this.semanticLabel,
  }) : assert(fraction == null || units == null);

  final String asset;
  final String label;
  final String value;
  final String detail;
  final double? fraction;
  final UnitLightGrid? units;
  final bool hero;
  final String? semanticLabel;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final type = Theme.of(context).textTheme;
    Color ink(Color c) => OpticalSurfaceCard.inkOnCard(context, c, hero: hero);
    final muted = ink(theme.textDim);
    final accent = theme.telemetryGlow;
    final scale = MediaQuery.textScalerOf(context).scale(14) / 14;
    final caption = Row(
      mainAxisSize: MainAxisSize.min,
      spacing: 8,
      children: [
        OrchestellaIcon(asset, size: 18, color: muted),
        Flexible(
          child: Text(
            label,
            style: type.bodyMedium?.copyWith(
              color: theme.text,
              fontWeight: FontWeight.w500,
              fontSize: 14,
            ),
          ),
        ),
      ],
    );
    const digits = [FontFeature.tabularFigures()];
    final number = Text(
      value,
      textDirection: TextDirection.ltr,
      textAlign: TextAlign.end,
      style: type.titleMedium?.copyWith(
        color: theme.text,
        fontFeatures: digits,
        height: 1.25,
        fontSize: 17,
        fontWeight: FontWeight.w600,
      ),
    );
    final annotation = Text(
      detail,
      style: type.bodySmall?.copyWith(
        color: muted,
        fontFeatures: digits,
        height: 1.3,
      ),
    );
    final ratio = fraction;
    return Semantics(
      label: semanticLabel ?? '$label，$detail，$value',
      excludeSemantics: true,
      child: LayoutBuilder(
        builder: (context, box) {
          final compact = box.maxWidth < 280 * scale;
          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              if (compact) ...[
                Wrap(
                  alignment: WrapAlignment.spaceBetween,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  spacing: 8,
                  runSpacing: 4,
                  children: [caption, if (value.isNotEmpty) number],
                ),
                if (detail.isNotEmpty) ...[
                  const SizedBox(height: 4),
                  annotation,
                ],
              ] else
                Row(
                  spacing: 8,
                  children: [
                    caption,
                    Expanded(
                      child: Align(
                        alignment: AlignmentDirectional.centerEnd,
                        child: annotation,
                      ),
                    ),
                    if (value.isNotEmpty) number,
                  ],
                ),
              const SizedBox(height: 6),
              // Never paint a missing reading as zero; retain the same row height
              // to avoid shifting the next action when data becomes available.
              if (units case final UnitLightGrid grid)
                grid
              else if (ratio == null || !ratio.isFinite)
                const SizedBox(height: 6)
              else
                OpticalMeter(label: label, fraction: ratio, color: accent),
            ],
          );
        },
      ),
    );
  }
}

/// One fixed-size square per item. A lit square means one cached image or
/// one assigned/recommended core, never a percentage or CPU load.
class UnitLightGrid extends StatelessWidget {
  const UnitLightGrid.cores({
    super.key,
    required this.count,
    required this.assigned,
    this.compact = false,
  }) : _keyPrefix = 'cpu_core_';

  const UnitLightGrid.images({
    super.key,
    required this.count,
    required int cached,
  }) : assigned = cached,
       compact = false,
       _keyPrefix = 'catalog_image_';

  final String _keyPrefix;
  final int count;
  final int? assigned;
  final bool compact;

  @override
  Widget build(BuildContext context) {
    if (count <= 0 || count > 512) return const SizedBox.shrink();
    final theme = OpticalTheme.of(context);
    final plain = OpticalTheme.plainSurfacesOf(context);
    final color = theme.telemetryGlow;
    final lit = BoxDecoration(
      color: color,
      borderRadius: BorderRadius.circular(2.5),
      boxShadow: plain
          ? null
          : [BoxShadow(color: color.withValues(alpha: .36), blurRadius: 6)],
    );
    final idle = BoxDecoration(
      color: theme.text.withValues(alpha: plain ? .28 : .14),
      borderRadius: BorderRadius.circular(2.5),
    );
    final cells = Wrap(
      spacing: 5,
      runSpacing: 5,
      alignment: compact ? WrapAlignment.center : WrapAlignment.start,
      children: [
        for (var i = 0; i < count; i++)
          DecoratedBox(
            key: ValueKey('$_keyPrefix$i'),
            decoration: i < (assigned ?? count) ? lit : idle,
            child: const SizedBox.square(dimension: 10),
          ),
      ],
    );
    if (!compact) return cells;
    return FittedBox(
      fit: BoxFit.scaleDown,
      child: SizedBox(width: count > 16 ? 115 : 55, child: cells),
    );
  }
}
