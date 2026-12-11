import 'package:material_ui/material_ui.dart';

import '../../../core/icons/orchestella_icon_assets.g.dart';
import '../../../core/icons/orchestella_icons.dart';
import '../../../core/theme/optical_tokens.dart';

/// Minimal-chrome precision workstation header ribbon combining Orchestella
/// `after-v2` status capsule + `Ref-01/07/08` borderless instrument controls.
/// Every compact icon button retains a true >= 48x48dp touch target.
class WorkstationStatusRibbon extends StatelessWidget {
  const WorkstationStatusRibbon({
    super.key,
    required this.instanceCount,
    required this.runningCount,
    required this.activeEngineLabel,
    required this.isConnected,
    required this.isRefreshing,
    required this.onRefresh,
    required this.onOpenThemeStudio,
    required this.onOpenLegacyShell,
    this.compact = false,
  });

  final int instanceCount;
  final int runningCount;
  final String? activeEngineLabel;
  final bool isConnected;
  final bool isRefreshing;
  final VoidCallback onRefresh;
  final VoidCallback onOpenThemeStudio;
  final VoidCallback onOpenLegacyShell;
  final bool compact;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final textScale = MediaQuery.textScalerOf(context).scale(1.0);
    final dotColor = !isConnected
        ? theme.statusError
        : runningCount > 0
        ? theme.primary
        : theme.statusIdle;

    final subtitle = !isConnected
        ? '宿主连接已中断'
        : '$instanceCount 个实例 · $runningCount 运行中'
              '${activeEngineLabel != null ? ' · $activeEngineLabel' : ''}';

    final actions = Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        _CompactOpticalIconButton(
          key: const ValueKey('workstation_theme_studio_btn'),
          tooltip: '主题与材质工作室',
          assetPath: OrchestellaIconAssets.icOePalette,
          accented: true,
          onPressed: onOpenThemeStudio,
        ),
        _CompactOpticalIconButton(
          key: const ValueKey('workstation_refresh_btn'),
          tooltip: '刷新工作站状态',
          assetPath: OrchestellaIconAssets.icOeRefresh,
          spinning: isRefreshing,
          onPressed: onRefresh,
        ),
        _CompactOpticalIconButton(
          key: const ValueKey('workstation_legacy_shell_btn'),
          tooltip: '切换旧版工作站壳层',
          assetPath: OrchestellaIconAssets.icOeTools,
          onPressed: onOpenLegacyShell,
        ),
      ],
    );

    return LayoutBuilder(
      builder: (context, constraints) {
        final largeNarrow = textScale >= 1.5 && constraints.maxWidth < 360;
        final titleStyle = Theme.of(context).textTheme.headlineSmall?.copyWith(
          color: theme.text,
          fontWeight: FontWeight.w700,
          letterSpacing: -0.4,
          fontSize: compact ? 18 : 24,
          height: 1.15,
        );
        final statusFill = isConnected
            ? theme.surface
            : Color.alphaBlend(
                theme.statusError.withValues(alpha: .14),
                theme.surface,
              );
        final statusStyle = Theme.of(context).textTheme.bodySmall?.copyWith(
          color: OpticalThemeData.legibleOn(
            isConnected ? theme.textDim : theme.statusError,
            statusFill,
          ),
          fontSize: largeNarrow ? 11 : 12.5,
          height: 1.2,
          fontFeatures: const [FontFeature.tabularFigures()],
        );

        final statusPill = Container(
          padding: EdgeInsets.symmetric(
            horizontal: compact ? 10 : 12,
            vertical: compact ? 5 : 7,
          ),
          decoration: BoxDecoration(
            color: statusFill,
            borderRadius: BorderRadius.circular(999),
            border: Border.all(
              color: !isConnected
                  ? theme.statusError.withValues(alpha: 0.40)
                  : theme.rimBorder,
              width: 1,
            ),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              ExcludeSemantics(
                child: Container(
                  width: 7,
                  height: 7,
                  decoration: BoxDecoration(
                    color: dotColor,
                    shape: BoxShape.circle,
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Flexible(
                child: Text(subtitle, style: statusStyle, softWrap: true),
              ),
            ],
          ),
        );

        if (compact) {
          return Row(
            crossAxisAlignment: CrossAxisAlignment.center,
            children: [
              Semantics(header: true, child: Text('工作站', style: titleStyle)),
              const SizedBox(width: 10),
              Expanded(
                child: Align(
                  alignment: Alignment.centerLeft,
                  child: statusPill,
                ),
              ),
              const SizedBox(width: 6),
              actions,
            ],
          );
        }

        return Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            if (largeNarrow)
              Wrap(
                alignment: WrapAlignment.spaceBetween,
                crossAxisAlignment: WrapCrossAlignment.center,
                spacing: 8,
                runSpacing: 6,
                children: [
                  Semantics(
                    header: true,
                    child: Text('工作站', style: titleStyle),
                  ),
                  actions,
                ],
              )
            else
              Row(
                crossAxisAlignment: CrossAxisAlignment.center,
                children: [
                  Expanded(
                    child: Align(
                      alignment: Alignment.centerLeft,
                      child: Semantics(
                        header: true,
                        child: Text('工作站', style: titleStyle),
                      ),
                    ),
                  ),
                  const SizedBox(width: 4),
                  actions,
                ],
              ),
            SizedBox(height: largeNarrow ? 4 : 8),
            statusPill,
          ],
        );
      },
    );
  }
}

class _CompactOpticalIconButton extends StatefulWidget {
  const _CompactOpticalIconButton({
    super.key,
    required this.tooltip,
    required this.assetPath,
    required this.onPressed,
    this.accented = false,
    this.spinning = false,
  });

  final String tooltip;
  final String assetPath;
  final VoidCallback onPressed;
  final bool accented;
  final bool spinning;

  @override
  State<_CompactOpticalIconButton> createState() =>
      _CompactOpticalIconButtonState();
}

class _CompactOpticalIconButtonState extends State<_CompactOpticalIconButton> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final bg = widget.accented
        ? theme.primaryContainer
        : theme.surface.withValues(alpha: theme.isDark ? 0.90 : 0.94);
    final iconColor = widget.accented ? theme.primaryOnContainer : theme.text;
    final borderColor = _focused
        ? theme.focusRing
        : widget.accented
        ? theme.primary.withValues(alpha: theme.isDark ? 0.36 : 0.28)
        : theme.controlBorder;

    return Tooltip(
      message: widget.tooltip,
      excludeFromSemantics: true,
      child: Semantics(
        button: true,
        label: widget.tooltip,
        child: Material(
          type: MaterialType.transparency,
          child: InkWell(
            onTap: widget.onPressed,
            onFocusChange: (v) {
              if (_focused != v) setState(() => _focused = v);
            },
            borderRadius: BorderRadius.circular(14),
            focusColor: theme.focusRing.withValues(alpha: 0.14),
            child: SizedBox(
              width: 48,
              height: 48,
              child: Center(
                child: Container(
                  width: 38,
                  height: 38,
                  decoration: BoxDecoration(
                    color: bg,
                    borderRadius: BorderRadius.circular(12),
                    border: Border.all(
                      color: borderColor,
                      width: _focused ? 2.0 : 1.0,
                    ),
                  ),
                  alignment: Alignment.center,
                  child: AnimatedOpacity(
                    duration: const Duration(milliseconds: 180),
                    opacity: widget.spinning ? 0.55 : 1.0,
                    child: OrchestellaIcon(
                      widget.assetPath,
                      size: 19,
                      color: iconColor,
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
