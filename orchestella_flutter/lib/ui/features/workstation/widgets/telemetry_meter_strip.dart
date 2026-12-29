import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/glass/prism_controls.dart';
import '../../../core/surfaces/equal_height_row.dart';
import '../../../core/surfaces/optical_dial.dart';
import '../../../core/surfaces/optical_surface_card.dart';
import '../../../core/theme/optical_tokens.dart';
import '../../shared/capacity_row.dart';
import '../../shared/storage_distribution.dart';
import 'resource_activity.dart';

class TelemetryMeterStrip extends StatelessWidget {
  const TelemetryMeterStrip({
    super.key,
    required this.telemetry,
    this.instanceName,
    this.selection,
    this.onSelect,
    this.showStorageDistribution = true,
    this.storageOnly = false,
    this.showStorageDial = true,
    this.besideSession = false,
  });

  final TelemetrySnapshot telemetry;
  final String? instanceName;
  final ResourceKind? selection;
  final ValueChanged<ResourceKind?>? onSelect;
  final bool showStorageDistribution;
  final bool storageOnly;
  final bool showStorageDial;
  final bool besideSession;

  static double minimumRowWidth(BuildContext context) =>
      280 * MediaQuery.textScalerOf(context).scale(12) / 12;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final type = Theme.of(context).textTheme;
    final t = telemetry;
    final cores = t.cpuHostCores > 0 && t.cpuHostCores <= 512
        ? t.cpuHostCores
        : 0;
    final cpu = t.cpuKnown && cores > 0 && t.cpuAllocatedCores >= 0
        ? (t.cpuAllocatedCores / cores).clamp(0.0, 1.0)
        : null;
    final memory = resourceUsage(t, memory: true);
    final storage = resourceUsage(t, memory: false);
    // Dart DateTime covers 100 million days on either side of the epoch.
    final maxEpoch = const Duration(days: 100000000).inMilliseconds;
    final timestamp = t.sampledAtEpochMs > 0 && t.sampledAtEpochMs <= maxEpoch
        ? DateTime.fromMillisecondsSinceEpoch(t.sampledAtEpochMs)
        : null;
    final time = timestamp == null
        ? '暂无采样时间'
        : '更新于 ${[timestamp.hour, timestamp.minute, timestamp.second].map((v) => v.toString().padLeft(2, '0')).join(':')}';
    final stats = [
      _Gauge(
        key: const ValueKey('telemetry_cpu_slot'),
        label: cpu == null && cores > 0 ? 'CPU 核心' : 'CPU 分配',
        onTap: () => onSelect?.call(ResourceKind.cpu),
        fraction: cpu,
        cores: cores,
        assigned: cpu != null ? t.cpuAllocatedCores : 0,
        detail: cpu != null
            ? '${t.cpuAllocatedCores} / $cores 核'
            : cores > 0
            ? '未分配'
            : '未采样',
        value: cores > 0 ? '$cores 核' : '—',
        color: theme.telemetryGlow,
        semantics: cpu == null
            ? 'CPU 核心，${cores > 0 ? '共 $cores 核，未分配' : '未采样'}'
            : 'CPU 分配，${instanceName ?? '当前实例'} ${t.cpuAllocatedCores} 核，宿主共 $cores 核，非实时负载，$time',
      ),
      _Gauge(
        key: const ValueKey('telemetry_ram_slot'),
        label: '内存已用',
        onTap: () => onSelect?.call(ResourceKind.memory),
        value: _percent(memory),
        detail: memory == null ? '未采样' : capacityText(t.ramTotalBytes),
        fraction: memory,
        color: theme.utilization(memory ?? 0),
        semantics: memory == null
            ? null
            : '宿主内存，已用 ${_percent(memory)}，${capacityText(t.ramUsedBytes)}，共 ${capacityText(t.ramTotalBytes)}，$time',
      ),
      _Gauge(
        key: const ValueKey('telemetry_storage_slot'),
        label: '存储已用',
        onTap: () => onSelect?.call(ResourceKind.storage),
        value: _percent(storage),
        detail: storage == null ? '未采样' : capacityText(t.storageTotalBytes),
        fraction: storage,
        color: theme.utilization(storage ?? 0),
        semantics: storage == null
            ? null
            : '存储空间，已用 ${_percent(storage)}，${capacityText(t.storageUsedBytes)}，总计 ${capacityText(t.storageTotalBytes)}，$time',
      ),
    ];
    final visible = [
      if (!storageOnly) ...stats.take(2),
      if (showStorageDial) stats.last,
    ];
    final key = ValueKey(
      storageOnly ? 'workstation_storage_section' : 'telemetry_meter_strip',
    );
    final gauges = LayoutBuilder(
      builder: (context, box) {
        if (box.maxWidth < minimumRowWidth(context)) {
          return Column(spacing: 12, children: visible);
        }
        return EqualHeightRow(spacing: 12, children: visible);
      },
    );
    if (besideSession && selection == null) {
      return Semantics(
        key: key,
        container: true,
        explicitChildNodes: true,
        label: '系统遥测',
        child: gauges,
      );
    }
    return Column(
      key: key,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: 8,
      children: [
        if (!storageOnly || selection != null)
          Wrap(
            alignment: WrapAlignment.spaceBetween,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              if (selection == null)
                Semantics(
                  header: true,
                  child: Text('系统遥测', style: type.titleMedium),
                )
              else
                prism.PressSurface(
                  key: const ValueKey('resource_overview'),
                  shape: prism.AppShape.full,
                  fill: Colors.transparent,
                  tapTarget: const Size.square(48),
                  onPressed: () => onSelect?.call(null),
                  child: ControlGlass(
                    child: Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 10,
                        vertical: 6,
                      ),
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        spacing: 3,
                        children: [
                          Icon(
                            Icons.chevron_left_rounded,
                            color: theme.text,
                            size: 18,
                          ),
                          Text('资源总览', style: type.labelLarge),
                        ],
                      ),
                    ),
                  ),
                ),
              if (selection != null)
                Text(
                  stats[selection!.index].fraction == null ? '等待采样' : time,
                  style: type.bodySmall?.copyWith(
                    color: theme.canvasInk(theme.textDim),
                  ),
                ),
            ],
          ),
        if (selection != null)
          _ReadingDetail(
            index: selection!.index,
            latest: t,
            instanceName: instanceName,
            gauge: stats[selection!.index],
          )
        else
          gauges,
        if (showStorageDistribution &&
            selection == ResourceKind.storage &&
            storage != null)
          RepaintBoundary(
            child: StorageDistribution(
              key: const ValueKey('host_storage_distribution'),
              parts: [
                (label: '已用', bytes: t.storageUsedBytes),
                (label: '可用', bytes: t.storageTotalBytes - t.storageUsedBytes),
              ],
            ),
          ),
      ],
    );
  }

  static String _percent(double? sample) =>
      sample == null ? '—' : '${(sample * 100).round()}%';
}

