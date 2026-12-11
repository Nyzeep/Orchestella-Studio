import 'dart:ui' as ui;

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';
import 'package:orchestella_flutter/ui/features/theme_studio/theme_studio_screen.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_view_model.dart';

import '../helpers/fake_workspace_bridge.dart';

const colors = <int>[
  0xff9b87c4, 0xffbd93f9, 0xff8be9fd, 0xffff79c6,
  0xff50fa7b, 0xff61afef, 0xfffe8019, 0xffd62828,
];

String hex(int argb) => argb.toRadixString(16).substring(2).toUpperCase();
Finder swatch(int i) => find.byKey(ValueKey('accent_swatch_${colors[i].toRadixString(16)}'));

Future<FakeWorkspaceBridgeService> open(WidgetTester tester, String language) async {
  final dispatcher = tester.binding.platformDispatcher;
  dispatcher.localeTestValue = Locale(language);
  addTearDown(dispatcher.clearLocaleTestValue);
  tester.view.devicePixelRatio = 1;
  tester.view.physicalSize = const Size(320, 860);
  addTearDown(tester.view.resetPhysicalSize);
  addTearDown(tester.view.resetDevicePixelRatio);
  final bridge = FakeWorkspaceBridgeService(initialSnapshot: buildSampleSnapshot(reduceMotion: true));
  final repo = WorkspaceRepository(bridge: bridge);
  final vm = WorkstationViewModel(repository: repo);
  await vm.initialize();
  addTearDown(() { vm.dispose(); repo.dispose(); });
  await tester.pumpWidget(MaterialApp(
    builder: (context, child) => MediaQuery(
      data: MediaQuery.of(context).copyWith(textScaler: const TextScaler.linear(2)),
      child: child!,
    ),
    home: Scaffold(body: ThemeStudioScreen(
      viewModel: vm, onClose: () {}, initialTab: ThemeStudioTab.accent,
    )),
  ));
  await tester.pumpAndSettle();
  expect(MediaQuery.textScalerOf(tester.element(swatch(0))).scale(10), 20);
  return bridge;
}

void main() {
  for (final language in ['zh', 'en']) {
    testWidgets('eight named non-overlapping accent targets at 320dp/200% ($language)', (tester) async {
      final bridge = await open(tester, language);
      expect(ThemeStudioConstants.accentSwatches, colors);
      final boxes = <Rect>[];
      for (var i = 0; i < colors.length; i++) {
        final box = tester.getRect(swatch(i));
        expect(box.width, greaterThanOrEqualTo(48));
        expect(box.height, greaterThanOrEqualTo(48));
        final disk = find.descendant(of: swatch(i), matching: find.byWidgetPredicate(
          (w) => w is Container && w.decoration is BoxDecoration &&
              (w.decoration! as BoxDecoration).shape == BoxShape.circle &&
              (w.decoration! as BoxDecoration).color == Color(colors[i])));
        expect(tester.getSize(disk), const Size.square(36));
        expect(box.left, greaterThanOrEqualTo(0));
        expect(box.right, lessThanOrEqualTo(320));
        expect(boxes.any((other) => other.overlaps(box)), isFalse);
        boxes.add(box);
      }
      expect(boxes.last.top, greaterThan(boxes.first.top));
      for (var i = 0; i < colors.length; i++) {
        await tester.ensureVisible(swatch(i));
        await tester.pumpAndSettle();
        final pattern = RegExp(language == 'zh'
            ? '^强调色[^#\\n]+#${hex(colors[i])}\$'
            : '^Accent color[^#\\n]+#${hex(colors[i])}\$');
        final nodes = find.semantics.byLabel(pattern).evaluate();
        expect(nodes, hasLength(1));
        final data = nodes.single.getSemanticsData();
        expect(data.flagsCollection.isButton, isTrue);
        expect(data.hasAction(ui.SemanticsAction.tap), isTrue);
        expect(data.flagsCollection.isSelected, ui.Tristate.isFalse);
        final rect = tester.getRect(swatch(i));
        await tester.tapAt(rect.centerLeft + const Offset(2, 0));
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.customAccentArgb, colors[i]);
        expect(find.descendant(of: swatch(i), matching: find.byIcon(Icons.check_rounded)), findsOneWidget);
        expect(find.semantics.byLabel(pattern).evaluate().single.getSemanticsData().flagsCollection.isSelected, ui.Tristate.isTrue);
      }
      final follow = find.byKey(const ValueKey('accent_follow_theme_chip'));
      await Scrollable.ensureVisible(tester.element(follow), alignment: 0.5);
      await tester.pumpAndSettle();
      await tester.tap(follow);
      await tester.pumpAndSettle();
      expect(bridge.currentSnapshot.theme.customAccentArgb, isNull);
      expect(tester.takeException(), isNull);
    });
  }

  testWidgets('keyboard selects two swatches via Tab, Enter and Space', (tester) async {
    final bridge = await open(tester, 'en');
    final first = find.semantics.byLabel(RegExp('^Accent color[^#\\n]+#9B87C4\$'));
    await tester.ensureVisible(swatch(0));
    await tester.pumpAndSettle();
    bool focused() => first.evaluate().any((n) => n.getSemanticsData().flagsCollection.isFocused == ui.Tristate.isTrue);
    for (var i = 0; i < 32 && !focused(); i++) {
      await tester.sendKeyEvent(LogicalKeyboardKey.tab);
      await tester.pumpAndSettle();
    }
    expect(focused(), isTrue);
    await tester.sendKeyEvent(LogicalKeyboardKey.enter);
    await tester.pumpAndSettle();
    expect(bridge.currentSnapshot.theme.customAccentArgb, colors.first);
    await tester.sendKeyEvent(LogicalKeyboardKey.tab);
    await tester.pumpAndSettle();
    await tester.sendKeyEvent(LogicalKeyboardKey.space);
    await tester.pumpAndSettle();
    expect(bridge.currentSnapshot.theme.customAccentArgb, colors[1]);
  });
}
