import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/catalog_view.dart';
import '../shared/backup_banner.dart';
import '../shared/capacity_row.dart';
import '../shared/session_commands.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../shared/section_masthead.dart';
import '../workstation/workstation_view_model.dart';

enum _DistroFilter { all, cachedImage, serverLts, lightweight, other }

/// Phase 2 Stage 2B — Categorized Distro Catalog with vector logos, engine tags,
/// offline local asset reuse badges, archive import, and 1-tap wizard launch.
class DistrosScreen extends StatefulWidget {
  const DistrosScreen({
    super.key,
    required this.viewModel,
    required this.dockHeightReserve,
    required this.compact,
  });

  final WorkstationViewModel viewModel;
  final double dockHeightReserve;
  final bool compact;

  @override
  State<DistrosScreen> createState() => _DistrosScreenState();
}

class _DistrosScreenState extends State<DistrosScreen> {
  final TextEditingController _searchCtrl = TextEditingController();
  List<DistroCatalogEntryData> _entries = const <DistroCatalogEntryData>[];
  bool _loading = true;
  String _query = '';
  _DistroFilter _filter = _DistroFilter.all;
  int _catalogRequest = 0;
  String? _catalogError;
  final _backupOwner = Object();

  @override
  void initState() {
    super.initState();
    _loadCatalog();
  }

  @override
  void dispose() {
    _searchCtrl.dispose();
    super.dispose();
  }

  Future<void> _loadCatalog() async {
    final request = ++_catalogRequest;
    setState(() => _loading = true);
    try {
      final list = await widget.viewModel.listDistroCatalog();
      if (!mounted || request != _catalogRequest) return;
      setState(() {
        _catalogError = null;
        _entries = list;
        _loading = false;
      });
    } catch (_) {
      if (!mounted || request != _catalogRequest) return;
      setState(() {
        _loading = false;
        _entries = const [];
        _catalogError = '暂时无法读取发行版目录，请重新检查。';
      });
    }
  }

  List<DistroCatalogEntryData> get _filtered {
    final q = _query.trim().toLowerCase();
    return _entries.where((e) {
      final matchFilter = switch (_filter) {
        _DistroFilter.all => true,
        _DistroFilter.cachedImage => e.localAssetReady,
        _DistroFilter.serverLts => e.category == 'server_lts',
        _DistroFilter.lightweight => e.category == 'lightweight',
        _DistroFilter.other =>
          e.category != 'server_lts' && e.category != 'lightweight',
      };
      if (!matchFilter) return false;
      if (q.isEmpty) return true;
      return e.displayName.toLowerCase().contains(q) ||
          e.id.toLowerCase().contains(q) ||
          e.version.toLowerCase().contains(q);
    }).toList();
  }

