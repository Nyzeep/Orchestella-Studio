import 'package:material_ui/material_ui.dart';

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../../data/repositories/workspace_repository.dart';
import '../../../core/motion/contour_sweep_arc.dart';
import '../../../core/motion/optical_breathing_rim.dart';
import '../../../core/theme/optical_tokens.dart';
import '../workstation_view_model.dart';

/// Single primary focus deck for the active Linux instance.
///
/// Follows Precision Optical Workbench discipline:
/// - Solid high-contrast ContentPlane surface (never translucent glass).
/// - Breathing rim ONLY when [instance.status == InstanceStatus.running].
/// - Asymmetric button sizing: wide primary CTA, medium secondary controls,
///   all >= 48dp touch targets; cleanly wraps at 320dp@200% without truncating.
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
    final primaryIcon = _primaryCtaIcon(current);

    final textScale = MediaQuery.textScalerOf(context).scale(1.0);
    final tightVertical = compact || textScale >= 1.6;

    return OpticalBreathingRim(
      key: const ValueKey('primary_breathing_rim'),
      isRunning: isTrulyRunning,
      isVisible: isVisible,
      accentColor: theme.statusRunning,
      staticBorderColor: theme.rimBorder,
      borderRadius: theme.cornerRadius,
      reduceMotion: reduceMotion,
      child: DecoratedBox(
        decoration: BoxDecoration(
          color: theme.surface,
          borderRadius: BorderRadius.circular(theme.cornerRadius),
          gradient: LinearGradient(
            begin: Alignment.topRight,
            end: Alignment.bottomLeft,
            colors: [
              (isTrulyRunning ? theme.statusRunning : theme.primary).withValues(
                alpha: theme.isDark ? 0.14 : 0.07,
              ),
              theme.surface,
              theme.surface,
            ],
            stops: const [0.0, 0.55, 1.0],
          ),
        ),
        child: Padding(
          padding: EdgeInsets.all(tightVertical ? 14 : 18),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisSize: MainAxisSize.min,
            children: [
              Wrap(
                spacing: 8,
                runSpacing: 6,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  _StatusPill(
                    key: const ValueKey('primary_status_pill'),
                    glyph: statusGlyph,
                    label: statusText,
                    color: statusColor,
                  ),
                  _EngineIdentityChip(label: current.engineLabel, theme: theme),
                ],
              ),
              SizedBox(height: tightVertical ? 8 : 14),
              Text(
                current.name,
                key: const ValueKey('primary_instance_name'),
                style: Theme.of(context).textTheme.headlineSmall?.copyWith(
                  color: theme.text,
                  fontWeight: FontWeight.w700,
                  fontSize: textScale >= 1.6 ? 20 : null,
                  height: 1.12,
                ),
                softWrap: true,
              ),
              const SizedBox(height: 4),
              Text(
                '${current.hostname} · ${current.cpuCores} vCPU · '
                '${_formatRamMb(current.ramMb)} · ${current.diskGb} GB',
                style: Theme.of(context).textTheme.bodySmall?.copyWith(
                  color: theme.textDim,
                  fontFeatures: const [FontFeature.tabularFigures()],
                ),
                softWrap: true,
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
                        : theme.statusBusy,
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
                    successColor: theme.statusRunning,
                    errorColor: theme.statusError,
                    borderRadius: 15,
                    reduceMotion: reduceMotion,
                    child: SizedBox(
                      width: double.infinity,
                      child: ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 50),
                        child: FilledButton.icon(
                          key: const ValueKey('primary_cta_btn'),
                          onPressed: onPrimaryAction,
                          style: FilledButton.styleFrom(
                            backgroundColor: theme.primary,
                            foregroundColor: theme.onPrimary,
                            padding: const EdgeInsets.symmetric(
                              horizontal: 18,
                              vertical: 12,
                            ),
                            shape: RoundedRectangleBorder(
                              borderRadius: BorderRadius.circular(15),
                            ),
                          ),
                          icon: Icon(primaryIcon, size: 19),
                          label: Text(
                            primaryLabel,
                            softWrap: true,
                            textAlign: TextAlign.center,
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
                          icon: Icons.stop_rounded,
                          compactIconOnly: !compactStack,
                          tooltip: '停止当前实例',
                          onPressed: onStopAction,
                        ),
                      _SecondaryDeckButton(
                        key: const ValueKey('secondary_desktop_btn'),
                        label: '桌面',
                        icon: Icons.desktop_windows_outlined,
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
                        icon: Icons.tune_rounded,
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
      ),
    );
  }

  Widget _buildEmptyDeck(BuildContext context, OpticalThemeData theme) {
    return DecoratedBox(
      decoration: BoxDecoration(
        color: theme.surface,
        borderRadius: BorderRadius.circular(theme.cornerRadius),
        border: Border.all(color: theme.rimBorder, width: 1),
      ),
      child: Padding(
        padding: const EdgeInsets.all(20),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              '尚未创建 Linux 实例',
              style: Theme.of(context).textTheme.titleMedium
                  ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
            ),
            const SizedBox(height: 6),
            Text(
              '可从发行版目录创建新实例，或复用本地已缓存的离线镜像。',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.textDim),
            ),
            const SizedBox(height: 14),
            ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 48),
              child: FilledButton.icon(
                key: const ValueKey('empty_create_instance_btn'),
                onPressed: onCreateInstance,
                style: FilledButton.styleFrom(
                  backgroundColor: theme.primary,
                  foregroundColor: theme.onPrimary,
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(14),
                  ),
                ),
                icon: const Icon(Icons.add_rounded, size: 20),
                label: const Text('前往发行版目录'),
              ),
            ),
          ],
        ),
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

  IconData _primaryCtaIcon(InstanceSummary item) {
    if (item.status == InstanceStatus.running && item.canOpenTerminal) {
      return Icons.terminal_rounded;
    }
    if (item.canLaunch) {
      return Icons.play_arrow_rounded;
    }
    return Icons.info_outline_rounded;
  }

  String _formatRamMb(int ramMb) {
    if (ramMb >= 1024) {
      final gb = ramMb / 1024.0;
      return '${gb.toStringAsFixed(gb == gb.roundToDouble() ? 0 : 1)} GB';
    }
    return '$ramMb MB';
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
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.14),
        borderRadius: BorderRadius.circular(999),
        border: Border.all(color: color.withValues(alpha: 0.45), width: 1),
      ),
      child: Text(
        '$glyph $label',
        style: Theme.of(context).textTheme.labelMedium
            ?.copyWith(color: color, fontWeight: FontWeight.w700),
      ),
    );
  }
}

