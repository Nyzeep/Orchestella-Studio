import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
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
  AppSettingsData? _settings;
  bool _loading = true;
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
        _settings = data;
        _loading = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _statusMessage = '读取系统设置失败：$e';
        _statusError = true;
      });
    }
  }

  Future<void> _save(AppSettingsData next) async {
    setState(() => _settings = next);
    try {
      final saved = await widget.viewModel.updateAppSettings(next);
      if (!mounted) return;
      setState(() {
        _settings = saved;
        _statusMessage = '已同步保存至 Android orchestella_settings';
        _statusError = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _statusMessage = '保存设置失败：$e';
        _statusError = true;
      });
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
    final theme = OpticalTheme.of(context);
    final s = _settings;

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
                          key: const ValueKey('settings_sub_back_btn'),
                          tooltip: '返回配置中心',
                          onPressed: widget.onClose,
                          icon: Icon(
                            Icons.arrow_back_rounded,
                            color: theme.text,
                          ),
                        ),
                      ),
                      Expanded(
                        child: Semantics(
                          header: true,
                          child: Text(
                            '系统与镜像源设置',
                            style: Theme.of(context).textTheme.titleMedium
                                ?.copyWith(
                                  color: theme.text,
                                  fontWeight: FontWeight.w700,
                                ),
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
                Expanded(
                  child: _loading || s == null
                      ? const Center(child: CircularProgressIndicator())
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
                                    padding: const EdgeInsets.all(16),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        Text(
                                          '镜像源与界面动效策略',
                                          style: Theme.of(context)
                                              .textTheme
                                              .titleSmall
                                              ?.copyWith(
                                                color: theme.text,
                                                fontWeight: FontWeight.w700,
                                              ),
                                        ),
                                        const SizedBox(height: 8),
                                        Wrap(
                                          spacing: 8,
                                          runSpacing: 8,
                                          children: [
                                            for (final m in const [
                                              ('MULTI_TIER', '多级自动'),
                                              ('TUNA', '清华 TUNA'),
                                              ('USTC', '中科大 USTC'),
                                              ('ALIYUN', '阿里云'),
                                            ])
                                              ChoiceChip(
                                                key: ValueKey(
                                                  'settings_mirror_${m.$1}',
                                                ),
                                                label: Text(m.$2),
                                                selected:
                                                    s.defaultMirror == m.$1,
                                                onSelected: (_) => _save(
                                                  _copy(s, defaultMirror: m.$1),
                                                ),
                                              ),
                                          ],
                                        ),
                                        const SizedBox(height: 12),
                                        Wrap(
                                          spacing: 8,
                                          runSpacing: 8,
                                          children: [
                                            for (final m in const [
                                              ('standard', '标准动效'),
                                              ('reduced', '减弱动效'),
                                              ('off', '关闭动效'),
                                            ])
                                              ChoiceChip(
                                                key: ValueKey(
                                                  'settings_motion_${m.$1}',
                                                ),
                                                label: Text(m.$2),
                                                selected:
                                                    s.sectionMotion == m.$1,
                                                onSelected: (_) => _save(
                                                  _copy(s, sectionMotion: m.$1),
                                                ),
                                              ),
                                          ],
                                        ),
                                        const SizedBox(height: 12),
                                        Wrap(
                                          spacing: 8,
                                          runSpacing: 8,
                                          children: [
                                            for (final b in const [
                                              ('BALANCED', '均衡省电策略'),
                                              ('PERFORMANCE', '性能优先策略'),
                                            ])
                                              ChoiceChip(
                                                key: ValueKey(
                                                  'settings_battery_${b.$1}',
                                                ),
                                                label: Text(b.$2),
                                                selected:
                                                    s.batteryPolicy == b.$1,
                                                onSelected: (_) => _save(
                                                  _copy(s, batteryPolicy: b.$1),
                                                ),
                                              ),
                                          ],
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(height: 12),

                                  // Terminal & Native Sync switches
                                  OpticalSurfaceCard(
                                    padding: const EdgeInsets.all(16),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        Text(
                                          '原生终端与运行通道偏好',
                                          style: Theme.of(context)
                                              .textTheme
                                              .titleSmall
                                              ?.copyWith(
                                                color: theme.text,
                                                fontWeight: FontWeight.w700,
                                              ),
                                        ),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_cursor_blink',
                                          ),
                                          contentPadding: EdgeInsets.zero,
                                          title: const Text('终端光标闪烁'),
                                          value: s.terminalCursorBlink,
                                          onChanged: (v) => _save(
                                            _copy(s, terminalCursorBlink: v),
                                          ),
                                        ),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_keep_screen',
                                          ),
                                          contentPadding: EdgeInsets.zero,
                                          title: const Text('终端运行期间屏幕常亮'),
                                          value: s.terminalKeepScreenOn,
                                          onChanged: (v) => _save(
                                            _copy(s, terminalKeepScreenOn: v),
                                          ),
                                        ),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_canvas_renderer',
                                          ),
                                          contentPadding: EdgeInsets.zero,
                                          title: const Text('终端 Canvas 高速渲染器'),
                                          value: s.terminalCanvasRenderer,
                                          onChanged: (v) => _save(
                                            _copy(s, terminalCanvasRenderer: v),
                                          ),
                                        ),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_bell_haptic',
                                          ),
                                          contentPadding: EdgeInsets.zero,
                                          title: const Text('终端响铃触觉反馈'),
                                          value: s.terminalBellHaptic,
                                          onChanged: (v) => _save(
                                            _copy(s, terminalBellHaptic: v),
                                          ),
                                        ),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_bell_flash',
                                          ),
                                          contentPadding: EdgeInsets.zero,
                                          title: const Text('终端响铃视觉闪烁'),
                                          value: s.terminalBellFlash,
                                          onChanged: (v) => _save(
                                            _copy(s, terminalBellFlash: v),
                                          ),
                                        ),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_uml_shm',
                                          ),
                                          contentPadding: EdgeInsets.zero,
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
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_clipboard_sync',
                                          ),
                                          contentPadding: EdgeInsets.zero,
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
                                    padding: const EdgeInsets.all(16),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        Text(
                                          '系统启动、更新与诊断',
                                          style: Theme.of(context)
                                              .textTheme
                                              .titleSmall
                                              ?.copyWith(
                                                color: theme.text,
                                                fontWeight: FontWeight.w700,
                                              ),
                                        ),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_boot_auto',
                                          ),
                                          contentPadding: EdgeInsets.zero,
                                          title: const Text('开机自动冷恢复最近实例'),
                                          subtitle: const Text(
                                            '遵循 ADR-0011 默认关闭，需用户主动授权开启',
                                          ),
                                          value: s.bootAutoStart,
                                          onChanged: (v) =>
                                              _save(_copy(s, bootAutoStart: v)),
                                        ),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_update_check',
                                          ),
                                          contentPadding: EdgeInsets.zero,
                                          title: const Text('检查 GitHub 发行更新'),
                                          subtitle: const Text('零遥测，可随时彻底关闭'),
                                          value: s.updateCheckEnabled,
                                          onChanged: (v) => _save(
                                            _copy(s, updateCheckEnabled: v),
                                          ),
                                        ),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_accelerator_lane',
                                          ),
                                          contentPadding: EdgeInsets.zero,
                                          title: const Text('启用加速车道实验开关'),
                                          value: s.acceleratorLaneEnabled,
                                          onChanged: (v) => _save(
                                            _copy(s, acceleratorLaneEnabled: v),
                                          ),
                                        ),
                                        SwitchListTile(
                                          key: const ValueKey(
                                            'settings_switch_stage_trace',
                                          ),
                                          contentPadding: EdgeInsets.zero,
                                          title: const Text(
                                            '记录启动阶段诊断轨迹 (JSONL)',
                                          ),
                                          subtitle: const Text(
                                            '默认关闭，排障时开启以落盘阶段耗时',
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

                                  // Dashboard layout sync (.commit() backed)
                                  OpticalSurfaceCard(
                                    padding: const EdgeInsets.all(16),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        Text(
                                          '工作台卡片显示与排序控制（同步落盘）',
                                          style: Theme.of(context)
                                              .textTheme
                                              .titleSmall
                                              ?.copyWith(
                                                color: theme.text,
                                                fontWeight: FontWeight.w700,
                                              ),
                                        ),
                                        const SizedBox(height: 8),
                                        Column(
                                          crossAxisAlignment:
                                              CrossAxisAlignment.stretch,
                                          children: [
                                            for (
                                              var i = 0;
                                              i < s.dashboardCardOrder.length;
                                              i++
                                            )
                                              Builder(
                                                builder: (context) {
                                                  final cardId =
                                                      s.dashboardCardOrder[i];
                                                  final label = _cardLabel(
                                                    cardId,
                                                  );
                                                  return Padding(
                                                    padding:
                                                        const EdgeInsets.only(
                                                          bottom: 6,
                                                        ),
                                                    child: Row(
                                                      children: [
                                                        Expanded(
                                                          child: FilterChip(
                                                            key: ValueKey(
                                                              'settings_dash_card_$cardId',
                                                            ),
                                                            label: Text(label),
                                                            selected: !s
                                                                .dashboardHiddenCards
                                                                .contains(
                                                                  cardId,
                                                                ),
                                                            onSelected: (visible) {
                                                              final hidden =
                                                                  List<
                                                                    String
                                                                  >.from(
                                                                    s.dashboardHiddenCards,
                                                                  );
                                                              if (visible) {
                                                                hidden.remove(
                                                                  cardId,
                                                                );
                                                              } else if (!hidden
                                                                  .contains(
                                                                    cardId,
                                                                  )) {
                                                                hidden.add(
                                                                  cardId,
                                                                );
                                                              }
                                                              _save(
                                                                _copy(
                                                                  s,
                                                                  dashboardHiddenCards:
                                                                      hidden,
                                                                ),
                                                              );
                                                            },
                                                          ),
                                                        ),
                                                        IconButton(
                                                          key: ValueKey(
                                                            'settings_dash_up_$cardId',
                                                          ),
                                                          tooltip: '上移 $label',
                                                          constraints:
                                                              const BoxConstraints(
                                                                minWidth: 48,
                                                                minHeight: 48,
                                                              ),
                                                          onPressed: i > 0
                                                              ? () {
                                                                  final next =
                                                                      List<
                                                                        String
                                                                      >.from(
                                                                        s.dashboardCardOrder,
                                                                      );
                                                                  final item =
                                                                      next.removeAt(
                                                                        i,
                                                                      );
                                                                  next.insert(
                                                                    i - 1,
                                                                    item,
                                                                  );
                                                                  _save(
                                                                    _copy(
                                                                      s,
                                                                      dashboardCardOrder:
                                                                          next,
                                                                    ),
                                                                  );
                                                                }
                                                              : null,
                                                          icon: const Icon(
                                                            Icons
                                                                .arrow_upward_rounded,
                                                            size: 18,
                                                          ),
                                                        ),
                                                        IconButton(
                                                          key: ValueKey(
                                                            'settings_dash_down_$cardId',
                                                          ),
                                                          tooltip: '下移 $label',
                                                          constraints:
                                                              const BoxConstraints(
                                                                minWidth: 48,
                                                                minHeight: 48,
                                                              ),
                                                          onPressed:
                                                              i <
                                                                  s.dashboardCardOrder.length -
                                                                      1
                                                              ? () {
                                                                  final next =
                                                                      List<
                                                                        String
                                                                      >.from(
                                                                        s.dashboardCardOrder,
                                                                      );
                                                                  final item =
                                                                      next.removeAt(
                                                                        i,
                                                                      );
                                                                  next.insert(
                                                                    i + 1,
                                                                    item,
                                                                  );
                                                                  _save(
                                                                    _copy(
                                                                      s,
                                                                      dashboardCardOrder:
                                                                          next,
                                                                    ),
                                                                  );
                                                                }
                                                              : null,
                                                          icon: const Icon(
                                                            Icons
                                                                .arrow_downward_rounded,
                                                            size: 18,
                                                          ),
                                                        ),
                                                      ],
                                                    ),
                                                  );
                                                },
                                              ),
                                          ],
                                        ),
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

  String _cardLabel(String id) => switch (id) {
    'Primary' => '主焦点实例卡片',
    'Storage' => '存储与配额读数',
    'Metrics' => '遥测仪表带',
    'Recent' => '最近切换实例',
    _ => id,
  };
}
