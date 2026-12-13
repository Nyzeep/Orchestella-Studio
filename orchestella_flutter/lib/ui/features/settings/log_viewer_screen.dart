import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/catalog_view.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';

/// Phase 2 Stage 2C — Unified Diagnostics Log Viewer replacing `LogViewerActivity`.
class LogViewerScreen extends StatefulWidget {
  const LogViewerScreen({
    super.key,
    required this.viewModel,
    required this.onClose,
    this.initialKind = 'guest',
    this.instanceId,
  });

  final WorkstationViewModel viewModel;
  final VoidCallback onClose;
  final String initialKind;
  final String? instanceId;

  @override
  State<LogViewerScreen> createState() => _LogViewerScreenState();
}

class _LogViewerScreenState extends State<LogViewerScreen> {
  final TextEditingController _searchCtrl = TextEditingController();
  late String _kind;
  late final String? _instanceId =
      widget.instanceId ?? widget.viewModel.activeInstance?.id;
  int _loadId = 0;
  String _levelFilter = 'ALL';
  String _query = '';
  bool _wrapLines = true;
  bool _loading = true;
  LogSnapshotData? _snapshot;
  String? _feedback;

  @override
  void initState() {
    super.initState();
    _kind = widget.initialKind;
    _loadLogs();
  }

  @override
  void dispose() {
    _searchCtrl.dispose();
    super.dispose();
  }

  Future<void> _loadLogs({String? feedback}) async {
    final loadId = ++_loadId;
    setState(() {
      _loading = true;
      _snapshot = null;
      _feedback = feedback;
    });
    try {
      final snap = await widget.viewModel.readLogs(_kind, _instanceId);
      if (!mounted || loadId != _loadId) return;
      setState(() {
        _snapshot = snap;
        _loading = false;
      });
    } catch (e) {
      if (!mounted || loadId != _loadId) return;
      setState(() {
        _loading = false;
        _feedback = '读取日志失败：$e';
      });
    }
  }

  List<LogEntryData> get _filteredEntries {
    final entries = _snapshot?.entries ?? const <LogEntryData>[];
    final q = _query.trim().toLowerCase();
    return entries.where((e) {
      if (_levelFilter != 'ALL' && e.level != _levelFilter) return false;
      if (q.isEmpty) return true;
      return e.message.toLowerCase().contains(q);
    }).toList();
  }

  Future<void> _clearLogs() async {
    final source = _snapshot;
    if (source == null) return;
    final confirmed = await OpticalConfirmDialog.show(
      context,
      title: '清空当前日志',
      message: '将清空${source.sourceLabel}。',
      confirmLabel: '清空',
      destructive: true,
    );
    if (confirmed == null || !mounted || !identical(source, _snapshot)) return;
    final res = await widget.viewModel.clearLogs(source.kind, _instanceId);
    if (!mounted || !identical(source, _snapshot)) return;
    await _loadLogs(feedback: res.message ?? '已清空日志');
  }

  Future<void> _exportLogs() async {
    final source = _snapshot;
    if (source == null) return;
    final res = await widget.viewModel.exportLogs(source.kind, _instanceId);
    if (!mounted || !identical(source, _snapshot)) return;
    setState(() => _feedback = res.message ?? '已分享日志');
  }