class _Gauge extends StatelessWidget {
  const _Gauge({
    super.key,
    required this.label,
    required this.onTap,
    required this.value,
    required this.detail,
    required this.fraction,
    required this.color,
    this.semantics,
    this.cores,
    this.assigned,
  });
  final String label, value, detail;
  final VoidCallback onTap;
  final String? semantics;
  final double? fraction;
  final Color color;
  final int? cores, assigned;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final type = Theme.of(context).textTheme;
    Widget title({bool centered = false}) => Text(
      label,
      textAlign: centered ? TextAlign.center : TextAlign.start,
      style: type.labelLarge?.copyWith(
        fontSize: 13,
        fontWeight: FontWeight.w600,
      ),
    );
    final pending = fraction == null;
    final scale = MediaQuery.textScalerOf(context).scale(15) / 15;
    final number = Text(
      value,
      textAlign: TextAlign.center,
      style: type.titleMedium?.copyWith(
        fontSize: fraction == null ? 19 : 15,
        fontWeight: FontWeight.w700,
      ),
    );
    final diameter = 66.0 * scale.clamp(1, 1.45);
    final coreGrid = cores != null && cores! > 0
        ? UnitLightGrid.cores(count: cores!, assigned: assigned, compact: true)
        : null;
    final dial = SizedBox.square(
      dimension: diameter,
      child: cores != null
          ? Center(child: coreGrid ?? number)
          : OpticalDial(
              fraction: fraction,
              color: color,
              track: theme.text.withValues(alpha: .115),
              child: SizedBox(
                width: 44 * scale.clamp(1, 1.45),
                child: FittedBox(fit: BoxFit.scaleDown, child: number),
              ),
            ),
    );
    return Semantics(
      label: semantics ?? '$label，$value，$detail',
      button: true,
      excludeSemantics: true,
      onTap: onTap,
      hint: '查看资源详情',
      child: prism.PressSurface(
        fill: Colors.transparent,
        shape: theme.roundedActionShape,
        onPressed: onTap,
        childFills: true,
        child: OpticalSurfaceCard(
          flat: true,
          padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 8),
          child: LayoutBuilder(
            builder: (context, box) {
              // Keep the 1.0x threshold (186dp) while expanding with textScale
              // so CJK labels never orphan-wrap next to the scaled dial.
              final horizontalMinWidth = diameter + 40 + 80 * scale;
              if (box.maxWidth > horizontalMinWidth) {
                return Row(
                  spacing: 12,
                  children: [
                    dial,
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          title(),
                          if (pending) Text(detail, style: type.bodySmall),
                        ],
                      ),
                    ),
                    Icon(
                      Icons.chevron_right_rounded,
                      color: theme.textDim,
                      size: 16,
                    ),
                  ],
                );
              }
              return Column(
                mainAxisAlignment: MainAxisAlignment.center,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  if (box.maxWidth < 24 + 56 * scale)
                    title(centered: true)
                  else
                    Row(
                      children: [
                        // Reserve equal space either side so the chevron
                        // doesn't pull the heading away from the dial axis.
                        const SizedBox(width: 12),
                        Expanded(child: title(centered: true)),
                        Icon(
                          Icons.chevron_right_rounded,
                          size: 12,
                          color: theme.textDim,
                        ),
                      ],
                    ),
                  const SizedBox(height: 4),
                  if (pending)
                    ConstrainedBox(
                      constraints: BoxConstraints(minHeight: diameter),
                      child: Column(
                        mainAxisAlignment: MainAxisAlignment.center,
                        children: [
                          coreGrid ?? number,
                          Text(
                            detail,
                            textAlign: TextAlign.center,
                            style: type.bodySmall,
                          ),
                        ],
                      ),
                    )
                  else
                    Center(child: dial),
                ],
              );
            },
          ),
        ),
      ),
    );
  }
}

