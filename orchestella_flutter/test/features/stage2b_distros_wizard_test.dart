import 'dart:async';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/distros/distro_collections.dart';

import '../../tool/generate_distro_collections.dart' as generator;
import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  test('collections describe the shipped IDs but cannot add engines or downloads', () {
    final compiled = generator.render(File(generator.input).readAsStringSync());
    expect(File(generator.output).readAsStringSync().replaceAll('\r\n', '\n'), compiled);
    const categories = distroCollections;
    expect(categories.groups.keys, unorderedEquals([..._catalogIds, 'alpine']));
    expect(categories.groups['arch'], DistroGroup.community);
    expect(categories.groups['rocky'], DistroGroup.compatibility);
    final items = _catalogMatrix(qemu: {'debian'}, qaReviewId: 'arch');
    final before = items.map((e) => e.encode()).toList();
    final ordered = categories.ordered(items);
    expect(ordered.map((e) => e.id).take(2), ['debian', 'arch']);
    expect(items.map((e) => e.encode()), before);
    expect(ordered, unorderedEquals(items));
    expect(ordered[1].supportsUml, isFalse);
    final fedora = items.firstWhere((e) => e.id == 'fedora');
    fedora.version = '43';
    fedora.umlCandidateVersion = '45';
    expect(categories.isRetired(fedora), isTrue);
    final copy = DistroCatalogEntryData.decode(fedora.encode());
    expect(copy.umlCandidateVersion, '45');
    expect(copy.supportsUml, isFalse);
    copy.version = '45';
    expect(categories.isRetired(copy), isFalse);
    copy.id = 'future';
    expect(categories.ordered([copy]), [copy]);
  });

  test('invalid collections cannot mix display policy with runtime grants', () {
    for (final source in [
      'groups: {primary: [arch], community: [arch], compatibility: []}\nretired: {}',
      'groups: {primary: [], community: [], compatibility: []}\nretired: {typo: 15.6}',
      'groups: {primary: [], community: [], compatibility: []}\nretired: {}\ncreatable: true',
    ]) {
      expect(() => generator.render(source), throwsFormatException);
    }
  });

  testWidgets('Ubuntu QA selection survives rotation without QEMU hints', (tester) async {
    await tester.binding.setSurfaceSize(const Size(412, 910));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = _UbuntuBridge();
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tester.tap(workspaceTarget('dock_item_distros'));
    await tester.pumpAndSettle();
    expect(find.text('Ubuntu 26.04.1 LTS (QA)'), findsOneWidget);
    expect(find.textContaining('(QA) 26.04.1'), findsNothing);
    await tester.tap(find.byKey(const ValueKey('distro_install_ubuntu-26.04')));
    await tester.pumpAndSettle();
    expect(find.textContaining('对应 QEMU'), findsNothing);
    for (final id in ['ubuntu', 'ubuntu-26.04']) {
      final choice = find.byKey(ValueKey('wizard_distro_$id'));
      await tester.ensureVisible(choice);
      await tester.pumpAndSettle();
      await tester.tap(choice);
      await tester.pumpAndSettle();
      expect(find.textContaining('arm64-root.tar.xz'),
          id == 'ubuntu' ? findsNothing : findsOneWidget);
      expect(bridge.nativeInstallRequests, isEmpty);
    }
    await tester.binding.setSurfaceSize(const Size(910, 412));
    await tester.pumpAndSettle();
    expect(find.textContaining('从官方源下载或导入'), findsOneWidget);
    expect(find.textContaining('(QA) 26.04.1'), findsNothing);
    await tester.tap(find.byKey(const ValueKey('wizard_native_install')));
    await tester.pumpAndSettle();
    expect(bridge.nativeInstallRequests.single.$2, 'ubuntu-26.04');
    expect(tester.takeException(), isNull);
  });

  testWidgets('catalog distinguishes a QA seed from a retired QEMU image', (tester) async {
    await tester.binding.setSurfaceSize(const Size(412, 910));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = _CommunityBridge();
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tester.tap(workspaceTarget('dock_item_distros'));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('distros_filter_community')));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('distro_card_debian')), findsNothing);
    expect(find.text('UML 45 · 仅限测试'), findsOneWidget);
    expect(find.textContaining('· QEMU 43'), findsOneWidget);
    expect(find.textContaining('QEMU 43 已停止维护'), findsOneWidget);
    expect(find.text('UML'), findsNothing);
    await tester.tap(find.byKey(const ValueKey('distro_install_fedora')));
    await tester.pumpAndSettle();
    expect(find.text('UML · 测试'), findsOneWidget);
    expect(find.textContaining('UML 45 仅供隔离测试'), findsOneWidget);
    expect(bridge.nativeInstallRequests, isEmpty);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'catalog lights count verified assets, wrap and never imply progress',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(320, 870));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      for (final (total, cached) in [(0, 0), (7, 0), (7, 7), (25, 4)]) {
        final bridge = _CountBridge(total, cached);
        await tester.pumpWidget(
          OrchestellaFlutterApp(key: UniqueKey(), bridgeService: bridge),
        );
        await tester.pumpAndSettle();
        await tester.tap(workspaceTarget('dock_item_distros'));
        await tester.pumpAndSettle();
        final dial = workspaceTarget('catalog_cache_dial');
        expect(tester.widget<InkWell>(dial).onTap != null, total > 0);
        expect(
          find.descendant(
            of: dial,
            matching: find.text(total == 0 ? '—' : '$cached / $total'),
          ),
          findsOneWidget,
        );
        Finder cell(int i) => workspaceTarget('catalog_image_$i');
        final accent = OpticalTheme.of(tester.element(dial)).telemetryGlow;
        for (var i = 0; i < total; i++) {
          final decoration =
              tester.widget<DecoratedBox>(cell(i)).decoration as BoxDecoration;
          expect(decoration.color == accent, i < cached);
          expect(tester.getSize(cell(i)), const Size.square(10));
        }
        expect(cell(total), findsNothing);
        if (total == 25) {
          expect(
            tester.getTopLeft(cell(24)).dy,
            greaterThan(tester.getTopLeft(cell(0)).dy),
          );
        }
        expect(tester.takeException(), isNull);
      }
    },
  );

  testWidgets(
    'offline filter, correct created identity, repeat same distro with a fresh request',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      );
      bridge.onNativeInstall = (request, distro) async {
        final old = bridge.currentSnapshot;
        final id = 'new-${bridge.nativeInstallRequests.length}';
        final instance = InstanceSummary(
          id: id,
          name: 'New',
          hostname: 'work',
          distroId: distro,
          status: InstanceStatus.stopped,
          engineId: 'qemu',
          engineLabel: 'QEMU',
          cpuCores: 2,
          ramMb: 2048,
          diskGb: 8,
          canOpenTerminal: false,
          canOpenDesktop: false,
          canLaunch: true,
          canStop: false,
        );
        bridge.pushHostSnapshot(
          copySnapshot(
            old,
            activeInstanceId: id,
            instances: [...old.instances, instance],
          ),
        );
        return CreateInstanceResultData(
          requestId: request,
          status: CommandStatus.completed,
          createdInstanceId: id,
          message: '已创建',
          retryable: false,
        );
      };
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      for (var i = 1; i <= 2; i++) {
        await tester.tap(workspaceTarget('dock_item_distros'));
        await tester.pumpAndSettle();
        final cachedFilter = find.byKey(
          const ValueKey('distros_filter_offline'),
        );

        await tester.ensureVisible(cachedFilter);
        await tester.tap(cachedFilter);
        await tester.pumpAndSettle();
        expect(
          find.semantics.byLabel('已缓存').evaluate().single,
          isSemantics(isButton: true, hasSelectedState: true, isSelected: true),
        );
        expect(
          find.semantics.byLabel('全部').evaluate().single,
          isSemantics(
            isButton: true,
            hasSelectedState: true,
            isSelected: false,
          ),
        );
        expect(find.byKey(const ValueKey('distro_card_arch')), findsNothing);
        final install = find.byKey(const ValueKey('distro_install_ubuntu'));
        await tester.ensureVisible(install);
        await tester.tap(install);
        await tester.pumpAndSettle();
        final launch = find.byKey(const ValueKey('wizard_native_install'));
        await tester.ensureVisible(launch);
        await tester.tap(launch);
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.activeInstanceId, 'new-$i');
        expect(
          find.byKey(const ValueKey('create_instance_wizard_screen')),
          findsNothing,
        );
        expect(bridge.nativeInstallRequests.last.$2, 'ubuntu');
      }
      expect(
        bridge.nativeInstallRequests.map((e) => e.$1).toSet(),
        hasLength(2),
      );
      expect(bridge.startInstanceCalls, isEmpty);
      expect(bridge.pickCustomRootfsCalls, 0);
      expect(bridge.createInstanceCalls, isEmpty);
    },
  );

  testWidgets(
    'cached image with missing runtime is informational, not a creation choice',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(320, 800));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      tester.platformDispatcher.textScaleFactorTestValue = 2;
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final bridge = _CapabilityBridge();
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      final tab = workspaceTarget('dock_item_distros');
      await tester.ensureVisible(tab);
      await tester.tap(tab);
      await tester.pumpAndSettle();
      expect(find.text('1 / 7'), findsOneWidget);
      expect(find.semantics.byValue('共 7 个官方镜像 · 已缓存 1 个'), findsOneWidget);
      expect(find.textContaining('离线就绪'), findsNothing);
      expect(find.textContaining('Alpine'), findsNothing);
      expect(find.byKey(const ValueKey('distro_install_debian')), findsNothing);
      final reason = find.descendant(
        of: find.byKey(const ValueKey('distro_card_debian')),
        matching: find.text(_CapabilityBridge.reason),
      );
      await tester.scrollUntilVisible(
        reason,
        320,
        scrollable: _catalogScroll(),
      );
      expect(find.byKey(const ValueKey('distro_install_debian')), findsNothing);
      expect(
        tester.getSemantics(reason).label,
        contains(_CapabilityBridge.reason),
      );
      final start = find.byKey(const ValueKey('distros_open_wizard_btn'));
      await tester.pumpAndSettle();
      await tester.scrollUntilVisible(
        start,
        -320,
        scrollable: _catalogScroll(),
      );
      await tester.pumpAndSettle();
      await tester.tap(start);
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('wizard_distro_debian')), findsNothing);
      expect(
        find.byKey(const ValueKey('wizard_distro_ubuntu')),
        findsOneWidget,
      );
      expect(bridge.nativeInstallRequests, isEmpty);
      expect(bridge.startInstanceCalls, isEmpty);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'catalog retry restores seven choices without clearing import feedback or accepting an older failure',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _RetryCatalogBridge();
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('dock_item_distros'));
      await tester.pumpAndSettle();
      const loadError = '暂时无法读取发行版目录，请重新检查。';
      expect(find.text(loadError), findsOneWidget);
      await tester.tap(
        find.byKey(const ValueKey('distros_import_archive_btn')),
      );
      await tester.pumpAndSettle();
      expect(find.textContaining('等待备份导入结果'), findsOneWidget);
      bridge.pushCommandEvent(
        CommandResult(
          requestId: 'distro:import_archive:${bridge.importArchiveCalls}',
          status: CommandStatus.completed,
          resultingVersion: bridge.currentSnapshot.version,
          message: '已成功导入实例：测试副本',
          retryable: false,
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('已成功导入实例：测试副本'), findsOneWidget);
      expect(find.text(loadError), findsOneWidget);

      // Two taps may reach the old button before the busy-state frame. The latest result wins.
      final retry = find.widgetWithText(OutlinedButton, '重新检查');
      await tester.ensureVisible(retry);
      await tester.tap(retry);
      await tester.tap(retry);
      await tester.pumpAndSettle();
      expect(bridge.reads, 3);
      expect(find.text(loadError), findsNothing);
      bridge.olderRetry.completeError(StateError('stale'));
      await tester.pumpAndSettle();
      expect(find.text(loadError), findsNothing);
      expect(find.text('已成功导入实例：测试副本'), findsOneWidget);
      for (final id in _RetryCatalogBridge.ids) {
        final install = find.byKey(ValueKey('distro_install_$id'));
        await tester.scrollUntilVisible(
          install,
          300,
          scrollable: _catalogScroll(),
        );
        expect(install, findsOneWidget);
      }
      final configure = find.byKey(const ValueKey('distros_open_wizard_btn'));
      await tester.pumpAndSettle();
      await tester.scrollUntilVisible(
        configure,
        -300,
        scrollable: _catalogScroll(),
      );
      await tester.pumpAndSettle();
      await tester.tap(configure);
      await tester.pumpAndSettle();
      for (final id in _RetryCatalogBridge.ids) {
        expect(find.byKey(ValueKey('wizard_distro_$id')), findsOneWidget);
      }
      expect(bridge.nativeInstallRequests, isEmpty);
      expect(bridge.startInstanceCalls, isEmpty);
    },
  );

  testWidgets(
    'all unavailable rows share one reason and no installation button',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _CapabilityBridge()..allowUbuntu = false;
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('dock_item_distros'));
      await tester.pumpAndSettle();
      expect(find.text(_CapabilityBridge.reason), findsOneWidget);
      expect(
        find.byKey(const ValueKey('distros_open_wizard_btn')),
        findsNothing,
      );
      for (final id in _catalogIds) {
        expect(find.byKey(ValueKey('distro_install_$id')), findsNothing);
      }
      expect(find.text('QEMU 配置'), findsNothing);
      expect(bridge.nativeInstallRequests, isEmpty);
    },
  );

  testWidgets(
    'isolated QA review-only candidate is not a recommended or runnable engine',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _CapabilityBridge()
        ..allowUbuntu = false
        ..qaReviewId = 'arch';
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('dock_item_distros'));
      await tester.pumpAndSettle();
      expect(find.text('QEMU 配置'), findsNothing);
      expect(find.text('UML 配置'), findsNothing);
      expect(find.textContaining('仅供原生向导核对'), findsOneWidget);
      for (final id in _catalogIds) {
        expect(
          find.byKey(ValueKey('distro_install_$id')),
          id == 'arch' ? findsOneWidget : findsNothing,
        );
      }
      final configure = find.byKey(const ValueKey('distro_install_arch'));
      await tester.ensureVisible(configure);
      await tester.tap(configure);
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('wizard_distro_arch')), findsOneWidget);
      expect(find.textContaining('仅供原生向导核对'), findsOneWidget);
      expect(bridge.nativeInstallRequests, isEmpty);
      expect(bridge.startInstanceCalls, isEmpty);
    },
  );

  for (final dimensions in [
    (const Size(360, 800), 1.0),
    (const Size(860, 390), 1.0),
    (const Size(320, 640), 2.0),
  ]) {
    testWidgets(
      'accordion keeps one selection and a reachable action at $dimensions',
      (tester) async {
        final (size, scale) = dimensions;
        await tester.binding.setSurfaceSize(size);
        addTearDown(() => tester.binding.setSurfaceSize(null));
        tester.platformDispatcher.textScaleFactorTestValue = scale;
        addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
        final bridge = _CommunityBridge();
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();
        final tab = workspaceTarget('dock_item_distros');
        await tester.ensureVisible(tab);
        await tester.tap(tab);
        await tester.pumpAndSettle();
        final start = find.byKey(const ValueKey('distros_open_wizard_btn'));
        await tester.ensureVisible(start);
        await tester.pumpAndSettle();
        await tester.tap(start);
        await tester.pumpAndSettle();
        final one = find.byKey(const ValueKey('wizard_distro_debian'));
        final other = find.byKey(const ValueKey('wizard_distro_fedora'));
        final summary = find.byKey(const ValueKey('wizard_selected_summary'));
        final next = find.byKey(const ValueKey('wizard_native_install'));
        expect(summary, findsOneWidget);
        expect(tester.getSize(one).height, greaterThanOrEqualTo(48));
        if (size.width > 740) {
          expect(
            tester.getCenter(other).dx,
            greaterThan(tester.getCenter(one).dx),
          );
        } else {
          expect(
            tester.getTopLeft(other).dy,
            greaterThan(tester.getTopLeft(one).dy),
          );
        }
        await tester.ensureVisible(one);
        await tester.tap(one);
        await tester.pumpAndSettle();
        expect(summary, findsNothing);
        expect(next.hitTestable(), findsOneWidget);
        await tester.ensureVisible(other);
        await tester.pumpAndSettle();
        await tester.tap(other);
        await tester.pumpAndSettle();
        expect(summary, findsOneWidget);
        expect(find.textContaining('UML 45 仅供隔离测试'), findsOneWidget);
        expect(find.textContaining('QEMU 43 已停止维护'), findsOneWidget);
        expect(next.hitTestable(), findsOneWidget);
        expect(bridge.nativeInstallRequests, isEmpty);
        expect(tester.takeException(), isNull);
      },
    );
  }

  testWidgets('a deep catalog choice opens with its card already on screen', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(343, 646));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    tester.platformDispatcher.textScaleFactorTestValue = 1.3;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    final bridge = _AllChoicesBridge();
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tester.tap(workspaceTarget('dock_item_distros'));
    await tester.pumpAndSettle();
    final install = find.byKey(const ValueKey('distro_install_rocky'));
    await tester.scrollUntilVisible(install, 260, scrollable: _catalogScroll());
    await tester.pumpAndSettle();
    await tester.tap(install);
    await tester.pumpAndSettle();
    expect(
      find.byKey(const ValueKey('wizard_distro_rocky')).hitTestable(),
      findsOneWidget,
    );
    expect(
      find.descendant(
        of: find.byKey(const ValueKey('wizard_selected_summary')),
        matching: find.text('rocky 1'),
      ),
      findsOneWidget,
    );
    expect(bridge.nativeInstallRequests, isEmpty);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'wizard describes only engines actually available for the selected distro',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(360, 800));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _UmlCatalogBridge();
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('dock_item_distros'));
      await tester.pumpAndSettle();
      final install = find.byKey(const ValueKey('distro_install_ubuntu'));
      await tester.ensureVisible(install);
      await tester.tap(install);
      await tester.pumpAndSettle();
      expect(find.textContaining('QEMU 或 UML 完整档'), findsOneWidget);
      await tester.tap(find.byKey(const ValueKey('wizard_distro_alpine')));
      await tester.pumpAndSettle();
      expect(find.textContaining('Alpine 使用 UML 快速档'), findsOneWidget);
      expect(find.textContaining('QEMU 或 UML 完整档'), findsNothing);
      expect(bridge.nativeInstallRequests, isEmpty);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'eligibility lost before handoff shows reason and never opens installer',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _CapabilityBridge();
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('dock_item_distros'));
      await tester.pumpAndSettle();
      final install = find.byKey(const ValueKey('distro_install_ubuntu'));
      await tester.ensureVisible(install);
      bridge.allowUbuntu = false;
      await tester.tap(install);
      await tester.pumpAndSettle();
      expect(find.textContaining(_CapabilityBridge.reason), findsWidgets);
      expect(find.byKey(const ValueKey('wizard_native_install')), findsNothing);
      expect(find.byKey(const ValueKey('wizard_distro_debian')), findsNothing);
      expect(bridge.nativeInstallRequests, isEmpty);
      expect(bridge.startInstanceCalls, isEmpty);
    },
  );
}

