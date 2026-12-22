import 'dart:math' as math;

import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/glass/traveling_glass_tabs.dart';
import '../../../core/surfaces/optical_dial.dart';
import '../../../core/theme/optical_tokens.dart';
import '../../shared/storage_distribution.dart';
import '../workstation_view_model.dart';

double? resourceUsage(TelemetrySnapshot? t, {required bool memory}) {
  if (t == null) return null;
  final (known, used, total) = memory
      ? (t.ramKnown, t.ramUsedBytes, t.ramTotalBytes)
      : (t.storageKnown, t.storageUsedBytes, t.storageTotalBytes);
  if (!known || total <= 0 || used < 0 || used > total) return null;
  return used / total;
}

enum ResourceKind { cpu, memory, storage }

class ResourceActivity extends StatefulWidget {
  const ResourceActivity({
    super.key,
    required this.current,
    required this.history,
    this.selection,
    this.onSelect,
  });
  final ResourceKind? selection;
  final ValueChanged<ResourceKind>? onSelect;
  final TelemetrySnapshot current;
  final List<TelemetrySnapshot?> history;

  @override
  State<ResourceActivity> createState() => _ResourceActivityState();
}

class _ResourceActivityState extends State<ResourceActivity> {
  // One small rhythm step between a control and its plot; a full step
  // between two different readings. Keep the plots themselves compact.
  static const _plotGap = 12.0;
  static const _sectionGap = 16.0;
  bool? _memory;
  bool _timeline = false;

  @override
  Widget build(BuildContext context) {
    final t = widget.current;
    final theme = OpticalTheme.of(context);
    final type = Theme.of(context).textTheme;
    final detail =
        widget.selection == ResourceKind.memory ||
        widget.selection == ResourceKind.storage;
    final memory = detail
        ? widget.selection == ResourceKind.memory
        : _memory ?? (t.ramKnown || !t.storageKnown);
    final name = memory ? '内存' : '存储';
    final current = resourceUsage(t, memory: memory);
    final total = memory ? t.ramTotalBytes : t.storageTotalBytes;
    final used = memory ? t.ramUsedBytes : t.storageUsedBytes;
    final samples = widget.history
        .map((s) => resourceUsage(s, memory: memory))
        .toList();
    final recent = samples.skip(math.max(0, samples.length - 24)).toList();
    final read = recent.whereType<double>();
    final peak = read.isEmpty ? null : read.reduce(math.max);
    final low = read.isEmpty ? null : read.reduce(math.min);
    final ink = theme.canvasInk(theme.textDim);
    final accent = theme.utilization(current ?? 0);
    final active = current == null ? '—' : capacityText(used);
    final free = current == null ? '—' : capacityText(total - used);
    String rate(double value) => '${(value * 100).toStringAsFixed(1)}%';
    final most = peak == null ? '—' : rate(peak);
    final range = low != null && peak != null && peak - low >= .001;
    final scale = range ? '${rate(low)} – $most' : '峰值 $most';
    final count = samples.whereType<double>().length;
    final tileText = _timeline
        ? '每格 3 秒 · $count 次采样'
        : current == null
        ? '尚无读数'
        : '每格约 ${capacityText(total ~/ ResourceHistory.limit)}';
    final meaning = _timeline ? '越亮占用越高' : '亮格为已用';
    final label = type.bodySmall?.copyWith(color: ink);
    final value = type.titleMedium?.copyWith(
      fontSize: 16,
      fontWeight: FontWeight.w700,
    );
    Widget metric(String caption, String reading, {bool end = false}) => Column(
      crossAxisAlignment: end
          ? CrossAxisAlignment.end
          : CrossAxisAlignment.start,
      children: [
        Text(caption, style: label),
        Text(reading, style: value),
      ],
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _ChartHeader(
          title: '$name占用',
          options: const ['内存', '存储'],
          index: memory ? 0 : 1,
          select: (i) {
            if (detail) {
              widget.onSelect?.call(
                i == 0 ? ResourceKind.memory : ResourceKind.storage,
              );
            } else {
              setState(() => _memory = i == 0);
            }
          },
        ),
        const SizedBox(height: _plotGap),
        Row(
          crossAxisAlignment: CrossAxisAlignment.end,
          spacing: 10,
          children: [
            Expanded(
              flex: 3,
              child: detail
                  ? metric('最低', low == null ? '—' : rate(low))
                  : metric('已用', active),
            ),
            Expanded(
              flex: 5,
              child: Semantics(
                label: '最近 72 秒$name占用，${read.length} 个有效样本，峰值 $most',
                image: true,
                child: RepaintBoundary(
                  child: CustomPaint(
                    key: const ValueKey('resource_bars'),
                    size: const Size(double.infinity, 48),
                    painter: _ActivityPainter(
                      samples: recent,
                      ink: theme.text,
                      tint: theme.telemetryGlow,
                      bars: true,
                      glow: !OpticalTheme.plainSurfacesOf(context),
                    ),
                  ),
                ),
              ),
            ),
            Expanded(
              flex: 3,
              child: detail
                  ? metric('峰值', most, end: true)
                  : metric('可用', free, end: true),
            ),
          ],
        ),
        if (!detail && current != null) ...[
          const SizedBox(height: 10),
          OpticalMeter(label: '$name已用比例', fraction: current, color: accent),
        ],
        const SizedBox(height: 6),
        Wrap(
          alignment: WrapAlignment.spaceBetween,
          spacing: 8,
          runSpacing: 4,
          children: [
            Text('近 72 秒 · 每 3 秒采样', style: label),
            Text(detail ? '${read.length} 次采样' : scale, style: label),
          ],
        ),
        const SizedBox(height: _sectionGap),
        _ChartHeader(
          title: '$name点阵',
          options: const ['容量', '历史'],
          index: _timeline ? 1 : 0,
          select: (i) => setState(() => _timeline = i == 1),
        ),
        const SizedBox(height: _plotGap),
        Semantics(
          image: true,
          label:
              '$name点阵，$tileText，$meaning，${_timeline ? '从左到右，每列从上到下，空格表示没有采样' : '已用 $active'}',
          child: LayoutBuilder(
            builder: (context, box) => RepaintBoundary(
              child: CustomPaint(
                key: const ValueKey('resource_matrix'),
                size: Size(
                  box.maxWidth,
                  (box.maxWidth * 7 / 32).clamp(54, 106),
                ),
                painter: _ActivityPainter(
                  ink: theme.text,
                  tint: theme.telemetryGlow,
                  samples: _timeline ? samples : const [],
                  capacity: _timeline ? null : current,
                ),
              ),
            ),
          ),
        ),
        const SizedBox(height: 6),
        Wrap(
          alignment: WrapAlignment.spaceBetween,
          spacing: 8,
          runSpacing: 4,
          children: [
            Text(tileText, style: label),
            Text(meaning, style: label),
          ],
        ),
      ],
    );
  }
}

