import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/glass/traveling_glass_tabs.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';

/// The Android installer owns disk admission, verified downloads and durable
/// submit receipts. Opening it does not switch the app's default shell.
class CreateInstanceWizardScreen extends StatefulWidget {
  const CreateInstanceWizardScreen({
    super.key,
    required this.viewModel,
    required this.onClose,
    this.initialDistroId,
    this.previewWallpaperAsset,
  });
  final WorkstationViewModel viewModel;
  final VoidCallback onClose;
  final String? initialDistroId;
  final String? previewWallpaperAsset;
  @override
  State<CreateInstanceWizardScreen> createState() =>
      _CreateInstanceWizardScreenState();
}

class _CreateInstanceWizardScreenState
    extends State<CreateInstanceWizardScreen> {
  List<DistroCatalogEntryData> _entries = [];
  String? _selected;
  String? _notice;
  bool _loading = true;
  bool _opening = false;
  bool _checkInstances = false;

  String _installHint(DistroCatalogEntryData entry) {
    if (entry.umlCandidateVersion != null) {
      return 'UML ${entry.umlCandidateVersion} 仅供隔离测试，需在下一步通过设备检查。'
          '目录中的版本和缓存信息对应 QEMU 镜像。';
    }
    if (entry.supportsUml && entry.supportsQemu) {
      return '可在下一步的「执行策略与能力边界」中选择 QEMU 或 UML 完整档。确认安装后才会创建实例。';
    }
    if (entry.supportsUml && entry.id == 'alpine') {
      return 'Alpine 使用 UML 快速档，适合命令行服务。确认安装后才会创建实例。';
    }
    return '下一步将核对设备和镜像。确认安装后才会创建实例。';
  }

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _notice = null;
    });
    try {
      final entries = await widget.viewModel.listDistroCatalog();
      if (!mounted) return;
      final initial = widget.initialDistroId;
      final requested = entries
          .where((entry) => entry.id == initial)
          .firstOrNull;
      final choices = entries.where((entry) => entry.creatable).toList();
      setState(() {
        _entries = choices;
        _selected = initial == null
            ? choices.firstOrNull?.id
            : choices.where((entry) => entry.id == initial).firstOrNull?.id;
        if (initial != null && _selected == null) {
          _notice = requested?.refusalReason ?? '当前目录未提供该发行版的 QEMU / UML 配置。';
        } else if (choices.isEmpty && entries.isNotEmpty) {
          final reasons = entries.map((entry) => entry.refusalReason).toSet();
          _notice = reasons.length == 1 ? reasons.single : '请返回发行版目录查看各项原因。';
        }
      });
    } catch (_) {
      if (mounted) {
        setState(() {
          _entries = [];
          _selected = null;
          _notice = '暂时无法读取发行版目录，请重新检查。';
        });
      }
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _open() async {
    final distro = _selected;
    if (_opening || distro == null || _checkInstances) return;
    setState(() {
      _opening = true;
      _notice = null;
    });
    try {
      final result = await widget.viewModel.openNativeInstaller(distro);
      if (!mounted) return;
      if (result.status == CommandStatus.completed &&
          result.createdInstanceId?.isNotEmpty == true) {
        // The host only reports completion after the actual creation receipt.
        widget.viewModel.selectTab('workstation');
        widget.onClose();
      } else {
        setState(() {
          _checkInstances =
              !result.retryable && result.errorCode != 'INSTALL_CANCELLED';
          _notice = result.errorCode == 'INSTALL_CANCELLED'
              ? '已返回，发行版选择已保留。'
              : result.message;
        });
      }
    } catch (_) {
      if (mounted) {
        setState(() {
          _notice = '安装连接中断。请先核对实例列表，避免重复创建。';
          _checkInstances = true;
        });
      }
    } finally {
      if (mounted) setState(() => _opening = false);
    }
  }

  void _close() {
    if (!_opening) widget.onClose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final selected = _entries.where((e) => e.id == _selected).firstOrNull;
    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) _close();
      },
      child: Stack(
        fit: StackFit.expand,
        children: [
          OpticalWorkbenchBackdrop(
            mode: widget.viewModel.backdropMode,
            wallpaperBlurSigma: widget.viewModel.wallpaperBlurSigma,
            previewWallpaperAsset: widget.previewWallpaperAsset,
          ),
          SafeArea(
            child: Column(
              children: [
                OpticalPageBar(
                  backKey: const ValueKey('wizard_back_btn'),
                  onBack: _opening ? null : _close,
                  title: '创建 Linux 实例',
                  subtitle: '选择系统，再按需设置资源和开发环境',
                ),
                Expanded(
                  child: SingleChildScrollView(
                    padding: const EdgeInsets.all(16),
                    child: Align(
                      alignment: Alignment.topCenter,
                      child: ConstrainedBox(
                        constraints: const BoxConstraints(maxWidth: 620),
                        child: OpticalSurfaceCard(
                          heroHighlight: true,
                          hasBackdropArtwork: theme.hasWallpaper,
                          padding: const EdgeInsets.symmetric(
                            horizontal: 16,
                            vertical: 12,
                          ),
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              const OpticalSectionHeading(
                                icon: Icons.layers_outlined,
                                title: '选择发行版',
                              ),
                              const SizedBox(height: 8),
                              if (_loading)
                                const prism.LinearProgressIndicator()
                              else if (_entries.isEmpty)
                                Text(
                                  '当前目录没有可进入的 QEMU / UML 配置。',
                                  style: TextStyle(color: theme.text),
                                )
                              else
                                GlassChoices<String>(
                                  keyPrefix: 'wizard_distro_',
                                  items: [
                                    for (final e in _entries)
                                      (e.id, e.displayName),
                                  ],
                                  value: _selected,
                                  leading: (id, color) => DistroIcon(
                                    distroId: id,
                                    size: 18,
                                    color: color,
                                  ),
                                  onChanged: _opening || _checkInstances
                                      ? null
                                      : (id) => setState(() {
                                          _selected = id;
                                          _notice = null;
                                        }),
                                ),
                              if (selected != null) ...[
                                Divider(
                                  height: 28,
                                  color: theme.text.withValues(alpha: .12),
                                ),
                                Padding(
                                  key: const ValueKey(
                                    'wizard_selected_summary',
                                  ),
                                  padding: const EdgeInsets.symmetric(
                                    vertical: 4,
                                  ),
                                  child: Row(
                                    crossAxisAlignment:
                                        CrossAxisAlignment.start,
                                    spacing: 14,
                                    children: [
                                      DistroEmblemBadge(
                                        distroId: selected.id,
                                        boxSize: 46,
                                        iconSize: 38,
                                      ),
                                      Expanded(
                                        child: Column(
                                          crossAxisAlignment:
                                              CrossAxisAlignment.start,
                                          spacing: 4,
                                          children: [
                                            Text(
                                              '${selected.displayName} ${selected.version}',
                                              style: Theme.of(context)
                                                  .textTheme
                                                  .titleLarge
                                                  ?.copyWith(color: theme.text),
                                            ),
                                            Text(
                                              selected.localAssetSummary,
                                              style: Theme.of(context)
                                                  .textTheme
                                                  .bodySmall
                                                  ?.copyWith(
                                                    color:
                                                        OpticalSurfaceCard.inkOnCard(
                                                          context,
                                                          theme.textDim,
                                                          hero: true,
                                                        ),
                                                  ),
                                            ),
                                          ],
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                                const SizedBox(height: 12),
                                Wrap(
                                  spacing: 8,
                                  runSpacing: 8,
                                  children: [
                                    for (final engine in [
                                      if (selected.supportsUml) 'UML',
                                      if (selected.supportsQemu) 'QEMU',
                                      if (selected.umlCandidateVersion != null)
                                        'UML · 测试',
                                    ])
                                      DecoratedBox(
                                        decoration: BoxDecoration(
                                          color: theme.primary.withValues(
                                            alpha: .12,
                                          ),
                                          borderRadius: BorderRadius.circular(
                                            16,
                                          ),
                                        ),
                                        child: Padding(
                                          padding: const EdgeInsets.symmetric(
                                            horizontal: 12,
                                            vertical: 6,
                                          ),
                                          child: Text(
                                            engine,
                                            style: Theme.of(context)
                                                .textTheme
                                                .labelMedium
                                                ?.copyWith(
                                                  color:
                                                      OpticalSurfaceCard.inkOnCard(
                                                        context,
                                                        theme.primary,
                                                        hero: true,
                                                      ),
                                                ),
                                          ),
                                        ),
                                      ),
                                  ],
                                ),
                                const SizedBox(height: 12),
                                Text(
                                  _installHint(selected),
                                  style: Theme.of(context).textTheme.bodySmall
                                      ?.copyWith(
                                        color: OpticalSurfaceCard.inkOnPlane(
                                          context,
                                          theme.textDim,
                                        ),
                                      ),
                                ),
                              ],
                              if (_notice != null) ...[
                                const SizedBox(height: 12),
                                Semantics(
                                  liveRegion: true,
                                  child: Text(
                                    _notice!,
                                    style: TextStyle(color: theme.text),
                                  ),
                                ),
                              ],
                              const SizedBox(height: 16),
                              if (!_loading && _entries.isEmpty)
                                ConstrainedBox(
                                  constraints: const BoxConstraints(
                                    minHeight: 48,
                                  ),
                                  child: OutlinedButton(
                                    onPressed: _load,
                                    child: const Text('重新检查'),
                                  ),
                                )
                              else if (_checkInstances)
                                ConstrainedBox(
                                  constraints: const BoxConstraints(
                                    minHeight: 48,
                                  ),
                                  child: FilledButton(
                                    onPressed: () {
                                      widget.viewModel.selectTab('instances');
                                      widget.onClose();
                                    },
                                    child: const Text('核对实例列表'),
                                  ),
                                )
                              else if (!_loading && selected != null)
                                ConstrainedBox(
                                  constraints: const BoxConstraints(
                                    minHeight: 48,
                                  ),
                                  child: FilledButton(
                                    key: const ValueKey(
                                      'wizard_native_install',
                                    ),
                                    onPressed: _opening ? null : _open,
                                    child: Text(_opening ? '等待向导返回' : '继续配置'),
                                  ),
                                ),
                            ],
                          ),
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
