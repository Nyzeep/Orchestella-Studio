import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/settings/about_actions.dart';

import '../helpers/test_font_loader.dart';

const channel = MethodChannel('orchestella/about/v1');
const profile = <String, dynamic>{
  'author': 'Nyzeep',
  'authorUrl': 'https://github.com/Nyzeep',
  'projectUrl': 'https://github.com/Nyzeep/Orchestella-Studio',
  'automatic': false,
};

Future<void> mount(
  WidgetTester tester,
  Future<Object?> Function(MethodCall) handler, {
  bool preview = false,
}) async {
  final messenger = tester.binding.defaultBinaryMessenger;
  messenger.setMockMethodCallHandler(channel, handler);
  addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
  await tester.binding.setSurfaceSize(const Size(320, 840));
  addTearDown(() => tester.binding.setSurfaceSize(null));
  await tester.pumpWidget(
    MaterialApp(
      home: OpticalTheme(
        data: OpticalThemeData.darkDefault(),
        child: Scaffold(
          body: MediaQuery(
            data: const MediaQueryData(textScaler: TextScaler.linear(1.35)),
            child: SingleChildScrollView(child: AboutActions(preview: preview)),
          ),
        ),
      ),
    ),
  );
  await tester.pump();
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets('preview keeps project links without stable updates', (
    tester,
  ) async {
    final calls = <String>[];
    await mount(tester, (call) async {
      calls.add(call.method);
      return {...profile, 'due': true, 'version': 'v1.2.3'};
    }, preview: true);
    await tester.pumpAndSettle();
    expect(find.text('独立体验版'), findsOneWidget);
    expect(find.byKey(const ValueKey('about_check_update')), findsNothing);
    expect(find.byKey(const ValueKey('about_releases')), findsNothing);
    expect(find.byKey(const ValueKey('about_open_project')), findsOneWidget);
    expect(calls, ['read']);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'author and project are accessible and only open fixed destinations',
    (tester) async {
      final calls = <MethodCall>[];
      final clipboard = <String>[];
      final messenger = tester.binding.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
        if (call.method == 'Clipboard.setData') {
          clipboard.add(call.arguments['text'] as String);
        }
        return null;
      });
      addTearDown(
        () => messenger.setMockMethodCallHandler(SystemChannels.platform, null),
      );
      await mount(tester, (call) async {
        calls.add(call);
        return call.method == 'read' ? profile : null;
      });
      expect(find.text('项目作者'), findsOneWidget);
      expect(find.text('Nyzeep'), findsOneWidget);
      expect(find.text('N'), findsOneWidget);
      expect(find.textContaining('自动检查已关闭'), findsOneWidget);
      expect(calls.map((c) => c.method), ['read']);
      for (final id in [
        'open_author',
        'open_project',
        'releases',
        'copy_author',
        'copy_project',
      ]) {
        final finder = find.byKey(ValueKey('about_$id'));
        await tester.ensureVisible(finder);
        await tester.tap(finder);
        await tester.pumpAndSettle();
      }
      expect(clipboard, [profile['authorUrl'], profile['projectUrl']]);
      expect(calls.map((c) => c.method), [
        'read',
        'author',
        'project',
        'releases',
      ]);
      expect(calls.every((c) => c.arguments == null), isTrue);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'explicit checks are single-flight and never auto-launch a release',
    (tester) async {
      final pending = Completer<Map<String, dynamic>>();
      final calls = <MethodCall>[];
      await mount(tester, (call) async {
        calls.add(call);
        if (call.method == 'read') return profile;
        if (call.method == 'check') return pending.future;
        return null;
      });
      final check = find.byKey(const ValueKey('about_check_update'));
      await tester.tap(check);
      await tester.pump();
      expect(find.text('正在检查…'), findsOneWidget);
      await tester.tap(check);
      pending.complete({
        ...profile,
        'status': 'UPDATE_AVAILABLE',
        'version': 'v0.8.0',
        'summary': 'New features',
      });
      await tester.pumpAndSettle();
      expect(calls.map((c) => c.method), ['read', 'check']);
      expect(find.text('发现新版本 v0.8.0'), findsOneWidget);
      expect(find.text('New features'), findsOneWidget);
      await tester.tap(find.byKey(const ValueKey('about_download')));
      await tester.pumpAndSettle();
      expect(calls.last.method, 'download');
      expect(calls.last.arguments, 'v0.8.0');
    },
  );

  testWidgets(
    'offline check preserves the last known update and allows retry',
    (tester) async {
      var attempts = 0;
      await mount(tester, (call) async {
        if (call.method == 'read') return {...profile, 'version': 'v0.8.0'};
        if (++attempts == 1) throw PlatformException(code: 'OFFLINE');
        return {...profile, 'status': 'UP_TO_DATE'};
      });
      await tester.tap(find.text('检查更新'));
      await tester.pumpAndSettle();
      expect(find.textContaining('检查失败'), findsOneWidget);
      expect(find.text('发现新版本 v0.8.0'), findsOneWidget);
      await tester.tap(find.text('检查更新'));
      await tester.pumpAndSettle();
      expect(find.text('当前已是最新版本'), findsOneWidget);
      expect(find.byKey(const ValueKey('about_download')), findsNothing);
    },
  );

  testWidgets(
    'due background refresh is silent and cannot update a detached screen',
    (tester) async {
      final refresh = Completer<Map<String, dynamic>>();
      final calls = <String>[];
      await mount(tester, (call) async {
        calls.add(call.method);
        if (call.method == 'read') {
          return {...profile, 'automatic': true, 'due': true};
        }
        return refresh.future;
      });
      await tester.pump();
      expect(calls, ['read', 'refresh']);
      await tester.pumpWidget(const SizedBox());
      refresh.complete(profile);
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
    },
  );
}
