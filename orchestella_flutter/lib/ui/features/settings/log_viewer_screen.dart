import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../../data/services/workspace_bridge_service.dart'
    show workspaceFailureMessage;
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/catalog_view.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';
import 'log_summary.dart';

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
  // Keep the editable state and IME connection when moving into the toolbar.
  final _searchKey = GlobalKey();
  late String _kind;
  String? _instanceId;
  bool get _hasGuest =>
      widget.viewModel.snapshot?.instances.any((i) => i.id == _instanceId) ??
      false;
  String? get _target => _kind == 'app' ? null : _instanceId;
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
    _instanceId = widget.instanceId ?? widget.viewModel.activeInstance?.id;
    _loadLogs();
  }

  @override
  void didUpdateWidget(LogViewerScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.instanceId != oldWidget.instanceId) {
      _instanceId = widget.instanceId;
      _loadLogs();
    } else if (_kind == 'guest' &&
        !_hasGuest &&
        (_loading || _snapshot != null)) {
      // Invalidate pending reads and the source captured by any open dialog.
      _loadLogs();
    }
  }

  @override
  void dispose() {
    _searchCtrl.dispose();
    super.dispose();
  }

  Future<void> _loadLogs({String? feedback}) async {
    final loadId = ++_loadId;
    final unavailable = _kind == 'guest' && !_hasGuest;
    setState(() {
      _loading = !unavailable;
      _snapshot = null;
      _feedback = unavailable ? '控制台不可用，请重新选择实例。' : feedback;
    });
    if (unavailable) return;
    try {
      final snap = await widget.viewModel.readLogs(_kind, _target);
      if (!mounted || loadId != _loadId) return;
      setState(() {
        _snapshot = snap;
        _loading = false;
      });
    } catch (e) {
      if (!mounted || loadId != _loadId) return;
      setState(() {
        _loading = false;
        _snapshot = null;
        _feedback = switch (e) {
          PlatformException(code: 'LOGCAT_READ_FAILED') =>
            '读取日志失败，请检查系统权限（错误码：LOGCAT_READ_FAILED）',
          PlatformException(code: 'CONSOLE_READ_FAILED') =>
            '读取日志失败，请检查实例状态（错误码：CONSOLE_READ_FAILED）',
          _ => workspaceFailureMessage('读取日志失败', e),
        };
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
    if (source.kind == 'guest' && !_hasGuest) return _loadLogs();
    final res = await widget.viewModel.clearLogs(source.kind, _target);
    if (!mounted || !identical(source, _snapshot)) return;
    await _loadLogs(feedback: res.message ?? '已清空日志');
  }

  Future<void> _exportLogs() async {
    final source = _snapshot;
    if (source == null) return;
    if (source.kind == 'guest' && !_hasGuest) return _loadLogs();
    final res = await widget.viewModel.exportLogs(source.kind, _target);
    if (!mounted || !identical(source, _snapshot)) return;
    setState(() {
      if (res.errorCode == 'LOGCAT_READ_FAILED' ||
          res.errorCode == 'CONSOLE_READ_FAILED') {
        _snapshot = null;
        _feedback = '读取日志失败，请刷新后重试（错误码：${res.errorCode}）';
      } else {
        _feedback = res.message ?? '已打开分享面板';
      }
    });
  }

  Future<void> _copyLogs(List<LogEntryData> entries) async {
    final source = _snapshot;
    if (source == null) return;
    final text = safeLogSummary(source.kind, entries);
    try {
      await Clipboard.setData(ClipboardData(text: text));
      if (!mounted || !identical(source, _snapshot)) return;
      setState(() => _feedback = '已复制 ${entries.length} 行日志的诊断摘要');
    } catch (error) {
      if (!mounted || !identical(source, _snapshot)) return;
      setState(() => _feedback = workspaceFailureMessage('复制摘要失败', error));
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final filtered = _filteredEntries;
    final ready = _snapshot != null;

    final search = CatalogSearch(
      key: _searchKey,
      fieldKey: const ValueKey('log_search_field'),
      controller: _searchCtrl,
      hint: '搜索日志',
      onQueryChanged: (v) => setState(() => _query = v),
      filters: const [],
    );
    Widget buildFilters(bool inlineSearch) => Column(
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
                backgroundColor: _wrapLines ? theme.activeFill : theme.bubble,
                foregroundColor: _wrapLines ? theme.activeInk : theme.bubbleInk,
              ),
              onPressed: () => setState(() => _wrapLines = !_wrapLines),
              icon: const Icon(Icons.wrap_text_rounded),
            ),
          ],
        ),
        const SizedBox(height: 8),
        if (!inlineSearch) ...[search, const SizedBox(height: 8)],
        CatalogFilterBar(
          children: [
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
                onTap: () => setState(() => _levelFilter = lv.$1),
              ),
          ],
        ),
      ],
    );
    final feedback = _feedback == null
        ? const SizedBox.shrink()
        : Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
            child: Semantics(
              container: true,
              liveRegion: true,
              child: Text(
                _feedback!,
                style: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(color: theme.canvasInk(theme.primaryOnSurface)),
              ),
            ),
          );
    final actions = Padding(
      padding: const EdgeInsets.fromLTRB(16, 10, 16, 12),
      child: OpticalSurfaceCard(
        key: const ValueKey('log_actions_panel'),
        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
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
                label: Text('复制摘要', style: TextStyle(color: theme.text)),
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
                label: Text('分享摘要', style: TextStyle(color: theme.onPrimary)),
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
    );
    final logs = Padding(
      padding: const EdgeInsets.symmetric(horizontal: 16),
      child: Container(
        decoration: BoxDecoration(
          color: theme.terminalBg,
          borderRadius: BorderRadius.circular(theme.cardCornerRadius),
        ),
        child: _loading
            ? const Center(child: prism.ActivityIndicator(semanticLabel: '加载中'))
            : filtered.isEmpty
            ? Center(
                child: Padding(
                  padding: const EdgeInsets.all(20),
                  child: Text(
                    ready ? '暂无匹配的日志记录。' : '日志不可用，请刷新后重试。',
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
                    final errorSeed = theme.terminalBg.computeLuminance() < 0.25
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
    );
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
            child: Padding(
              padding: EdgeInsets.only(
                bottom: MediaQuery.viewInsetsOf(context).bottom,
              ),
              child: LayoutBuilder(
                builder: (context, bounds) {
                  // Leave the back and refresh buttons pinned. On a short
                  // screen the filters and actions scroll with the log list.
                  final scale = MediaQuery.textScalerOf(context).scale(14) / 14;
                  final compact = bounds.maxHeight < 460 * scale;
                  // The 54 dp bar and a full search target may not fit above
                  // a landscape keyboard, even with the header scrolled away.
                  final inlineSearch =
                      bounds.maxHeight < 54 + 48 * scale.clamp(1, 2);
                  final filters = buildFilters(inlineSearch);
                  final toolbar = OpticalPageBar(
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
                    bottom: compact
                        ? null
                        : ConstrainedBox(
                            constraints: BoxConstraints(
                              maxHeight: bounds.maxHeight * .32,
                            ),
                            child: SingleChildScrollView(child: filters),
                          ),
                  );
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      if (inlineSearch)
                        Padding(
                          padding: const EdgeInsets.symmetric(horizontal: 16),
                          child: Row(
                            key: const ValueKey('detail_navigation_panel'),
                            spacing: 8,
                            children: [
                              IconButton(
                                key: toolbar.backKey,
                                tooltip: toolbar.backLabel,
                                onPressed: toolbar.onBack,
                                icon: const Icon(Icons.chevron_left_rounded),
                              ),
                              Expanded(
                                child: Semantics(
                                  label: _snapshot?.sourceLabel,
                                  child: InputDecorationTheme(
                                    data: InputDecorationTheme.of(context)
                                        .copyWith(
                                          constraints: BoxConstraints(
                                            maxHeight: bounds.maxHeight,
                                          ),
                                        ),
                                    child: search,
                                  ),
                                ),
                              ),
                              toolbar.action!,
                            ],
                          ),
                        )
                      else
                        toolbar,
                      if (compact)
                        Expanded(
                          child: NestedScrollView(
                            headerSliverBuilder: (context, _) => [
                              SliverToBoxAdapter(
                                child: Column(
                                  crossAxisAlignment:
                                      CrossAxisAlignment.stretch,
                                  children: [
                                    Padding(
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 16,
                                      ),
                                      child: filters,
                                    ),
                                    feedback,
                                    actions,
                                  ],
                                ),
                              ),
                            ],
                            body: logs,
                          ),
                        )
                      else ...[
                        if (_feedback != null) feedback,
                        const SizedBox(height: 10),
                        Expanded(child: logs),
                        actions,
                      ],
                    ],
                  );
                },
              ),
            ),
          ),
        ],
      ),
    );
  }
}
