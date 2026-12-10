import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';

/// Phase 2 Stage 2C — Guest Features Screen replacing `GuestFeaturesActivity`.
class GuestFeaturesScreen extends StatefulWidget {
  const GuestFeaturesScreen({
    super.key,
    required this.viewModel,
    required this.onClose,
  });

  final WorkstationViewModel viewModel;
  final VoidCallback onClose;

  @override
  State<GuestFeaturesScreen> createState() => _GuestFeaturesScreenState();
}

class _GuestFeaturesScreenState extends State<GuestFeaturesScreen> {
  GuestFeaturesSnapshotData? _data;
  bool _loading = true;
  String? _feedback;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final snap = await widget.viewModel.getGuestFeatures(
        widget.viewModel.activeInstance?.id,
      );
      if (!mounted) return;
      setState(() {
        _data = snap;
        _loading = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _feedback = '加载访客特性失败：$e';
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final data = _data;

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
                          key: const ValueKey('guest_features_back_btn'),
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
                            Text(
                              '访客增强特性',
                              style: Theme.of(context).textTheme.titleMedium
                                  ?.copyWith(
                                    color: theme.text,
                                    fontWeight: FontWeight.w700,
                                  ),
                            ),
                            if (data != null)
                              Text(
                                data.instanceName,
                                style: Theme.of(context).textTheme.bodySmall
                                    ?.copyWith(color: theme.textDim),
                              ),
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
                Expanded(
                  child: _loading || data == null
                      ? const Center(child: CircularProgressIndicator())
                      : SingleChildScrollView(
                          padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                          child: Center(
                            child: ConstrainedBox(
                              constraints: const BoxConstraints(maxWidth: 880),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.stretch,
                                children: [
                                  if (_feedback != null) ...[
                                    OpticalSurfaceCard(
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 14,
                                        vertical: 10,
                                      ),
                                      child: Text(
                                        _feedback!,
                                        style: Theme.of(context)
                                            .textTheme
                                            .bodySmall
                                            ?.copyWith(color: theme.primary),
                                      ),
                                    ),
                                    const SizedBox(height: 12),
                                  ],
                                  OpticalSurfaceCard(
                                    emphasized: true,
                                    padding: const EdgeInsets.all(16),
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        Text(
                                          '推荐开发工具链安装命令',
                                          style: Theme.of(context)
                                              .textTheme
                                              .titleSmall
                                              ?.copyWith(
                                                color: theme.text,
                                                fontWeight: FontWeight.w700,
                                              ),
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
                                          child: SelectableText(
                                            data.toolchainCommand,
                                            style: TextStyle(
                                              fontFamily: 'monospace',
                                              color: theme.terminalFg,
                                              fontSize: 12.5,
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
                                                    OrchestellaIconAssets
                                                        .icOeTools,
                                                    size: 16,
                                                    color: theme.text,
                                                  ),
                                                  label: Text(
                                                    '原生本地编辑器',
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
                                  const SizedBox(height: 12),
                                  for (final item in data.features) ...[
                                    OpticalSurfaceCard(
                                      padding: const EdgeInsets.all(14),
                                      child: Column(
                                        crossAxisAlignment:
                                            CrossAxisAlignment.start,
                                        children: [
                                          Wrap(
                                            spacing: 8,
                                            runSpacing: 4,
                                            crossAxisAlignment:
                                                WrapCrossAlignment.center,
                                            children: [
                                              Text(
                                                item.title,
                                                style: Theme.of(context)
                                                    .textTheme
                                                    .labelLarge
                                                    ?.copyWith(
                                                      color: theme.text,
                                                      fontWeight:
                                                          FontWeight.w700,
                                                    ),
                                              ),
                                              Container(
                                                padding:
                                                    const EdgeInsets.symmetric(
                                                      horizontal: 8,
                                                      vertical: 2,
                                                    ),
                                                decoration: BoxDecoration(
                                                  color: item.available
                                                      ? theme.primaryContainer
                                                      : theme.surfaceRaised,
                                                  borderRadius:
                                                      BorderRadius.circular(8),
                                                ),
                                                child: Text(
                                                  item.statusLabel,
                                                  style: Theme.of(context)
                                                      .textTheme
                                                      .labelSmall
                                                      ?.copyWith(
                                                        color: item.available
                                                            ? theme.primary
                                                            : theme.textDim,
                                                      ),
                                                ),
                                              ),
                                            ],
                                          ),
                                          const SizedBox(height: 4),
                                          Text(
                                            item.description,
                                            style: Theme.of(context)
                                                .textTheme
                                                .bodySmall
                                                ?.copyWith(
                                                  color: theme.textDim,
                                                ),
                                          ),
                                        ],
                                      ),
                                    ),
                                    const SizedBox(height: 10),
                                  ],
                                  OpticalSurfaceCard(
                                    padding: const EdgeInsets.all(14),
                                    child: Text(
                                      data.desktopDisabledReason,
                                      style: Theme.of(context)
                                          .textTheme
                                          .bodySmall
                                          ?.copyWith(color: theme.textDim),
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
}
