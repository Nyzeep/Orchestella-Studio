import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets(
    'offline filter, correct created identity, repeat same distro with a fresh request',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      );
      bridge.onNativeInstall = (request, distro) async {
        final old = bridge.currentSnapshot;
        final id = 'new-${bridge.nativeInstallRequests.length}';
        final instance = InstanceSummary(
          id: id,
          name: 'New',
          hostname: 'work',
          distroId: distro,
          status: InstanceStatus.stopped,
          engineId: 'qemu',
          engineLabel: 'QEMU',
          cpuCores: 2,
          ramMb: 2048,
          diskGb: 8,
          canOpenTerminal: false,
          canOpenDesktop: false,
          canLaunch: true,
          canStop: false,
        );
        bridge.pushHostSnapshot(
          copySnapshot(
            old,
            activeInstanceId: id,
            instances: [...old.instances, instance],
          ),
        );
        return CreateInstanceResultData(
          requestId: request,
          status: CommandStatus.completed,
          createdInstanceId: id,
          message: '已创建',
          retryable: false,
        );
      };
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      for (var i = 1; i <= 2; i++) {
        await tester.tap(find.byKey(const ValueKey('dock_item_distros')));
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('distros_filter_offline')));
        await tester.pumpAndSettle();
        expect(find.byKey(const ValueKey('distro_card_arch')), findsNothing);
        final install = find.byKey(const ValueKey('distro_install_ubuntu'));
        await tester.ensureVisible(install);
        await tester.tap(install);
        await tester.pumpAndSettle();
        final launch = find.byKey(const ValueKey('wizard_native_install'));
        await tester.ensureVisible(launch);
        await tester.tap(launch);
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.activeInstanceId, 'new-$i');
        expect(
          find.byKey(const ValueKey('create_instance_wizard_screen')),
          findsNothing,
        );
        expect(bridge.nativeInstallRequests.last.$2, 'ubuntu');
      }
      expect(
        bridge.nativeInstallRequests.map((e) => e.$1).toSet(),
        hasLength(2),
      );
      expect(bridge.pickCustomRootfsCalls, 0);
      expect(bridge.createInstanceCalls, isEmpty);
    },
  );
}
