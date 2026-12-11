import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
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

  Future<void> _loadLogs() async {
    setState(() => _loading = true);
    try {
      final snap = await widget.viewModel.readLogs(
        _kind,
        widget.instanceId ?? widget.viewModel.activeInstance?.id,
      );
      if (!mounted) return;
      setState(() {
        _snapshot = snap;
        _loading = false;
      });
    } catch (e) {
      if (!mounted) return;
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
    final confirmed = await OpticalConfirmDialog.show(
      context,
      title: '清空当前日志',
      message: '将清空${_kind == 'app' ? '应用进程日志缓存' : '当前实例的 Linux 控制台日志文件'}。',
      confirmLabel: '清空',
      destructive: true,
    );
    if (confirmed == null || !mounted) return;
    final res = await widget.viewModel.clearLogs(
      _kind,
      widget.instanceId ?? widget.viewModel.activeInstance?.id,
    );
    if (!mounted) return;
    setState(() => _feedback = res.message ?? '已清空日志');
    await _loadLogs();
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final filtered = _filteredEntries;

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
                          key: const ValueKey('log_viewer_back_btn'),
                          tooltip: '返回',
                          onPressed: widget.onClose,
                          icon: Icon(
                            Icons.arrow_back_rounded,
                            color: theme.text,
                          ),
                        ),
                      ),
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Semantics(
                              header: true,
                              child: Text(
                                '诊断日志查看器',
                                style: Theme.of(context).textTheme.titleMedium
                                    ?.copyWith(
                                      color: theme.text,
                                      fontWeight: FontWeight.w700,
                                    ),
                              ),
                            ),
                            Text(
                              _snapshot?.sourceLabel ?? '读取中…',
                              style: Theme.of(context).textTheme.bodySmall
                                  ?.copyWith(color: theme.textDim),
                              softWrap: true,
                            ),
                          ],
                        ),
                      ),
                      SizedBox(
                        width: 48,
                        height: 48,
                        child: IconButton(
                          key: const ValueKey('log_viewer_refresh_btn'),
                          tooltip: '刷新日志',
                          onPressed: _loadLogs,
                          icon: OrchestellaIcon(
                            OrchestellaIconAssets.icOeRefresh,
                            size: 19,
                            color: theme.text,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),

                // Controls card
                Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 16),
                  child: OpticalSurfaceCard(
                    padding: const EdgeInsets.all(12),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Wrap(
                          spacing: 8,
                          runSpacing: 8,
                          children: [
                            ChoiceChip(
                              key: const ValueKey('log_kind_guest'),
                              label: const Text('Linux 控制台'),
                              selected: _kind == 'guest',
                              materialTapTargetSize:
                                  MaterialTapTargetSize.padded,
                              onSelected: (_) {
                                setState(() => _kind = 'guest');
                                _loadLogs();
                              },
                            ),
                            ChoiceChip(
                              key: const ValueKey('log_kind_app'),
                              label: const Text('应用进程 Logcat'),
                              selected: _kind == 'app',
                              materialTapTargetSize:
                                  MaterialTapTargetSize.padded,
                              onSelected: (_) {
                                setState(() => _kind = 'app');
                                _loadLogs();
                              },
                            ),
                            FilterChip(
                              key: const ValueKey('log_wrap_toggle'),
                              label: const Text('自动换行'),
                              selected: _wrapLines,
                              materialTapTargetSize:
                                  MaterialTapTargetSize.padded,
                              onSelected: (v) =>
                                  setState(() => _wrapLines = v),
                            ),
                          ],
                        ),
                        const SizedBox(height: 8),
                        TextField(
                          key: const ValueKey('log_search_field'),
                          controller: _searchCtrl,
                          onChanged: (v) => setState(() => _query = v),
                          decoration: InputDecoration(
                            hintText: '过滤关键词（如 Bridge、PortForward、ERROR）…',
                            prefixIcon: Icon(
                              Icons.search_rounded,
                              color: theme.textDim,
                            ),
                            filled: true,
                            fillColor: theme.surfaceRaised,
                            border: OutlineInputBorder(
                              borderRadius: BorderRadius.circular(12),
                            ),
                          ),
                        ),
                        const SizedBox(height: 8),
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final lv in const [
                              ('ALL', '全部'),
                              ('E', '错误 E'),
                              ('W', '警告 W'),
                              ('I', '信息 I'),
                              ('D', '调试 D'),
                            ])
                              ChoiceChip(
                                key: ValueKey('log_level_${lv.$1}'),
                                label: Text(lv.$2),
                                selected: _levelFilter == lv.$1,
                                materialTapTargetSize:
                                    MaterialTapTargetSize.padded,
                                onSelected: (_) =>
                                    setState(() => _levelFilter = lv.$1),
                              ),
                          ],
                        ),
                      ],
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
                        style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: theme.primaryOnSurface,
                        ),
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
                        borderRadius: BorderRadius.circular(16),
                        border: Border.all(color: theme.rimBorder),
                      ),
                      child: _loading
                          ? const Center(child: CircularProgressIndicator())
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

                // Bottom action strip
                Padding(
                  padding: const EdgeInsets.fromLTRB(16, 10, 16, 12),
                  child: Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 48),
                        child: OutlinedButton.icon(
                          key: const ValueKey('log_copy_btn'),
                          onPressed: () {
                            final text = filtered
                                .map((e) => e.message)
                                .join('\n');
                            Clipboard.setData(ClipboardData(text: text));
                            setState(
                              () => _feedback = '已复制 ${filtered.length} 行日志',
                            );
                          },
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
                        child: OutlinedButton.icon(
                          key: const ValueKey('log_export_btn'),
                          onPressed: () async {
                            final res = await widget.viewModel.exportLogs(
                              _kind,
                              widget.instanceId ??
                                  widget.viewModel.activeInstance?.id,
                            );
                            if (mounted) {
                              setState(
                                () => _feedback = res.message ?? '已分享日志',
                              );
                            }
                          },
                          icon: OrchestellaIcon(
                            OrchestellaIconAssets.icOeExport,
                            size: 16,
                            color: theme.text,
                          ),
                          label: Text(
                            '导出分享',
                            style: TextStyle(color: theme.text),
                          ),
                        ),
                      ),
                      ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 48),
                        child: OutlinedButton.icon(
                          key: const ValueKey('log_clear_btn'),
                          onPressed: _clearLogs,
                          icon: OrchestellaIcon(
                            OrchestellaIconAssets.icSymDelete,
                            size: 16,
                            color: theme.statusError,
                          ),
                          label: Text(
                            '清空',
                            style: TextStyle(color: theme.statusError),
                          ),
                        ),
                      ),
                    ],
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
