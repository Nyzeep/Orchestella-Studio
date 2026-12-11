import 'package:material_ui/material_ui.dart';

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../../data/repositories/workspace_repository.dart';
import '../../../core/icons/orchestella_icon_assets.g.dart';
import '../../../core/icons/orchestella_icons.dart';
import '../../../core/motion/contour_sweep_arc.dart';
import '../../../core/motion/optical_breathing_rim.dart';
import '../../../core/surfaces/optical_surface_card.dart';
import '../../../core/theme/optical_tokens.dart';
import '../workstation_view_model.dart';

/// Single primary focus deck for the active Linux instance.
///
/// Synthesizes Orchestella `after-v2` (authentic distro vector badge, vertical
/// accent engine pill, quiet directional light,
/// asymmetric lavender CTA) with `Ref-08` directional optical surface depth.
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
    required this.onCreateInstance,
    this.isVisible = true,
    this.compact = false,
  });

  final InstanceSummary? instance;
  final bool isTrulyRunning;
  final bool desktopEntryAllowed;
  final bool hostConnected;
  final CommandFeedback commandFeedback;
  final bool reduceMotion;
  final VoidCallback onPrimaryAction;
  final VoidCallback onStopAction;
  final VoidCallback onDesktopAction;
  final VoidCallback onInspectDetails;
  final VoidCallback onCreateInstance;
  final bool isVisible;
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

    final textScale = MediaQuery.textScalerOf(context).scale(1.0);
    final tightVertical = compact || textScale >= 1.6;
    final eyebrow = isTrulyRunning
        ? (tightVertical ? '当前会话' : '继续上次会话')
        : (tightVertical ? '当前实例' : '当前聚焦实例');

    return OpticalBreathingRim(
      key: const ValueKey('primary_breathing_rim'),
      isRunning: isTrulyRunning,
      isVisible: isVisible,
      accentColor: theme.primary,
      staticBorderColor: theme.rimBorder,
      borderRadius: theme.cornerRadius,
      reduceMotion: reduceMotion,
      child: OpticalSurfaceCard(
        emphasized: true,
        heroHighlight: true,
        hasBackdropArtwork: theme.hasWallpaper,
        padding: EdgeInsets.all(tightVertical ? 14 : 18),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            Row(
              crossAxisAlignment: CrossAxisAlignment.center,
              children: [
                Expanded(
                  child: Align(
                    alignment: Alignment.centerLeft,
                    child: Text(
                      eyebrow,
                      style: Theme.of(context).textTheme.labelMedium?.copyWith(
                        color: supportingInk,
                        fontWeight: FontWeight.w500,
                      ),
                      softWrap: true,
                    ),
                  ),
                ),
                const SizedBox(width: 8),
                _StatusPill(
                  key: const ValueKey('primary_status_pill'),
                  glyph: statusGlyph,
                  label: statusText,
                  color: statusColor,
                ),
              ],
            ),
            SizedBox(height: tightVertical ? 8 : 12),
            Row(
              crossAxisAlignment: CrossAxisAlignment.center,
              children: [
                if (!tightVertical) ...[
                  DistroEmblemBadge(
                    key: const ValueKey('primary_distro_badge'),
                    distroId: current.distroId,
                    boxSize: 50,
                    iconSize: 27,
                    emphasized: true,
                  ),
                  const SizedBox(width: 14),
                ],
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(
                        current.name,
                        key: const ValueKey('primary_instance_name'),
                        style: Theme.of(context).textTheme.headlineSmall
                            ?.copyWith(
                              color: theme.text,
                              fontWeight: FontWeight.w700,
                              fontSize: textScale >= 1.6
                                  ? 19
                                  : (compact ? 20 : 22),
                              height: 1.15,
                            ),
                        softWrap: true,
                      ),
                      const SizedBox(height: 3),
                      Text(
                        '${current.hostname} · ${current.cpuCores}\u00A0vCPU · '
                        '${_formatRamMb(current.ramMb)} · ${current.diskGb}\u00A0GB',
                        style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: supportingInk,
                          fontFeatures: const [FontFeature.tabularFigures()],
                        ),
                        softWrap: true,
                      ),
                    ],
                  ),
                ),
              ],
            ),
            SizedBox(height: tightVertical ? 8 : 12),
            _EngineIdentityBadge(
              engineLabel: current.engineLabel,
              modeSuffix: desktopStatus,
              theme: theme,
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
                    color: commandFeedback.phase == CommandFeedbackPhase.failure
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
            SizedBox(height: tightVertical ? 10 : 14),
            Divider(height: 1, thickness: 1, color: theme.divider),
            SizedBox(height: tightVertical ? 10 : 14),
            LayoutBuilder(
              builder: (context, constraints) {
                // Let the main action breathe. Stack utilities rather than
                // shrinking Chinese type to squeeze equal buttons onto one row.
                final stacked =
                    constraints.maxWidth < (showDesktop ? 420 : 272) ||
                    textScale >= 1.4;
                final primary = ContourSweepArc(
                  key: const ValueKey('primary_contour_arc'),
                  phase: arcPhase,
                  arcColor: theme.accent,
                  successColor: theme.primary,
                  errorColor: theme.statusError,
                  borderRadius: 16,
                  reduceMotion: reduceMotion,
                  child: FilledButton(
                    key: const ValueKey('primary_cta_btn'),
                    onPressed: pending || transitioning
                        ? null
                        : inspect
                        ? onInspectDetails
                        : onPrimaryAction,
                    style: FilledButton.styleFrom(
                      minimumSize: const Size(48, 56),
                      foregroundColor: theme.onPrimary,
                      backgroundColor: theme.primary,
                      disabledForegroundColor: theme.text,
                      disabledBackgroundColor: theme.surfaceRaised,
                      padding: const EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 9,
                      ),
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(16),
                      ),
                    ),
                    child: Row(
                      mainAxisAlignment: MainAxisAlignment.center,
                      children: [
                        OrchestellaIcon(
                          primaryIconAsset,
                          size: 20,
                          color: pending || transitioning
                              ? theme.text
                              : theme.onPrimary,
                        ),
                        const SizedBox(width: 8),
                        Flexible(
                          child: Text(
                            primaryLabel,
                            textAlign: TextAlign.center,
                            style: const TextStyle(fontWeight: FontWeight.w700),
                          ),
                        ),
                      ],
                    ),
                  ),
                );
                final utilities = Wrap(
                  spacing: 4,
                  runSpacing: 2,
                  children: [
                    if (showDesktop)
                      _UtilityAction(
                        key: const ValueKey('secondary_desktop_btn'),
                        label: '桌面',
                        hint: '打开原生 Linux 桌面',
                        asset: OrchestellaIconAssets.icSymDesktopWindows,
                        onPressed: onDesktopAction,
                      ),
                    if (current.canStop && hostConnected)
                      _UtilityAction(
                        key: const ValueKey('secondary_stop_btn'),
                        label: '停止',
                        hint: '停止当前实例',
                        asset: OrchestellaIconAssets.icSymPowerSettingsNew,
                        onPressed: pending ? null : onStopAction,
                      ),
                    if (!inspect)
                      _UtilityAction(
                        key: const ValueKey('secondary_detail_btn'),
                        label: '详情',
                        hint: '查看实例详情与操作',
                        iconOnly: !stacked,
                        asset: OrchestellaIconAssets.icSymInfo,
                        onPressed: onInspectDetails,
                      ),
                  ],
                );
                if (utilities.children.isEmpty) return primary;
                return stacked
                    ? Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          primary,
                          const SizedBox(height: 4),
                          utilities,
                        ],
                      )
                    : Row(
                        children: [
                          Expanded(child: primary),
                          const SizedBox(width: 8),
                          utilities,
                        ],
                      );
              },
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildEmptyDeck(BuildContext context, OpticalThemeData theme) {
    return OpticalSurfaceCard(
      emphasized: true,
      heroHighlight: true,
      padding: const EdgeInsets.all(20),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              const DistroEmblemBadge(
                distroId: 'linux',
                boxSize: 44,
                iconSize: 24,
                emphasized: true,
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Text(
                  '尚未创建 Linux 实例',
                  style: Theme.of(context).textTheme.titleMedium?.copyWith(
                    color: theme.text,
                    fontWeight: FontWeight.w700,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Text(
            '可从发行版目录创建新实例，或复用本地已缓存的离线镜像。',
            style: Theme.of(context).textTheme.bodySmall
                ?.copyWith(color: theme.textDim),
          ),
          const SizedBox(height: 14),
          ConstrainedBox(
            constraints: const BoxConstraints(minHeight: 48),
            child: FilledButton(
              key: const ValueKey('empty_create_instance_btn'),
              onPressed: onCreateInstance,
              style: FilledButton.styleFrom(
                backgroundColor: theme.primary,
                foregroundColor: theme.onPrimary,
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(14),
                ),
              ),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  OrchestellaIcon(
                    OrchestellaIconAssets.icSymRocket,
                    size: 18,
                    color: theme.onPrimary,
                  ),
                  const SizedBox(width: 8),
                  const Text('前往发行版目录'),
                ],
              ),
            ),
          ),
        ],
      ),
    );
  }

  String _formatRamMb(int ramMb) {
    if (ramMb >= 1024) {
      final gb = ramMb / 1024.0;
      return '${gb.toStringAsFixed(gb == gb.roundToDouble() ? 0 : 1)}\u00A0GB';
    }
    return '$ramMb\u00A0MB';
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
    final fill = Color.alphaBlend(
      color.withValues(alpha: theme.isDark ? 0.16 : 0.12),
      theme.surfaceRaised,
    );
    final ink = OpticalThemeData.legibleOn(theme.text, fill);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: fill,
        borderRadius: BorderRadius.circular(999),
        border: Border.all(
          color: color.withValues(alpha: theme.isDark ? 0.34 : 0.28),
          width: 1,
        ),
      ),
      child: Text.rich(
        TextSpan(
          children: [
            TextSpan(
              text: '$glyph ',
              style: TextStyle(color: color),
            ),
            TextSpan(
              text: label,
              style: TextStyle(color: ink),
            ),
          ],
        ),
        semanticsLabel: label,
        style: Theme.of(context).textTheme.labelMedium
            ?.copyWith(fontWeight: FontWeight.w700),
      ),
    );
  }
}