  String _formatSize(int bytes) {
    if (bytes <= 0) return '—';
    final mb = bytes / (1024 * 1024);
    if (mb >= 1024) return '${(mb / 1024).toStringAsFixed(2)} GB';
    return '${mb.toStringAsFixed(0)} MB';
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final cachedCount = _entries.where((e) => e.localAssetReady).length;
    final matches = _filtered;
    final filtered = [
      ...matches.where((entry) => entry.creatable),
      ...matches.where((entry) => !entry.creatable),
    ];
    final reasons = _entries
        .where((entry) => !entry.creatable)
        .map((entry) => entry.refusalReason)
        .toSet();
    final sharedReason =
        _entries.isNotEmpty &&
            !_entries.any((entry) => entry.creatable) &&
            reasons.length == 1
        ? reasons.single
        : null;

    return CatalogView(
      scrollKey: const ValueKey('distros_scroll_view'),
      compact: widget.compact,
      dockHeightReserve: widget.dockHeightReserve,
      header: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          SectionMasthead(
            title: '发行版目录',
            compact: widget.compact,
            action: ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 48),
              child: OutlinedButton.icon(
                style: OutlinedButton.styleFrom(
                  padding: const EdgeInsets.symmetric(horizontal: 14),
                ),
                key: const ValueKey('distros_import_archive_btn'),
                onPressed: widget.viewModel.backups.busy
                    ? null
                    : () => widget.viewModel.importInstanceArchive(
                        owner: _backupOwner,
                      ),
                icon: OrchestellaIcon(
                  OrchestellaIconAssets.icOeImport,
                  size: 19,
                  color: theme.text,
                ),
                label: Text('导入备份', style: TextStyle(color: theme.text)),
              ),
            ),
          ),
          const SizedBox(height: 12),
          BackupBanner(vm: widget.viewModel, owner: _backupOwner),
          OpticalSurfaceCard(
            key: const ValueKey('catalog_cache_summary'),

            heroHighlight: true,
            padding: const EdgeInsets.fromLTRB(16, 10, 16, 16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Builder(
                  builder: (context) {
                    final total = _entries.length;
                    final canFilter = !_loading && total > 0;
                    final description = _loading
                        ? '正在核对本机镜像…'
                        : '共 $total 个官方镜像 · 已缓存 $cachedCount 个';
                    final canCreate =
                        !_loading && _entries.any((entry) => entry.creatable);
                    final recheck =
                        !_loading &&
                        (_entries.isEmpty ||
                            _entries.any((entry) => !entry.creatable));
                    final summary = Semantics(
                      button: true,
                      enabled: canFilter,
                      selected: _filter == _DistroFilter.cachedImage,
                      label: _filter == _DistroFilter.cachedImage
                          ? '显示全部镜像'
                          : '筛选已缓存镜像',
                      value: description,
                      child: InkWell(
                        key: const ValueKey('catalog_cache_dial'),
                        borderRadius: BorderRadius.circular(12),
                        onTap: !canFilter
                            ? null
                            : () => setState(() {
                                _filter = _filter == _DistroFilter.cachedImage
                                    ? _DistroFilter.all
                                    : _DistroFilter.cachedImage;
                              }),
                        child: ExcludeSemantics(
                          child: Padding(
                            padding: const EdgeInsets.symmetric(vertical: 10),
                            child: CapacityRow(
                              asset: OrchestellaIconAssets.icSymHardDisk,
                              label: '本地镜像',
                              value: canFilter ? '$cachedCount / $total' : '—',
                              detail: _loading
                                  ? description
                                  : canFilter
                                  ? '已缓存 / 官方镜像'
                                  : '暂无官方镜像',
                              hero: true,
                              units: canFilter
                                  ? UnitLightGrid.images(
                                      count: total,
                                      cached: cachedCount,
                                    )
                                  : null,
                            ),
                          ),
                        ),
                      ),
                    );
                    final create = canCreate
                        ? prism.FilledButton.icon(
                            key: const ValueKey('distros_open_wizard_btn'),
                            onPressed: () => widget.viewModel.openWizard(),
                            style: SessionCommands.style(theme),
                            icon: OrchestellaIcon(
                              OrchestellaIconAssets.icSymRocket,
                              size: 18,
                              color: theme.signalInk,
                            ),
                            label: const Text('选择发行版'),
                          )
                        : null;
                    return LayoutBuilder(
                      builder: (context, box) {
                        if (widget.compact &&
                            !recheck &&
                            create != null &&
                            box.maxWidth >=
                                600 *
                                    MediaQuery.textScalerOf(context).scale(14) /
                                    14) {
                          return Row(
                            spacing: 16,
                            children: [
                              Expanded(child: summary),
                              create,
                            ],
                          );
                        }
                        return Column(
                          crossAxisAlignment: CrossAxisAlignment.stretch,
                          spacing: 8,
                          children: [
                            summary,
                            ?create,
                            if (recheck)
                              OutlinedButton(
                                style: OutlinedButton.styleFrom(
                                  minimumSize: const Size(48, 48),
                                  shape: SessionCommands.shape(theme),
                                ),
                                onPressed: _loadCatalog,
                                child: const Text('重新检查'),
                              ),
                          ],
                        );
                      },
                    );
                  },
                ),
              ],
            ),
          ),
          const SizedBox(height: 12),
          KeyedSubtree(
            key: const ValueKey('distro_search_panel'),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                CatalogSearch(
                  compact: widget.compact,
                  fieldKey: const ValueKey('distros_search_field'),
                  controller: _searchCtrl,
                  hint: '搜索发行版名称或版本',
                  onQueryChanged: (v) => setState(() => _query = v),
                  filters: [
                    for (final f in [
                      (_DistroFilter.all, '全部', 'all'),
                      (_DistroFilter.cachedImage, '已缓存', 'offline'),
                      (_DistroFilter.serverLts, 'LTS', 'lts'),
                      if (_entries.any((e) => e.category == 'lightweight'))
                        (_DistroFilter.lightweight, '轻量', 'light'),
                      (_DistroFilter.other, '其他', 'other'),
                    ])
                      CatalogFilter(
                        key: ValueKey('distros_filter_${f.$3}'),
                        label: f.$2,
                        selected: _filter == f.$1,
                        onTap: () => setState(() => _filter = f.$1),
                      ),
                  ],
                ),
                if (!_loading && sharedReason != null) ...[
                  const SizedBox(height: 12),
                  Semantics(
                    liveRegion: true,
                    child: OpticalSurfaceCard(
                      padding: const EdgeInsets.all(12),
                      child: Text(
                        sharedReason,
                        style: TextStyle(color: theme.text),
                      ),
                    ),
                  ),
                ],
              ],
            ),
          ),
          if (_catalogError != null) ...[
            const SizedBox(height: 12),
            OpticalErrorBanner(
              message: _catalogError!,
              onDismiss: () => setState(() => _catalogError = null),
            ),
          ],
          const SizedBox(height: 12),
          if (_loading)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 48),
              child: Center(
                child: prism.ActivityIndicator(semanticLabel: '加载中'),
              ),
            )
          else if (_entries.isEmpty)
            OpticalSurfaceCard(
              child: Text('暂时没有可显示的发行版。', style: TextStyle(color: theme.text)),
            )
          else if (filtered.isEmpty)
            OpticalEmptyState(
              iconAsset: OrchestellaIconAssets.icSymGlobe,
              title: '未找到匹配的发行版',
              description: '试试其他发行版名称，或清空筛选条件。',
              actionLabel: '重置筛选',
              onAction: () {
                _searchCtrl.clear();
                setState(() {
                  _query = '';
                  _filter = _DistroFilter.all;
                });
              },
            ),
        ],
      ),
      itemCount: _loading ? 0 : filtered.length,
      itemBuilder: (context, index) {
        final item = filtered[index];
        return Semantics(
          container: true,
          explicitChildNodes: true,
          identifier: 'distro_card_${item.id}',
          child: _DistroCatalogCard(
            key: ValueKey('distro_card_${item.id}'),
            entry: item,
            showReason: sharedReason == null,
            sizeLabel: _formatSize(item.rootfsSizeBytes),
            onInstall: () => widget.viewModel.openWizard(distroId: item.id),
          ),
        );
      },
    );
  }
}

