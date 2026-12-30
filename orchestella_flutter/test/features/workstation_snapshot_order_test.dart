import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

class _DelayedInitialRead extends FakeWorkspaceBridgeService {
  final initial = Completer<WorkspaceSnapshot>();

  @override
  Future<WorkspaceSnapshot> getWorkspaceSnapshot() => initial.future;
}

void main() {
  setUpAll(ensureReadableTestFonts);

  for (final pushFirst in [true, false]) {
    testWidgets('workstation disconnect banner follows the latest host state, '
        'push before failed read = $pushFirst', (tester) async {
      await tester.binding.setSurfaceSize(const Size(360, 1000));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _DelayedInitialRead();
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      final error = find.byKey(const ValueKey('bridge_disconnected_banner'));
      expect(error, findsNothing);

      if (pushFirst) {
        bridge.pushHostSnapshot(
          buildSampleSnapshot(version: 20, reduceMotion: true),
        );
        await tester.pump();
        expect(error, findsNothing);
      }
      bridge.initial.completeError(TimeoutException('snapshot'));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 32));
      expect(error, pushFirst ? findsNothing : findsOneWidget);

      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 21, reduceMotion: true),
      );
      await tester.pumpAndSettle();
      expect(error, findsNothing);
      expect(tester.takeException(), isNull);
    });
  }
}
