import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../instances/instance_catalog.dart';
import '../workstation/workstation_view_model.dart';
import 'docker_engine_card.dart';
import 'guest_desktop_card.dart';

/// Guest management stays bound to the instance that opened this page.
class GuestFeaturesScreen extends StatefulWidget {
  const GuestFeaturesScreen({
    super.key,
    required this.viewModel,
    required this.onClose,
    this.instanceId,
    this.onReturnToTerminal,
    this.showEditorFirst = false,
  });

  final WorkstationViewModel viewModel;
  final VoidCallback onClose;
  final VoidCallback? onReturnToTerminal;
  final String? instanceId;
  final bool showEditorFirst;

  @override
  State<GuestFeaturesScreen> createState() => _GuestFeaturesScreenState();
}

class _GuestFeaturesScreenState extends State<GuestFeaturesScreen> {
  String? get _instanceId => widget.instanceId;
  int _loadRevision = 0;
  bool _drafting = false;
  GuestFeaturesSnapshotData? _data;
  bool _loading = true;
  String? _feedback;

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void didUpdateWidget(GuestFeaturesScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.instanceId != oldWidget.instanceId) {
      _load();
    }
  }

  Future<void> _draft(String id) async {
    final revision = _loadRevision;
    setState(() => _drafting = true);
    final message = await requestToolchainDraft(id);
    if (!mounted || revision != _loadRevision) return;
    setState(() {
      _drafting = false;
      _feedback = message;
    });
  }

  Future<void> _load() async {
    final revision = ++_loadRevision;
    final target = _instanceId;
    // Only the instance pinned when this page opened may supply commands.
    setState(() {
      _loading = target != null;
      _data = null;
      _drafting = false;
      _feedback = null;
    });
    if (target == null) return;
    try {
      final snap = await widget.viewModel.getGuestFeatures(target);
      if (!mounted || revision != _loadRevision) return;
      setState(() {
        _loading = false;
        // A missing instance can make the host fall back to another guest.
        if (snap.instanceId != target) {
          _feedback = '所选实例暂不可用，请重试或返回实例列表。';
        } else {
          _data = snap;
        }
      });
    } catch (_) {
      if (!mounted || revision != _loadRevision) return;
      setState(() {
        _loading = false;
        _feedback = '加载访客特性失败，请重试。';
      });
    }
  }

  String? _disambiguatedName(GuestFeaturesSnapshotData? data) {
    if (data == null) return null;
    final id = data.instanceId;
    final instances = widget.viewModel.snapshot?.instances;
    if (id != null && instances != null) {
      for (final item in instances) {
        if (item.id == id) {
          return disambiguatedInstanceLabel(item, instances);
        }
      }
    }
    return data.instanceName;
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final data = _data;
    final displayName = _disambiguatedName(data);
    final toolchain = data?.features
        .where((item) => item.profileId == 'dev-toolchain')
        .firstOrNull;
    final canCheck =
        toolchain?.available == true &&
        data != null &&
        data.instanceId != null &&
        data.toolchainCommand.trim().isNotEmpty &&
        data.toolchainCommand == toolchain?.recommendedCommand;
    // The desktop and toolchain have dedicated controls above the list.
    final features =
        data?.features
            .where(
              (item) =>
                  item.profileId != 'desktop-labwc' &&
                  item.profileId != 'dev-toolchain',
            )
            .toList() ??
        [];

    // WorkstationScreen owns system back and Escape. Keep unmodified arrow
    // keys available to keyboard and D-pad focus traversal.
    return Focus(
      autofocus: true,
      skipTraversal: true,
      onKeyEvent: (_, event) {
        const back = SingleActivator(
          LogicalKeyboardKey.arrowLeft,
          alt: true,
          includeRepeats: false,
        );
        if (!back.accepts(event, HardwareKeyboard.instance)) {
          return KeyEventResult.ignored;
        }
        widget.onClose();
        return KeyEventResult.handled;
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
                  backKey: const ValueKey('guest_features_back_btn'),
                  onBack: widget.onClose,
                  title: '访客增强特性',
                  subtitle: displayName,
                ),
                Expanded(
                  child: _loading
                      ? const Center(
                          child: prism.ActivityIndicator(semanticLabel: '加载中'),
                        )
                      : data == null
                      ? SingleChildScrollView(
                          padding: const EdgeInsets.all(16),
                          child: _instanceId == null
                              ? const OpticalInfoBanner(
                                  message: '请先创建或选择实例，再打开访客增强特性。',
                                )
                              : OpticalErrorBanner(
                                  message: _feedback ?? '加载访客特性失败',
                                  onRetry: _load,
                                ),
                        )
                      : SingleChildScrollView(
                          padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                          child: Center(
                            child: ConstrainedBox(
                              constraints: const BoxConstraints(maxWidth: 880),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.stretch,
                                children: [
                                  if (_feedback != null) ...[
                                    OpticalInfoBanner(message: _feedback!),
                                    const SizedBox(height: 12),
                                  ],
                                  if (data.instanceId case final id?) ...[
                                    GuestDesktopCard(
                                      key: ValueKey('guest_desktop_$id'),
                                      showEditorFirst: widget.showEditorFirst,
                                      instanceId: id,
                                      instanceName:
                                          displayName ?? data.instanceName,
                                    ),
                                    const SizedBox(height: 12),
                                  ],
                                  if (data.instanceId != null) ...[
                                    DockerEngineCard(
                                      key: ValueKey(data.instanceId),
                                      viewModel: widget.viewModel,
                                      instanceId: data.instanceId!,
                                      instanceName:
                                          displayName ?? data.instanceName,
                                    ),
                                    const SizedBox(height: 12),
                                  ],
                                  OpticalSurfaceCard(
                                    padding: const EdgeInsets.all(16),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        const OpticalSectionHeading(
                                          icon: Icons.terminal_rounded,
                                          title: '检查开发工具',
                                        ),
                                        const SizedBox(height: 8),
                                        Text(
                                          toolchain?.description ??
                                              '暂未获取所选实例的工具检查指引。',
                                          style: Theme.of(context)
                                              .textTheme
                                              .bodySmall
                                              ?.copyWith(color: theme.text),
                                        ),
                                        if (canCheck) ...[
                                          const SizedBox(height: 8),
                                          Container(
                                            width: double.infinity,
                                            padding: const EdgeInsets.all(12),
                                            decoration: BoxDecoration(
                                              color: theme.terminalBg,
                                              borderRadius:
                                                  BorderRadius.circular(12),
                                            ),
                                            child: SelectionArea(
                                              child: Text(
                                                data.toolchainCommand,
                                                style: TextStyle(
                                                  fontFamily: 'monospace',
                                                  color: theme.terminalFg,
                                                  fontSize: 12.5,
                                                ),
                                              ),
                                            ),
                                          ),
                                        ],
                                        const SizedBox(height: 10),
                                        Wrap(
                                          spacing: 8,
                                          runSpacing: 8,
                                          children: [
                                            if (canCheck) ...[
                                              ConstrainedBox(
                                                constraints:
                                                    const BoxConstraints(
                                                      minHeight: 48,
                                                    ),
                                                child: FilledButton.icon(
                                                  key: const ValueKey(
                                                    'guest_copy_toolchain_btn',
                                                  ),
                                                  onPressed: () {
                                                    Clipboard.setData(
                                                      ClipboardData(
                                                        text: data
                                                            .toolchainCommand,
                                                      ),
                                                    );
                                                    setState(
                                                      () => _feedback =
                                                          '已复制只读检查命令',
                                                    );
                                                  },
                                                  style: FilledButton.styleFrom(
                                                    backgroundColor:
                                                        theme.primary,
                                                    foregroundColor:
                                                        theme.onPrimary,
                                                  ),
                                                  icon: OrchestellaIcon(
                                                    OrchestellaIconAssets
                                                        .icSymContentCopy,
                                                    size: 16,
                                                    color: theme.onPrimary,
                                                  ),
                                                  label: const Text('复制检查命令'),
                                                ),
                                              ),
                                              OutlinedButton(
                                                key: const ValueKey(
                                                  'guest_toolchain_draft_btn',
                                                ),
                                                style: OutlinedButton.styleFrom(
                                                  minimumSize: const Size(
                                                    48,
                                                    48,
                                                  ),
                                                ),
                                                onPressed: _drafting
                                                    ? null
                                                    : () => _draft(
                                                        data.instanceId!,
                                                      ),
                                                child: const Text('在终端预填检查命令'),
                                              ),
                                            ],
                                            if (data.instanceId != null &&
                                                features.any(
                                                  (item) =>
                                                      item.profileId ==
                                                          'code-server' &&
                                                      item.available,
                                                ))
                                              ConstrainedBox(
                                                constraints:
                                                    const BoxConstraints(
                                                      minHeight: 48,
                                                    ),
                                                child: OutlinedButton.icon(
                                                  key: const ValueKey(
                                                    'guest_open_editor_btn',
                                                  ),
                                                  onPressed: () async {
                                                    final res = await widget
                                                        .viewModel
                                                        .openLocalEditor(
                                                          data.instanceId!,
                                                        );
                                                    if (mounted &&
                                                        _data == data) {
                                                      setState(
                                                        () => _feedback =
                                                            res.message ??
                                                            '已打开本地编辑器',
                                                      );
                                                    }
                                                  },
                                                  icon: OrchestellaIcon(
                                                    OrchestellaGlyphs.editor,
                                                    size: 16,
                                                    color: theme.text,
                                                  ),
                                                  label: Text(
                                                    '本地编辑器',
                                                    style: TextStyle(
                                                      color: theme.text,
                                                    ),
                                                  ),
                                                ),
                                              ),
                                            if (data.instanceId case final id?)
                                              OutlinedButton(
                                                key: const ValueKey(
                                                  'guest_return_terminal_btn',
                                                ),
                                                style: OutlinedButton.styleFrom(
                                                  minimumSize: const Size(
                                                    48,
                                                    48,
                                                  ),
                                                ),
                                                onPressed: () async {
                                                  final back =
                                                      widget.onReturnToTerminal;
                                                  if (back != null &&
                                                      widget.instanceId == id) {
                                                    back();
                                                    return;
                                                  }
                                                  final result = await widget
                                                      .viewModel
                                                      .openTerminalById(id);
                                                  if (mounted &&
                                                      _data == data) {
                                                    setState(
                                                      () => _feedback =
                                                          result.message,
                                                    );
                                                  }
                                                },
                                                child: const Text('返回终端'),
                                              ),
                                          ],
                                        ),
                                      ],
                                    ),
                                  ),
                                  if (features.isNotEmpty) ...[
                                    const SizedBox(height: 12),
                                    OpticalSurfaceCard(
                                      key: const ValueKey(
                                        'guest_capabilities_panel',
                                      ),
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 12,
                                        vertical: 10,
                                      ),
                                      child: Column(
                                        crossAxisAlignment:
                                            CrossAxisAlignment.stretch,
                                        children: [
                                          OpticalSectionHeading(
                                            icon: Icons.extension_outlined,
                                            title: '可用特性',
                                            summary:
                                                '${features.where((f) => f.available).length} / ${features.length}',
                                          ),
                                          const SizedBox(height: 8),
                                          for (final item in features)
                                            OpticalDisclosure(
                                              embedded: true,
                                              key: ValueKey(item.title),
                                              icon: item.available
                                                  ? Icons
                                                        .check_circle_outline_rounded
                                                  : Icons
                                                        .remove_circle_outline_rounded,
                                              title: item.title,
                                              status: item.statusLabel,
                                              detail: item.description,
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