class _ReadingDetail extends StatelessWidget {
  const _ReadingDetail({
    required this.index,
    required this.latest,
    required this.instanceName,
    required this.gauge,
  });
  final int index;
  final TelemetrySnapshot latest;
  final String? instanceName;
  final _Gauge gauge;

  @override
  Widget build(BuildContext context) {
    final type = Theme.of(context).textTheme;
    final cpu = index == 0;
    final t = latest;
    final used = [
      t.cpuAllocatedCores,
      t.ramUsedBytes,
      t.storageUsedBytes,
    ][index];
    final total = [
      gauge.cores ?? 0,
      t.ramTotalBytes,
      t.storageTotalBytes,
    ][index];
    final fraction = gauge.fraction;
    final free = fraction == null ? null : 1 - fraction;
    String format(int n) => cpu ? '$n 核' : capacityText(n);
    final reading = Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: 6,
      children: [
        Text(
          cpu
              ? '当前实例分配'
              : index == 1
              ? '宿主内存 · 可用'
              : '存储空间 · 可用',
          style: type.titleSmall,
        ),
        if (cpu && instanceName != null)
          Text(instanceName!, style: type.bodySmall),
        Text(
          cpu
              ? fraction == null
                    ? '—'
                    : format(used)
              : free == null
              ? '—'
              : '${100 - (fraction! * 100).round()}%',
          style: type.headlineSmall?.copyWith(fontSize: 32),
        ),
        if (cpu && total > 0) ...[
          UnitLightGrid.cores(count: total, assigned: gauge.assigned),
          Text(
            fraction == null ? '未分配 · 共 $total 核' : '亮格为已分配核心，非实时负载',
            style: type.bodySmall,
          ),
        ] else if (free != null) ...[
          OpticalMeter(label: '可用比例', fraction: free, color: gauge.color),
          Text('已用 ${format(used)}', style: type.bodySmall),
          Text('已用 $used 字节\n总计 $total 字节', style: type.bodySmall),
        ] else
          Text(gauge.detail, style: type.bodySmall),
      ],
    );
    final account = OpticalSurfaceCard(
      padding: const EdgeInsets.all(12),
      heroHighlight: true,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        spacing: 4,
        children: [
          Text(cpu ? '宿主核心' : '总容量', style: type.bodySmall),
          Text(total > 0 ? format(total) : '—', style: type.titleMedium),
          const SizedBox(height: 4),
          Text(cpu ? '实例配额' : '剩余', style: type.bodySmall),
          Text(
            fraction == null ? '—' : format(cpu ? used : total - used),
            style: type.titleMedium,
          ),
        ],
      ),
    );
    return LayoutBuilder(
      builder: (context, bounds) {
        if (bounds.maxWidth < 260 * MediaQuery.textScalerOf(context).scale(1)) {
          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            spacing: 12,
            children: [reading, account],
          );
        }
        return Row(
          spacing: 16,
          children: [
            Expanded(flex: 3, child: reading),
            Expanded(flex: 2, child: account),
          ],
        );
      },
    );
  }
}
