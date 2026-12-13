import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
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
