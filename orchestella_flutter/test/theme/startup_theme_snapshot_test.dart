import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../helpers/fake_workspace_bridge.dart';

void main() {
  testWidgets('startup palette can change before the viewport gains area', (
    tester,
  ) async {
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(themeId: 'mascot-dark'),
    );
    final app = OrchestellaFlutterApp(bridgeService: bridge);

    Widget launch(Size size) => Center(
      child: SizedBox.fromSize(size: size, child: app),
    );
    await tester.pumpWidget(launch(Size.zero));
    await tester.pump();

    bridge.pushHostSnapshot(
      buildSampleSnapshot(themeId: 'mascot-light', isDark: false, version: 42),
    );
    await tester.pump();

    expect(tester.takeException(), isNull);
    await tester.pumpWidget(launch(const Size(412, 892)));
    await tester.pump(const Duration(milliseconds: 300));
    final studioButton = find.byKey(
      const ValueKey('workstation_theme_studio_btn'),
    );
    expect(studioButton, findsOneWidget);
    expect(
      MediaQuery.disableAnimationsOf(tester.element(studioButton)),
      isFalse,
    );
    final prismFade = find.byType(prism.ThemeCrossFade);
    expect(prismFade, findsOneWidget);
    expect(MediaQuery.disableAnimationsOf(tester.element(prismFade)), isTrue);
    expect(tester.takeException(), isNull);
  });
}
