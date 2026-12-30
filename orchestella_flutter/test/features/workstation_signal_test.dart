import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/debug_ui_signals.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

class _FailedRead extends FakeWorkspaceBridgeService {
  @override
  Future<WorkspaceSnapshot> getWorkspaceSnapshot() =>
      Future.error(TimeoutException('private-fixture'));
}

void main() {
  setUpAll(ensureReadableTestFonts);

  test('debug marker delegates once and never prints the failure details', () {
    final previous = ErrorWidget.builder;
    final previousPrinter = debugPrint;
    final handler = FlutterError.onError;
    final messages = <String>[];
    final failure = FlutterErrorDetails(exception: StateError('private-fixture'));
    final displayed = SizedBox(key: UniqueKey());
    var calls = 0;
    try {
      debugPrint = (message, {wrapWidth}) => messages.add(message ?? '');
      ErrorWidget.builder = (details) {
        expect(details, same(failure));
        calls++;
        return displayed;
      };
      installDebugUiSignals();
      installDebugUiSignals();
      expect(ErrorWidget.builder(failure), same(displayed));
      expect(FlutterError.onError, same(handler));
      expect(calls, 1);
      expect(messages, ['OE_UI error_widget']);
      debugPrint = (message, {wrapWidth}) => throw StateError('test sink');
      expect(ErrorWidget.builder(failure), same(displayed));
      expect(calls, 2);
    } finally {
      ErrorWidget.builder = previous;
      debugPrint = previousPrinter;
    }
  });

  testWidgets('bridge banner has a content-free debug signal', (tester) async {
    final messages = <String>[];
    final original = debugPrint;
    debugPrint = (message, {wrapWidth}) {
      if (message != null && message.startsWith('OE_UI ')) {
        messages.add(message);
      }
    };
    try {
      await tester.binding.setSurfaceSize(const Size(360, 1000));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      await tester.pumpWidget(
        OrchestellaFlutterApp(bridgeService: _FailedRead()),
      );
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 32));
      expect(
        find.byKey(const ValueKey('bridge_disconnected_banner')),
        findsOneWidget,
      );
      expect(messages, ['OE_UI bridge_banner']);
      expect(tester.takeException(), isNull);
    } finally {
      debugPrint = original;
    }
  });
}
