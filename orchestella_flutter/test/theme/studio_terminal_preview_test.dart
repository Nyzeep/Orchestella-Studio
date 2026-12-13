import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/workspace_finder.dart';

void main() {
  test('preview bundles byte-identical native font and OFL provenance', () {
    expect(
      File('assets/fonts/jetbrains_mono_regular.ttf').readAsBytesSync(),
      orderedEquals(
        File('../app/src/main/res/font/jetbrains_mono_regular.ttf')
            .readAsBytesSync(),
      ),
    );
    expect(
      File('assets/licenses/JetBrainsMono-OFL-1.1.txt').readAsBytesSync(),
      orderedEquals(
        File('../app/src/main/assets/licenses/JetBrainsMono-OFL-1.1.txt')
            .readAsBytesSync(),
      ),
    );
  });

  testWidgets('Studio shows native font, cursor, colors and auxiliary keys', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(412, 892));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final tokens = buildThemeTokens(
      themeId: 'everforest',
      terminalFontSizeSp: 20,
      terminalLetterSpacingEm: .125,
      terminalLineSpacingPx: 6,
      terminalScrimAlpha: 140,
    );
    final restored = ThemeTokens.decode(tokens.encode());
    expect(restored.terminalLineSpacingPx, 6);
    expect(restored.terminalFontSizeSp, 20);
    final sample = copySnapshot(buildSampleSnapshot(), theme: restored);
    final bridge = FakeWorkspaceBridgeService(initialSnapshot: sample);
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    await tester.tap(workspaceTarget('workstation_theme_studio_btn'));
    await tester.pumpAndSettle();
    await tester.tap(workspaceTarget('studio_tab_material'));
    await tester.pumpAndSettle();

    final terminal = workspaceTarget('studio_terminal_palette_preview');
    await tester.ensureVisible(terminal);
    await tester.pumpAndSettle();
    final style = tester
        .widget<Text>(workspaceTarget('studio_terminal_sample'))
        .textSpan!
        .style!;
    expect(style.fontFamily, 'JetBrains Mono NL');
    expect(style.fontSize, 20);
    expect(style.letterSpacing, 2.5);
    expect(style.color, Color(tokens.terminalFgArgb));
    final rail =
        tester
                .widget<DecoratedBox>(
                  workspaceTarget('studio_terminal_command_rail'),
                )
                .decoration
            as BoxDecoration;
    expect((rail.border! as Border).left.color, Color(tokens.accentArgb));
    expect(find.text('命令分组需要 Bash 集成与 Canvas 渲染'), findsOneWidget);
    for (var index = 0; index < 16; index++) {
      expect(
        tester
            .widget<ColoredBox>(workspaceTarget('studio_terminal_ansi_$index'))
            .color,
        Color(tokens.ansiColors[index]),
      );
    }
    for (final key in ['ESC', 'TAB', 'CTRL', 'ALT']) {
      expect(find.descendant(of: terminal, matching: find.text(key)), findsOne);
    }

    Color cursor() => tester
        .widget<ColoredBox>(workspaceTarget('studio_terminal_cursor'))
        .color;
    final before = cursor();
    await tester.pump(const Duration(milliseconds: 500));
    expect(cursor(), isNot(before));
    expect([cursor(), before], contains(Color(tokens.terminalFgArgb)));

    await tester.tap(workspaceTarget('studio_tab_accent'));
    await tester.pumpAndSettle();
    final toggle = workspaceTarget('studio_cursor_blink_switch');
    await tester.ensureVisible(toggle);
    await tester.tap(toggle);
    await tester.pumpAndSettle();
    expect(bridge.currentSnapshot.theme.cursorBlink, isFalse);
    await tester.tap(workspaceTarget('studio_tab_material'));
    await tester.pumpAndSettle();
    expect(cursor(), Color(tokens.terminalFgArgb));
    await tester.pump(const Duration(seconds: 1));
    expect(cursor(), Color(tokens.terminalFgArgb));
    expect(workspaceTarget('studio_terminal_wallpaper'), findsNothing);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'Studio terminal uses a dedicated unblurred cover image and native scrim',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final imageFile = File('assets/images/mascot_original.png').absolute;
      final tokens = buildThemeTokens(
        cursorBlink: false,
        terminalBackgroundFilePath: imageFile.path,
        terminalScrimAlpha: 140,
      );
      final sample = copySnapshot(
        buildSampleSnapshot(reduceMotion: true),
        theme: tokens,
      );
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: sample);
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('workstation_theme_studio_btn'));
      await tester.pumpAndSettle();
      // Prime the Flutter image cache using real file IO, not a fake painted image.
      await tester.runAsync(
        () => precacheImage(
          FileImage(imageFile),
          tester.element(workspaceTarget('studio_tab_material')),
        ),
      );
      await tester.tap(workspaceTarget('studio_tab_material'));
      await tester.pumpAndSettle();
      expect(
        tester.widget<Image>(workspaceTarget('studio_terminal_wallpaper')).fit,
        BoxFit.cover,
      );
      expect(
        tester
            .widget<ColoredBox>(workspaceTarget('studio_terminal_scrim'))
            .color,
        Color(tokens.terminalBgArgb).withAlpha(140),
      );
      expect(tester.takeException(), isNull);
    },
  );
}
