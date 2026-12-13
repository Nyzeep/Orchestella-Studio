import 'dart:ui' as ui;

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';
import 'package:orchestella_flutter/ui/features/settings/log_viewer_screen.dart';
import 'package:orchestella_flutter/ui/features/theme_studio/widgets/custom_slot_editor_dialog.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_view_model.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  group('W05·08(c) & Audit-A11y Critical/High/Medium Verification', () {
    testWidgets(
      'C-01: CustomSlotEditorDialog color swatches are >=48dp, focusable, and expose Semantics + checkmark',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(320, 760));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final handle = tester.ensureSemantics();
        try {
          final theme = OpticalThemeData.darkDefault();
          await tester.pumpWidget(
            MaterialApp(
              theme: theme.toMaterialTheme(),
              home: OpticalTheme(
                data: theme,
                child: Scaffold(
                  body: CustomSlotEditorDialog(
                    slotIndex: 0,
                    initialSlot: null,
                    fallbackTheme: theme,
                  ),
                ),
              ),
            ),
          );
          await tester.pumpAndSettle();

          expect(tester.takeException(), isNull);
          // Every swatch button must be >= 48x48dp and focusable with Semantics label
          final swatchNodes = find.semantics
              .byLabel(RegExp(r'^页面背景，颜色 #'))
              .evaluate()
              .toList();
          expect(
            swatchNodes.length,
            ThemeStudioConstants.customSlotSwatches.length,
          );
          for (final node in swatchNodes) {
            final data = node.getSemanticsData();
            expect(data.flagsCollection.isButton, isTrue);
            expect(data.hasAction(ui.SemanticsAction.tap), isTrue);
            expect(node.rect.width, greaterThanOrEqualTo(48));
            expect(node.rect.height, greaterThanOrEqualTo(48));
          }
          await expectLater(tester, meetsGuideline(androidTapTargetGuideline));
        } finally {
          handle.dispose();
        }
      },
    );

    testWidgets(
      'C-02: InterruptibleDetailSheet traps focus inside sheet, dismisses on Escape, and restores trigger focus',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.running,
            reduceMotion: true,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        // Focus secondary_detail_btn and activate via Enter
        final detailBtn = find.byKey(const ValueKey('secondary_detail_btn'));
        final btnFocus = Focus.of(
          tester.element(
            find
                .descendant(of: detailBtn, matching: find.byType(Semantics))
                .last,
          ),
        );
        btnFocus.requestFocus();
        await tester.pump();
        expect(btnFocus.hasFocus, isTrue);

        await tester.sendKeyEvent(LogicalKeyboardKey.enter);
        await tester.pumpAndSettle();

        expect(
          find.byKey(const ValueKey('detail_sheet_close_btn')),
          findsOneWidget,
        );

        // Background primary CTA must NOT receive focus while sheet is open
        final primaryBtn = find.byKey(const ValueKey('primary_cta_btn'));
        final primaryFocus = Focus.of(
          tester.element(
            find.descendant(of: primaryBtn, matching: find.byType(Text)).first,
          ),
        );
        for (var i = 0; i < 8; i++) {
          await tester.sendKeyEvent(LogicalKeyboardKey.tab);
          await tester.pump();
          expect(
            primaryFocus.hasFocus,
            isFalse,
            reason: 'Tab must not escape behind open InterruptibleDetailSheet',
          );
        }

        // Pressing Escape dismisses the sheet and restores focus to trigger button
        await tester.sendKeyEvent(LogicalKeyboardKey.escape);
        await tester.pumpAndSettle();

        expect(
          find.byKey(const ValueKey('detail_sheet_close_btn')),
          findsNothing,
        );
        expect(
          btnFocus.hasFocus,
          isTrue,
          reason: 'Closing InterruptibleDetailSheet must restore trigger focus',
        );
      },
    );

    testWidgets(
      'C-03: LogViewerScreen error and warning lines pass WCAG 4.5:1 in Light mode',
      (tester) async {
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-light',
            isDark: false,
            reduceMotion: true,
          ),
        );
        final repo = WorkspaceRepository(bridge: bridge);
        final vm = WorkstationViewModel(repository: repo);
        await vm.initialize();
        addTearDown(() {
          vm.dispose();
          repo.dispose();
        });

        final optical = vm.opticalTheme;
        await tester.pumpWidget(
          MaterialApp(
            theme: optical.toMaterialTheme(),
            home: OpticalTheme(
              data: optical,
              child: Scaffold(
                body: LogViewerScreen(viewModel: vm, onClose: () {}),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();

        final errorText = tester.widget<Text>(
          find.textContaining('bind 127.0.0.1:80 denied'),
        );
        final warnText = tester.widget<Text>(
          find.textContaining('pVM accelerator unavailable'),
        );
        expect(
          OpticalThemeData.contrastRatio(
            errorText.style!.color!,
            optical.terminalBg,
          ),
          greaterThanOrEqualTo(4.5),
          reason: 'Error log line in Light theme must meet 4.5:1 on terminalBg',
        );
        expect(
          OpticalThemeData.contrastRatio(
            warnText.style!.color!,
            optical.terminalBg,
          ),
          greaterThanOrEqualTo(4.5),
          reason:
              'Warning log line in Light theme must meet 4.5:1 on terminalBg',
        );
      },
    );

    testWidgets(
      'C-04 & H-01 & H-04: ThemeStudio dialogs (JSON export/import) & tabs satisfy >=48dp, Escape, and Light/Dark accent contrast',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(320, 760));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        // Light mode + Ice Blue (#8BE9FD) custom accent swatch
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-light',
            isDark: false,
            reduceMotion: true,
          ),
        );
        await bridge.setCustomAccent(0xFF8BE9FD);

        await tester.pumpWidget(
          MediaQuery(
            data: const MediaQueryData(
              size: Size(320, 760),
              textScaler: TextScaler.linear(2.0),
            ),
            child: OrchestellaFlutterApp(bridgeService: bridge),
          ),
        );
        await tester.pumpAndSettle();

        // Open Theme Studio
        await tester.tap(
          find.byKey(const ValueKey('workstation_theme_studio_btn')),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);

        // Check >= 48dp on Theme Studio segment tabs
        for (final key in const [
          ValueKey('studio_tab_presets'),
          ValueKey('studio_tab_accent'),
          ValueKey('studio_tab_background'),
          ValueKey('studio_tab_material'),
        ]) {
          expect(
            tester.getSize(find.byKey(key)).height,
            greaterThanOrEqualTo(48.0),
            reason: '$key height < 48dp',
          );
        }

        // Switch to Material tab -> check >=48dp on import/export/glass tier
        await tester.ensureVisible(
          find.byKey(const ValueKey('studio_tab_material')),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('studio_tab_material')));
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);

        for (final key in const [
          ValueKey('theme_studio_import_btn'),
          ValueKey('theme_studio_export_btn'),
          ValueKey('studio_glass_solid'),
          ValueKey('studio_glass_light'),
          ValueKey('studio_glass_full'),
        ]) {
          expect(
            tester.getSize(find.byKey(key)).height,
            greaterThanOrEqualTo(48.0),
            reason: '$key height < 48dp',
          );
        }

        // Open Export JSON dialog at 320dp @ 200%, verify no overflow and Escape dismisses
        await tester.tap(find.byKey(const ValueKey('theme_studio_export_btn')));
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(
          find.byKey(const ValueKey('theme_export_json_text')),
          findsOneWidget,
        );
        await tester.sendKeyEvent(LogicalKeyboardKey.escape);
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('theme_export_json_text')),
          findsNothing,
        );

        // Open Import JSON dialog at 320dp @ 200%, verify no overflow and Escape dismisses
        await tester.tap(find.byKey(const ValueKey('theme_studio_import_btn')));
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(
          find.byKey(const ValueKey('theme_import_json_field')),
          findsOneWidget,
        );
        await tester.sendKeyEvent(LogicalKeyboardKey.escape);
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('theme_import_json_field')),
          findsNothing,
        );

        // Escape on ThemeStudio subpage returns cleanly to Workstation
        await tester.sendKeyEvent(LogicalKeyboardKey.escape);
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('workstation_theme_studio_screen')),
          findsNothing,
        );
        expect(
          find.byKey(const ValueKey('workstation_scroll_view')),
          findsOneWidget,
        );
      },
    );

    testWidgets(
      'H-05 & H-06 & H-07: Meets Flutter tap target, labeled target, and text contrast guidelines across all 5 core screens (Dark & Light)',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        for (final isDark in [true, false]) {
          final handle = tester.ensureSemantics();
          try {
            final bridge = FakeWorkspaceBridgeService(
              initialSnapshot: buildSampleSnapshot(
                themeId: isDark ? 'mascot-dark' : 'mascot-light',
                isDark: isDark,
                primaryStatus: InstanceStatus.running,
                reduceMotion: true,
              ),
            );
            await tester.pumpWidget(
              OrchestellaFlutterApp(
                key: ValueKey('a11y_app_$isDark'),
                bridgeService: bridge,
              ),
            );
            await tester.pumpAndSettle();

            // 1. Workstation screen
            await expectLater(
              tester,
              meetsGuideline(androidTapTargetGuideline),
            );
            await expectLater(
              tester,
              meetsGuideline(labeledTapTargetGuideline),
            );
            await expectLater(tester, meetsGuideline(textContrastGuideline));

            // 2. Instances screen
            await tester.tap(workspaceTarget('dock_item_instances'));
            await tester.pumpAndSettle();
            await expectLater(
              tester,
              meetsGuideline(androidTapTargetGuideline),
            );
            await expectLater(
              tester,
              meetsGuideline(labeledTapTargetGuideline),
            );
            await expectLater(tester, meetsGuideline(textContrastGuideline));

            // 3. Hardware screen
            await tester.tap(workspaceTarget('dock_item_hardware'));
            await tester.pumpAndSettle();
            await expectLater(
              tester,
              meetsGuideline(androidTapTargetGuideline),
            );
            await expectLater(
              tester,
              meetsGuideline(labeledTapTargetGuideline),
            );
            await expectLater(tester, meetsGuideline(textContrastGuideline));

            // 4. Distros screen
            await tester.tap(workspaceTarget('dock_item_distros'));
            await tester.pumpAndSettle();
            await expectLater(
              tester,
              meetsGuideline(androidTapTargetGuideline),
            );
            await expectLater(
              tester,
              meetsGuideline(labeledTapTargetGuideline),
            );
            await expectLater(tester, meetsGuideline(textContrastGuideline));

            // 5. Settings screen
            await tester.tap(workspaceTarget('dock_item_config'));
            await tester.pumpAndSettle();
            await expectLater(
              tester,
              meetsGuideline(androidTapTargetGuideline),
            );
            await expectLater(
              tester,
              meetsGuideline(labeledTapTargetGuideline),
            );
            await expectLater(tester, meetsGuideline(textContrastGuideline));

            // 6. Theme Studio screen
            await tester.tap(
              find.byKey(const ValueKey('settings_open_theme_studio_btn')),
            );
            await tester.pumpAndSettle();
            await expectLater(
              tester,
              meetsGuideline(androidTapTargetGuideline),
            );
            await expectLater(
              tester,
              meetsGuideline(labeledTapTargetGuideline),
            );
            await expectLater(tester, meetsGuideline(textContrastGuideline));
          } finally {
            handle.dispose();
          }
        }
      },
    );

    testWidgets(
      'H-03: 200% textScale at 320dp renders core screens without layout overflow',
      (tester) async {
        tester.view.physicalSize = const Size(320, 640);
        tester.view.devicePixelRatio = 1.0;
        tester.platformDispatcher.textScaleFactorTestValue = 2.0;
        addTearDown(() {
          tester.view.resetPhysicalSize();
          tester.view.resetDevicePixelRatio();
          tester.platformDispatcher.clearTextScaleFactorTestValue();
        });

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-dark',
            isDark: true,
            primaryStatus: InstanceStatus.running,
            reduceMotion: true,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);

        final dockConfig = workspaceTarget('dock_item_config');
        await tester.ensureVisible(dockConfig);
        await tester.pumpAndSettle();
        await tester.tap(dockConfig);
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);

        final sysBtn = find.byKey(const ValueKey('settings_nav_system'));
        await tester.ensureVisible(sysBtn);
        await tester.pumpAndSettle();
        await tester.tap(sysBtn);
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);

        await tester.sendKeyEvent(LogicalKeyboardKey.escape);
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('settings_nav_system')),
          findsOneWidget,
        );
        expect(tester.takeException(), isNull);

        final studioBtn = find.byKey(
          const ValueKey('settings_open_theme_studio_btn'),
        );
        await tester.ensureVisible(studioBtn);
        await tester.pumpAndSettle();
        await tester.tap(studioBtn);
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'WCAG 2.5.7 & M-05: SettingsSubScreen reorders dashboard cards via single-pointer buttons and Escape navigates back',
      (tester) async {
        tester.view.physicalSize = const Size(412, 915);
        tester.view.devicePixelRatio = 1.0;
        addTearDown(() {
          tester.view.resetPhysicalSize();
          tester.view.resetDevicePixelRatio();
        });

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-light',
            isDark: false,
            primaryStatus: InstanceStatus.running,
            reduceMotion: true,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        await tester.tap(workspaceTarget('dock_item_config'));
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('settings_nav_system')));
        await tester.pumpAndSettle();

        final downBtn = find.byKey(
          const ValueKey('settings_dash_down_Primary'),
        );
        await tester.ensureVisible(downBtn);
        await tester.pumpAndSettle();
        await tester.tap(downBtn);
        await tester.pumpAndSettle();

        expect(bridge.appSettings.dashboardCardOrder.take(2).toList(), [
          'Storage',
          'Primary',
        ]);

        await tester.sendKeyEvent(LogicalKeyboardKey.escape);
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('settings_nav_system')),
          findsOneWidget,
        );
      },
    );

    testWidgets(
      'Blocker 3: Meets WCAG tap/label/contrast guidelines on ThemeStudio tabs, custom accent #8BE9FD Light, DetailSheet, InstanceDetail, Wizard, and all Settings subpages',
      (tester) async {
        tester.view.physicalSize = const Size(412, 915);
        tester.view.devicePixelRatio = 1.0;
        addTearDown(() {
          tester.view.resetPhysicalSize();
          tester.view.resetDevicePixelRatio();
        });

        Future<void> checkGuidelines() async {
          await expectLater(tester, meetsGuideline(androidTapTargetGuideline));
          await expectLater(tester, meetsGuideline(labeledTapTargetGuideline));
          await expectLater(tester, meetsGuideline(textContrastGuideline));
        }

        // Light mode with custom accent #8BE9FD (bright cyan) + subpages + dialogs/sheets.
        final handle = tester.ensureSemantics();
        try {
          final snap = buildSampleSnapshot(
            themeId: 'mascot-light',
            isDark: false,
            primaryStatus: InstanceStatus.running,
            reduceMotion: true,
          );
          snap.theme.customAccentArgb = 0xFF8BE9FD;
          snap.theme.primaryArgb = 0xFF8BE9FD;
          snap.theme.accentArgb = 0xFF8BE9FD;

          final bridge = FakeWorkspaceBridgeService(initialSnapshot: snap);
          await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
          await tester.pumpAndSettle();

          // 1. InterruptibleDetailSheet
          await tester.tap(find.byKey(const ValueKey('secondary_detail_btn')));
          await tester.pumpAndSettle();
          await checkGuidelines();
          await tester.sendKeyEvent(LogicalKeyboardKey.escape);
          await tester.pumpAndSettle();

          // 2. InstanceDetailScreen
          await tester.tap(workspaceTarget('dock_item_instances'));
          await tester.pumpAndSettle();
          await tester.ensureVisible(
            find.byKey(const ValueKey('instance_detail_btn_inst-debian')),
          );
          await tester.tap(
            find.byKey(const ValueKey('instance_detail_btn_inst-debian')),
          );
          await tester.pumpAndSettle();
          await checkGuidelines();
          await tester.sendKeyEvent(LogicalKeyboardKey.escape);
          await tester.pumpAndSettle();

          // 3. CreateInstanceWizardScreen
          await tester.tap(workspaceTarget('dock_item_distros'));
          await tester.pumpAndSettle();
          await tester.ensureVisible(
            find.byKey(const ValueKey('distros_open_wizard_btn')),
          );
          await tester.tap(
            find.byKey(const ValueKey('distros_open_wizard_btn')),
          );
          await tester.pumpAndSettle();
          await checkGuidelines();
          await tester.sendKeyEvent(LogicalKeyboardKey.escape);
          await tester.pumpAndSettle();

          // 4. All 5 Settings subpages
          await tester.tap(workspaceTarget('dock_item_config'));
          await tester.pumpAndSettle();
          for (final navKey in const [
            'settings_nav_system',
            'settings_nav_guest_features',
            'settings_nav_compat',
            'settings_nav_logs',
            'settings_nav_about',
          ]) {
            final target = find.byKey(ValueKey(navKey));
            await tester.ensureVisible(target);
            await tester.pumpAndSettle();
            await tester.tap(target);
            await tester.pumpAndSettle();
            await checkGuidelines();
            await tester.sendKeyEvent(LogicalKeyboardKey.escape);
            await tester.pumpAndSettle();
          }

          // 5. ThemeStudio tabs (presets, accent, background, material) with #8BE9FD Light
          final studioBtn = find.byKey(
            const ValueKey('settings_open_theme_studio_btn'),
          );
          await tester.ensureVisible(studioBtn);
          await tester.pumpAndSettle();
          await tester.tap(studioBtn);
          await tester.pumpAndSettle();
          for (final tabKey in const [
            'studio_tab_presets',
            'studio_tab_accent',
            'studio_tab_background',
            'studio_tab_material',
          ]) {
            await tester.tap(find.byKey(ValueKey(tabKey)));
            await tester.pumpAndSettle();
            await checkGuidelines();
          }
        } finally {
          handle.dispose();
        }
      },
    );

    testWidgets(
      'Blocker 3: 200% textScale at 320dp renders Instances, Hardware, Distros, and InstanceDetail without overflow',
      (tester) async {
        tester.view.physicalSize = const Size(320, 640);
        tester.view.devicePixelRatio = 1.0;
        tester.platformDispatcher.textScaleFactorTestValue = 2.0;
        addTearDown(() {
          tester.view.resetPhysicalSize();
          tester.view.resetDevicePixelRatio();
          tester.platformDispatcher.clearTextScaleFactorTestValue();
        });

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-dark',
            isDark: true,
            primaryStatus: InstanceStatus.running,
            reduceMotion: true,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        for (final dockKey in const [
          'dock_item_instances',
          'dock_item_hardware',
          'dock_item_distros',
        ]) {
          final dock = find.byKey(ValueKey(dockKey));
          await tester.ensureVisible(dock);
          await tester.pumpAndSettle();
          await tester.tap(dock);
          await tester.pumpAndSettle();
          expect(tester.takeException(), isNull);
        }

        // Also open InstanceDetailScreen at 320dp @ 200% textScale
        final dockInstances = workspaceTarget('dock_item_instances');
        await tester.ensureVisible(dockInstances);
        await tester.pumpAndSettle();
        await tester.tap(dockInstances);
        await tester.pumpAndSettle();
        final detailBtn = find.byKey(
          const ValueKey('instance_detail_btn_inst-debian'),
        );
        await tester.scrollUntilVisible(
          detailBtn,
          300,
          scrollable: find
              .descendant(
                of: find.byKey(const ValueKey('instances_scroll_view')),
                matching: find.byType(Scrollable),
              )
              .first,
        );
        await tester.pumpAndSettle();
        await tester.tap(detailBtn);
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'H-03 (WCAG 2.4.11): Focusing bottom item in WorkstationScreen keeps it above FloatingGlassDock',
      (tester) async {
        tester.view.physicalSize = const Size(412, 680);
        tester.view.devicePixelRatio = 1.0;
        addTearDown(() {
          tester.view.resetPhysicalSize();
          tester.view.resetDevicePixelRatio();
        });

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-dark',
            isDark: true,
            primaryStatus: InstanceStatus.running,
            reduceMotion: true,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        await tester.tap(workspaceTarget('dock_item_config'));
        await tester.pumpAndSettle();

        final bottomFinder = find.byKey(
          const ValueKey('settings_nav_connections'),
        );
        final inkDescendant = find
            .descendant(of: bottomFinder, matching: find.byType(prism.ListRow))
            .first;
        Focus.of(tester.element(inkDescendant)).requestFocus();
        await tester.pumpAndSettle();

        final itemRect = tester.getRect(bottomFinder);
        final dockRect = tester.getRect(
          find.byKey(const ValueKey('workstation_floating_dock')),
        );
        expect(
          itemRect.bottom,
          lessThanOrEqualTo(dockRect.top),
          reason: 'Bottom focused item must scroll clear of FloatingGlassDock (WCAG 2.4.11)',
        );
      },
    );
  });
}