class _DistroCatalogCard extends StatelessWidget {
  const _DistroCatalogCard({
    super.key,
    required this.entry,
    required this.showReason,
    required this.sizeLabel,
    required this.onInstall,
  });

  final DistroCatalogEntryData entry;
  final bool showReason;
  final String sizeLabel;
  final VoidCallback onInstall;

  @override
  Widget build(BuildContext context) => LayoutBuilder(builder: _buildCard);

  Widget _buildCard(BuildContext context, BoxConstraints box) {
    const padding = EdgeInsets.symmetric(horizontal: 12, vertical: 9);
    final theme = OpticalTheme.of(context);
    final ink = OpticalSurfaceCard.inkOnCard(context, theme.textDim);
    final accent = OpticalSurfaceCard.inkOnCard(context, theme.primary);
    final type = Theme.of(context).textTheme;
    return OpticalSurfaceCard(
      flat: true,
      hasBackdropArtwork: theme.hasWallpaper,
      padding: padding,
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Column(
            children: [
              DistroEmblemBadge(
                distroId: entry.id,
                boxSize: 38,
                iconSize: 34,
                emphasized: entry.localAssetReady,
              ),
              const SizedBox(height: 6),
              IconButton(
                tooltip: '镜像详情',
                icon: OrchestellaIcon(
                  OrchestellaIconAssets.icSymInfo,
                  size: 19,
                  color: ink,
                ),
                onPressed: () => showOpticalDialog<void>(
                  context: context,
                  builder: (ctx) => prism.AlertDialog(
                    title: entry.displayName,
                    actions: [
                      prism.TextButton(
                        onPressed: () => Navigator.of(ctx).pop(),
                        child: const Text('关闭'),
                      ),
                    ],
                    child: SingleChildScrollView(
                      child: prism.SelectableText(
                        '${entry.localAssetSummary}\n\n${entry.architecture}  ·  $sizeLabel\nSHA-256  ${entry.sha256Prefix}…',
                      ),
                    ),
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(width: 10),
          Expanded(
            child: _details(
              minHeight: box.deflate(padding).minHeight,
              description: [
                Wrap(
                  spacing: 10,
                  runSpacing: 4,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    Text(
                      '${entry.displayName} ${entry.version}',
                      style: type.titleMedium?.copyWith(color: theme.text),
                    ),
                    if (entry.localAssetReady)
                      Text(
                        '镜像已缓存',
                        style: type.labelMedium?.copyWith(color: accent),
                      ),
                  ],
                ),
                const SizedBox(height: 3),
                Text(
                  '${entry.architecture}  ·  $sizeLabel',
                  style: type.bodySmall?.copyWith(
                    color: ink,
                    fontFeatures: const [FontFeature.tabularFigures()],
                  ),
                ),
                if (!entry.creatable ||
                    (!entry.supportsUml && !entry.supportsQemu))
                  Text(
                    entry.localAssetSummary,
                    style: type.bodySmall?.copyWith(color: ink),
                  ),
              ],
              actions: [
                Wrap(
                  spacing: 12,
                  runSpacing: 4,
                  alignment: WrapAlignment.spaceBetween,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    if (entry.supportsUml || entry.supportsQemu)
                      Row(
                        mainAxisSize: MainAxisSize.min,
                        spacing: 5,
                        children: [
                          Icon(Icons.memory_rounded, size: 16, color: accent),
                          Flexible(
                            child: Text(
                              [
                                if (entry.supportsUml) 'UML',
                                if (entry.supportsQemu) 'QEMU',
                              ].join(' · '),
                              style: type.labelMedium?.copyWith(color: ink),
                            ),
                          ),
                        ],
                      ),
                    if (entry.creatable)
                      prism.FilledButton.icon(
                        key: ValueKey('distro_install_${entry.id}'),
                        onPressed: onInstall,
                        style: SessionCommands.style(theme, active: false),
                        icon: const Icon(Icons.add_rounded, size: 17),
                        label: const Text('配置'),
                      ),
                  ],
                ),
                if (!entry.creatable && showReason)
                  Padding(
                    padding: const EdgeInsets.only(top: 8),
                    child: Text(
                      entry.refusalReason ??
                          '尚未核实当前安装包的 QEMU / UML 配置条件。请重新检查。',
                      style: type.bodyMedium?.copyWith(color: theme.text),
                    ),
                  ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  // Row loosens the height for each column. Forward the measured minimum
  // so only spare space goes above the action group, never between labels.
  Widget _details({
    required double minHeight,
    required List<Widget> description,
    required List<Widget> actions,
  }) => ConstrainedBox(
    constraints: BoxConstraints(minHeight: minHeight),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisAlignment: entry.creatable
          ? MainAxisAlignment.spaceBetween
          : MainAxisAlignment.start,
      children: [
        Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: description,
        ),
        ...actions,
      ],
    ),
  );
}