/// Matches Orchestella `after-v2` `Oe3RuntimeIdentityBadge` (`| UML · arm64 · 纯终端`).
class _EngineIdentityBadge extends StatelessWidget {
  const _EngineIdentityBadge({
    required this.engineLabel,
    required this.modeSuffix,
    required this.theme,
  });

  final String engineLabel;
  final String modeSuffix;
  final OpticalThemeData theme;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 6),
      decoration: BoxDecoration(
        color: theme.surfaceRaised,
        borderRadius: BorderRadius.circular(11),
        border: Border.all(color: theme.rimBorder, width: 1),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Container(
            width: 2.5,
            height: 13,
            decoration: BoxDecoration(
              color: theme.primary,
              borderRadius: BorderRadius.circular(2),
            ),
          ),
          const SizedBox(width: 8),
          Flexible(
            child: Text.rich(
              TextSpan(
                children: [
                  TextSpan(
                    text: engineLabel,
                    style: Theme.of(context).textTheme.labelMedium?.copyWith(
                      color: OpticalThemeData.legibleOn(
                        theme.text,
                        theme.surfaceRaised,
                      ),
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                  TextSpan(
                    text: ' · $modeSuffix',
                    style: Theme.of(context).textTheme.labelSmall?.copyWith(
                      color: OpticalThemeData.legibleOn(
                        theme.textDim,
                        theme.surfaceRaised,
                      ),
                      fontWeight: FontWeight.w500,
                    ),
                  ),
                ],
              ),
              softWrap: true,
            ),
          ),
        ],
      ),
    );
  }
}

