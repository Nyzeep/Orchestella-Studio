import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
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
  String?
  _banner; // Action feedback has a separate lifetime from catalog reads.
  bool _bannerError = false;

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

    return CustomScrollView(
      key: const ValueKey('distros_scroll_view'),
      slivers: [
        SliverPadding(
          padding: EdgeInsets.fromLTRB(
            16,
            widget.compact ? 8 : 14,
            16,
            widget.dockHeightReserve + 18,
          ),
          sliver: SliverToBoxAdapter(
            child: Center(
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 960),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Wrap(
                      alignment: WrapAlignment.spaceBetween,
                      crossAxisAlignment: WrapCrossAlignment.center,
                      spacing: 10,
                      runSpacing: 8,
                      children: [
                        Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Semantics(
                              header: true,
                              child: Text(
                                '发行版目录',
                                style: Theme.of(context).textTheme.headlineSmall
                                    ?.copyWith(
                                      color: theme.text,
                                      fontWeight: FontWeight.w700,
                                    ),
                              ),
                            ),
                            const SizedBox(height: 2),
                            Text(
                              _loading
                                  ? '正在核对本机镜像…'
                                  : '共 ${_entries.length} 个官方镜像 · 已缓存 $cachedCount 个',
                              style: Theme.of(context).textTheme.bodySmall
                                  ?.copyWith(color: theme.textDim),
                            ),
                          ],
                        ),
                        Wrap(
                          spacing: 8,
                          runSpacing: 8,
                          children: [
                            ConstrainedBox(
                              constraints: const BoxConstraints(minHeight: 48),
                              child: OutlinedButton.icon(
                                key: const ValueKey(
                                  'distros_import_archive_btn',
                                ),
                                onPressed: () async {
                                  final res = await widget.viewModel
                                      .importInstanceArchive();
                                  if (mounted) {
                                    setState(() {
                                      _banner = res.message ?? '已请求导入实例归档';
                                      _bannerError =
                                          res.status == CommandStatus.failed ||
                                          res.status == CommandStatus.rejected;
                                    });
                                  }
                                },
                                icon: OrchestellaIcon(
                                  OrchestellaIconAssets.icOeImport,
                                  size: 16,
                                  color: theme.text,
                                ),
                                label: Text(
                                  '导入备份归档',
                                  style: TextStyle(color: theme.text),
                                ),
                              ),
                            ),
                            if (!_loading &&
                                (_entries.isEmpty ||
                                    _entries.any((entry) => !entry.creatable)))
                              ConstrainedBox(
                                constraints: const BoxConstraints(minHeight: 48),
                                child: OutlinedButton(
                                  onPressed: _loadCatalog,
                                  child: const Text('重新检查'),
                                ),
                              ),
                            if (!_loading &&
                                _entries.any((entry) => entry.creatable))
                              ConstrainedBox(
                                constraints: const BoxConstraints(
                                  minHeight: 48,
                                ),
                                child: FilledButton.icon(
                                  key: const ValueKey(
                                    'distros_open_wizard_btn',
                                  ),
                                  onPressed: () =>
                                      widget.viewModel.openWizard(),
                                  style: FilledButton.styleFrom(
                                    backgroundColor: theme.primary,
                                    foregroundColor: theme.onPrimary,
                                    shape: RoundedRectangleBorder(
                                      borderRadius: BorderRadius.circular(14),
                                    ),
                                  ),
                                  icon: OrchestellaIcon(
                                    OrchestellaIconAssets.icSymRocket,
                                    size: 16,
                                    color: theme.onPrimary,
                                  ),
                                  label: const Text('选择发行版'),
                                ),
                              ),
                          ],
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    OpticalSurfaceCard(
                      padding: const EdgeInsets.all(12),
                      hasBackdropArtwork: theme.hasWallpaper,
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          TextField(
                            key: const ValueKey('distros_search_field'),
                            controller: _searchCtrl,
                            onChanged: (v) => setState(() => _query = v),
                            decoration: InputDecoration(
                              hintText: '搜索发行版名称或版本',
                              prefixIcon: Icon(
                                Icons.search_rounded,
                                color: theme.textDim,
                              ),
                              filled: true,
                              fillColor: theme.surfaceRaised,
                              border: OutlineInputBorder(
                                borderRadius: BorderRadius.circular(12),
                                borderSide: BorderSide(
                                  color: theme.controlBorder,
                                ),
                              ),
                              enabledBorder: OutlineInputBorder(
                                borderRadius: BorderRadius.circular(12),
                                borderSide: BorderSide(
                                  color: theme.controlBorder,
                                ),
                              ),
                            ),
                          ),
                          const SizedBox(height: 10),
                          Wrap(
                            spacing: 8,
                            runSpacing: 8,
                            children: [
                              for (final f in [
                                (_DistroFilter.all, '全部', 'all'),
                                (_DistroFilter.cachedImage, '镜像已缓存', 'offline'),
                                (_DistroFilter.serverLts, 'LTS 稳定', 'lts'),
                                if (_entries.any(
                                  (e) => e.category == 'lightweight',
                                ))
                                  (_DistroFilter.lightweight, '轻量', 'light'),
                                (_DistroFilter.other, '滚动 / 企业 / 安全', 'other'),
                              ])
                                _DistroFilterPill(
                                  key: ValueKey('distros_filter_${f.$3}'),
                                  label: f.$2,
                                  selected: _filter == f.$1,
                                  onTap: () => setState(() => _filter = f.$1),
                                ),
                            ],
                          ),
                        ],
                      ),
                    ),
                    if (!_loading && sharedReason != null) ...[
                      const SizedBox(height: 12),
                      Semantics(
                        liveRegion: true,
                        child: Text(
                          sharedReason,
                          style: TextStyle(color: theme.text),
                        ),
                      ),
                    ],
                    if (_catalogError != null) ...[
                      const SizedBox(height: 12),
                      OpticalErrorBanner(
                        message: _catalogError!,
                        onDismiss: () => setState(() => _catalogError = null),
                      ),
                    ],
                    if (_banner != null) ...[
                      const SizedBox(height: 12),
                      if (_bannerError)
                        OpticalErrorBanner(
                          message: _banner!,
                          onDismiss: () => setState(() => _banner = null),
                        )
                      else
                        OpticalInfoBanner(
                          message: _banner!,
                          onDismiss: () => setState(() => _banner = null),
                        ),
                    ],
                    const SizedBox(height: 12),
                    if (_loading)
                      const Padding(
                        padding: EdgeInsets.symmetric(vertical: 48),
                        child: Center(child: CircularProgressIndicator()),
                      )
                    else if (_entries.isEmpty)
                      Text('暂时没有可显示的发行版。', style: TextStyle(color: theme.text))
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
                      )
                    else
                      for (final item in filtered) ...[
                        _DistroCatalogCard(
                          key: ValueKey('distro_card_${item.id}'),
                          entry: item,
                          showReason: sharedReason == null,
                          sizeLabel: _formatSize(item.rootfsSizeBytes),
                          onInstall: () =>
                              widget.viewModel.openWizard(distroId: item.id),
                        ),
                        const SizedBox(height: 12),
                      ],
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

class _DistroFilterPill extends StatefulWidget {
  const _DistroFilterPill({
    super.key,
    required this.label,
    required this.selected,
    required this.onTap,
  });

  final String label;
  final bool selected;
  final VoidCallback onTap;

  @override
  State<_DistroFilterPill> createState() => _DistroFilterPillState();
}

class _DistroFilterPillState extends State<_DistroFilterPill> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      button: true,
      selected: widget.selected,
      child: Material(
        color: widget.selected ? theme.primaryContainer : theme.surfaceRaised,
        borderRadius: BorderRadius.circular(12),
        child: InkWell(
          borderRadius: BorderRadius.circular(12),
          onTap: widget.onTap,
          onFocusChange: (v) {
            if (_focused != v) setState(() => _focused = v);
          },
          focusColor: theme.focusRing.withValues(alpha: 0.14),
          child: Container(
            constraints: const BoxConstraints(minHeight: 48),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(12),
              border: Border.all(
                color: _focused
                    ? theme.focusRing
                    : widget.selected
                    ? theme.primary.withValues(alpha: 0.45)
                    : theme.controlBorder,
                width: _focused ? 2.0 : 1.0,
              ),
            ),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            child: Center(
              widthFactor: 1.0,
              child: Text(
                widget.label,
                style: Theme.of(context).textTheme.labelMedium?.copyWith(
                  color: widget.selected
                      ? theme.primaryOnContainer
                      : theme.textDim,
                  fontWeight: widget.selected
                      ? FontWeight.w700
                      : FontWeight.w500,
                ),
              ),
            ),
          ),
        ),
      ),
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
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return OpticalSurfaceCard(
      emphasized: entry.localAssetReady,
      hasBackdropArtwork: theme.hasWallpaper,
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              DistroEmblemBadge(
                distroId: entry.id,
                boxSize: 46,
                iconSize: 24,
                emphasized: entry.localAssetReady,
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Wrap(
                      spacing: 6,
                      runSpacing: 4,
                      crossAxisAlignment: WrapCrossAlignment.center,
                      children: [
                        Text(
                          '${entry.displayName} ${entry.version}',
                          style: Theme.of(context).textTheme.titleMedium
                              ?.copyWith(
                                color: theme.text,
                                fontWeight: FontWeight.w700,
                              ),
                        ),
                        if (entry.localAssetReady)
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 9,
                              vertical: 4,
                            ),
                            decoration: BoxDecoration(
                              color: theme.primaryContainer,
                              borderRadius: BorderRadius.circular(8),
                            ),
                            child: Text(
                              '镜像已缓存',
                              style: Theme.of(context).textTheme.labelSmall
                                  ?.copyWith(
                                    color: theme.primaryOnContainer,
                                    fontWeight: FontWeight.w700,
                                  ),
                            ),
                          ),
                      ],
                    ),
                    const SizedBox(height: 4),
                    Text(
                      '${entry.architecture} · $sizeLabel · SHA ${entry.sha256Prefix}',
                      style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        color: theme.text,
                        fontSize: 13,
                        fontWeight: FontWeight.w500,
                      ),
                    ),
                  ],
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Wrap(
            spacing: 6,
            runSpacing: 6,
            children: [
              if (entry.supportsUml)
                _EngineTag(label: 'UML 配置', primary: false),
              if (entry.supportsQemu)
                _EngineTag(label: 'QEMU 配置', primary: false),
            ],
          ),
          const SizedBox(height: 8),
          Text(
            entry.localAssetSummary,
            style: Theme.of(context).textTheme.bodySmall
                ?.copyWith(color: theme.textDim),
          ),
          const SizedBox(height: 12),
          if (!entry.creatable && showReason)
            Text(
              entry.refusalReason ?? '尚未核实当前安装包的 QEMU / UML 配置条件。请重新检查。',
              style: Theme.of(context).textTheme.bodyMedium
                  ?.copyWith(color: theme.text),
            )
          else if (entry.creatable)
            Align(
              alignment: Alignment.centerRight,
              child: ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48, minWidth: 148),
                child: FilledButton.icon(
                  key: ValueKey('distro_install_${entry.id}'),
                  onPressed: onInstall,
                  style: FilledButton.styleFrom(
                    backgroundColor: theme.primary,
                    foregroundColor: theme.onPrimary,
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(14),
                    ),
                  ),
                  icon: OrchestellaIcon(
                    OrchestellaIconAssets.icOeDownload,
                    size: 16,
                    color: theme.onPrimary,
                  ),
                  label: const Text('进入配置'),
                ),
              ),
            ),
        ],
      ),
    );
  }
}

class _EngineTag extends StatelessWidget {
  const _EngineTag({required this.label, required this.primary});

  final String label;
  final bool primary;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: primary ? theme.primaryContainer : theme.surfaceRaised,
        borderRadius: BorderRadius.circular(8),
        border: Border.all(
          color: primary
              ? theme.primary.withValues(alpha: 0.35)
              : theme.rimBorder,
        ),
      ),
      child: Text(
        label,
        style: Theme.of(context).textTheme.labelSmall?.copyWith(
          color: primary ? theme.primaryOnContainer : theme.textDim,
          fontWeight: FontWeight.w600,
        ),
      ),
    );
  }
}
