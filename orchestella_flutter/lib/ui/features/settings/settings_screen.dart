import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';

/// Phase 2 Stage 2C — Settings Hub (Config Tab) uniting Theme & Material Studio,
/// System & Mirror Preferences, Backup & Migration, Guest Features, Compatibility,
/// Diagnostics Log Viewer, and About / Legacy Rollback.
class SettingsScreen extends StatefulWidget {
  const SettingsScreen({
    super.key,
    required this.viewModel,
    required this.dockHeightReserve,
    required this.compact,
  });

  final WorkstationViewModel viewModel;
  final double dockHeightReserve;
  final bool compact;

  @override
  State<SettingsScreen> createState() => _SettingsScreenState();
}

class _SettingsScreenState extends State<SettingsScreen> {
  String? _feedback;
  bool _feedbackError = false;

  void _showFeedback(String message, {bool isError = false}) {
    if (!mounted) return;
    setState(() {
      _feedback = message;
      _feedbackError = isError;
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final vm = widget.viewModel;
    final active = vm.activeInstance;

    return CustomScrollView(
      key: const ValueKey('settings_hub_scroll_view'),
      slivers: [
        SliverPadding(
          padding: EdgeInsets.fromLTRB(
            16,
            widget.compact ? 8 : 14,
            16,
            widget.dockHeightReserve + 32,
          ),
          sliver: SliverToBoxAdapter(
            child: Center(
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 960),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Text(
                      '配置与系统',
                      style: Theme.of(context).textTheme.headlineSmall
                          ?.copyWith(
                            color: theme.text,
                            fontWeight: FontWeight.w700,
                          ),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      '所有偏好与主题实时写回 Android 原生存储真源',
                      style: Theme.of(context).textTheme.bodySmall
                          ?.copyWith(color: theme.textDim),
                    ),
                    if (_feedback != null) ...[
                      const SizedBox(height: 12),
                      if (_feedbackError)
                        OpticalErrorBanner(
                          message: _feedback!,
                          onDismiss: () => setState(() => _feedback = null),
                        )
                      else
                        OpticalSurfaceCard(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 14,
                            vertical: 10,
                          ),
                          child: Row(
                            children: [
                              OrchestellaIcon(
                                OrchestellaIconAssets.icSymInfo,
                                size: 18,
                                color: theme.primary,
                              ),
                              const SizedBox(width: 10),
                              Expanded(
                                child: Text(
                                  _feedback!,
                                  style: Theme.of(context).textTheme.bodySmall
                                      ?.copyWith(color: theme.text),
                                ),
                              ),
                            ],
                          ),
                        ),
                    ],
                    const SizedBox(height: 12),

                    // Featured Theme & Material Studio Banner Card
                    OpticalSurfaceCard(
                      emphasized: true,
                      heroHighlight: true,
                      hasBackdropArtwork: theme.hasWallpaper,
                      padding: const EdgeInsets.all(16),
                      child: InkWell(
                        key: const ValueKey('settings_open_theme_studio_btn'),
                        borderRadius: BorderRadius.circular(theme.cornerRadius),
                        onTap: vm.openThemeStudio,
                        child: Row(
                          children: [
                            Container(
                              width: 48,
                              height: 48,
                              decoration: BoxDecoration(
                                color: theme.primaryContainer,
                                borderRadius: BorderRadius.circular(14),
                                border: Border.all(
                                  color: theme.primary.withValues(alpha: 0.4),
                                ),
                              ),
                              child: Center(
                                child: OrchestellaIcon(
                                  OrchestellaIconAssets.icOePalette,
                                  size: 24,
                                  color: theme.primary,
                                ),
                              ),
                            ),
                            const SizedBox(width: 14),
                            Expanded(
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Text(
                                    '主题与材质工作室',
                                    style: Theme.of(context)
                                        .textTheme
                                        .titleMedium
                                        ?.copyWith(
                                          color: theme.text,
                                          fontWeight: FontWeight.w700,
                                        ),
                                  ),
                                  const SizedBox(height: 3),
                                  Text(
                                    '当前主题：${theme.themeId} · 42 套预设、强调色、壁纸与三档液态玻璃实时预览',
                                    style: Theme.of(context).textTheme.bodySmall
                                        ?.copyWith(color: theme.textDim),
                                  ),
                                ],
                              ),
                            ),
                            Icon(
                              Icons.chevron_right_rounded,
                              color: theme.primary,
                            ),
                          ],
                        ),
                      ),
                    ),

                    const SizedBox(height: 12),

                    // Group 1: System, Mirror & Terminal Settings
                    OpticalSurfaceCard(
                      padding: const EdgeInsets.all(14),
                      hasBackdropArtwork: theme.hasWallpaper,
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          _GroupTitle(label: '系统、镜像源与终端'),
                          _SettingsNavTile(
                            key: const ValueKey('settings_nav_system'),
                            iconAsset: OrchestellaIconAssets.icSymSettings,
                            title: '系统与镜像源设置',
                            subtitle: '镜像源策略、电池策略、终端渲染器/震动/常亮、UML SHM 与工作台布局（18+ 键同步）',
                            onTap: () => vm.openSettingsSubpage('system'),
                          ),
                          _SettingsNavTile(
                            key: const ValueKey('settings_nav_guest_features'),
                            iconAsset: OrchestellaIconAssets.icSymRocket,
                            title: '访客增强特性',
                            subtitle: '一键开发工具链命令、SSH 服务、本地编辑器与桌面门控状态',
                            onTap: () =>
                                vm.openSettingsSubpage('guest_features'),
                          ),
                          _SettingsNavTile(
                            key: const ValueKey('settings_nav_compat'),
                            iconAsset: OrchestellaIconAssets.icOeShield,
                            title: '兼容性与引擎说明',
                            subtitle: 'AVF / pVM 限制说明、UML 16 KB 页兼容与原生边界',
                            onTap: () => vm.openSettingsSubpage('compat'),
                          ),
                        ],
                      ),
                    ),

                    const SizedBox(height: 12),

                    // Group 2: Backup, Migration & Diagnostics
                    OpticalSurfaceCard(
                      padding: const EdgeInsets.all(14),
                      hasBackdropArtwork: theme.hasWallpaper,
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          _GroupTitle(label: '备份迁移与诊断日志'),
                          _SettingsNavTile(
                            key: const ValueKey('settings_backup_export_btn'),
                            iconAsset: OrchestellaIconAssets.icOeBackup,
                            title: '导出实例冷备份（SAF）',
                            subtitle: active == null
                                ? '暂无可导出的实例'
                                : '当前焦点：${active.name}（需关机态导出 ZIP 归档）',
                            onTap: () async {
                              if (active == null) {
                                _showFeedback('暂无可导出的实例', isError: true);
                                return;
                              }
                              final res = await vm.exportInstanceBackup(
                                active.id,
                              );
                              _showFeedback(
                                res.message ?? '已请求冷备份导出',
                                isError:
                                    res.status == CommandStatus.failed ||
                                    res.status == CommandStatus.rejected,
                              );
                            },
                          ),
                          _SettingsNavTile(
                            key: const ValueKey('settings_backup_import_btn'),
                            iconAsset: OrchestellaIconAssets.icOeImport,
                            title: '导入实例归档（SAF）',
                            subtitle: '从本地或外部存储恢复完整 Linux 实例镜像',
                            onTap: () async {
                              final res = await vm.importInstanceArchive();
                              _showFeedback(
                                res.message ?? '已打开归档选择器',
                                isError:
                                    res.status == CommandStatus.failed ||
                                    res.status == CommandStatus.rejected,
                              );
                            },
                          ),
                          _SettingsNavTile(
                            key: const ValueKey('settings_nav_logs'),
                            iconAsset: OrchestellaIconAssets.icOeLog,
                            title: '诊断日志查看器',
                            subtitle: 'Linux 控制台日志与应用进程日志，支持级别筛选、搜索、复制与导出',
                            onTap: () => vm.openSettingsSubpage('logs'),
                          ),
                        ],
                      ),
                    ),

