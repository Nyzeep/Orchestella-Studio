import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';

/// Phase 2 Stage 2C — About Orchestella Screen replacing `AboutActivity`,
/// featuring mascot artwork, build/architecture facts, open-source licenses,
/// and developer fallback switch to legacy Compose shell (`FlutterShellConfig`).
class AboutScreen extends StatefulWidget {
  const AboutScreen({
    super.key,
    required this.viewModel,
    required this.onClose,
  });

  final WorkstationViewModel viewModel;
  final VoidCallback onClose;

  @override
  State<AboutScreen> createState() => _AboutScreenState();
}

class _AboutScreenState extends State<AboutScreen> {
  AppAboutInfoData? _about;
  bool _flutterShellEnabled = true;
  bool _loading = true;
  bool _showLicenses = false;
  String? _feedback;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final results = await Future.wait([
        widget.viewModel.getAppAboutInfo(),
        widget.viewModel.getAppSettings(),
      ]);
      if (!mounted) return;
      setState(() {
        _about = results[0] as AppAboutInfoData;
        _flutterShellEnabled =
            (results[1] as AppSettingsData).flutterShellEnabled;
        _loading = false;
      });
    } catch (_) {
      if (!mounted) return;
      setState(() => _loading = false);
    }
  }

  Future<void> _switchToLegacyShell() async {
    final confirmed = await OpticalConfirmDialog.show(
      context,
      title: '切换至旧版 Compose 外壳',
      message: '将把 FlutterShellConfig 设为关闭，并打开旧版 Compose 工作站页面（保留全部实例与主题数据）。您随时可在设置中切回 Flutter 外壳。',
      confirmLabel: '切换旧版外壳',
    );
    if (confirmed == null || !mounted) return;
    await widget.viewModel.setFlutterShellEnabled(false);
    await widget.viewModel.openLegacyRoute('legacy_workstation');
    if (mounted) {
      setState(() {
        _flutterShellEnabled = false;
        _feedback = '已切换至旧版 Compose 退路外壳';
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final info = _about;

    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) widget.onClose();
      },
      child: Stack(
        fit: StackFit.expand,
        children: [
          OpticalWorkbenchBackdrop(mode: widget.viewModel.backdropMode),
          SafeArea(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(8, 8, 12, 6),
                  child: Row(
                    children: [
                      SizedBox(
                        width: 48,
                        height: 48,
                        child: IconButton(
                          key: const ValueKey('about_back_btn'),
                          tooltip: '返回',
                          onPressed: widget.onClose,
                          icon: Icon(
                            Icons.arrow_back_rounded,
                            color: theme.text,
                          ),
                        ),
                      ),
                      Expanded(
                        child: Semantics(
                          header: true,
                          child: Text(
                            '关于 Orchestella',
                            style: Theme.of(context).textTheme.titleMedium
                                ?.copyWith(
                                  color: theme.text,
                                  fontWeight: FontWeight.w700,
                                ),
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
                Expanded(
                  child: _loading || info == null
                      ? const Center(child: CircularProgressIndicator())
                      : SingleChildScrollView(
                          padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                          child: Center(
                            child: ConstrainedBox(
                              constraints: const BoxConstraints(maxWidth: 840),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.stretch,
                                children: [
                                  OpticalSurfaceCard(
                                    emphasized: true,
                                    heroHighlight: true,
                                    padding: const EdgeInsets.all(20),
                                    child: Row(
                                      children: [
                                        ClipRRect(
                                          borderRadius: BorderRadius.circular(
                                            18,
                                          ),
                                          child: Image.asset(
                                            OrchestellaIconAssets
                                                .mascotOriginal,
                                            width: 68,
                                            height: 68,
                                            fit: BoxFit.cover,
                                            excludeFromSemantics: true,
                                          ),
                                        ),
                                        const SizedBox(width: 14),
                                        Expanded(
                                          child: Column(
                                            crossAxisAlignment:
                                                CrossAxisAlignment.start,
                                            children: [
                                              Text(
                                                info.appName,
                                                style: Theme.of(context)
                                                    .textTheme
                                                    .headlineSmall
                                                    ?.copyWith(
                                                      color: theme.text,
                                                      fontWeight:
                                                          FontWeight.w700,
                                                    ),
                                              ),
                                              const SizedBox(height: 2),
                                              Text(
                                                '版本 ${info.versionName} (${info.versionCode}) · ${info.buildChannel}',
                                                style: Theme.of(context)
                                                    .textTheme
                                                    .bodySmall
                                                    ?.copyWith(
                                                      color: OpticalSurfaceCard
                                                          .inkOnCard(
                                                            context,
                                                            theme.primary,
                                                            hero: true,
                                                          ),
                                                    ),
                                              ),
                                              const SizedBox(height: 2),
                                              Text(
                                                info.flutterEngineSummary,
                                                style: Theme.of(context)
                                                    .textTheme
                                                    .bodySmall
                                                    ?.copyWith(
                                                      color: theme.textDim,
                                                    ),
                                              ),
                                            ],
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(height: 12),
                                  OpticalSurfaceCard(
                                    padding: const EdgeInsets.all(16),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        _InfoLine(
                                          label: '应用包名',
                                          value: info.packageName,
                                        ),
                                        _InfoLine(
                                          label: '目标 ABI',
                                          value: info.architecture,
                                        ),
                                        _InfoLine(
                                          label: '永久原生页面',
                                          value: 'TerminalActivity / DesktopActivity / LocalEditorActivity',
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(height: 12),
                                  OpticalSurfaceCard(
                                    padding: const EdgeInsets.all(16),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.stretch,
                                      children: [
                                        Text(
                                          '开发者退路与外壳切换（FlutterShellConfig）',
                                          style: Theme.of(context)
                                              .textTheme
                                              .titleSmall
                                              ?.copyWith(
                                                color: theme.text,
                                                fontWeight: FontWeight.w700,
                                              ),
                                        ),
                                        const SizedBox(height: 6),
                                        Text(
                                          '保留旧版 Compose/XML Activity 作为零风险回滚退路，绝不删除既有业务逻辑。',
                                          style: Theme.of(context)
                                              .textTheme
                                              .bodySmall
                                              ?.copyWith(color: theme.textDim),
                                        ),
                                        if (_feedback != null) ...[
                                          const SizedBox(height: 8),
                                          Semantics(
                                            container: true,
                                            liveRegion: true,
                                            child: Text(
                                              _feedback!,
                                              style: Theme.of(context)
                                                  .textTheme
                                                  .bodySmall
                                                  ?.copyWith(
                                                    color: OpticalSurfaceCard
                                                        .inkOnCard(
                                                          context,
                                                          theme.primary,
                                                        ),
                                                  ),
                                            ),
                                          ),
                                        ],
                                        const SizedBox(height: 10),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'about_flutter_shell_switch',
                                          ),
                                          contentPadding: EdgeInsets.zero,
                                          title: const Text(
                                            '默认使用 Flutter 光学工作台外壳',
                                          ),
                                          value: _flutterShellEnabled,
                                          onChanged: (v) async {
                                            await widget.viewModel
                                                .setFlutterShellEnabled(v);
                                            if (mounted) {
                                              setState(() {
                                                _flutterShellEnabled = v;
                                                _feedback = v
                                                    ? '已启用 Flutter 默认入口'
                                                    : '已停用 Flutter 默认入口（下次启动进入旧版 Compose）';
                                              });
                                            }
                                          },
                                        ),
                                        ConstrainedBox(
                                          constraints: const BoxConstraints(
                                            minHeight: 48,
                                          ),
                                          child: OutlinedButton.icon(
                                            key: const ValueKey(
                                              'about_fallback_legacy_btn',
                                            ),
                                            onPressed: _switchToLegacyShell,
                                            icon: OrchestellaIcon(
                                              OrchestellaIconAssets.icOeTools,
                                              size: 16,
                                              color: theme.text,
                                            ),
                                            label: Text(
                                              '立即切回旧版 Compose 外壳',
                                              style: TextStyle(
                                                color: theme.text,
                                              ),
                                            ),
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(height: 12),
                                  OpticalSurfaceCard(
                                    padding: const EdgeInsets.all(16),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.stretch,
                                      children: [
                                        Row(
                                          children: [
                                            Expanded(
                                              child: Text(
                                                '第三方开源许可声明',
                                                style: Theme.of(context)
                                                    .textTheme
                                                    .titleSmall
                                                    ?.copyWith(
                                                      color: theme.text,
                                                      fontWeight:
                                                          FontWeight.w700,
                                                    ),
                                              ),
                                            ),
                                            ConstrainedBox(
                                              constraints: const BoxConstraints(
                                                minHeight: 48,
                                              ),
                                              child: TextButton(
                                                key: const ValueKey(
                                                  'about_toggle_licenses_btn',
                                                ),
                                                onPressed: () => setState(
                                                  () => _showLicenses =
                                                      !_showLicenses,
                                                ),
                                                child: Text(
                                                  _showLicenses ? '收起' : '展开查看',
                                                ),
                                              ),
                                            ),
                                          ],
                                        ),
                                        if (_showLicenses) ...[
                                          const SizedBox(height: 8),
                                          SelectionArea(
                                            child: Text(
                                              info.licensesText,
                                              style: Theme.of(context)
                                                  .textTheme
                                                  .bodySmall
                                                  ?.copyWith(
                                                    color: theme.textDim,
                                                    fontFamily: 'monospace',
                                                  ),
                                            ),
                                          ),
                                        ],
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
            ),
          ),
        ],
      ),
    );
  }
}

class _InfoLine extends StatelessWidget {
  const _InfoLine({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final textScale = MediaQuery.textScalerOf(context).scale(1.0);
    return LayoutBuilder(
      builder: (context, constraints) {
        final stack = textScale >= 1.5 || constraints.maxWidth < 340;
        if (stack) {
          return Padding(
            padding: const EdgeInsets.symmetric(vertical: 4),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  label,
                  style: Theme.of(context).textTheme.bodySmall
                      ?.copyWith(color: theme.textDim),
                ),
                const SizedBox(height: 2),
                Text(
                  value,
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: theme.text,
                    fontFamily: 'monospace',
                  ),
                ),
              ],
            ),
          );
        }
        return Padding(
          padding: const EdgeInsets.symmetric(vertical: 4),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              SizedBox(
                width: 96,
                child: Text(
                  label,
                  style: Theme.of(context).textTheme.bodySmall
                      ?.copyWith(color: theme.textDim),
                ),
              ),
              Expanded(
                child: Text(
                  value,
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: theme.text,
                    fontFamily: 'monospace',
                  ),
                ),
              ),
            ],
          ),
        );
      },
    );
  }
}
