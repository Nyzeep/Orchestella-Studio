import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  for (final (dark, dpr) in const [
    (true, 1.0),
    (false, 1.0),
    (true, 3.0),
    (false, 3.0),
  ]) {
    final theme = dark ? 'mascot-dark' : 'mascot-light';
    testWidgets('Chinese status and filter contrast on $theme at ${dpr}x', (
      tester,
    ) async {
      tester.view.physicalSize = dpr == 1
          ? Size(412, dark ? 892 : 915)
          : const Size(1080, 2400);
      tester.view.devicePixelRatio = dpr;
      if (dpr == 3) {
        tester.view.padding = const FakeViewPadding(top: 90);
        addTearDown(tester.view.resetPadding);
      }
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      final snap = buildSampleSnapshot(
        themeId: theme,
        isDark: dark,
        reduceMotion: true,
      );
      if (!dark) {
        snap.theme.customAccentArgb = 0xFF8BE9FD;
        snap.theme.primaryArgb = 0xFF8BE9FD;
        snap.theme.accentArgb = 0xFF8BE9FD;
      }
      final boundary = GlobalKey();
      await tester.pumpWidget(
        RepaintBoundary(
          key: boundary,
          child: OrchestellaFlutterApp(
            bridgeService: FakeWorkspaceBridgeService(initialSnapshot: snap),
          ),
        ),
      );
      await tester.pumpAndSettle();
      final failures = <String>[];

      Future<void> check(String target, String page, Finder label) async {
        await tester.ensureVisible(workspaceTarget(target));
        await tester.pumpAndSettle();
        await tester.tap(workspaceTarget(target));
        await tester.pumpAndSettle();
        expect(label, findsOneWidget);
        final report = await textContrastGuideline.evaluate(tester);
        if (!report.passed) failures.add('$page ${report.reason}');
        final dir = Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'];
        if (dir == null) return;
        final name = '$theme-$page-${dpr.toInt()}x';
        debugPrint('$name target ${tester.getRect(label)}');
        for (final sample in [
          '根卷格式',
          '已声明能力',
          '端口转发规则',
          '配置',
          '配额',
          '实例',
          '发行版',
        ]) {
          final text = find.text(sample);
          if (text.evaluate().length == 1) {
            debugPrint('$name $sample ${tester.getRect(text)}');
          }
        }
        await tester.runAsync(() async {
          final render =
              boundary.currentContext!.findRenderObject()!
                  as RenderRepaintBoundary;
          final image = await render.toImage(pixelRatio: dpr);
          final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
          image.dispose();
          Directory(dir).createSync(recursive: true);
          File('$dir/$name.png').writeAsBytesSync(bytes!.buffer.asUint8List());
        });
      }

      await check(
        'dock_item_instances',
        'all',
        workspaceTarget('instances_filter_all'),
      );
      await check(
        'instances_filter_stopped',
        'stopped',
        workspaceTarget('instances_filter_stopped'),
      );
      await check(
        'instance_detail_btn_inst-debian',
        'detail',
        find.text('○ 已停止'),
      );
      expect(find.text('根卷格式'), findsOneWidget);
      expect(find.text('已声明能力'), findsOneWidget);
      expect(failures, isEmpty, reason: failures.join('\n'));
    });
  }
}