Finder _catalogScroll() => find
    .descendant(
      of: find.byKey(const ValueKey('distros_scroll_view')),
      matching: find.byType(Scrollable),
    )
    .first;

class _CountBridge extends FakeWorkspaceBridgeService {
  _CountBridge(this.count, this.cached)
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));
  final int count, cached;

  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() async => [
    for (var i = 0; i < count; i++)
      _catalogMatrix(qemu: {}).first
        ..id = 'image$i'
        ..localAssetReady = i < cached,
  ];
}

class _AllChoicesBridge extends _CapabilityBridge {
  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() async =>
      _catalogMatrix(qemu: _catalogIds.toSet());
}

class _RetryCatalogBridge extends FakeWorkspaceBridgeService {
  _RetryCatalogBridge()
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  static const ids = _catalogIds;
  final olderRetry = Completer<List<DistroCatalogEntryData>>();
  int reads = 0;

  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() async {
    reads++;
    if (reads == 1) throw StateError('initial');
    if (reads == 2) return olderRetry.future;
    return _catalogMatrix(qemu: ids.toSet());
  }
}

class _UmlCatalogBridge extends FakeWorkspaceBridgeService {
  _UmlCatalogBridge()
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() async => [
    _catalogMatrix(qemu: {'ubuntu'}).first..supportsUml = true,
    _catalogMatrix(qemu: {}).first
      ..id = 'alpine'
      ..displayName = 'Alpine'
      ..supportsUml = true
      ..creatable = true
      ..refusalReason = null,
  ];
}

