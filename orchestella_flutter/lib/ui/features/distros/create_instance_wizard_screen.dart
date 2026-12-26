import 'package:flutter/semantics.dart' show OrdinalSortKey;
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';
import 'distro_collections.dart';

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
  bool _expanded = true;
  String? _notice;
  bool _loading = true;
  bool _opening = false;
  bool _checkInstances = false;

  String _installHint(DistroCatalogEntryData entry) {
    if (entry.umlCandidateVersion != null) {
      if (entry.isolatedUmlSeed) {
        return 'UML 完整档仅供隔离测试，需通过设备检查。'
            '可从官方源下载或导入 ${entry.rootfsFileName}，SHA-256 前缀 ${entry.sha256Prefix}。';
      }
      return 'UML ${entry.umlCandidateVersion} 仅供隔离测试，需在下一步通过设备检查。'
          '目录中的版本和缓存信息对应 QEMU 镜像。';
    }
    if (entry.supportsUml && entry.supportsQemu) {
      return '可在下一步的「执行策略与能力边界」中选择 QEMU 或 UML 完整档。确认安装后才会创建实例。';
    }
    if (entry.supportsUml && entry.id == 'alpine') {
      return 'Alpine 使用 UML 快速档，适合命令行服务。确认安装后才会创建实例。';
    }
    if (entry.supportsUml && !entry.supportsQemu) {
      return '${entry.localAssetSummary}\n${entry.rootfsFileName} · SHA-256 前缀 ${entry.sha256Prefix}';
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
      final choices = distroCollections.ordered(
        entries.where((entry) => entry.creatable),
      );
      setState(() {
        _entries = choices;
        _expanded = true;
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
      if (requested != null && _selected == requested.id) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (!mounted || _selected != requested.id) return;
          final card = GlobalObjectKey(requested).currentContext;
          if (card != null) Scrollable.ensureVisible(card, alignment: .08);
        });
      }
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
                  subtitle: '选择发行版，再配置资源和开发环境',
                ),
                Expanded(
                  child: LayoutBuilder(
                    builder: (context, box) {
                      final compactHeight =
                          MediaQuery.sizeOf(context).height < 450;
                      final wide =
                          box.maxWidth >= 740 &&
                          MediaQuery.textScalerOf(context).scale(16) <= 22;
                      final groupData =
                          <
                            ({
                              DistroGroup? group,
                              List<DistroCatalogEntryData> items,
                            })
                          >[];
                      for (final group in [...DistroGroup.values, null]) {
                        final items = _entries
                            .where(
                              (e) => distroCollections.groups[e.id] == group,
                            )
                            .toList();
                        if (items.isEmpty) continue;
                        groupData.add((group: group, items: items));
                      }
                      final balancedPair =
                          wide &&
                          groupData.length == 2 &&
                          (groupData[0].items.length -
                                      groupData[1].items.length)
                                  .abs() <=
                              1;
                      return SingleChildScrollView(
                        key: const ValueKey('wizard_distro_scroll'),
                        padding: compactHeight
                            ? const EdgeInsets.fromLTRB(16, 4, 16, 8)
                            : const EdgeInsets.fromLTRB(16, 8, 16, 12),
                        child: Align(
                          alignment: Alignment.topCenter,
                          child: ConstrainedBox(
                            constraints: BoxConstraints(
                              maxWidth: wide ? 1060 : 620,
                            ),
                            child: Column(
                              spacing: compactHeight ? 14 : 18,
                              crossAxisAlignment: CrossAxisAlignment.stretch,
                              children: [
                                if (_loading)
                                  const prism.LinearProgressIndicator()
                                else if (_entries.isEmpty)
                                  OpticalSurfaceCard(
                                    child: Text(
                                      '当前目录没有可进入的 QEMU / UML 配置。',
                                      style: TextStyle(
                                        color: OpticalSurfaceCard.inkOnCard(
                                          context,
                                          theme.text,
                                        ),
                                      ),
                                    ),
                                  )
                                else if (balancedPair)
                                  Row(
                                    spacing: 16,
                                    crossAxisAlignment:
                                        CrossAxisAlignment.start,
                                    children: [
                                      Expanded(
                                        child: _groupColumn(
                                          context,
                                          groupData[0].group,
                                          groupData[0].items,
                                        ),
                                      ),
                                      Expanded(
                                        child: _groupColumn(
                                          context,
                                          groupData[1].group,
                                          groupData[1].items,
                                        ),
                                      ),
                                    ],
                                  )
                                else if (wide)
                                  for (final entry in groupData)
                                    _groupTwoColumn(
                                      context,
                                      entry.group,
                                      entry.items,
                                    )
                                else
                                  for (final entry in groupData)
                                    _groupColumn(
                                      context,
                                      entry.group,
                                      entry.items,
                                    ),
                                if (_notice != null)
                                  Semantics(
                                    liveRegion: true,
                                    child: OpticalSurfaceCard(
                                      child: Text(
                                        _notice!,
                                        style: TextStyle(
                                          color: OpticalSurfaceCard.inkOnCard(
                                            context,
                                            theme.text,
                                          ),
                                        ),
                                      ),
                                    ),
                                  ),
                              ],
                            ),
                          ),
                        ),
                      );
                    },
                  ),
                ),
                if (!_loading &&
                    (_entries.isEmpty || _checkInstances || selected != null))
                  Padding(
                    padding: MediaQuery.sizeOf(context).height < 450
                        ? const EdgeInsets.fromLTRB(16, 4, 16, 8)
                        : const EdgeInsets.fromLTRB(16, 6, 16, 12),
                    child: ConstrainedBox(
                      constraints: const BoxConstraints(
                        maxWidth: 620,
                        minHeight: 48,
                      ),
                      child: SizedBox(
                        width: double.infinity,
                        child: _checkInstances
                            ? FilledButton(
                                onPressed: () {
                                  widget.viewModel.selectTab('instances');
                                  widget.onClose();
                                },
                                child: const Text('核对实例列表'),
                              )
                            : _entries.isEmpty
                            ? OutlinedButton(
                                onPressed: _load,
                                child: const Text('重新检查'),
                              )
                            : FilledButton(
                                key: const ValueKey('wizard_native_install'),
                                onPressed: _opening ? null : _open,
                                child: Text(_opening ? '等待向导返回' : '继续配置'),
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

  OpticalSectionHeading _groupHeading(DistroGroup? group, int itemCount) =>
      OpticalSectionHeading(
        title: group?.label ?? '其他',
        summary: '$itemCount 个系统',
        icon: switch (group) {
          DistroGroup.primary => Icons.star_outline_rounded,
          DistroGroup.community => Icons.people_outline_rounded,
          _ => Icons.layers_outlined,
        },
      );

  Widget _groupColumn(
    BuildContext context,
    DistroGroup? group,
    List<DistroCatalogEntryData> items,
  ) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    spacing: 10,
    children: [
      _groupHeading(group, items.length),
      for (final item in items) _choice(context, item),
    ],
  );

  /// Full-width section with balanced even/odd columns so tall expanded cards
  /// do not leave a multi-group empty void along the opposite edge.
  /// Cards stay in stable columns across taps; traversal order stays linear.
  Widget _groupTwoColumn(
    BuildContext context,
    DistroGroup? group,
    List<DistroCatalogEntryData> items,
  ) {
    if (items.length < 2) return _groupColumn(context, group, items);
    final left = <int>[
      for (var i = 0; i < items.length; i += 2) i,
    ];
    final right = <int>[
      for (var i = 1; i < items.length; i += 2) i,
    ];
    Widget orderedCard(int index) => FocusTraversalOrder(
      order: NumericFocusOrder(index.toDouble()),
      child: Semantics(
        sortKey: OrdinalSortKey(index.toDouble()),
        child: _choice(context, items[index]),
      ),
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: 10,
      children: [
        _groupHeading(group, items.length),
        FocusTraversalGroup(
          policy: OrderedTraversalPolicy(),
          child: Semantics(
            container: true,
            explicitChildNodes: true,
            child: Row(
              spacing: 16,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    spacing: 10,
                    children: [for (final i in left) orderedCard(i)],
                  ),
                ),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    spacing: 10,
                    children: [for (final i in right) orderedCard(i)],
                  ),
                ),
              ],
            ),
          ),
        ),
      ],
    );
  }

  Widget _choice(BuildContext context, DistroCatalogEntryData entry) {
    final theme = OpticalTheme.of(context);
    final type = Theme.of(context).textTheme;
    final picked = entry.id == _selected;
    final open = picked && _expanded;
    final ink = OpticalSurfaceCard.inkOnCard(
      context,
      theme.textDim,
      hero: picked,
    );
    final accent = OpticalSurfaceCard.inkOnCard(
      context,
      theme.primary,
      hero: picked,
    );
    final duration = OpticalTheme.motionOff(context)
        ? Duration.zero
        : const Duration(milliseconds: 180);
    final engines = [
      if (entry.supportsUml) 'UML',
      if (entry.supportsQemu) 'QEMU',
      if (entry.umlCandidateVersion != null) 'UML · 测试',
    ];
    final details = open
        ? Padding(
            padding: const EdgeInsets.fromLTRB(14, 0, 14, 14),
            child: Column(
              spacing: 8,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Divider(height: 1, color: theme.text.withValues(alpha: .13)),
                if (engines.isNotEmpty)
                  Wrap(
                    spacing: 8,
                    runSpacing: 6,
                    children: [
                      for (final engine in engines)
                        DecoratedBox(
                          decoration: BoxDecoration(
                            color: theme.primary.withValues(alpha: .12),
                            borderRadius: BorderRadius.circular(16),
                          ),
                          child: Padding(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 11,
                              vertical: 5,
                            ),
                            child: Text(
                              engine,
                              style: type.labelMedium?.copyWith(color: accent),
                            ),
                          ),
                        ),
                    ],
                  ),
                if (distroCollections.isRetired(entry))
                  Text(
                    'QEMU ${entry.version} 已停止维护，建议仅用于恢复旧环境。',
                    style: type.bodySmall?.copyWith(color: ink),
                  ),
                Text(
                  entry.localAssetSummary,
                  style: type.bodySmall?.copyWith(color: ink),
                ),
                Text(
                  _installHint(entry),
                  style: type.bodySmall?.copyWith(color: ink),
                ),
              ],
            ),
          )
        : const SizedBox.shrink();
    return OpticalSurfaceCard(
      key: GlobalObjectKey(entry),
      heroHighlight: picked,
      emphasized: picked,
      flat: !picked,
      hasBackdropArtwork: theme.hasWallpaper,
      padding: EdgeInsets.zero,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Semantics(
            selected: picked,
            button: true,
            expanded: open,
            child: InkWell(
              key: ValueKey('wizard_distro_${entry.id}'),
              borderRadius: BorderRadius.circular(theme.cardCornerRadius),
              focusColor: theme.focusRing.withValues(alpha: .24),
              onTap: _opening || _checkInstances
                  ? null
                  : () => setState(() {
                      _expanded = !open;
                      _selected = entry.id;
                      _notice = null;
                    }),
              child: Padding(
                padding: const EdgeInsets.symmetric(
                  horizontal: 14,
                  vertical: 12,
                ),
                child: Row(
                  spacing: 10,
                  children: [
                    DistroEmblemBadge(
                      distroId: entry.id,
                      boxSize: 40,
                      iconSize: 32,
                      emphasized: picked,
                    ),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        key: open
                            ? const ValueKey('wizard_selected_summary')
                            : null,
                        spacing: 3,
                        children: [
                          Text(
                            entry.imageTitle,
                            style: type.titleMedium?.copyWith(
                              color: OpticalSurfaceCard.inkOnCard(
                                context,
                                theme.text,
                                hero: picked,
                              ),
                            ),
                          ),
                          Text(
                            [
                              entry.architecture,
                              if (entry.localAssetReady)
                                entry.umlCandidateVersion != null && !entry.isolatedUmlSeed
                                    ? 'QEMU 镜像已缓存'
                                    : '镜像已缓存',
                              if (!open && entry.umlCandidateVersion != null && !entry.isolatedUmlSeed)
                                'UML 测试版 ${entry.umlCandidateVersion}',
                            ].join(' · '),
                            style: type.bodySmall?.copyWith(color: ink),
                          ),
                        ],
                      ),
                    ),
                    if (picked)
                      Icon(Icons.check_circle_rounded, size: 21, color: accent),
                    AnimatedRotation(
                      turns: open ? .5 : 0,
                      duration: duration,
                      curve: Curves.easeOutCubic,
                      child: Icon(
                        Icons.keyboard_arrow_down_rounded,
                        size: 21,
                        color: ink,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
          if (duration == Duration.zero)
            details
          else
            AnimatedSize(
              duration: duration,
              alignment: Alignment.topCenter,
              curve: Curves.easeOutCubic,
              child: details,
            ),
        ],
      ),
    );
  }
}
