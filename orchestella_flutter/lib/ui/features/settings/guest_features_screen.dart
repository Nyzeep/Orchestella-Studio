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

/// Phase 2 Stage 2C — Guest Features Screen replacing `GuestFeaturesActivity`.
class GuestFeaturesScreen extends StatefulWidget {
  const GuestFeaturesScreen({
    super.key,
    required this.viewModel,
    required this.onClose,
    this.instanceId,
  });

  final WorkstationViewModel viewModel;
  final VoidCallback onClose;
  final String? instanceId;

  @override
  State<GuestFeaturesScreen> createState() => _GuestFeaturesScreenState();
}

class _GuestFeaturesScreenState extends State<GuestFeaturesScreen> {
  late final String? _instanceId =
      widget.instanceId ?? widget.viewModel.activeInstance?.id;
  GuestFeaturesSnapshotData? _data;
  bool _loading = true;
  String? _feedback;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _feedback = null;
    });
    try {
      final snap = await widget.viewModel.getGuestFeatures(_instanceId);
      if (!mounted) return;
      setState(() {
        _loading = false;
        // A missing instance can make the host fall back to another guest.
        if (_instanceId != null && snap.instanceId != _instanceId) {
          _feedback = '所选实例暂不可用，请重试或返回实例列表。';
        } else {
          _data = snap;
        }
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _feedback = '加载访客特性失败：$e';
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
                          child: OpticalErrorBanner(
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
                                          title: '安装开发工具',
                                        ),
                                        const SizedBox(height: 8),
                                        Container(
                                          width: double.infinity,
                                          padding: const EdgeInsets.all(12),
                                          decoration: BoxDecoration(
                                            color: theme.terminalBg,
                                            borderRadius: BorderRadius.circular(
                                              12,
                                            ),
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
                                        const SizedBox(height: 10),
                                        Wrap(
                                          spacing: 8,
                                          runSpacing: 8,
                                          children: [
                                            ConstrainedBox(
                                              constraints: const BoxConstraints(
                                                minHeight: 48,
                                              ),
                                              child: FilledButton.icon(
                                                key: const ValueKey(
                                                  'guest_copy_toolchain_btn',
                                                ),
                                                onPressed: () {
                                                  Clipboard.setData(
                                                    ClipboardData(
                                                      text:
                                                          data.toolchainCommand,
                                                    ),
                                                  );
                                                  setState(
                                                    () => _feedback =
                                                        '已复制工具链安装命令',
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
                                                label: const Text('复制命令'),
                                              ),
                                            ),
                                            if (data.instanceId != null)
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
                                                    if (mounted) {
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
                                          ],
                                        ),
                                      ],
                                    ),
                                  ),
                                  if (data.features.isNotEmpty ||
                                      data
                                          .desktopDisabledReason
                                          .isNotEmpty) ...[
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
                                          if (data.features.isNotEmpty) ...[
                                            OpticalSectionHeading(
                                              icon: Icons.extension_outlined,
                                              title: '可用特性',
                                              summary:
                                                  '${data.features.where((f) => f.available).length} / ${data.features.length}',
                                            ),
                                          ],
                                          const SizedBox(height: 8),
                                          for (final item in data.features)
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
                                          if (data
                                              .desktopDisabledReason
                                              .isNotEmpty)
                                            OpticalDisclosure(
                                              embedded: true,
                                              title: '桌面入口说明',
                                              detail:
                                                  data.desktopDisabledReason,
                                              icon: Icons
                                                  .desktop_windows_outlined,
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