class _UbuntuBridge extends _CapabilityBridge {
  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() async => [
    _catalogMatrix(qemu: {'ubuntu'}).first..version = '24.04',
    _catalogMatrix(qemu: {}, qaReviewId: 'ubuntu').first
      ..id = 'ubuntu-26.04'
      ..displayName = 'Ubuntu 26.04.1 LTS (QA)'
      ..version = '26.04.1'
      ..rootfsFileName = 'ubuntu-26.04-server-cloudimg-arm64-root.tar.xz'
      ..umlCandidateVersion = '26.04.1',
  ];
}

class _CommunityBridge extends _CapabilityBridge {
  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() async {
    final items = _catalogMatrix(qemu: {'debian', 'fedora'});
    items.firstWhere((e) => e.id == 'fedora')
      ..version = '43'
      ..umlCandidateVersion = '45';
    return items;
  }
}

class _CapabilityBridge extends FakeWorkspaceBridgeService {
  _CapabilityBridge()
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  static const reason = '当前安装包缺少 QEMU 组件。请使用包含完整组件的版本。';
  bool allowUbuntu = true;
  String? qaReviewId;

  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() async =>
      _catalogMatrix(
        qemu: allowUbuntu ? {'ubuntu'} : {},
        qaReviewId: qaReviewId,
      );
}

// Real registry IDs; cache, packaged components and QA eligibility are all synthetic.
const _catalogIds = [
  'ubuntu',
  'debian',
  'fedora',
  'arch',
  'opensuse',
  'almalinux',
  'rocky',
];

List<DistroCatalogEntryData> _catalogMatrix({
  required Set<String> qemu,
  String? qaReviewId,
}) => [
  for (final id in _catalogIds)
    DistroCatalogEntryData(
      id: id,
      displayName: id,
      version: '1',
      architecture: 'arm64',
      category: 'server_lts',
      rootfsFileName: '$id.tar',
      rootfsSizeBytes: 16,
      sha256Prefix: '12345678',
      supportsUml: false,
      supportsQemu: qemu.contains(id),
      recommendedEngine: '',
      localAssetReady: id == 'debian',
      localAssetSummary: id == qaReviewId
          ? '仅供原生向导核对 UML 配置。'
          : (id == 'debian' ? '镜像已校验。' : '尚无匹配缓存。'),
      creatable: qemu.contains(id) || id == qaReviewId,
      refusalReason: qemu.contains(id) || id == qaReviewId
          ? null
          : _CapabilityBridge.reason,
    ),
];
