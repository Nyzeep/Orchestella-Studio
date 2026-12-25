import 'package:flutter/foundation.dart' show ValueListenable;
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../../data/repositories/workspace_repository.dart';
import '../../../core/glass/prism_controls.dart';
import '../../../core/icons/orchestella_icon_assets.g.dart';
import '../../../core/icons/orchestella_icons.dart';
import '../../../core/motion/contour_sweep_arc.dart';
import '../../../core/motion/optical_breathing_rim.dart';
import '../../../core/surfaces/optical_surface_card.dart';
import '../../shared/session_commands.dart';
import '../../../core/theme/optical_tokens.dart';
import '../workstation_view_model.dart';

/// Single primary focus deck for the active Linux instance.
class PrimaryInstanceDeck extends StatelessWidget {
  const PrimaryInstanceDeck({
    super.key,
    required this.instance,
    required this.isTrulyRunning,
    required this.desktopEntryAllowed,
    required this.hostConnected,
    required this.commandFeedback,
    required this.reduceMotion,
    required this.onPrimaryAction,
    required this.onStopAction,
    required this.onDesktopAction,
    required this.onInspectDetails,
    this.onOpenServices,
    required this.onCreateInstance,
    this.header,
    this.isVisible = true,
    this.isVisibleListenable,
    this.compact = false,
  });

  final InstanceSummary? instance;
  final Widget? header;
  final bool isTrulyRunning;
  final bool desktopEntryAllowed;
  final bool hostConnected;
  final CommandFeedback commandFeedback;
  final bool reduceMotion;
  final VoidCallback onPrimaryAction;
  final VoidCallback onStopAction;
  final VoidCallback onDesktopAction;
  final VoidCallback onInspectDetails;
  final ValueChanged<String>? onOpenServices;
  final VoidCallback onCreateInstance;
  final bool isVisible;
  final ValueListenable<bool>? isVisibleListenable;
  final bool compact;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final current = instance;

    if (current == null) {
      return _buildEmptyDeck(context, theme);
    }

    final supportingInk = OpticalSurfaceCard.inkOnCard(
      context,
      theme.textDim,
      hero: true,
    );
    final statusColor = theme.statusColor(current.status);
    final statusText = instanceStatusLabel(current.status);
    final statusGlyph = instanceStatusGlyph(current.status);
    final isCommandForThis =
        commandFeedback.instanceId == null ||
        commandFeedback.instanceId == current.id;
    final arcPhase = isCommandForThis
        ? commandFeedback.phase
        : CommandFeedbackPhase.idle;

    final pending = arcPhase == CommandFeedbackPhase.pending;
    final resume =
        hostConnected &&
        current.status == InstanceStatus.running &&
        current.canOpenTerminal;
    final launch =
        hostConnected &&
        current.canLaunch &&
        (current.status == InstanceStatus.stopped ||
            current.status == InstanceStatus.suspended);
    final transitioning =
        hostConnected &&
        (current.status == InstanceStatus.preparing ||
            current.status == InstanceStatus.stopping);
    final showDesktop =
        hostConnected && desktopEntryAllowed && current.canOpenDesktop;
    final inspect = !resume && !launch && !transitioning;
    final desktopStatus = !hostConnected
        ? '等待主机连接'
        : !desktopEntryAllowed
        ? '桌面入口未开放'
        : showDesktop
        ? '桌面可用'
        : '桌面暂不可用';
    final primaryLabel = pending
        ? switch (commandFeedback.action) {
            'start' => '启动请求已发出…',
            'open_terminal' => '正在打开终端…',
            _ => '处理中…',
          }
        : resume
        ? '续接原生终端'
        : launch
        ? '启动实例'
        : transitioning
        ? instanceStatusLabel(current.status)
        : '查看状态与诊断';
    final primaryIconAsset = resume
        ? OrchestellaIconAssets.icSymTerminal
        : launch
        ? OrchestellaIconAssets.icSymRocket
        : OrchestellaIconAssets.icSymInfo;

