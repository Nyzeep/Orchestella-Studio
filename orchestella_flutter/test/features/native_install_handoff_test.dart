import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });
  testWidgets(
    'empty workstation opens creation; uncorrelated completion never switches focus or retries',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(320, 680));
      tester.platformDispatcher.textScaleFactorTestValue = 2;
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final empty = buildSampleSnapshot(reduceMotion: true)
        ..instances = []
        ..activeInstanceId = null;
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: empty);
      bridge.onNativeInstall = (id, distro) async => CreateInstanceResultData(
        requestId: 'unrelated',
        status: CommandStatus.completed,
        createdInstanceId: 'unrelated-instance',
        message: 'done',
        retryable: false,
      );
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      final first = find.byKey(const ValueKey('empty_create_instance_btn'));
      expect(
        find.byKey(const ValueKey('workstation_new_instance_btn')),
        findsNothing,
      );
      expect(find.text('最近实例'), findsNothing);
      await tester.ensureVisible(first);
      await tester.tap(first);
      await tester.pumpAndSettle();
      final launch = find.byKey(const ValueKey('wizard_native_install'));
      await tester.ensureVisible(launch);
      expect(MediaQuery.textScalerOf(tester.element(launch)).scale(10), 13);
      expect(tester.getSize(launch).height, greaterThanOrEqualTo(48));
      expect(tester.takeException(), isNull);
      await tester.tap(launch);
      await tester.pumpAndSettle();
      expect(bridge.nativeInstallRequests, hasLength(1));
      expect(find.text('核对实例列表'), findsOneWidget);
      expect(launch, findsNothing);
      expect(bridge.currentSnapshot.activeInstanceId, isNull);
    },
  );
  testWidgets(
    'no cache opens selected distro once; cancel and retry preserve selection',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      );
      final pending = Completer<CreateInstanceResultData>();
      bridge.onNativeInstall = (_, _) => pending.future;
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('dock_item_distros'));
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const ValueKey('distros_search_field')),
        'Arch',
      );
      await tester.pumpAndSettle();
      final distro = find.byKey(const ValueKey('distro_install_arch'));
      await tester.ensureVisible(distro);
      await tester.tap(distro);
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('wizard_pick_custom_rootfs_btn')),
        findsNothing,
      );
      final launch = find.byKey(const ValueKey('wizard_native_install'));
      await tester.ensureVisible(launch);
      await tester.tap(launch);
      await tester.tap(launch);
      await tester.pump();
      expect(bridge.nativeInstallRequests.single.$2, 'arch');
      final firstId = bridge.nativeInstallRequests.single.$1;
      pending.complete(
        CreateInstanceResultData(
          requestId: firstId,
          status: CommandStatus.rejected,
          errorCode: 'INSTALL_CANCELLED',
          message: '已退出',
          retryable: true,
        ),
      );
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('create_instance_wizard_screen')),
        findsOneWidget,
      );
      bridge.onNativeInstall = (id, _) async => CreateInstanceResultData(
        requestId: id,
        status: CommandStatus.failed,
        errorCode: 'INSTALL_UNAVAILABLE',
        message: '暂时无法打开安装向导',
        retryable: true,
      );
      await tester.tap(launch);
      await tester.pumpAndSettle();
      expect(bridge.nativeInstallRequests.last.$1, isNot(firstId));
      expect(bridge.nativeInstallRequests.last.$2, 'arch');
      expect(find.text('暂时无法打开安装向导'), findsOneWidget);
    },
  );
}
