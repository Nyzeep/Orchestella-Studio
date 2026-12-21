import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';
import 'about_actions.dart';

/// Build and licensing information for the installed app.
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
  bool _loading = true;
  bool _showLicenses = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final about = await widget.viewModel.getAppAboutInfo();
      if (!mounted) return;
      setState(() {
        _about = about;
        _loading = false;
      });
    } catch (_) {
      if (!mounted) return;
      setState(() => _loading = false);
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
          OpticalWorkbenchBackdrop(
            mode: widget.viewModel.backdropMode,
            wallpaperBlurSigma: widget.viewModel.wallpaperBlurSigma,
          ),
          SafeArea(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                OpticalPageBar(
                  backKey: const ValueKey('about_back_btn'),
                  onBack: widget.onClose,
                  title: '关于 Orchestella',
                ),
                Expanded(
                  child: _loading
                      ? const Center(
                          child: prism.ActivityIndicator(semanticLabel: '加载中'),
                        )
                      : info == null
                      ? Center(
                          child: TextButton(
                            onPressed: _load,
                            child: const Text("重新加载版本信息"),
                          ),
                        )
                      : SingleChildScrollView(
                          padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                          child: Center(
                            child: ConstrainedBox(
                              constraints: const BoxConstraints(maxWidth: 840),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.stretch,
                                children: [
                                  OpticalSurfaceCard(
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
                                                      color:
                                                          OpticalSurfaceCard.inkOnCard(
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
                                  AboutActions(
                                    preview: info.buildChannel == 'preview',
                                  ),
                                  const SizedBox(height: 12),
                                  OpticalSurfaceCard(
                                    flat: true,
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 8,
                                      vertical: 12,
                                    ),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        const OpticalSectionHeading(
                                          icon: Icons.memory_rounded,
                                          title: '构建信息',
                                        ),
                                        const SizedBox(height: 12),
                                        _InfoLine(
                                          label: '应用包名',
                                          value: info.packageName,
                                        ),
                                        _InfoLine(
                                          label: '目标 ABI',
                                          value: info.architecture,
                                        ),
                                        OpticalDisclosure(
                                          embedded: true,
                                          icon: Icons.info_outline_rounded,
                                          title: '商标与合规声明',
                                          detail:
                                              'Ubuntu、Debian、Alpine、Fedora、'
                                              'Arch Linux、openSUSE、AlmaLinux 和 '
                                              'Rocky Linux 的名称与标志归各自权利人所有。'
                                              '它们用于标明发行版，不代表相关项目认可或赞助本应用。',
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(height: 12),
                                  OpticalSurfaceCard(
                                    flat: true,
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 8,
                                      vertical: 12,
                                    ),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.stretch,
                                      children: [
                                        Row(
                                          children: [
                                            const Expanded(
                                              child: OpticalSectionHeading(
                                                icon:
                                                    Icons.description_outlined,
                                                title: '开源许可',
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
                                                style: TextButton.styleFrom(
                                                  foregroundColor:
                                                      OpticalSurfaceCard.inkOnPlane(
                                                        context,
                                                        theme.primary,
                                                      ),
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
                                          const Text(
                                            'Prism UI 0.1.3 · GPL-3.0',
                                          ),
                                          const Text(
                                            'chen08209 · 页面布局、导航、控件与玻璃着色器',
                                          ),
                                          Align(
                                            alignment: AlignmentDirectional
                                                .centerStart,
                                            child: TextButton(
                                              key: const ValueKey(
                                                'about_flutter_licenses',
                                              ),
                                              onPressed: () => showLicensePage(
                                                context: context,
                                                applicationName: 'Orchestella',
                                              ),
                                              child: const Text(
                                                '查看 Flutter 组件许可与第三方声明',
                                              ),
                                            ),
                                          ),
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
    final valueStyle = Theme.of(context).textTheme.bodyMedium?.copyWith(
      color: OpticalSurfaceCard.inkOnCard(context, theme.text),
      fontWeight: FontWeight.w700,
    );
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
                Text(value, style: valueStyle),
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
              Expanded(child: Text(value, style: valueStyle)),
            ],
          ),
        );
      },
    );
  }
}