class _EngineIdentityChip extends StatelessWidget {
  const _EngineIdentityChip({required this.label, required this.theme});

  final String label;
  final OpticalThemeData theme;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: theme.surfaceRaised,
        borderRadius: BorderRadius.circular(999),
        border: Border.all(color: theme.rimBorder, width: 1),
      ),
      child: Text(
        label,
        style: Theme.of(context).textTheme.labelSmall
            ?.copyWith(color: theme.textDim, fontWeight: FontWeight.w600),
      ),
    );
  }
}

class _SecondaryDeckButton extends StatelessWidget {
  const _SecondaryDeckButton({
    super.key,
    required this.label,
    required this.icon,
    required this.onPressed,
    this.compactIconOnly = false,
    this.enabled = true,
    this.tooltip,
  });

  final String label;
  final IconData icon;
  final VoidCallback onPressed;
  final bool compactIconOnly;
  final bool enabled;
  final String? tooltip;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final btn = Semantics(
      button: true,
      label: tooltip ?? label,
      child: ConstrainedBox(
        constraints: const BoxConstraints(minWidth: 48, minHeight: 50),
        child: OutlinedButton(
          onPressed: onPressed,
          style: OutlinedButton.styleFrom(
            foregroundColor: enabled ? theme.text : theme.textDim,
            backgroundColor: theme.surfaceRaised,
            side: BorderSide(color: theme.rimBorder, width: 1),
            padding: compactIconOnly
                ? EdgeInsets.zero
                : const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
            minimumSize: const Size(48, 50),
            fixedSize: compactIconOnly ? const Size(48, 50) : null,
            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(14),
            ),
          ),
          child: compactIconOnly
              ? Icon(icon, size: 19)
              : Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Icon(icon, size: 17),
                    const SizedBox(width: 5),
                    Text(label, softWrap: true),
                  ],
                ),
        ),
      ),
    );
    if (tooltip != null) {
      return Tooltip(message: tooltip!, child: btn);
    }
    return btn;
  }
}
