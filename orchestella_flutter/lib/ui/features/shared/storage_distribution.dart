import 'dart:math' as math;

import 'package:flutter/widgets.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../core/glass/optical_glass_host.dart';
import '../../core/theme/optical_tokens.dart';

typedef StoragePart = ({String label, int bytes});

String capacityText(int bytes) {
  const gib = 1 << 30;
  const mib = 1 << 20;
  if (bytes == 0) return '0 B';
  if (bytes < mib) return '<1 MB';
  return bytes >= gib
      ? '${(bytes / gib).toStringAsFixed(1)} GB'
      : '${(bytes / mib).round()} MB';
}

/// The denominator is always the sum of a single source. Never mix sparse
/// virtual disk capacity and occupied filesystem bytes in one graphic.
class StorageDistribution extends StatelessWidget {
  const StorageDistribution({super.key, required this.parts});
  final List<StoragePart> parts;

  static const _tints = [
    Color(0xff4989ee),
    Color(0xff3dca90),
    Color(0xffdc9c42),
    Color(0xffae71e8),
  ];

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final total = parts.fold<int>(0, (sum, p) => sum + p.bytes);
    if (total <= 0 || parts.any((p) => p.bytes < 0)) {
      return const SizedBox.shrink();
    }
    final colors = [
      for (final (i, _) in parts.indexed)
        Color.lerp(_tints[i % _tints.length], theme.signal, .10)!,
    ];
    final glass = OrchestellaGlassHost.admitsFrost(context);
    final frost = OrchestellaGlassHost.usesFrost(context);
    final scale = MediaQuery.textScalerOf(context).scale(12) / 12;
    final visible = parts.indexed.where((p) => p.$2.bytes > 0).toList();
    final text = TextStyle(
      fontSize: 12,
      fontWeight: FontWeight.w600,
      color: theme.canvasInk(theme.text),
      fontFeatures: const [FontFeature.tabularFigures()],
      locale: OpticalThemeData.uiLocale,
      leadingDistribution: TextLeadingDistribution.even,
    );
    // Round cumulative boundaries so displayed shares always add up to 100.
    var sum = 0;
    final shares = <int>[];
    for (final p in parts) {
      final start = (sum * 100 / total).round();
      sum += p.bytes;
      shares.add((sum * 100 / total).round() - start);
    }
    String percent(int index) => '${shares[index]}%';
    return Semantics(
      label: [
        for (final (i, p) in parts.indexed)
          '${p.label} ${capacityText(p.bytes)}，${percent(i)}',
      ].join('，'),
      excludeSemantics: true,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          SizedBox(
            height: math.max(38, scale * 26),
            child: prism.LiquidGlassGroup(
              child: Row(
                spacing: 4,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  for (final (i, part) in visible)
                    Expanded(
                      flex: part.bytes,
                      child: LayoutBuilder(
                        builder: (context, box) {
                          final radius = BorderRadiusDirectional.horizontal(
                            start: Radius.circular(
                              i == visible.first.$1 ? 14 : 5,
                            ),
                            end: Radius.circular(
                              i == visible.last.$1 ? 14 : 5,
                            ),
                          ).resolve(Directionality.of(context));
                          final color = colors[i];
                          final fill = Color.lerp(
                            color,
                            const Color(0xff090b18),
                            .47,
                          )!;
                          final label = Center(
                            child: box.maxWidth < 35 * scale
                                ? null
                                : Text(
                                    box.maxWidth > 96 * scale
                                        ? '${part.label}  ${percent(i)}'
                                        : percent(i),
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                    style: text.copyWith(
                                      color: const Color(0xffffffff),
                                    ),
                                  ),
                          );
                          if (!glass || box.maxWidth < 12) {
                            return DecoratedBox(
                              decoration: BoxDecoration(
                                color: fill,
                                borderRadius: radius,
                              ),
                              child: label,
                            );
                          }
                          return prism.LiquidGlass(
                            borderRadius: radius,
                            style: frost
                                ? frostedStyle(
                                    theme,
                                    tint: fill.withValues(alpha: .94),
                                  )
                                : prism.LiquidGlassStyle(
                                    tint: fill.withValues(alpha: .87),
                                    refraction: 18,
                                    bevel: 8,
                                    rim: .56,
                                    rimTail: .22,
                                    saturation: 1.4,
                                  ),
                            shadows: [
                              BoxShadow(
                                color: color.withValues(alpha: .15),
                                blurRadius: 9,
                              ),
                            ],
                            child: label,
                          );
                        },
                      ),
                    ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 7),
          Wrap(
            alignment: WrapAlignment.spaceBetween,
            runSpacing: 5,
            spacing: 10,
            children: [
              for (final (index, p) in parts.indexed)
                Row(
                  mainAxisSize: MainAxisSize.min,
                  spacing: 5,
                  children: [
                    DecoratedBox(
                      decoration: BoxDecoration(
                        color: colors[index],
                        shape: BoxShape.circle,
                      ),
                      child: const SizedBox.square(dimension: 7),
                    ),
                    Flexible(
                      child: Text(
                        '${p.label}  ${capacityText(p.bytes)}',
                        style: text,
                      ),
                    ),
                  ],
                ),
            ],
          ),
        ],
      ),
    );
  }
}