class _ChartHeader extends StatelessWidget {
  const _ChartHeader({
    required this.title,
    required this.options,
    required this.index,
    required this.select,
  });

  final String title;
  final List<String> options;
  final int index;
  final ValueChanged<int> select;

  @override
  Widget build(BuildContext context) {
    final text = Theme.of(context).textTheme;
    return Wrap(
      alignment: WrapAlignment.spaceBetween,
      crossAxisAlignment: WrapCrossAlignment.center,
      spacing: 8,
      runSpacing: 8,
      children: [
        Semantics(header: true, child: Text(title, style: text.titleMedium)),
        SizedBox(
          width: (MediaQuery.textScalerOf(context).scale(13) * 4 + 62).clamp(
            114,
            190,
          ),
          child: TravelingGlassTabs(
            key: ValueKey(
              options.first == '内存'
                  ? 'resource_kind_tabs'
                  : 'resource_history_tabs',
            ),
            labels: options,
            selectedIndex: index,
            onSelected: select,
            compact: true,
          ),
        ),
      ],
    );
  }
}

/// Select a complete column-major grid without stretching historical samples.
@visibleForTesting
class MemoryDotGrid {
  MemoryDotGrid(Size size) {
    var best = 0.0;
    for (final count in const [7, 8, 4, 14, 2, 16]) {
      if (ResourceHistory.limit % count != 0) continue;
      final step = math.min(
        size.width / (ResourceHistory.limit ~/ count),
        size.height / count,
      );
      if (step > best) {
        rows = count;
        best = step;
      }
    }
    pitch = best;
    origin = Offset(
      (size.width - columns * pitch) / 2,
      (size.height - rows * pitch) / 2,
    );
  }
  late final Offset origin;
  late final double pitch;
  int rows = 7;
  int get columns => ResourceHistory.limit ~/ rows;

  Rect cell(int i) => Rect.fromLTWH(
    origin.dx + (i ~/ rows + .105) * pitch,
    origin.dy + (i % rows + .105) * pitch,
    pitch * .79,
    pitch * .79,
  );
}

/// An unsampled interval stays empty after backgrounding the app.
class _ActivityPainter extends CustomPainter {
  const _ActivityPainter({
    required this.samples,
    required this.ink,
    required this.tint,
    this.capacity,
    this.bars = false,
    this.glow = false,
  });
  final List<double?> samples;
  final Color ink, tint;
  final double? capacity;
  final bool bars, glow;

