import 'package:flutter/foundation.dart' show kDebugMode;
import 'package:flutter/services.dart'
    show MethodChannel, MissingPluginException, PlatformException;
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/theme/optical_signature.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../instances/instance_catalog.dart';
import '../shared/section_masthead.dart';
import '../workstation/workstation_view_model.dart';

/// Phase 2 Stage 2C — Settings Hub (Config Tab) uniting Theme & Material Studio,
/// System & Mirror Preferences, Backup & Migration, Guest Features, Compatibility,
/// Diagnostics Log Viewer, and About.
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
  bool _themeBannerFocused = false;
  ServerPowerStatusData? _powerStatus;
  static const _compat = MethodChannel('orchestella/compat/v1');
  bool _hasCompat = false;

  @override
  void initState() {
    super.initState();
    _loadPowerStatus();
    if (kDebugMode) _checkCompat();
  }

  Future<void> _checkCompat() async {
    try {
      final available = await _compat.invokeMethod<bool>('available');
      if (mounted && available == true) setState(() => _hasCompat = true);
    } on MissingPluginException {
      // Only internal Android debug builds include the userspace lab.
    } on PlatformException {
      // Keep the entry hidden if the host cannot confirm availability.
    }
  }

  Future<void> _openCompat() async {
    try {
      await _compat.invokeMethod<void>('open');
    } on MissingPluginException {
      _showFeedback('当前构建未包含轻量引擎。', isError: true);
    } on PlatformException {
      _showFeedback('轻量引擎启动失败，请重新打开工作站。', isError: true);
    }
  }

  Future<void> _loadPowerStatus() async {
    try {
      final status = await widget.viewModel.getServerPowerStatus();
      if (mounted) {
        setState(() => _powerStatus = status);
      }
    } catch (_) {
      // Optional on legacy fakes; leave null cleanly.
    }
  }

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
                    SectionMasthead(title: '配置与系统', compact: widget.compact),
                    const SizedBox(height: 12),
                    if (_feedback != null) ...[
                      if (_feedbackError)
                        OpticalErrorBanner(
                          message: _feedback!,
                          onDismiss: () => setState(() => _feedback = null),
                        )
                      else
                        OpticalInfoBanner(message: _feedback!),
                      const SizedBox(height: 12),
                    ],

                    LayoutBuilder(
                      builder: (context, box) {
                        final muted = OpticalSurfaceCard.inkOnCard(
                          context,
                          theme.textDim,
                          hero: true,
                        );
                        final appearance = OpticalSurfaceCard(
                          key: const ValueKey('appearance_panel'),

                          heroHighlight: true,
                          focused: _themeBannerFocused,
                          hasBackdropArtwork: theme.hasWallpaper,
                          padding: EdgeInsets.zero,
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              Semantics(
                                button: true,
                                child: InkWell(
                                  key: const ValueKey(
                                    'settings_open_theme_studio_btn',
                                  ),
                                  borderRadius: BorderRadius.circular(
                                    theme.cornerRadius,
                                  ),
                                  onTap: vm.openThemeStudio,
                                  onFocusChange: (f) =>
                                      setState(() => _themeBannerFocused = f),
                                  child: Padding(
                                    padding: const EdgeInsets.all(16),
                                    child: Row(
                                      children: [
                                        OrchestellaIcon(
                                          OrchestellaIconAssets.icOePalette,
                                          size: 22,
                                          color: OpticalSurfaceCard.inkOnCard(
                                            context,
                                            theme.primary,
                                            hero: true,
                                          ),
                                        ),
                                        const SizedBox(width: 12),
                                        Expanded(
                                          child: Column(
                                            crossAxisAlignment:
                                                CrossAxisAlignment.start,
                                            children: [
                                              Text(
                                                '主题与材质工作室',
                                                style: Theme.of(context)
                                                    .textTheme
                                                    .titleMedium
                                                    ?.copyWith(
                                                      color: theme.text,
                                                      fontWeight:
                                                          FontWeight.w600,
                                                    ),
                                              ),
                                              const SizedBox(height: 3),
                                              Text(
                                                OpticalSignature.nameOf(
                                                  theme,
                                                  vm.themeTokens,
                                                ),
                                                style: Theme.of(context)
                                                    .textTheme
                                                    .bodySmall
                                                    ?.copyWith(color: muted),
                                              ),
                                            ],
                                          ),
                                        ),
                                        if (box.maxWidth >
                                            350 *
                                                MediaQuery.textScalerOf(context)
                                                    .scale(1)) ...[
                                          const SizedBox(width: 8),
                                          Text(
                                            '${theme.surfaceOpacityPercent}%',
                                            semanticsLabel:
                                                '表面不透明度 ${theme.surfaceOpacityPercent}%',
                                            style: Theme.of(context)
                                                .textTheme
                                                .labelMedium
                                                ?.copyWith(
                                                  color: muted,
                                                  fontFeatures: const [
                                                    FontFeature.tabularFigures(),
                                                  ],
                                                ),
                                          ),
                                        ],
                                        const SizedBox(width: 8),
                                        Icon(
                                          Icons.arrow_forward_rounded,
                                          size: 21,
                                          color: OpticalSurfaceCard.inkOnCard(
                                            context,
                                            theme.primary,
                                            hero: true,
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                ),
                              ),
                            ],
                          ),
                        );
                        final system = OpticalSurfaceCard(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 14,
                            vertical: 10,
                          ),
                          hasBackdropArtwork: theme.hasWallpaper,
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              _GroupTitle(label: '偏好设置'),
                              _SettingsNavTile(
                                key: const ValueKey('settings_nav_system'),
                                iconAsset: OrchestellaIconAssets.icSymSettings,
                                title: '系统与镜像源',
                                subtitle: '终端、动效与电池策略',
                                onTap: () => vm.openSettingsSubpage('system'),
                              ),
                              _SettingsNavTile(
                                key: const ValueKey(
                                  'settings_nav_guest_features',
                                ),
                                iconAsset: OrchestellaGlyphs.features,
                                title: '访客增强特性',
                                subtitle: 'Docker、开发工具与本地编辑器',
                                onTap: () =>
                                    vm.openSettingsSubpage('guest_features'),
                              ),
                              _SettingsNavTile(
                                key: const ValueKey('settings_nav_compat'),
                                iconAsset: OrchestellaIconAssets.icOeShield,
                                title: '兼容性与引擎说明',
                                subtitle: 'UML、QEMU 与 AVF',
                                onTap: () => vm.openSettingsSubpage('compat'),
                              ),
                              if (_hasCompat)
                                _SettingsNavTile(
                                  key: const ValueKey(
                                    'settings_nav_compat_lab',
                                  ),
                                  iconAsset:
                                      OrchestellaIconAssets.icSymTerminal,
                                  title: '轻量 Linux · 实验版',
                                  subtitle: '共享 Android 内核，试用 ARM64 命令行',
                                  onTap: _openCompat,
                                ),
                            ],
                          ),
                        );
                        final backup = OpticalSurfaceCard(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 14,
                            vertical: 12,
                          ),
                          hasBackdropArtwork: theme.hasWallpaper,
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              _GroupTitle(label: '数据与诊断'),
                              _SettingsNavTile(
                                key: const ValueKey(
                                  'settings_backup_export_btn',
                                ),
                                iconAsset: OrchestellaIconAssets.icOeBackup,
                                title: '导出实例备份',
                                subtitle: active == null
                                    ? '暂无可导出的实例'
                                    : () {
                                        final activeLabel =
                                            disambiguatedInstanceLabel(
                                              active,
                                              vm.snapshot?.instances ??
                                                  const <InstanceSummary>[],
                                            );
                                        return active.status ==
                                                InstanceStatus.stopped
                                            ? '$activeLabel · ZIP'
                                            : '请先关闭 $activeLabel';
                                      }(),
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
                                key: const ValueKey(
                                  'settings_backup_import_btn',
                                ),
                                iconAsset: OrchestellaIconAssets.icOeImport,
                                title: '从备份恢复实例',
                                subtitle: '选择 ZIP 归档',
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
                                title: '诊断日志',
                                subtitle: '控制台与应用日志',
                                onTap: () => vm.openSettingsSubpage('logs'),
                              ),
                            ],
                          ),
                        );
                        final about = OpticalSurfaceCard(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 14,
                            vertical: 10,
                          ),
                          hasBackdropArtwork: theme.hasWallpaper,
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              _GroupTitle(label: '关于与版本'),
                              _SettingsNavTile(
                                key: const ValueKey('settings_nav_about'),
                                iconAsset: OrchestellaIconAssets.icSymInfo,
                                title: '关于 Orchestella',
                                subtitle: '检查更新、项目作者与开源许可',
                                onTap: () => vm.openSettingsSubpage('about'),
                              ),
                            ],
                          ),
                        );
                        final connections = OpticalSurfaceCard(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 14,
                            vertical: 10,
                          ),
                          hasBackdropArtwork: theme.hasWallpaper,
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              _GroupTitle(label: '连接与网络'),
                              _SettingsNavTile(
                                key: const ValueKey('settings_nav_connections'),
                                iconAsset: OrchestellaIconAssets.icOeSsh,
                                title: 'SSH 连接与端口转发',
                                subtitle: '连接配置与转发规则',
                                onTap: vm.openConnections,
                              ),
                            ],
                          ),
                        );
                        final powerStatus = _powerStatus;
                        final serverBase = OpticalSurfaceCard(
                          key: const ValueKey('settings_server_base_card'),
                          padding: const EdgeInsets.symmetric(
                            horizontal: 14,
                            vertical: 10,
                          ),
                          hasBackdropArtwork: theme.hasWallpaper,
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              _GroupTitle(label: '服务器底座状态'),
                              Padding(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 4,
                                  vertical: 6,
                                ),
                                child: Text(
                                  powerStatus == null
                                      ? '正在读取 WakeLock / WifiLock 与电池豁免状态…'
                                      : '电池优化：${powerStatus.isIgnoringBatteryOptimizations ? '已豁免' : '受系统限制'} · '
                                            'WakeLock：${powerStatus.wakeLockHeld ? '持有中' : '未持有'} · '
                                            'WifiLock：${powerStatus.wifiLockHeld ? '持有中' : '未持有'}\n'
                                            '活跃租约（${powerStatus.activeLeaseCount}）：'
                                            '${powerStatus.activeLeaseSummary.isEmpty ? '无' : powerStatus.activeLeaseSummary}',
                                  key: const ValueKey(
                                    'settings_hub_power_summary',
                                  ),
                                  style: Theme.of(context).textTheme.bodySmall
                                      ?.copyWith(
                                        color: OpticalSurfaceCard.inkOnCard(
                                          context,
                                          theme.textDim,
                                        ),
                                      ),
                                ),
                              ),
                              _SettingsNavTile(
                                key: const ValueKey('settings_hub_battery_btn'),
                                iconAsset: OrchestellaIconAssets.icSymBolt,
                                title: '打开系统电池优化设置',
                                subtitle:
                                    powerStatus
                                            ?.isIgnoringBatteryOptimizations ==
                                        true
                                    ? '当前已加入后台白名单'
                                    : '建议设为不受限制，保障长驻 SSH 与服务稳定',
                                onTap: () async {
                                  final res = await vm
                                      .openBatteryOptimizationSettings();
                                  _showFeedback(
                                    res.message ?? '已打开系统电池优化设置',
                                    isError:
                                        res.status == CommandStatus.failed ||
                                        res.status == CommandStatus.rejected,
                                  );
                                  await _loadPowerStatus();
                                },
                              ),
                            ],
                          ),
                        );
                        final scale =
                            MediaQuery.textScalerOf(context).scale(14) / 14;
                        if (box.maxWidth < 720 * scale) {
                          return Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            spacing: 12,
                            children: [
                              appearance,
                              system,
                              connections,
                              backup,
                              about,
                              serverBase,
                            ],
                          );
                        }
                        return Column(
                          crossAxisAlignment: CrossAxisAlignment.stretch,
                          spacing: 16,
                          children: [
                            appearance,
                            Row(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              spacing: 16,
                              children: [
                                Expanded(
                                  child: Column(
                                    spacing: 16,
                                    crossAxisAlignment:
                                        CrossAxisAlignment.stretch,
                                    children: [system, connections, serverBase],
                                  ),
                                ),
                                Expanded(
                                  child: Column(
                                    spacing: 16,
                                    crossAxisAlignment:
                                        CrossAxisAlignment.stretch,
                                    children: [backup, about],
                                  ),
                                ),
                              ],
                            ),
                          ],
                        );
                      },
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
    return Align(
      alignment: AlignmentDirectional.centerStart,
      child: Semantics(
        header: true,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(4, 2, 4, 5),
          child: Text(
            label,
            style: Theme.of(context).textTheme.titleSmall?.copyWith(
              color: OpticalSurfaceCard.inkOnCard(context, theme.primary),
              fontWeight: FontWeight.w600,
            ),
          ),
        ),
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
    final ink = OpticalSurfaceCard.inkOnCard(context, theme.textDim);
    return prism.PressSurface(
      shape: theme.roundedActionShape,
      fill: Colors.transparent,
      childFills: true,
      onPressed: onTap,
      child: prism.ListRow(
        padding: const EdgeInsets.symmetric(horizontal: 4),
        minHeight: 54,
        horizontalTitleGap: 12,
        leading: OrchestellaIcon(iconAsset, size: 20, color: ink),
        title: Text(
          title,
          style: Theme.of(context).textTheme.titleSmall
              ?.copyWith(fontWeight: FontWeight.w600, color: theme.text),
        ),
        subtitle: Text(
          subtitle,
          style: Theme.of(context).textTheme.bodySmall?.copyWith(color: ink),
        ),
        trailing: Icon(Icons.chevron_right_rounded, color: ink, size: 18),
      ),
    );
  }
}