  void _copyLogs(List<LogEntryData> entries) {
    final text = entries.map((e) => e.message).join('\n');
    Clipboard.setData(ClipboardData(text: text));
    setState(() => _feedback = '已复制 ${entries.length} 行日志');
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final filtered = _filteredEntries;
    final ready = _snapshot != null;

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
                  backKey: const ValueKey('log_viewer_back_btn'),
                  onBack: widget.onClose,
                  title: '诊断日志查看器',
                  subtitle: ready
                      ? '${_snapshot!.sourceLabel} · ${filtered.length} 行'
                      : _loading
                      ? '读取中…'
                      : '读取失败',
                  action: IconButton(
                    key: const ValueKey('log_viewer_refresh_btn'),
                    tooltip: '刷新日志',
                    onPressed: _loadLogs,
                    icon: OrchestellaIcon(
                      OrchestellaIconAssets.icOeRefresh,
                      size: 19,
                      color: theme.bubbleInk,
                    ),
                  ),
                  bottom: ConstrainedBox(
                    constraints: BoxConstraints(
                      maxHeight: MediaQuery.sizeOf(context).height * .32,
                    ),
                    child: SingleChildScrollView(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          Row(
                            spacing: 8,
                            children: [
                              Expanded(
                                child: CatalogFilterBar(
                                  children: [
                                    for (final source in const [
                                      ('guest', 'Linux 控制台'),
                                      ('app', '应用日志'),
                                    ])
                                      CatalogFilter(
                                        key: ValueKey('log_kind_${source.$1}'),
                                        label: source.$2,
                                        selected: _kind == source.$1,
                                        onTap: () {
                                          setState(() => _kind = source.$1);
                                          _loadLogs();
                                        },
                                      ),
                                  ],
                                ),
                              ),
                              IconButton(
                                key: const ValueKey('log_wrap_toggle'),
                                tooltip: '自动换行',
                                isSelected: _wrapLines,
                                style: IconButton.styleFrom(
                                  minimumSize: const Size.square(48),
                                  backgroundColor: _wrapLines
                                      ? theme.activeFill
                                      : theme.bubble,
                                  foregroundColor: _wrapLines
                                      ? theme.activeInk
                                      : theme.bubbleInk,
                                ),
                                onPressed: () =>
                                    setState(() => _wrapLines = !_wrapLines),
                                icon: const Icon(Icons.wrap_text_rounded),
                              ),
                            ],
                          ),
                          const SizedBox(height: 8),
                          CatalogSearch(
                            fieldKey: const ValueKey('log_search_field'),
                            controller: _searchCtrl,
                            hint: '搜索日志',
                            onQueryChanged: (v) => setState(() => _query = v),
                            filters: [
                              for (final lv in const [
                                ('ALL', '全部'),
                                ('E', '错误'),
                                ('W', '警告'),
                                ('I', '信息'),
                                ('D', '调试'),
                              ])
                                CatalogFilter(
                                  key: ValueKey('log_level_${lv.$1}'),
                                  label: lv.$2,
                                  selected: _levelFilter == lv.$1,
                                  onTap: () =>
                                      setState(() => _levelFilter = lv.$1),
                                ),
                            ],
                          ),
                        ],
                      ),
                    ),
                  ),
                ),

                if (_feedback != null)
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
                    child: Semantics(
                      container: true,
                      liveRegion: true,
                      child: Text(
                        _feedback!,
                        style: Theme.of(context).textTheme.bodySmall
                            ?.copyWith(color: theme.primaryOnSurface),
                      ),
                    ),
                  ),

                const SizedBox(height: 10),

                // Terminal-toned log output panel
                Expanded(
                  child: Padding(
                    padding: const EdgeInsets.symmetric(horizontal: 16),
                    child: Container(
                      decoration: BoxDecoration(
                        color: theme.terminalBg,
                        borderRadius: BorderRadius.circular(
                          theme.cardCornerRadius,
                        ),
                      ),
                      child: _loading
                          ? const Center(
                              child: prism.ActivityIndicator(
                                semanticLabel: '加载中',
                              ),
                            )
                          : filtered.isEmpty
                          ? Center(
                              child: Padding(
                                padding: const EdgeInsets.all(20),
                                child: Text(
                                  '暂无匹配的日志记录。',
                                  style: TextStyle(
                                    color: OpticalThemeData.legibleOn(
                                      theme.terminalFg,
                                      theme.terminalBg,
                                    ),
                                    fontFamily: 'monospace',
                                  ),
                                ),
                              ),
                            )
                          : SelectionArea(
                              child: ListView.builder(
                                key: const ValueKey('log_entries_list'),
                                padding: const EdgeInsets.all(12),
                                itemCount: filtered.length,
                                itemBuilder: (context, idx) {
                                  final entry = filtered[idx];
                                  final errorSeed =
                                      theme.terminalBg.computeLuminance() < 0.25
                                      ? const Color(0xFFFFB4AB)
                                      : const Color(0xFFBA1A1A);
                                  final warnSeed = theme.ansiColors.length > 11
                                      ? theme.ansiColors[11]
                                      : theme.statusBusy;
                                  final color = switch (entry.level) {
                                    'E' => OpticalThemeData.legibleOn(
                                      errorSeed,
                                      theme.terminalBg,
                                    ),
                                    'W' => OpticalThemeData.legibleOn(
                                      warnSeed,
                                      theme.terminalBg,
                                    ),
                                    _ => OpticalThemeData.legibleOn(
                                      theme.terminalFg,
                                      theme.terminalBg,
                                    ),
                                  };
                                  final textWidget = Text(
                                    entry.message,
                                    style: TextStyle(
                                      fontFamily: 'monospace',
                                      fontSize: 12,
                                      height: 1.45,
                                      color: color,
                                    ),
                                  );
                                  return Padding(
                                    padding: const EdgeInsets.only(bottom: 4),
                                    child: _wrapLines
                                        ? textWidget
                                        : SingleChildScrollView(
                                            scrollDirection: Axis.horizontal,
                                            child: textWidget,
                                          ),
                                  );
                                },
                              ),
                            ),
                    ),
                  ),
                ),

                // Actions stay on one surface, even when text wraps.
                Padding(
                  padding: const EdgeInsets.fromLTRB(16, 10, 16, 12),
                  child: OpticalSurfaceCard(
                    key: const ValueKey('log_actions_panel'),
                    padding: const EdgeInsets.symmetric(
                      horizontal: 8,
                      vertical: 6,
                    ),
                    child: Wrap(
                      alignment: WrapAlignment.spaceBetween,
                      crossAxisAlignment: WrapCrossAlignment.center,
                      spacing: 4,
                      children: [
                        ConstrainedBox(
                          constraints: const BoxConstraints(minHeight: 48),
                          child: OutlinedButton.icon(
                            key: const ValueKey('log_copy_btn'),
                            onPressed: ready ? () => _copyLogs(filtered) : null,
                            icon: OrchestellaIcon(
                              OrchestellaIconAssets.icSymContentCopy,
                              size: 16,
                              color: theme.text,
                            ),
                            label: Text(
                              '复制',
                              style: TextStyle(color: theme.text),
                            ),
                          ),
                        ),
                        ConstrainedBox(
                          constraints: const BoxConstraints(minHeight: 48),
                          child: FilledButton.icon(
                            key: const ValueKey('log_export_btn'),
                            onPressed: ready ? _exportLogs : null,
                            icon: OrchestellaIcon(
                              OrchestellaIconAssets.icOeExport,
                              size: 16,
                              color: theme.onPrimary,
                            ),
                            label: Text(
                              '导出日志',
                              style: TextStyle(color: theme.onPrimary),
                            ),
                          ),
                        ),
                        IconButton(
                          key: const ValueKey('log_clear_btn'),
                          tooltip: '清空日志',
                          onPressed: ready ? _clearLogs : null,
                          icon: OrchestellaIcon(
                            OrchestellaIconAssets.icSymDelete,
                            size: 21,
                            color: theme.statusError,
                          ),
                        ),
                      ],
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
