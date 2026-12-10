import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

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
        await tester.tap(find.byKey(const ValueKey('dock_item_distros')));
        await tester.pumpAndSettle();
        final cachedFilter = find.byKey(
          const ValueKey('distros_filter_offline'),
        );
        final allFilter = find.byKey(const ValueKey('distros_filter_all'));
        await tester.ensureVisible(cachedFilter);
        await tester.tap(cachedFilter);
        await tester.pumpAndSettle();
        expect(
          tester.getSemantics(cachedFilter),
          isSemantics(isButton: true, hasSelectedState: true, isSelected: true),
        );
        expect(
          tester.getSemantics(allFilter),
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
      final tab = find.byKey(const ValueKey('dock_item_distros'));
      await tester.ensureVisible(tab);
      await tester.tap(tab);
      await tester.pumpAndSettle();
      expect(find.textContaining('已缓存 1 个'), findsOneWidget);
      expect(find.textContaining('离线就绪'), findsNothing);
      expect(find.textContaining('Alpine'), findsNothing);
      expect(find.byKey(const ValueKey('distro_install_debian')), findsNothing);
      final reason = find.descendant(
        of: find.byKey(const ValueKey('distro_card_debian')),
        matching: find.text(_CapabilityBridge.reason),
      );
      await tester.ensureVisible(reason);
      expect(
        tester.getSemantics(reason).label,
        contains(_CapabilityBridge.reason),
      );
      final start = find.byKey(const ValueKey('distros_open_wizard_btn'));
      await tester.ensureVisible(start);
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
      await tester.tap(find.byKey(const ValueKey('dock_item_distros')));
      await tester.pumpAndSettle();
      const loadError = '暂时无法读取发行版目录，请重新检查。';
      expect(find.text(loadError), findsOneWidget);
      await tester.tap(
        find.byKey(const ValueKey('distros_import_archive_btn')),
      );
      await tester.pumpAndSettle();
      expect(find.text('已打开实例归档选择器'), findsOneWidget);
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
      expect(find.text('已打开实例归档选择器'), findsOneWidget);
      for (final id in _RetryCatalogBridge.ids) {
        expect(find.byKey(ValueKey('distro_install_$id')), findsOneWidget);
      }
      final configure = find.byKey(const ValueKey('distros_open_wizard_btn'));
      await tester.ensureVisible(configure);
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
      await tester.tap(find.byKey(const ValueKey('dock_item_distros')));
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
      await tester.tap(find.byKey(const ValueKey('dock_item_distros')));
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

  testWidgets(
    'eligibility lost before handoff shows reason and never opens installer',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _CapabilityBridge();
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('dock_item_distros')));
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
