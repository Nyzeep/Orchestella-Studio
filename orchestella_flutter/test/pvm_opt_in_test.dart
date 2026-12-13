import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/glass/prism_controls.dart';

import 'helpers/fake_workspace_bridge.dart';
import 'helpers/test_font_loader.dart';
import 'helpers/workspace_finder.dart';

class _Bridge extends FakeWorkspaceBridgeService {
  _Bridge() : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  bool refuse = false;

  @override
  Future<AppSettingsData> updateAppSettings(AppSettingsData settings) {
    if (refuse) throw StateError('save failed');
    return super.updateAppSettings(settings);
  }
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets(
    'settings requires consent, reports unavailable pVM, and rolls failed saves back',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(360, 800));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _Bridge();
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('dock_item_config'));
      await tester.pumpAndSettle();

      Future<void> tapVisible(Finder target) async {
        await tester.ensureVisible(target);
        await tester.pumpAndSettle();
        await tester.tap(target);
        await tester.pumpAndSettle();
      }

      await tapVisible(find.byKey(const ValueKey('settings_nav_system')));
      final option = find.byKey(
        const ValueKey('settings_switch_accelerator_lane'),
      );
      final label = find.text('pVM 编译加速（实验）');
      expect(tester.widget<PreferenceSwitch>(option).value, isFalse);
      expect(find.textContaining('不可用时仍可本地编译'), findsOneWidget);
      bridge.refuse = true;
      await tapVisible(label);
      expect(tester.widget<PreferenceSwitch>(option).value, isFalse);
      bridge.refuse = false;
      await tapVisible(find.text('检查 GitHub 发行更新'));
      expect(bridge.appSettings.acceleratorLaneEnabled, isFalse);
      await tapVisible(label);
      expect(bridge.appSettings.acceleratorLaneEnabled, isTrue);
      expect(find.textContaining('设备未开放 pVM'), findsOneWidget);
      expect(find.textContaining('distcc 提交方式'), findsOneWidget);
      await tapVisible(label);
      expect(bridge.appSettings.acceleratorLaneEnabled, isFalse);
      expect(find.textContaining('设备未开放 pVM'), findsNothing);
      expect(find.textContaining('更改在下次冷启动时生效'), findsOneWidget);
      expect(tester.takeException(), isNull);
    },
  );
}
