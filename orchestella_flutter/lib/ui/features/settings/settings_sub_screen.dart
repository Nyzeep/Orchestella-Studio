import 'dart:collection';

import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/glass/prism_controls.dart';
import '../../core/glass/traveling_glass_tabs.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../workstation/dashboard_layout.dart';
import '../workstation/workstation_view_model.dart';

/// Phase 2 Stage 2C — System, Mirror, Terminal & Dashboard Layout Settings
/// replacing legacy `SettingsSubActivity` with full 18+ `orchestella_settings`
/// key parity.
class SettingsSubScreen extends StatefulWidget {
  const SettingsSubScreen({
    super.key,
    required this.viewModel,
    required this.onClose,
  });

  final WorkstationViewModel viewModel;
  final VoidCallback onClose;

  @override
  State<SettingsSubScreen> createState() => _SettingsSubScreenState();
}

class _SettingsSubScreenState extends State<SettingsSubScreen> {
  static const _cardPadding = EdgeInsets.all(18);

  AppSettingsData? _settings;
  AppSettingsData? _confirmedSettings;
  final Queue<AppSettingsData Function(AppSettingsData)> _pendingMutations =
      Queue<AppSettingsData Function(AppSettingsData)>();
  bool _loading = true;
  bool _saving = false;
  String? _acceleratorStatus;
  int _probe = 0;
  String? _statusMessage;
  bool _statusError = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final data = await widget.viewModel.getAppSettings();
      if (!mounted) return;
      setState(() {
        _confirmedSettings = data;
        _settings = data;
        _loading = false;
      });
      if (data.acceleratorLaneEnabled) _refreshAccelerator();
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _statusMessage = '读取系统设置失败：$e';
        _statusError = true;
      });
    }
  }

  Future<void> _refreshAccelerator() async {
    final probe = ++_probe;
    String? label;
    try {
      final host = await widget.viewModel.getHostHardwareInfo();
      for (final engine in host.engines) {
        if (engine.engineId == 'avf') label = engine.statusLabel;
      }
    } catch (_) {
      // A failed capability read must not turn a saved request into success.
    }
    if (!mounted || probe != _probe || _settings?.acceleratorLaneEnabled != true) {
      return;
    }
    setState(() => _acceleratorStatus = label ?? '暂时无法确认编译条件');
  }

  Future<void> _save(AppSettingsData next) async {
    // Non-layout edits stay serialized and never carry an unconfirmed pVM
    // toggle into a later, unrelated edit if a host write fails.
    if (_saving) return;
    _enqueueMutation((_) => next);
  }

  void _enqueueMutation(AppSettingsData Function(AppSettingsData base) mutate) {
    final previewBase = _settings ?? _confirmedSettings;
    if (previewBase == null) return;
    _pendingMutations.add(mutate);
    final optimistic = mutate(previewBase);
    if (mounted) {
      setState(() => _settings = optimistic);
    } else {
      _settings = optimistic;
    }
    if (!_saving) {
      _drainMutations();
    }
  }

  Future<void> _drainMutations() async {
    _saving = true;
    try {
      while (_pendingMutations.isNotEmpty) {
        final mutate = _pendingMutations.removeFirst();
        final base = _confirmedSettings ?? _settings;
        if (base == null) break;
        final next = mutate(base);
        try {
          final saved = await widget.viewModel.updateAppSettings(next);
          final prevAccel = _confirmedSettings?.acceleratorLaneEnabled;
          _confirmedSettings = saved;
          var display = saved;
          for (final pending in _pendingMutations) {
            display = pending(display);
          }
          if (mounted) {
            setState(() {
              _settings = display;
              _statusMessage = '设置已保存';
              _statusError = false;
            });
            if (prevAccel != saved.acceleratorLaneEnabled) {
              _acceleratorStatus = null;
              if (saved.acceleratorLaneEnabled) _refreshAccelerator();
            }
          }
        } catch (e) {
          // Drop queued follow-ups on write failure so an unconfirmed edit is
          // never silently carried into a later request.
          _pendingMutations.clear();
          if (mounted) {
            setState(() {
              _settings = _confirmedSettings;
              _statusMessage = '保存设置失败：$e';
              _statusError = true;
            });
          }
          break;
        }
      }
    } finally {
      _saving = false;
    }
  }

  AppSettingsData _copy(
    AppSettingsData s, {
    bool? bootAutoStart,
    bool? updateCheckEnabled,
    String? batteryPolicy,
    bool? terminalCursorBlink,
    bool? terminalKeepScreenOn,
    bool? terminalCanvasRenderer,
    bool? terminalBellHaptic,
    bool? terminalBellFlash,
    bool? acceleratorLaneEnabled,
    bool? stageTraceDiagnosticsEnabled,
    bool? desktopClipboardSync,
    bool? umlDisplayShmEnabled,
    String? sectionMotion,
    String? defaultMirror,
    List<String>? dashboardCardOrder,
    List<String>? dashboardHiddenCards,
  }) => AppSettingsData(
    bootAutoStart: bootAutoStart ?? s.bootAutoStart,
    updateCheckEnabled: updateCheckEnabled ?? s.updateCheckEnabled,
    batteryPolicy: batteryPolicy ?? s.batteryPolicy,
    terminalCursorBlink: terminalCursorBlink ?? s.terminalCursorBlink,
    terminalKeepScreenOn: terminalKeepScreenOn ?? s.terminalKeepScreenOn,
    terminalCanvasRenderer: terminalCanvasRenderer ?? s.terminalCanvasRenderer,
    terminalBellHaptic: terminalBellHaptic ?? s.terminalBellHaptic,
    terminalBellFlash: terminalBellFlash ?? s.terminalBellFlash,
    acceleratorLaneEnabled: acceleratorLaneEnabled ?? s.acceleratorLaneEnabled,
    stageTraceDiagnosticsEnabled:
        stageTraceDiagnosticsEnabled ?? s.stageTraceDiagnosticsEnabled,
    desktopClipboardSync: desktopClipboardSync ?? s.desktopClipboardSync,
    umlDisplayShmEnabled: umlDisplayShmEnabled ?? s.umlDisplayShmEnabled,
    sectionMotion: sectionMotion ?? s.sectionMotion,
    defaultMirror: defaultMirror ?? s.defaultMirror,
    dashboardCardOrder: dashboardCardOrder ?? s.dashboardCardOrder,
    dashboardHiddenCards: dashboardHiddenCards ?? s.dashboardHiddenCards,
    flutterShellEnabled: s.flutterShellEnabled,
  );

  @override
  Widget build(BuildContext context) {
    final s = _settings;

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
                  backKey: const ValueKey('settings_sub_back_btn'),
                  onBack: widget.onClose,
                  title: '系统与镜像源设置',
                  backLabel: '返回配置中心',
                ),
                Expanded(
                  child: _loading || s == null
                      ? const Center(
                          child: prism.ActivityIndicator(semanticLabel: '加载中'),
                        )
                      : SingleChildScrollView(
                          key: const ValueKey('settings_sub_scroll_view'),
                          padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                          child: Center(
                            child: ConstrainedBox(
                              constraints: const BoxConstraints(maxWidth: 880),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.stretch,
                                children: [
                                  if (_statusMessage != null) ...[
                                    if (_statusError)
                                      OpticalErrorBanner(
                                        message: _statusMessage!,
                                      )
                                    else
                                      OpticalInfoBanner(
                                        message: _statusMessage!,
                                      ),
                                    const SizedBox(height: 12),
                                  ],

                                  // Mirror & Motion policy
                                  OpticalSurfaceCard(
                                    padding: _cardPadding,
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        const OpticalSectionHeading(
                                          icon: Icons.cloud_download_outlined,
                                          title: '下载镜像源',
                                        ),
                                        const SizedBox(height: 8),
                                        _mirrorChoices(s),
                                        const SizedBox(height: 12),
                                        const OpticalSectionHeading(
                                          icon: Icons.animation_rounded,
                                          title: '界面动效',
                                        ),
                                        const SizedBox(height: 8),
                                        GlassChoices<String>(
                                          keyPrefix: 'settings_motion_',
                                          items: const [
                                            ('standard', '标准动效'),
                                            ('reduced', '减弱动效'),
                                            ('off', '关闭动效'),
                                          ],
                                          value: s.sectionMotion,
                                          onChanged: (next) => _save(
                                            _copy(s, sectionMotion: next),
                                          ),
                                        ),
                                        const SizedBox(height: 12),
                                        const OpticalSectionHeading(
                                          icon: Icons
                                              .battery_charging_full_rounded,
                                          title: '电池策略',
                                        ),
                                        const SizedBox(height: 8),
                                        GlassChoices<String>(
                                          keyPrefix: 'settings_battery_',
                                          items: const [
                                            ('BALANCED', '均衡省电'),
                                            ('PERFORMANCE', '性能优先'),
                                          ],
                                          value: s.batteryPolicy,
                                          onChanged: (next) => _save(
                                            _copy(s, batteryPolicy: next),
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(height: 12),

                                  // Terminal & Native Sync switches
                                  OpticalSurfaceCard(
                                    flat: true,
                                    padding: _cardPadding,
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        const OpticalSectionHeading(
                                          icon: Icons.terminal_rounded,
                                          title: '终端与桌面',
                                        ),
                                        const SizedBox(height: 8),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_cursor_blink',
                                          ),
                                          title: const Text('光标闪烁'),
                                          value: s.terminalCursorBlink,
                                          onChanged: (v) => _save(
                                            _copy(s, terminalCursorBlink: v),
                                          ),
                                        ),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_keep_screen',
                                          ),
                                          title: const Text('运行时保持亮屏'),
                                          value: s.terminalKeepScreenOn,
                                          onChanged: (v) => _save(
                                            _copy(s, terminalKeepScreenOn: v),
                                          ),
                                        ),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_canvas_renderer',
                                          ),
                                          title: const Text('Canvas 渲染'),
                                          value: s.terminalCanvasRenderer,
                                          onChanged: (v) => _save(
                                            _copy(s, terminalCanvasRenderer: v),
                                          ),
                                        ),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_bell_haptic',
                                          ),
                                          title: const Text('终端响铃触觉反馈'),
                                          value: s.terminalBellHaptic,
                                          onChanged: (v) => _save(
                                            _copy(s, terminalBellHaptic: v),
                                          ),
                                        ),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_bell_flash',
                                          ),
                                          title: const Text('终端响铃视觉闪烁'),
                                          value: s.terminalBellFlash,
                                          onChanged: (v) => _save(
                                            _copy(s, terminalBellFlash: v),
                                          ),
                                        ),
                                        const SizedBox(height: 14),
                                        const OpticalSectionHeading(
                                          icon: Icons.desktop_windows_outlined,
                                          title: '桌面共享',
                                        ),
                                        const SizedBox(height: 8),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_uml_shm',
                                          ),
                                          title: const Text(
                                            'UML 共享内存 (SHM) 显示',
                                          ),
                                          subtitle: const Text(
                                            '关闭后回退至 60 FPS ZRLE 通道',
                                          ),
                                          value: s.umlDisplayShmEnabled,
                                          onChanged: (v) => _save(
                                            _copy(s, umlDisplayShmEnabled: v),
                                          ),
                                        ),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_clipboard_sync',
                                          ),
                                          title: const Text('桌面双向剪贴板同步'),
                                          value: s.desktopClipboardSync,
                                          onChanged: (v) => _save(
                                            _copy(s, desktopClipboardSync: v),
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(height: 12),

                                  // System & Diagnostics switches
                                  OpticalSurfaceCard(
                                    padding: _cardPadding,
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        const OpticalSectionHeading(
                                          icon: Icons.tune_rounded,
                                          title: '系统启动、更新与诊断',
                                        ),
                                        const SizedBox(height: 8),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_boot_auto',
                                          ),
                                          title: const Text('开机自动冷恢复最近实例'),
                                          subtitle: const Text(
                                            '默认关闭，开启后在开机时恢复上次使用的实例',
                                          ),
                                          value: s.bootAutoStart,
                                          onChanged: (v) =>
                                              _save(_copy(s, bootAutoStart: v)),
                                        ),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_update_check',
                                          ),
                                          title: const Text('检查 GitHub 发行更新'),
                                          subtitle: const Text(
                                            '仅检查新版本，不上传使用数据',
                                          ),
                                          value: s.updateCheckEnabled,
                                          onChanged: (v) => _save(
                                            _copy(s, updateCheckEnabled: v),
                                          ),
                                        ),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_accelerator_lane',
                                          ),
                                          title: const Text('pVM 编译加速（实验）'),
                                          subtitle: Text(
                                            s.acceleratorLaneEnabled
                                                ? '${_acceleratorStatus ?? '正在检查条件'}。下次冷启动 QEMU 时尝试，'
                                                      '在「硬件」查看 distcc 提交方式。'
                                                : '默认关闭，只用于 QEMU 内的 distcc 编译。'
                                                      '更改在下次冷启动时生效。'
                                                      '不可用时仍可本地编译，不影响 UML。',
                                          ),
                                          value: s.acceleratorLaneEnabled,
                                          onChanged: (v) => _save(
                                            _copy(s, acceleratorLaneEnabled: v),
                                          ),
                                        ),
                                        PreferenceSwitch(
                                          key: const ValueKey(
                                            'settings_switch_stage_trace',
                                          ),
                                          title: const Text(
                                            '记录启动阶段诊断轨迹 (JSONL)',
                                          ),
                                          subtitle: const Text(
                                            '记录各阶段耗时，方便排查启动问题',
                                          ),
                                          value: s.stageTraceDiagnosticsEnabled,
                                          onChanged: (v) => _save(
                                            _copy(
                                              s,
                                              stageTraceDiagnosticsEnabled: v,
                                            ),
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(height: 12),

                                  _dashboardLayout(s),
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

  Widget _mirrorChoices(AppSettingsData s) => LayoutBuilder(
    builder: (context, constraints) {
      // Keep all four mirrors visible on phones without shrinking the type.
      final scale = MediaQuery.textScalerOf(context).scale(13) / 13;
      final width = constraints.maxWidth / scale;
      return GlassChoices<String>(
        keyPrefix: 'settings_mirror_',
        items: [
          ('MULTI_TIER', width < 280 ? '自动' : '多级自动'),
          ('TUNA', width < 392 ? '清华' : '清华 TUNA'),
          ('USTC', width < 392 ? '中科大' : '中科大 USTC'),
          ('ALIYUN', '阿里云'),
        ],
        value: s.defaultMirror,
        onChanged: (next) => _save(_copy(s, defaultMirror: next)),
      );
    },
  );

  Widget _dashboardLayout(AppSettingsData s) {
    final normalized = DashboardLayoutConfig.fromSettings(s);
    final order = normalized.order;
    final hiddenSet = normalized.hiddenOrder;
    void moveCard(String id, int by) {
      _enqueueMutation((base) {
        final baseLayout = DashboardLayoutConfig.fromSettings(base);
        final next = List<String>.of(baseLayout.order);
        final index = next.indexOf(id);
        final target = index + by;
        if (index < 0 || target < 0 || target >= next.length) {
          return _copy(
            base,
            dashboardCardOrder: next,
            dashboardHiddenCards: baseLayout.hiddenOrder,
          );
        }
        final item = next.removeAt(index);
        next.insert(target, item);
        return _copy(
          base,
          dashboardCardOrder: next,
          dashboardHiddenCards: baseLayout.hiddenOrder,
        );
      });
    }

    void toggleCard(String id, bool visible) {
      _enqueueMutation((base) {
        final baseLayout = DashboardLayoutConfig.fromSettings(base);
        final hidden = List<String>.of(baseLayout.hiddenOrder);
        if (visible) {
          hidden.remove(id);
        } else if (!hidden.contains(id)) {
          hidden.add(id);
        }
        return _copy(
          base,
          dashboardCardOrder: baseLayout.order,
          dashboardHiddenCards: hidden,
        );
      });
    }

    return OpticalSurfaceCard(
      flat: true,
      padding: _cardPadding,
      child: LayoutBuilder(
        builder: (context, constraints) {
          const gap = 8.0;
          const target = 48.0;
          // Reserve two full touch targets. Give large labels their own line.
          final longest = order.fold<int>(0, (length, id) {
            final count = _cardLabel(id).runes.length;
            return count > length ? count : length;
          });
          final em = MediaQuery.textScalerOf(context).scale(13);
          final labelWidth = em * longest + 24;
          final stacked = constraints.maxWidth < labelWidth + 2 * (target + gap);
          Widget entry(int i) {
            final id = order[i];
            final label = _cardLabel(id);
            final choice = PreferenceChoice(
              key: ValueKey('settings_dash_card_$id'),
              label: Text(label),
              selected: !hiddenSet.contains(id),
              onSelected: (visible) => toggleCard(id, visible),
            );
            final arrows = Row(
              mainAxisSize: MainAxisSize.min,
              mainAxisAlignment: MainAxisAlignment.center,
              spacing: gap,
              children: [
                IconButton(
                  key: ValueKey('settings_dash_up_$id'),
                  tooltip: '上移 $label',
                  constraints: const BoxConstraints.tightFor(
                    width: target,
                    height: target,
                  ),
                  onPressed: i > 0 ? () => moveCard(id, -1) : null,
                  icon: const Icon(Icons.arrow_upward_rounded, size: 20),
                ),
                IconButton(
                  key: ValueKey('settings_dash_down_$id'),
                  tooltip: '下移 $label',
                  constraints: const BoxConstraints.tightFor(
                    width: target,
                    height: target,
                  ),
                  onPressed: i + 1 < order.length ? () => moveCard(id, 1) : null,
                  icon: const Icon(Icons.arrow_downward_rounded, size: 20),
                ),
              ],
            );
            if (stacked) {
              return Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                spacing: 4,
                children: [choice, arrows],
              );
            }
            return Row(
              spacing: gap,
              children: [Expanded(child: choice), arrows],
            );
          }

          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            spacing: 12,
            children: [
              const OpticalSectionHeading(
                icon: Icons.dashboard_outlined,
                title: '工作站布局',
              ),
              for (var i = 0; i < order.length; i++) entry(i),
            ],
          );
        },
      ),
    );
  }

  String _cardLabel(String id) => switch (id) {
    'Primary' => '主焦点实例卡片',
    'Storage' => '存储与配额读数',
    'Metrics' => '遥测仪表带',
    'Recent' => '最近切换实例',
    _ => id,
  };
}
