import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/motion/optical_breathing_rim.dart';

import '../test/helpers/fake_workspace_bridge.dart';

void main() {
  IntegrationTestWidgetsFlutterBinding.ensureInitialized();

  testWidgets('End-to-end Workstation -> Terminal -> Switch -> Start flow', (
    tester,
  ) async {
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(
        activeInstanceId: 'inst-ubuntu',
        primaryStatus: InstanceStatus.running,
      ),
    );

    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    // 1. Active running instance shows breathing rim and opens native TerminalActivity
    final rimState = tester.state<OpticalBreathingRimState>(
      find.byKey(const ValueKey('primary_breathing_rim')),
    );
    expect(rimState.isAnimating, isTrue);

    await tester.tap(find.byKey(const ValueKey('primary_cta_btn')));
    await tester.pump();
    expect(bridge.openTerminalCalls, ['inst-ubuntu']);

    // 2. Desktop entry stays honestly gated when DesktopEntryPolicy is closed
    await tester.tap(find.byKey(const ValueKey('secondary_desktop_btn')));
    await tester.pump();
    expect(bridge.openDesktopCalls, ['inst-ubuntu']);
    expect(find.textContaining('图形桌面公开入口尚未启用'), findsOneWidget);

    // 3. Switch to stopped instance -> breathing rim stops immediately
    await tester.ensureVisible(
      find.byKey(const ValueKey('switch_instance_inst-debian')),
    );
    await tester.tap(find.byKey(const ValueKey('switch_instance_inst-debian')));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(rimState.isAnimating, isFalse);
    expect(
      tester
          .widget<Text>(find.byKey(const ValueKey('primary_instance_name')))
          .data,
      'Debian 12 Bookworm',
    );

    // 4. Start stopped instance -> accepted stays preparing, NOT falsely running
    await tester.tap(find.byKey(const ValueKey('primary_cta_btn')));
    await tester.pump();
    expect(bridge.startInstanceCalls, ['inst-debian']);
    expect(rimState.isAnimating, isFalse);
  });
}
