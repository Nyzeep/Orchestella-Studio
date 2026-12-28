import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../../data/services/secondary_page_service.dart';
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../workstation/workstation_view_model.dart';

/// Phase 2 Stage 2C — Compatibility & Engine Explanation Screen replacing
/// `CompatExplanationActivity`.
class CompatExplanationScreen extends StatefulWidget {
  const CompatExplanationScreen({
    super.key,
    required this.viewModel,
    required this.onClose,
  });

  final WorkstationViewModel viewModel;
  final VoidCallback onClose;

  @override
  State<CompatExplanationScreen> createState() =>
      _CompatExplanationScreenState();
}

class _CompatExplanationScreenState extends State<CompatExplanationScreen> {
  List<CompatSectionData> _sections = const <CompatSectionData>[];
  bool _loading = true;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final list = await widget.viewModel.getCompatExplanations();
      if (!mounted) return;
      setState(() {
        _sections = list;
        _loading = false;
      });
    } catch (_) {
      if (!mounted) return;
      setState(() => _loading = false);
    }
  }

  @override
  Widget build(BuildContext context) {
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
                  backKey: const ValueKey('compat_back_btn'),
                  onBack: widget.onClose,
                  title: '兼容性与引擎说明',
                ),
                Expanded(
                  child: _loading
                      ? const Center(
                          child: prism.ActivityIndicator(semanticLabel: '加载中'),
                        )
                      : SingleChildScrollView(
                          padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                          child: Center(
                            child: ConstrainedBox(
                              constraints: const BoxConstraints(maxWidth: 860),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.stretch,
                                children: [
                                  if (_sections.isEmpty)
                                    OpticalSurfaceCard(
                                      child: TextButton.icon(
                                        onPressed: _load,
                                        icon: const Icon(Icons.refresh_rounded),
                                        label: const Text('重新读取说明'),
                                      ),
                                    ),
                                  if (_sections.isNotEmpty)
                                    OpticalSurfaceCard(
                                      heroHighlight: true,
                                      child: Column(
                                        crossAxisAlignment:
                                            CrossAxisAlignment.stretch,
                                        children: [
                                          OpticalSectionHeading(
                                            title: _sections.first.title,
                                            icon: Icons.shield_outlined,
                                          ),
                                          if (_sections.first.badge.isNotEmpty)
                                            Padding(
                                              padding: const EdgeInsets.only(
                                                top: 6,
                                              ),
                                              child: Text(
                                                _sections.first.badge,
                                                style: Theme.of(context)
                                                    .textTheme
                                                    .labelMedium,
                                              ),
                                            ),
                                          const SizedBox(height: 10),
                                          Text(
                                            _sections.first.body,
                                            style: Theme.of(context)
                                                .textTheme
                                                .bodyMedium,
                                          ),
                                        ],
                                      ),
                                    ),
                                  const SizedBox(height: 12),
                                  const HostPreflight(),
                                  if (_sections.length > 1) ...[
                                    const SizedBox(height: 12),
                                    OpticalSurfaceCard(
                                      key: const ValueKey(
                                        'compat_sections_panel',
                                      ),
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 10,
                                        vertical: 8,
                                      ),
                                      child: Column(
                                        crossAxisAlignment:
                                            CrossAxisAlignment.stretch,
                                        children: [
                                          for (final (i, sec)
                                              in _sections.indexed.skip(1))
                                            OpticalDisclosure(
                                              embedded: true,
                                              key: ValueKey(sec.title),
                                              title: sec.title,
                                              status: sec.badge,
                                              detail: sec.body,
                                              icon: switch (i) {
                                                0 => Icons.shield_outlined,
                                                1 => Icons.memory_outlined,
                                                2 => Icons.layers_outlined,
                                                _ => Icons.terminal_rounded,
                                              },
                                            ),
                                        ],
                                      ),
                                    ),
                                  ],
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

class HostPreflight extends StatefulWidget {
  const HostPreflight({super.key});

  @override
  State<HostPreflight> createState() => _HostPreflightState();
}

class _HostPreflightState extends State<HostPreflight>
    with WidgetsBindingObserver {
  Map<String, dynamic>? _facts;
  Map<String, dynamic>? _client;
  String? _feedback;
  int _epoch = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    secondaryPages.setMethodCallHandler(_changed);
    unawaited(_read());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      unawaited(_read());
    } else if (state == AppLifecycleState.paused) {
      _epoch++;
      _client = null;
      _facts = null;
      unawaited(_close());
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    secondaryPages.setMethodCallHandler(null);
    unawaited(_close());
    super.dispose();
  }

  Future<void> _close() async {
    try {
      await secondaryPages.invokeMethod<void>('compat.close');
    } on Exception {
      // Engine teardown also retires any pending permission observer.
    }
  }

  Future<void> _changed(MethodCall call) async {
    if (mounted &&
        _facts?['eligible'] == true &&
        call.method == 'compat.changed') {
      setState(() {
        _client = Map<String, dynamic>.from(call.arguments as Map);
        _feedback = null;
      });
    }
  }

  Future<void> _read() async {
    final id = ++_epoch;
    Map<String, dynamic>? data;
    try {
      data = await secondaryPages.invokeMapMethod<String, dynamic>(
        'compat.read',
      );
    } on Exception {
      // The explanatory sections remain available when preflight is unavailable.
    }
    if (!mounted || id != _epoch) return;
    setState(() {
      _facts = data;
      if (data?['eligible'] != true) _client = null;
    });
  }

  Future<void> _action(String name) async {
    final id = _epoch;
    try {
      await secondaryPages.invokeMethod<void>('compat.$name');
      if (!mounted || id != _epoch) return;
      setState(() => _feedback = name == 'copy' ? '已复制 ADB 指令，未执行。' : null);
    } on Exception {
      if (!mounted || id != _epoch) return;
      setState(() => _feedback = '操作未完成，请重新检查连接。');
    }
  }

  @override
  Widget build(BuildContext context) {
    final facts = _facts;
    final client = _client;
    // Display only known reason codes, including when talking to an older host.
    final (state, code, hint) = switch (facts?['processMonitor']) {
      'PROCESS_MONITOR_ON' => (
        '已开启',
        'PROCESS_MONITOR_ON',
        '系统可能回收子进程。若任务中断，请减少并行任务后重试。',
      ),
      'PROCESS_MONITOR_OFF' => (
        '已关闭',
        'PROCESS_MONITOR_OFF',
        '内存压力和厂商省电策略仍可能中断任务。',
      ),
      'PROCESS_MONITOR_UNSUPPORTED' => (
        '不适用',
        'PROCESS_MONITOR_UNSUPPORTED',
        '此 Android 版本早于 Android 12。',
      ),
      _ => ('未知', 'PROCESS_MONITOR_UNKNOWN', '无法确认系统开关，不能据此判断任务中断原因。'),
    };
    return OpticalSurfaceCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (facts == null)
            TextButton(onPressed: _read, child: const Text('检查本机虚拟化条件'))
          else
            OpticalDisclosure(
              embedded: true,
              icon: Icons.memory_outlined,
              title: '本机虚拟化预检',
              detail: facts['details'] as String,
            ),
          const SizedBox(height: 12),
          Text(
            '子进程监控 · $state\n$hint\n$code',
            key: const ValueKey('process_monitor'),
          ),
          if (facts?['eligible'] == true) ...[
            TextButton(
              onPressed: () => _action('check'),
              child: Text(client == null ? '检查 Shizuku 连接' : '重新检查连接'),
            ),
            if (client != null) ...[
              Semantics(
                liveRegion: true,
                child: Text(client['status'] as String),
              ),
              const SizedBox(height: 8),
              Text(facts!['boundary'] as String),
              if (client['requestable'] == true)
                OutlinedButton(
                  onPressed: () => _action('request'),
                  child: const Text('请求客户端授权'),
                ),
              TextButton(
                onPressed: () => _action('manager'),
                child: Text(
                  client['missing'] == true ? '官方安装页面' : '打开 Shizuku',
                ),
              ),
              TextButton(
                onPressed: () => _action('setup'),
                child: const Text('官方配对与启动指引'),
              ),
              TextButton(
                onPressed: () => _action('copy'),
                child: const Text('复制两条 ADB 授权命令'),
              ),
            ],
            if (_feedback != null)
              Semantics(liveRegion: true, child: Text(_feedback!)),
          ],
        ],
      ),
    );
  }
}