  @override
  void paint(Canvas canvas, Size size) {
    if (size.isEmpty) return;
    final paint = Paint();
    if (bars) {
      // The labelled range is local to this sparkline. The meter below
      // and the rings always retain their absolute 0–100% scale.
      final live = samples.whereType<double>();
      final low = live.isEmpty ? 0.0 : live.reduce(math.min);
      final high = live.isEmpty ? 1.0 : live.reduce(math.max);
      final step = size.width / 24;
      final width = step * .72;
      final bounds = Offset.zero & size;
      final light = LinearGradient(
        begin: Alignment.bottomLeft,
        end: Alignment.topRight,
        colors: [tint.withValues(alpha: .35), ink],
      ).createShader(bounds);
      final path = Path();
      for (int i = 0; i < 24; i++) {
        final index = i - 24 + samples.length;
        final value = index < 0 ? null : samples[index];
        final normalized = value != null && high - low >= .001
            ? .08 + .92 * (value - low) / (high - low)
            : value;
        final h = normalized == null
            ? 2.0
            : math.max(1.0, normalized * size.height);
        final bar = RRect.fromRectAndRadius(
          Rect.fromLTWH(i * step, size.height - h, width, h),
          const Radius.circular(2),
        );
        if (value == null) {
          canvas.drawRRect(bar, paint..color = ink.withValues(alpha: .14));
        } else {
          path.addRRect(bar);
        }
      }
      if (glow) {
        canvas.drawPath(
          path,
          paint
            ..style = PaintingStyle.stroke
            ..strokeWidth = 2.6
            ..strokeJoin = StrokeJoin.round
            ..color = tint.withValues(alpha: .18),
        );
      }
      canvas.drawPath(
        path,
        paint
          ..style = PaintingStyle.fill
          ..color = const Color(0xffffffff)
          ..shader = light,
      );
      return;
    }
    final grid = MemoryDotGrid(size);
    final cellRect =
        grid.origin & Size(grid.pitch * grid.columns, grid.pitch * grid.rows);
    if (capacity != null) {
      final filled = capacity! * ResourceHistory.limit;
      final filledPath = Path();
      final emptyPath = Path();
      RRect? partialRRect;
      Color? partialColor;
      for (var i = 0; i < ResourceHistory.limit; i++) {
        final v = (filled - i).clamp(0.0, 1.0);
        final x = i ~/ grid.rows;
        final cell = grid.cell(i);
        final rrect = RRect.fromRectAndRadius(
          cell,
          Radius.circular(cell.shortestSide * .19),
        );
        if (v >= 0.999) {
          filledPath.addRRect(rrect);
        } else if (v <= 0.001) {
          emptyPath.addRRect(rrect);
        } else {
          partialRRect = rrect;
          partialColor = Color.lerp(
            tint,
            ink,
            .5 + .5 * x / (grid.columns - 1),
          )!.withValues(alpha: .15 + .78 * v);
        }
      }
      final gradStart = Color.lerp(tint, ink, .5)!;
      final emptyGradient = LinearGradient(
        begin: Alignment.centerLeft,
        end: Alignment.centerRight,
        colors: [gradStart.withValues(alpha: .15), ink.withValues(alpha: .15)],
      ).createShader(cellRect);
      canvas.drawPath(emptyPath, paint..shader = emptyGradient);
      final filledGradient = LinearGradient(
        begin: Alignment.centerLeft,
        end: Alignment.centerRight,
        colors: [gradStart.withValues(alpha: .93), ink.withValues(alpha: .93)],
      ).createShader(cellRect);
      canvas.drawPath(filledPath, paint..shader = filledGradient);
      if (partialRRect != null && partialColor != null) {
        canvas.drawRRect(
          partialRRect,
          paint
            ..shader = null
            ..color = partialColor,
        );
      }
      return;
    }
    final points = samples.whereType<double>();
    final floor = points.isEmpty ? 0.0 : points.reduce(math.min);
    final span = points.isEmpty ? 0.0 : points.reduce(math.max) - floor;
    final emptyPath = Path();
    for (var i = 0; i < ResourceHistory.limit; i++) {
      final pos = i - ResourceHistory.limit + samples.length;
      final v = pos < 0 ? null : samples[pos];
      final x = i ~/ grid.rows;
      final cell = grid.cell(i);
      final rrect = RRect.fromRectAndRadius(
        cell,
        Radius.circular(cell.shortestSide * .19),
      );
      if (v == null) {
        emptyPath.addRRect(rrect);
        continue;
      }
      final intensity = span >= .001 ? .15 + .85 * (v - floor) / span : v;
      paint.color = Color.lerp(
        tint,
        ink,
        .5 + .5 * x / (grid.columns - 1),
      )!.withValues(alpha: .15 + .78 * intensity);
      canvas.drawRRect(rrect, paint);
    }
    canvas.drawPath(emptyPath, paint..color = ink.withValues(alpha: .085));
  }

  @override
  bool shouldRepaint(_ActivityPainter old) =>
      tint != old.tint ||
      ink != old.ink ||
      capacity != old.capacity ||
      glow != old.glow ||
      bars != old.bars ||
      !listEquals(samples, old.samples);
}
