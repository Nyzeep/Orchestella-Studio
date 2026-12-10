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
/// accent engine pill, active-theme primary radial highlight + micro-dots,
/// asymmetric lavender CTA) with `Ref-08` directional optical surface depth.
class PrimaryInstanceDeck extends StatelessWidget {
  const PrimaryInstanceDeck({
    super.key,
    required this.instance,
    required this.isTrulyRunning,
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

    final statusColor = theme.statusColor(current.status);
    final statusText = instanceStatusLabel(current.status);
    final statusGlyph = instanceStatusGlyph(current.status);
    final isCommandForThis =
        commandFeedback.instanceId == null ||
        commandFeedback.instanceId == current.id;
    final arcPhase = isCommandForThis
        ? commandFeedback.phase
        : CommandFeedbackPhase.idle;

    final primaryLabel = _primaryCtaLabel(current, arcPhase);
    final primaryIconAsset = _primaryCtaIconAsset(current);

    final textScale = MediaQuery.textScalerOf(context).scale(1.0);
    final tightVertical = compact || textScale >= 1.6;
    final eyebrow = isTrulyRunning ? '继续上次会话' : '当前聚焦实例';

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
                  child: Text(
                    eyebrow,
                    style: Theme.of(context).textTheme.labelMedium?.copyWith(
                      color: theme.textDim,
                      fontWeight: FontWeight.w500,
                    ),
                    softWrap: true,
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
                          color: theme.textDim,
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
              modeSuffix: current.canOpenDesktop ? '支持桌面' : '纯终端',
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
                      : theme.textDim,
                ),
                softWrap: true,
              ),
            ],
            if (isCommandForThis &&
                commandFeedback.message != null &&
                commandFeedback.phase != CommandFeedbackPhase.idle) ...[
              const SizedBox(height: 8),
              Text(
                commandFeedback.message!,
                key: const ValueKey('primary_command_feedback'),
                style: Theme.of(context).textTheme.bodySmall?.copyWith(
                  color: commandFeedback.phase == CommandFeedbackPhase.failure
                      ? theme.statusError
                      : theme.primary,
                  fontWeight: FontWeight.w600,
                ),
                softWrap: true,
              ),
            ],
            SizedBox(height: tightVertical ? 10 : 14),
            Divider(height: 1, thickness: 1, color: theme.divider),
            SizedBox(height: tightVertical ? 10 : 14),
            LayoutBuilder(
              builder: (context, constraints) {
                final compactStack =
                    constraints.maxWidth < 265 ||
                    (constraints.maxWidth < 360 && textScale >= 1.5);

                final primaryBtn = ContourSweepArc(
                  key: const ValueKey('primary_contour_arc'),
                  phase: arcPhase,
                  arcColor: theme.accent,
                  successColor: theme.primary,
                  errorColor: theme.statusError,
                  borderRadius: 16,
                  reduceMotion: reduceMotion,
                  child: SizedBox(
                    width: double.infinity,
                    child: ConstrainedBox(
                      constraints: const BoxConstraints(minHeight: 50),
                      child: FilledButton(
                        key: const ValueKey('primary_cta_btn'),
                        onPressed: onPrimaryAction,
                        style: FilledButton.styleFrom(
                          backgroundColor: theme.primary,
                          foregroundColor: theme.onPrimary,
                          padding: EdgeInsets.symmetric(
                            horizontal: compactStack ? 16 : 12,
                            vertical: 12,
                          ),
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(16),
                          ),
                        ),
                        child: (!compactStack && textScale < 1.3)
                            ? FittedBox(
                                fit: BoxFit.scaleDown,
                                child: Row(
                                  mainAxisAlignment: MainAxisAlignment.center,
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    OrchestellaIcon(
                                      primaryIconAsset,
                                      size: 19,
                                      color: theme.onPrimary,
                                    ),
                                    const SizedBox(width: 7),
                                    Text(
                                      primaryLabel,
                                      style: const TextStyle(
                                        fontWeight: FontWeight.w700,
                                      ),
                                      softWrap: false,
                                      textAlign: TextAlign.center,
                                    ),
                                  ],
                                ),
                              )
                            : Row(
                                mainAxisAlignment: MainAxisAlignment.center,
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  OrchestellaIcon(
                                    primaryIconAsset,
                                    size: 19,
                                    color: theme.onPrimary,
                                  ),
                                  const SizedBox(width: 8),
                                  Flexible(
                                    child: Text(
                                      primaryLabel,
                                      style: const TextStyle(
                                        fontWeight: FontWeight.w700,
                                      ),
                                      softWrap: true,
                                      textAlign: TextAlign.center,
                                    ),
                                  ),
                                ],
                              ),
                      ),
                    ),
                  ),
                );

                final secondaryControls = Wrap(
                  spacing: 6,
                  runSpacing: 8,
                  children: [
                    if (current.canStop)
                      _SecondaryDeckButton(
                        key: const ValueKey('secondary_stop_btn'),
                        label: '停止',
                        assetPath: OrchestellaIconAssets.icSymPowerSettingsNew,
                        compactIconOnly: !compactStack,
                        tooltip: '停止当前实例',
                        onPressed: onStopAction,
                      ),
                    _SecondaryDeckButton(
                      key: const ValueKey('secondary_desktop_btn'),
                      label: '桌面',
                      assetPath: OrchestellaIconAssets.icSymDesktopWindows,
                      compactIconOnly: !compactStack,
                      enabled: current.canOpenDesktop,
                      tooltip: current.canOpenDesktop
                          ? '打开原生 Linux 桌面'
                          : '图形桌面公开入口尚未启用或实例未运行',
                      onPressed: onDesktopAction,
                    ),
                    _SecondaryDeckButton(
                      key: const ValueKey('secondary_detail_btn'),
                      label: '详情',
                      assetPath: OrchestellaIconAssets.icSymTune,
                      compactIconOnly: !compactStack,
                      tooltip: '查看实例详情与操作',
                      onPressed: onInspectDetails,
                    ),
                  ],
                );

                if (compactStack) {
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      primaryBtn,
                      const SizedBox(height: 10),
                      secondaryControls,
                    ],
                  );
                }

                return Row(
                  crossAxisAlignment: CrossAxisAlignment.center,
                  children: [
                    Expanded(child: primaryBtn),
                    const SizedBox(width: 10),
                    secondaryControls,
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

  String _primaryCtaLabel(InstanceSummary item, CommandFeedbackPhase arcPhase) {
    if (arcPhase == CommandFeedbackPhase.pending) {
      return switch (commandFeedback.action) {
        'start' => '启动请求已发出…',
        'open_terminal' => '正在打开终端…',
        _ => '处理中…',
      };
    }
    if (item.status == InstanceStatus.running && item.canOpenTerminal) {
      return '续接原生终端';
    }
    if (item.status == InstanceStatus.preparing) {
      return '实例准备中';
    }
    if (item.canLaunch) {
      return '启动实例';
    }
    return '查看状态与诊断';
  }

  String _primaryCtaIconAsset(InstanceSummary item) {
    if (item.status == InstanceStatus.running && item.canOpenTerminal) {
      return OrchestellaIconAssets.icSymTerminal;
    }
    if (item.canLaunch) {
      return OrchestellaIconAssets.icSymRocket;
    }
    return OrchestellaIconAssets.icSymInfo;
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
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: Color.alphaBlend(
          color.withValues(alpha: theme.isDark ? 0.16 : 0.12),
          theme.surfaceRaised,
        ),
        borderRadius: BorderRadius.circular(999),
        border: Border.all(
          color: color.withValues(alpha: theme.isDark ? 0.34 : 0.28),
          width: 1,
        ),
      ),
      child: Text(
        '$glyph $label',
        style: Theme.of(context).textTheme.labelMedium
            ?.copyWith(color: color, fontWeight: FontWeight.w700),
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
                      color: theme.text,
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                  TextSpan(
                    text: ' · $modeSuffix',
                    style: Theme.of(context).textTheme.labelSmall?.copyWith(
                      color: theme.textDim,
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

class _SecondaryDeckButton extends StatelessWidget {
  const _SecondaryDeckButton({
    super.key,
    required this.label,
    required this.assetPath,
    required this.onPressed,
    this.compactIconOnly = false,
    this.enabled = true,
    this.tooltip,
  });

  final String label;
  final String assetPath;
  final VoidCallback onPressed;
  final bool compactIconOnly;
  final bool enabled;
  final String? tooltip;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final fg = enabled ? theme.text : theme.textDim;
    final semanticLabel = tooltip ?? label;
    final btn = ConstrainedBox(
      constraints: const BoxConstraints(minWidth: 48, minHeight: 50),
      child: OutlinedButton(
        onPressed: onPressed,
        style: OutlinedButton.styleFrom(
          foregroundColor: fg,
          backgroundColor: theme.surfaceRaised,
          side: BorderSide(color: theme.rimBorder, width: 1),
          padding: compactIconOnly
              ? EdgeInsets.zero
              : const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
          minimumSize: const Size(48, 50),
          fixedSize: compactIconOnly ? const Size(48, 50) : null,
          tapTargetSize: MaterialTapTargetSize.shrinkWrap,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(15),
          ),
        ),
        child: Semantics(
          label: semanticLabel,
          excludeSemantics: true,
          child: compactIconOnly
              ? OrchestellaIcon(assetPath, size: 19, color: fg)
              : Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    OrchestellaIcon(assetPath, size: 17, color: fg),
                    const SizedBox(width: 5),
                    Text(label, softWrap: true),
                  ],
                ),
        ),
      ),
    );
    if (tooltip != null) {
      return Tooltip(message: tooltip!, excludeFromSemantics: true, child: btn);
    }
    return btn;
  }
}
