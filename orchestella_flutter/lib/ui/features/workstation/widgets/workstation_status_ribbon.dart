import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../core/glass/optical_glass_host.dart';

import '../../../core/icons/orchestella_icon_assets.g.dart';
import '../../../core/icons/orchestella_icons.dart';
import '../../../core/theme/optical_tokens.dart';
import '../../shared/section_masthead.dart';

/// A small masthead keeps system controls separate from session actions.
/// Every compact icon button retains a true >= 48x48dp touch target.
class WorkstationStatusRibbon extends StatelessWidget {
  const WorkstationStatusRibbon({
    super.key,
    required this.instanceCount,
    required this.runningCount,
    required this.isConnected,
    required this.isRefreshing,
    required this.onRefresh,
    required this.onOpenThemeStudio,
    required this.onOpenTools,
    this.compact = false,
  });

  final int instanceCount;
  final int runningCount;
  final bool isConnected;
  final bool isRefreshing;
  final VoidCallback onRefresh;
  final VoidCallback onOpenThemeStudio;
  final VoidCallback onOpenTools;
  final bool compact;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);

    final dotColor = !isConnected
        ? theme.statusError
        : runningCount > 0
        ? theme.positive
        : theme.statusIdle;

    final subtitle = !isConnected
        ? '宿主连接已中断'
        : '$instanceCount 个实例  ·  $runningCount 运行中';

    final actions = Row(
      key: const ValueKey('workstation_tool_cluster'),
      mainAxisSize: MainAxisSize.min,
      children: [
        _ToolButton(
          key: const ValueKey('workstation_theme_studio_btn'),
          tooltip: '主题与材质工作室',
          assetPath: OrchestellaIconAssets.icOePalette,
          accented: true,
          onPressed: onOpenThemeStudio,
        ),
        _ToolButton(
          key: const ValueKey('workstation_refresh_btn'),
          tooltip: '刷新工作站状态',
          assetPath: OrchestellaIconAssets.icOeRefresh,
          spinning: isRefreshing,
          onPressed: onRefresh,
        ),
        _ToolButton(
          key: const ValueKey('workstation_tools_btn'),
          tooltip: '工作站工具',
          assetPath: OrchestellaIconAssets.icOeTools,
          onPressed: onOpenTools,
        ),
      ],
    );

    return SectionMasthead(
      title: '工作站',
      compact: compact,
      subtitle: subtitle,
      dotColor: dotColor,
      warning: !isConnected,
      action: actions,
    );
  }
}

class _ToolButton extends StatelessWidget {
  const _ToolButton({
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
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final icon = Center(
      child: OrchestellaIcon(
        assetPath,
        size: 18,
        color: spinning
            ? theme.textDim
            : accented
            ? theme.canvasInk(theme.primary)
            : theme.text,
      ),
    );
    final colors = prism.Theme.of(context).colorScheme;
    final regular = prism.LiquidGlassStyle.regular(colors);
    // Keep the 35dp toolbar buttons on the shared blur=2.5 atlas band instead
    // of allocating three unshared full-DPR blur=0 + hazeBlur=15.6 bands.
    final buttonGlassStyle = prism.LiquidGlassStyle(
      tint: regular.tint,
      blur: regular.blur,
      refraction: 24,
      bevel: 10,
      saturation: regular.saturation,
      rim: 0.35,
      rimWidth: regular.rimWidth,
      rimTail: regular.rimTail,
      rimFocus: regular.rimFocus,
      rimAdded: regular.rimAdded,
      hairline: regular.hairline,
      hairlineSide: regular.hairlineSide,
    );
    return Tooltip(
      message: tooltip,
      excludeFromSemantics: true,
      child: prism.PressSurface(
        shape: prism.AppShape.full,
        fill: Colors.transparent,
        onPressed: onPressed,
        tapTarget: const Size.square(48),
        child: Semantics(
          label: tooltip,
          child: SizedBox.square(
            dimension: 35,
            child: OrchestellaGlassHost.admitsTrack(context)
                ? prism.LiquidGlass(style: buttonGlassStyle, child: icon)
                : DecoratedBox(
                    decoration: BoxDecoration(
                      shape: BoxShape.circle,
                      color: theme.bubble,
                    ),
                    child: icon,
                  ),
          ),
        ),
      ),
    );
  }
}