                    const SizedBox(height: 12),

                    // Group 3: About & Legacy Rollback
                    OpticalSurfaceCard(
                      padding: const EdgeInsets.all(14),
                      hasBackdropArtwork: theme.hasWallpaper,
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          _GroupTitle(label: '关于与退路开关'),
                          _SettingsNavTile(
                            key: const ValueKey('settings_nav_about'),
                            iconAsset: OrchestellaIconAssets.icSymInfo,
                            title: '关于 Orchestella',
                            subtitle: '构建版本、架构信息、开源许可与旧版 Compose 外壳退路开关',
                            onTap: () => vm.openSettingsSubpage('about'),
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ],
    );
  }
}

class _GroupTitle extends StatelessWidget {
  const _GroupTitle({required this.label});

  final String label;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 2, 4, 8),
      child: Text(
        label,
        style: Theme.of(context).textTheme.labelMedium
            ?.copyWith(color: theme.primary, fontWeight: FontWeight.w700),
      ),
    );
  }
}

class _SettingsNavTile extends StatelessWidget {
  const _SettingsNavTile({
    super.key,
    required this.iconAsset,
    required this.title,
    required this.subtitle,
    required this.onTap,
  });

  final String iconAsset;
  final String title;
  final String subtitle;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Padding(
      padding: const EdgeInsets.only(bottom: 6),
      child: Material(
        color: theme.surfaceRaised,
        borderRadius: BorderRadius.circular(14),
        child: InkWell(
          borderRadius: BorderRadius.circular(14),
          onTap: onTap,
          child: ConstrainedBox(
            constraints: const BoxConstraints(minHeight: 56),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
              child: Row(
                children: [
                  OrchestellaIcon(iconAsset, size: 20, color: theme.primary),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          title,
                          style: Theme.of(context).textTheme.bodyMedium
                              ?.copyWith(
                                color: theme.text,
                                fontWeight: FontWeight.w600,
                              ),
                        ),
                        const SizedBox(height: 2),
                        Text(
                          subtitle,
                          style: Theme.of(context).textTheme.bodySmall
                              ?.copyWith(color: theme.textDim),
                        ),
                      ],
                    ),
                  ),
                  Icon(Icons.chevron_right_rounded, color: theme.textDim),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
