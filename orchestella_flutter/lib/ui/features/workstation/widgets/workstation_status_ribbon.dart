import 'package:material_ui/material_ui.dart';

import '../../../core/theme/optical_tokens.dart';

/// Compact top workstation status ribbon without nested box noise.
/// Compact visual tool buttons keep >= 48dp touch targets.
class WorkstationStatusRibbon extends StatelessWidget {
  const WorkstationStatusRibbon({
    super.key,
    required this.instanceCount,
    required this.runningCount,
    required this.activeEngineLabel,
    required this.isConnected,
    required this.isRefreshing,
    required this.onRefresh,
    required this.onOpenLegacyShell,
    this.compact = false,
  });

  final int instanceCount;
  final int runningCount;
  final String? activeEngineLabel;
  final bool isConnected;
  final bool isRefreshing;
  final VoidCallback onRefresh;
  final VoidCallback onOpenLegacyShell;
  final bool compact;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final textScale = MediaQuery.textScalerOf(context).scale(1.0);
    final dotColor = !isConnected
        ? theme.statusError
        : runningCount > 0
        ? theme.statusRunning
        : theme.statusIdle;

    final subtitle = !isConnected
        ? '宿主连接已中断'
        : '$instanceCount 实例 · $runningCount 运行中'
              '${activeEngineLabel != null ? ' · $activeEngineLabel' : ''}';

    final actions = Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        _CompactOpticalIconButton(
          key: const ValueKey('workstation_refresh_btn'),
          tooltip: '刷新工作站状态',
          icon: isRefreshing ? Icons.sync : Icons.refresh_rounded,
          onPressed: onRefresh,
        ),
        const SizedBox(width: 4),
        _CompactOpticalIconButton(
          key: const ValueKey('workstation_legacy_shell_btn'),
          tooltip: '切换旧版工作站壳层',
          icon: Icons.layers_outlined,
          onPressed: onOpenLegacyShell,
        ),
      ],
    );

    return LayoutBuilder(
      builder: (context, constraints) {
        final largeNarrow = textScale >= 1.5 && constraints.maxWidth < 360;
        final titleStyle = Theme.of(context).textTheme.titleMedium?.copyWith(
          color: theme.text,
          fontWeight: FontWeight.w700,
          letterSpacing: -0.2,
          fontSize: largeNarrow ? 14 : null,
          height: 1.15,
        );
        final subStyle = Theme.of(context).textTheme.bodySmall?.copyWith(
          color: !isConnected ? theme.statusError : theme.textDim,
          fontSize: largeNarrow ? 11 : null,
          height: 1.2,
          fontFeatures: const [FontFeature.tabularFigures()],
        );

        if (largeNarrow) {
          return Semantics(
            header: true,
            label: 'Orchestella 工作站，$subtitle',
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Row(
                  crossAxisAlignment: CrossAxisAlignment.center,
                  children: [
                    Container(
                      width: 8,
                      height: 8,
                      decoration: BoxDecoration(
                        color: dotColor,
                        shape: BoxShape.circle,
                      ),
                    ),
                    const SizedBox(width: 6),
                    Expanded(
                      child: Text(
                        'Orchestella',
                        style: titleStyle,
                        softWrap: false,
                        overflow: TextOverflow.fade,
                      ),
                    ),
                    const SizedBox(width: 4),
                    actions,
                  ],
                ),
                Text(subtitle, style: subStyle, softWrap: true),
              ],
            ),
          );
        }

        return Row(
          crossAxisAlignment: CrossAxisAlignment.center,
          children: [
            Expanded(
              child: Semantics(
                header: true,
                label: 'Orchestella 工作站，$subtitle',
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Row(
                      children: [
                        Container(
                          width: 8,
                          height: 8,
                          decoration: BoxDecoration(
                            color: dotColor,
                            shape: BoxShape.circle,
                          ),
                        ),
                        const SizedBox(width: 8),
                        Flexible(
                          child: Text(
                            'Orchestella 工作站',
                            style: titleStyle,
                            softWrap: true,
                          ),
                        ),
                      ],
                    ),
                    if (!compact) const SizedBox(height: 2),
                    Text(subtitle, style: subStyle, softWrap: true),
                  ],
                ),
              ),
            ),
            const SizedBox(width: 8),
            actions,
          ],
        );
      },
    );
  }
}

class _CompactOpticalIconButton extends StatelessWidget {
  const _CompactOpticalIconButton({
    super.key,
    required this.tooltip,
    required this.icon,
    required this.onPressed,
  });

  final String tooltip;
  final IconData icon;
  final VoidCallback onPressed;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Tooltip(
      message: tooltip,
      child: Semantics(
        button: true,
        label: tooltip,
        child: Material(
          type: MaterialType.transparency,
          child: InkWell(
            onTap: onPressed,
            borderRadius: BorderRadius.circular(14),
            focusColor: theme.focusRing.withValues(alpha: 0.25),
            child: SizedBox(
              width: 48,
              height: 48,
              child: Center(
                child: Container(
                  width: 40,
                  height: 40,
                  decoration: BoxDecoration(
                    color: theme.surfaceRaised,
                    borderRadius: BorderRadius.circular(12),
                    border: Border.all(color: theme.rimBorder, width: 1),
                  ),
                  alignment: Alignment.center,
                  child: Icon(icon, size: 20, color: theme.text),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
