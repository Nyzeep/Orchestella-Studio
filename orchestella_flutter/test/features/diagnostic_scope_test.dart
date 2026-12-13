import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

class _DiagnosticsBridge extends FakeWorkspaceBridgeService {
  _DiagnosticsBridge()
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  final calls = <(String, String?)>[];
  bool failFeatures = false;
  String? fallbackGuestId;
  Completer<void>? pendingAppRead;

  @override
  Future<GuestFeaturesSnapshotData> getGuestFeatures(String? instanceId) async {
    calls.add(('features', instanceId));
    if (failFeatures) throw StateError('offline');
    return super.getGuestFeatures(fallbackGuestId ?? instanceId);
  }

  @override
  Future<LogSnapshotData> readLogs(String kind, String? instanceId) async {
    calls.add(('read:$kind', instanceId));
    if (kind == 'app') await pendingAppRead?.future;
    return super.readLogs(kind, instanceId);
  }

  @override
  Future<CommandResult> exportLogs(String kind, String? instanceId) {
    calls.add(('export:$kind', instanceId));
    return super.exportLogs(kind, instanceId);
  }

  @override
  Future<CommandResult> clearLogs(String kind, String? instanceId) {
    calls.add(('clear:$kind', instanceId));
    return super.clearLogs(kind, instanceId);
  }
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Future<_DiagnosticsBridge> launch(WidgetTester tester) async {
    await tester.binding.setSurfaceSize(const Size(412, 892));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = _DiagnosticsBridge();
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    return bridge;
  }

  Future<void> tap(WidgetTester tester, String key) async {
    final target = workspaceTarget(key);
    await tester.ensureVisible(target);
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<void> openDebianDiagnostics(WidgetTester tester) async {
    await tap(tester, 'dock_item_instances');
    await tap(tester, 'instance_detail_btn_inst-debian');
    await tap(tester, 'detail_tab_diagnostics');
  }

  testWidgets('inactive instance logs stay scoped for read, share and clear', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await openDebianDiagnostics(tester);
    await tap(tester, 'detail_open_logs_btn');
    await tap(tester, 'log_export_btn');
    await tap(tester, 'log_clear_btn');
    expect(find.textContaining('将清空Linux 控制台日志（inst-debian）'), findsOneWidget);
    await tap(tester, 'confirm_dialog_confirm_btn');
    expect(bridge.calls, [
      ('read:guest', 'inst-debian'),
      ('export:guest', 'inst-debian'),
      ('clear:guest', 'inst-debian'),
      ('read:guest', 'inst-debian'),
    ]);
    expect(bridge.selectInstanceCalls, isEmpty);
  });

  testWidgets('guest feature failure and retry keep the detailed instance', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await openDebianDiagnostics(tester);
    bridge.failFeatures = true;
    await tap(tester, 'detail_open_guest_features_btn');
    expect(find.textContaining('加载访客特性失败'), findsOneWidget);
    bridge.failFeatures = false;
    bridge.fallbackGuestId = 'inst-ubuntu';
    await tester.tap(find.text('重试'));
    await tester.pumpAndSettle();
    expect(find.textContaining('所选实例暂不可用'), findsOneWidget);
    expect(workspaceTarget('guest_open_editor_btn'), findsNothing);
    bridge.fallbackGuestId = null;
    await tester.tap(find.text('重试'));
    await tester.pumpAndSettle();
    expect(find.textContaining('加载访客特性失败'), findsNothing);
    await tap(tester, 'guest_open_editor_btn');
    expect(bridge.localEditorCalls, ['inst-debian']);
    expect(bridge.calls, [
      ('features', 'inst-debian'),
      ('features', 'inst-debian'),
      ('features', 'inst-debian'),
    ]);
    expect(bridge.selectInstanceCalls, isEmpty);
  });

  testWidgets('settings pins the active instance until diagnostics close', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await tap(tester, 'dock_item_config');
    await tap(tester, 'settings_nav_logs');
    await tap(tester, 'log_clear_btn');
    bridge.pushHostSnapshot(
      buildSampleSnapshot(
        version: 2,
        activeInstanceId: 'inst-debian',
        reduceMotion: true,
      ),
    );
    await tester.pumpAndSettle();
    await tap(tester, 'confirm_dialog_confirm_btn');
    await tap(tester, 'log_viewer_back_btn');
    await tap(tester, 'settings_nav_guest_features');
    expect(bridge.calls, [
      ('read:guest', 'inst-ubuntu'),
      ('clear:guest', 'inst-ubuntu'),
      ('read:guest', 'inst-ubuntu'),
      ('features', 'inst-debian'),
    ]);
  });

  testWidgets('a failed or late log read cannot act on a different source', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await tap(tester, 'dock_item_config');
    await tap(tester, 'settings_nav_logs');
    bridge.pendingAppRead = Completer<void>();
    await tester.tap(workspaceTarget('log_kind_app'));
    await tester.pump();
    bridge.pendingAppRead!.completeError(StateError('offline'));
    await tester.pumpAndSettle();
    expect(find.textContaining('读取日志失败'), findsOneWidget);
    expect(find.textContaining('UML fast kernel'), findsNothing);
    expect(
      tester.widget<IconButton>(workspaceTarget('log_clear_btn')).onPressed,
      isNull,
    );
    bridge.pendingAppRead = Completer<void>();
    await tester.tap(workspaceTarget('log_viewer_refresh_btn'));
    await tester.pump();
    await tap(tester, 'log_kind_guest');
    bridge.pendingAppRead!.complete();
    await tester.pumpAndSettle();
    expect(find.textContaining('读取日志失败'), findsNothing);
    expect(find.textContaining('UML fast kernel'), findsOneWidget);
    await tap(tester, 'log_export_btn');
    expect(bridge.calls.last, ('export:guest', 'inst-ubuntu'));
  });
}