    final textScale = MediaQuery.textScalerOf(context).scale(16) / 16;
    final tightVertical = compact || textScale >= 1.6;

    final statusPill = _StatusPill(
      key: const ValueKey('primary_status_pill'),
      glyph: statusGlyph,
      label: statusText,
      color: statusColor,
    );
    final status = statusPill;
    final starting =
        hostConnected &&
        (current.status == InstanceStatus.preparing ||
            pending && commandFeedback.action == 'start');
    final plate = LayoutBuilder(
      builder: (context, constraints) {
        final inset = tightVertical ? 10.0 : 13.0;
        final room = constraints.maxWidth - 2 * inset;

        final scale = MediaQuery.textScalerOf(context).scale(14) / 14;
        final narrow = room < 274 * scale;
        final showMark = room >= 228 * scale;
        final type = Theme.of(context).textTheme;
        final title = Text(
          current.name,
          key: const ValueKey('primary_instance_name'),
          style: type.titleLarge?.copyWith(
            color: theme.text,
            fontWeight: FontWeight.w600,
            fontSize: room >= 330 * scale ? 19 : 17,
            height: 1.25,
          ),
        );
        final detail = Text.rich(
          TextSpan(
            children: [
              TextSpan(
                text: current.engineLabel,
                style: TextStyle(
                  color: theme.text,
                  fontWeight: FontWeight.w500,
                ),
              ),
              TextSpan(
                text: '  ·  $desktopStatus',
                style: TextStyle(color: supportingInk),
              ),
            ],
          ),
          style: type.bodySmall,
        );
        return OpticalSurfaceCard(
          emphasized: true,
          heroHighlight: true,
          backgroundColor: Color.alphaBlend(
            (pending || transitioning
                    ? theme.caution
                    : isTrulyRunning
                    ? const Color(0xff50b9ff)
                    : theme.signal)
                .withValues(alpha: .075),
            theme.featureFill,
          ),
          borderRadius: theme.cornerRadius,
          hasBackdropArtwork: theme.hasWallpaper,
          padding: EdgeInsets.all(inset),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              if (header != null) ...[
                header!,
                Divider(color: theme.divider, height: 24),
              ],
              Row(
                spacing: 12,
                children: [
                  if (showMark)
                    DistroEmblemBadge(
                      key: const ValueKey('primary_distro_badge'),
                      distroId: current.distroId,
                      boxSize: 40,
                      iconSize: 36,
                      emphasized: true,
                    ),
                  Expanded(
                    child: Column(
                      spacing: 3,
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        title,
                        Text(
                          current.hostname,
                          style: type.bodySmall?.copyWith(color: supportingInk),
                        ),
                      ],
                    ),
                  ),
                  if (!narrow) status,
                ],
              ),
              SizedBox(height: tightVertical ? 4 : 7),
              if (narrow)
                Wrap(
                  spacing: 8,
                  runSpacing: 6,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [status, detail],
                )
              else
                detail,
              const SizedBox(height: 8),
              _InstanceResources(
                cores: current.cpuCores,
                memory: _formatRamMb(current.ramMb),
                disk: '${current.diskGb}\u00A0GiB',
                color: supportingInk,
              ),
              if (current.statusDetail != null &&
                  current.statusDetail!.isNotEmpty) ...[
                const SizedBox(height: 8),
                Text(
                  current.statusDetail!,
                  key: const ValueKey('primary_status_detail'),
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color:
                        current.status == InstanceStatus.error ||
                            current.status == InstanceStatus.disconnected
                        ? theme.statusError
                        : supportingInk,
                  ),
                  softWrap: true,
                ),
              ],
              if (isCommandForThis &&
                  commandFeedback.message != null &&
                  commandFeedback.phase != CommandFeedbackPhase.idle) ...[
                const SizedBox(height: 8),
                Semantics(
                  container: true,
                  liveRegion: true,
                  child: Text(
                    commandFeedback.message!,
                    key: const ValueKey('primary_command_feedback'),
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                      color:
                          commandFeedback.phase == CommandFeedbackPhase.failure
                          ? theme.statusError
                          : OpticalSurfaceCard.inkOnCard(
                              context,
                              theme.primary,
                              hero: true,
                            ),
                      fontWeight: FontWeight.w600,
                    ),
                    softWrap: true,
                  ),
                ),
              ],
              SizedBox(height: tightVertical ? 8 : 10),
              Builder(
                builder: (context) {
                  final primary = ContourSweepArc(
                    key: const ValueKey('primary_contour_arc'),
                    phase: arcPhase,
                    arcColor: theme.accent,
                    successColor: theme.primary,
                    errorColor: theme.statusError,
                    borderRadius: theme.cornerRadius,
                    reduceMotion: reduceMotion,
                    child: prism.FilledButton(
                      key: const ValueKey('primary_cta_btn'),
                      onPressed: pending || transitioning
                          ? null
                          : inspect
                          ? onInspectDetails
                          : onPrimaryAction,
                      style: SessionCommands.style(theme),
                      child: Row(
                        mainAxisAlignment: MainAxisAlignment.center,
                        crossAxisAlignment: CrossAxisAlignment.center,
                        children: [
                          OrchestellaIcon(
                            primaryIconAsset,
                            size: 20,
                            color: pending || transitioning
                                ? theme.text
                                : theme.signalInk,
                          ),
                          const SizedBox(width: 8),
                          Flexible(
                            child: Text(
                              primaryLabel,
                              textAlign: TextAlign.center,
                            ),
                          ),
                        ],
                      ),
                    ),
                  );
                  return SessionCommands(
                    primary: primary,
                    primaryGlyphs: primaryLabel.runes.length,
                    groupKey: const ValueKey('primary_utility_grip'),
                    tools: [
                      if (showDesktop)
                        SessionTool(
                          key: const ValueKey('secondary_desktop_btn'),
                          label: '桌面',
                          hint: '打开原生 Linux 桌面',
                          asset: OrchestellaIconAssets.icSymDesktopWindows,
                          onPressed: onDesktopAction,
                        ),
                      if (!inspect)
                        SessionTool(
                          key: const ValueKey('secondary_detail_btn'),
                          label: '详情',
                          hint: '查看实例详情与操作',
                          asset: OrchestellaIconAssets.icSymInfo,
                          onPressed: onInspectDetails,
                        ),
                      if (resume && onOpenServices != null)
                        SessionTool(
                          key: const ValueKey('secondary_services_btn'),
                          label: '服务',
                          hint: '管理当前实例的服务、SSH 与端口转发',
                          asset: OrchestellaIconAssets.icOePort,
                          onPressed: pending
                              ? null
                              : () => onOpenServices!(current.id),
                        ),
                      if (current.canStop && hostConnected)
                        SessionTool(
                          key: const ValueKey('secondary_stop_btn'),
                          label: '停止',
                          hint: '停止当前实例',
                          destructive: true,
                          asset: OrchestellaIconAssets.icSymPowerSettingsNew,
                          onPressed: pending ? null : onStopAction,
                        ),
                    ],
                  );
                },
              ),
            ],
          ),
        );
      },
    );
    Widget rim(bool visible) => OpticalBreathingRim(
      key: const ValueKey('primary_breathing_rim'),
      isRunning: isTrulyRunning || starting,
      isVisible: isVisible && visible,
      accentColor: starting ? theme.signal : theme.positive,
      staticBorderColor: Colors.transparent,
      borderRadius: theme.cornerRadius,
      reduceMotion: reduceMotion || OpticalTheme.motionOff(context),
      child: plate,
    );
    final visibility = isVisibleListenable;
    return visibility == null
        ? rim(true)
        : ValueListenableBuilder<bool>(
            valueListenable: visibility,
            builder: (_, visible, _) => rim(visible),
          );
  }

  Widget _buildEmptyDeck(BuildContext context, OpticalThemeData theme) {
    final type = Theme.of(context).textTheme;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: 8,
      children: [
        ?header,
        OpticalSurfaceCard(
          heroHighlight: true,
          padding: EdgeInsets.zero,
          child: prism.PressSurface(
            key: const ValueKey('empty_create_instance_btn'),
            onPressed: onCreateInstance,
            fill: Colors.transparent,
            shape: prism.AppShape.all(theme.cornerRadius),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
            child: Row(
              spacing: 12,
              children: [
                const DistroEmblemBadge(
                  distroId: 'linux',
                  boxSize: 36,
                  iconSize: 28,
                  emphasized: true,
                ),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    spacing: 3,
                    children: [
                      Text('尚未创建 Linux 实例', style: type.titleMedium),
                      Text(
                        '前往发行版目录',
                        style: type.bodySmall?.copyWith(
                          color: OpticalSurfaceCard.inkOnCard(
                            context,
                            theme.textDim,
                            hero: true,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
                ControlGlass(
                  color: theme.text,
                  child: Padding(
                    padding: const EdgeInsets.all(6),
                    child: Icon(
                      Icons.add_rounded,
                      color: theme.background,
                      size: 18,
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
      ],
    );
  }

  String _formatRamMb(int ramMb) {
    if (ramMb >= 1024) {
      final gib = ramMb / 1024.0;
      return '${gib.toStringAsFixed(gib == gib.roundToDouble() ? 0 : 1)}\u00A0GiB';
    }
    return '$ramMb\u00A0MiB';
  }
}

class _InstanceResources extends StatelessWidget {
  const _InstanceResources({
    required this.cores,
    required this.memory,
    required this.disk,
    required this.color,
  });
  final int cores;
  final String memory;
  final String disk;
  final Color color;

  @override
  Widget build(BuildContext context) {
    final values = [
      ('CPU', '$cores\u00A0vCPU', OrchestellaIconAssets.icSymBolt),
      ('内存', memory, OrchestellaIconAssets.icSymMemory),
      ('磁盘', disk, OrchestellaIconAssets.icSymHardDisk),
    ];
    final style = Theme.of(context).textTheme.bodySmall?.copyWith(
      color: color,
      fontFeatures: const [FontFeature.tabularFigures()],
    );
    return LayoutBuilder(
      builder: (context, box) {
        final large =
            box.maxWidth <
            226 * MediaQuery.textScalerOf(context).scale(12) / 12;
        if (large) {
          return Wrap(
            spacing: 12,
            runSpacing: 4,
            children: [
              for (final item in values)
                Text('${item.$1} ${item.$2}', style: style),
            ],
          );
        }
        return Row(
          children: [
            for (final item in values)
              Expanded(
                child: Semantics(
                  label: '${item.$1} ${item.$2}',
                  excludeSemantics: true,
                  child: Row(
                    spacing: 6,
                    children: [
                      OrchestellaIcon(item.$3, size: 16, color: color),
                      Flexible(child: Text(item.$2, style: style)),
                    ],
                  ),
                ),
              ),
          ],
        );
      },
    );
  }
}

class _StatusPill extends StatelessWidget {
  const _StatusPill({
    super.key,
    required this.glyph,
    required this.label,
    required this.color,
  });

  final String glyph;
  final String label;
  final Color color;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final signal = OpticalThemeData.legibleOn(
      color,
      theme.activeFill,
      minimum: 4.5,
    );
    final fill = Color.alphaBlend(color.withValues(alpha: .15), theme.surface);
    final ink = OpticalThemeData.legibleOn(color, fill);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: fill,
        borderRadius: BorderRadius.circular(999),
      ),
      child: Text.rich(
        TextSpan(
          children: [
            TextSpan(
              text: '$glyph ',
              style: TextStyle(color: signal),
            ),
            TextSpan(
              text: label,
              style: TextStyle(color: ink),
            ),
          ],
        ),
        semanticsLabel: label,
        style: Theme.of(context).textTheme.labelMedium
            ?.copyWith(fontWeight: FontWeight.w500),
      ),
    );
  }
}