/// The quiet action may look small; the actual focus/press box never is.
class _UtilityAction extends StatelessWidget {
  const _UtilityAction({
    super.key,
    required this.label,
    required this.hint,
    required this.asset,
    required this.onPressed,
    this.iconOnly = false,
  });

  final String label;
  final String hint;
  final String asset;
  final VoidCallback? onPressed;
  final bool iconOnly;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final style = TextButton.styleFrom(
      padding: iconOnly
          ? EdgeInsets.zero
          : const EdgeInsets.symmetric(horizontal: 8),
      minimumSize: const Size(48, 48),
      foregroundColor: theme.text,
      disabledForegroundColor: theme.textDim,
      tapTargetSize: MaterialTapTargetSize.shrinkWrap,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
    );
    final iconInk = OpticalSurfaceCard.inkOnCard(
      context,
      theme.textDim,
      hero: true,
    );
    return Tooltip(
      message: hint,
      excludeFromSemantics: true,
      child: TextButton(
        onPressed: onPressed,
        style: style,
        child: Semantics(
          label: hint,
          excludeSemantics: true,
          child: iconOnly
              ? OrchestellaIcon(asset, size: 20, color: iconInk)
              : Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    OrchestellaIcon(asset, size: 18, color: iconInk),
                    const SizedBox(width: 5),
                    Text(label),
                  ],
                ),
        ),
      ),
    );
  }
}
