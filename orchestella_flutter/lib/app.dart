import 'package:material_ui/material_ui.dart';

import 'data/repositories/workspace_repository.dart';
import 'data/services/workspace_bridge_service.dart';
import 'ui/core/glass/optical_glass_frame_gate.dart';
import 'ui/core/glass/optical_glass_host.dart';
import 'ui/core/glass/optical_glass_tier.dart';
import 'ui/features/workstation/workstation_screen.dart';
import 'ui/features/workstation/workstation_view_model.dart';

class OrchestellaFlutterApp extends StatefulWidget {
  const OrchestellaFlutterApp({
    super.key,
    this.bridgeService,
    this.glassHostController,
    this.glassCapPersistence,
    this.onResolvedDockGlassTier,
    this.previewWallpaperAsset,
  });

  final WorkspaceBridgeService? bridgeService;
  final OrchestellaGlassHostController? glassHostController;
  final GlassDeviceCapPersistence? glassCapPersistence;
  final void Function(OpticalGlassResolution resolution)?
  onResolvedDockGlassTier;
  final String? previewWallpaperAsset;

  @override
  State<OrchestellaFlutterApp> createState() => _OrchestellaFlutterAppState();
}

class _OrchestellaFlutterAppState extends State<OrchestellaFlutterApp> {
  late final WorkspaceRepository _repository;
  late final WorkstationViewModel _viewModel;

  @override
  void initState() {
    super.initState();
    _repository = WorkspaceRepository(
      bridge: widget.bridgeService ?? PigeonWorkspaceBridgeService(),
    );
    _viewModel = WorkstationViewModel(
      repository: _repository,
      glassCapPersistence: widget.glassCapPersistence,
    );
    _viewModel.initialize();
  }

  @override
  void dispose() {
    _viewModel.dispose();
    _repository.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: _viewModel,
      builder: (context, _) {
        final optical = _viewModel.opticalTheme;
        return MaterialApp(
          debugShowCheckedModeBanner: false,
          title: 'Orchestella',
          theme: optical.toMaterialTheme(),
          home: WorkstationScreen(
            viewModel: _viewModel,
            glassHostController: widget.glassHostController,
            onResolvedDockGlassTier: widget.onResolvedDockGlassTier,
            previewWallpaperAsset: widget.previewWallpaperAsset,
          ),
        );
      },
    );
  }
}
