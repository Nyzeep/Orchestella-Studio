import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';
import 'package:orchestella_flutter/ui/core/overlays/optical_overlays.dart';
import 'package:orchestella_flutter/ui/features/shared/backup_banner.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

const picker = '已打开系统文档选择器导出冷备份';
const importing = '已打开实例归档选择器';
const exported = '实例冷备份导出成功';

CommandResult result(
  String id,
  CommandStatus status,
  String message, [
  String? error,
]) => CommandResult(
  requestId: id,
  status: status,
  message: message,
  errorCode: error,
  resultingVersion: 1,
  retryable: false,
);

class _Bridge extends FakeWorkspaceBridgeService {
  _Bridge()
    : super(
        initialSnapshot: buildSampleSnapshot(
          primaryStatus: InstanceStatus.stopped,
          reduceMotion: true,
        ),
      );

  String? exportId;
  String get importId => 'distro:import_archive:$importArchiveCalls';
  Completer<CommandResult>? reply;
  bool disconnected = false;

  @override
  Future<WorkspaceSnapshot> refreshWorkspace() async {
    if (disconnected) throw StateError('disconnected');
    return super.refreshWorkspace();
  }

  @override
  Future<CommandResult> exportInstanceBackup(CommandRequest request) async {
    exportBackupCalls.add(request.instanceId);
    exportId = request.requestId;
    return reply?.future ?? result(exportId!, CommandStatus.accepted, picker);
  }

  @override
  Future<CommandResult> importInstanceArchive() async {
    importArchiveCalls++;
    return reply?.future ?? result(importId, CommandStatus.accepted, importing);
  }
}

Finder key(String id) => workspaceTarget(id);

Future<void> tap(WidgetTester t, String id) async {
  final item = key(id);
  await t.ensureVisible(item);
  await t.pumpAndSettle();
  await t.tap(item);
  await t.pumpAndSettle();
}

Future<_Bridge> _show(WidgetTester t, String tab) async {
  await t.binding.setSurfaceSize(const Size(412, 892));
  addTearDown(() => t.binding.setSurfaceSize(null));
  final bridge = _Bridge();
  await t.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
  await t.pumpAndSettle();
  await tap(t, 'dock_item_$tab');
  return bridge;
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets('detail replaces picker with persistent matching ZIP result', (
    t,
  ) async {
    final bridge = await _show(t, 'instances');
    await tap(t, 'instance_detail_btn_inst-debian');
    await tap(t, 'detail_backup_btn');
    expect(find.text(exported), findsNothing);
    bridge.pushCommandEvent(
      result(bridge.exportId!, CommandStatus.completed, exported),
    );
    await t.pumpAndSettle();
    await t.pump(const Duration(seconds: 120));
    expect(find.text(picker), findsNothing);
    expect(find.textContaining(exported), findsOneWidget);
    expect(bridge.exportBackupCalls, ['inst-debian']);
  });

  testWidgets('catalog replaces import picker even after selection changes', (
    t,
  ) async {
    final bridge = await _show(t, 'distros');
    await tap(t, 'distros_import_archive_btn');
    bridge.pushHostSnapshot(
      copySnapshot(bridge.currentSnapshot, activeInstanceId: 'inst-debian'),
    );
    bridge.pushCommandEvent(
      result(bridge.importId, CommandStatus.completed, '已成功导入实例：副本'),
    );
    await t.pumpAndSettle();
    expect(find.text(importing), findsNothing);
    expect(find.textContaining('已成功导入实例：副本'), findsOneWidget);
  });

  test('an unrelated backup cannot settle a pending start', () async {
    final bridge = _Bridge();
    final repo = WorkspaceRepository(bridge: bridge);
    addTearDown(repo.dispose);
    await repo.initialize();
    bridge.nextStartResult = result('start', CommandStatus.accepted, '正在启动');
    await repo.startInstance('inst-ubuntu');
    expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);
    bridge.pushCommandEvent(
      result('export:inst-debian', CommandStatus.completed, exported),
    );
    expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);
    expect(repo.commandFeedback.message, isNot(exported));
  });

  testWidgets('task center resumes a cold export without opening a second picker', (t) async {
    final bridge = await _show(t, 'instances');
    await tap(t, 'instance_detail_btn_inst-debian');
    await tap(t, 'detail_backup_btn');
    final id = bridge.exportId!;
    await tap(t, 'instance_detail_back_btn');
    await tap(t, 'dock_item_workstation');
    bridge.pushCommandEvent(result(id, CommandStatus.accepted, 'EXPORT_WRITING'));
    await t.pumpAndSettle();
    await tap(t, 'workspace_tasks');
    expect(find.textContaining('正在导出冷备份'), findsOneWidget);
    expect(find.text('Debian 12 Bookworm'), findsOneWidget);
    await tap(t, 'tasks_back');
    bridge.pushCommandEvent(result(id, CommandStatus.completed, exported));
    await t.pumpAndSettle();
    expect(find.text(exported), findsNothing);
    await tap(t, 'workspace_tasks');
    expect(find.text(exported), findsOneWidget);
    expect(bridge.exportBackupCalls, ['inst-debian']);
  });

  testWidgets('late result cannot attach to a new detail page or to home', (
    t,
  ) async {
    final bridge = await _show(t, 'instances');
    await tap(t, 'instance_detail_btn_inst-debian');
    await tap(t, 'detail_backup_btn');
    await tap(t, 'detail_backup_btn');
    expect(bridge.exportBackupCalls, ['inst-debian']);
    await tap(t, 'instance_detail_back_btn');
    await tap(t, 'instance_detail_btn_inst-ubuntu');
    bridge.pushCommandEvent(
      result(bridge.exportId!, CommandStatus.completed, exported),
    );
    await t.pumpAndSettle();
    expect(find.textContaining(exported), findsNothing);
    await tap(t, 'instance_detail_back_btn');
    await tap(t, 'dock_item_workstation');
    expect(find.textContaining(exported), findsNothing);
  });

  testWidgets(
    'list export cancellation is neutral and retries reject the previous receipt',
    (t) async {
      final bridge = await _show(t, 'instances');
      Future<void> launch() async {
        await tap(t, 'instance_more_inst-debian');
        await tap(t, 'menu_action_backup');
      }

      await launch();
      final old = bridge.exportId!;
      bridge.pushCommandEvent(
        result(old, CommandStatus.rejected, '已取消导出实例备份', 'EXPORT_CANCELLED'),
      );
      await t.pumpAndSettle();
      expect(find.textContaining('已取消导出实例备份'), findsOneWidget);
      expect(find.byType(OpticalErrorBanner), findsNothing);
      await launch();
      expect(bridge.exportId, isNot(old));
      bridge.pushCommandEvent(result(old, CommandStatus.completed, '旧备份'));
      bridge.pushCommandEvent(
        result('export:inst-ubuntu', CommandStatus.failed, '其他实例'),
      );
      await t.pumpAndSettle();
      expect(find.textContaining('等待备份导出结果'), findsOneWidget);
      expect(find.textContaining('已取消导出实例备份'), findsNothing);
      bridge.pushCommandEvent(
        result(
          bridge.exportId!,
          CommandStatus.failed,
          '目标空间不足',
          'EXPORT_FAILED',
        ),
      );
      await t.pumpAndSettle();
      expect(find.textContaining('目标空间不足'), findsOneWidget);
      expect(find.byType(OpticalErrorBanner), findsOneWidget);
      expect(find.textContaining('等待备份导出结果'), findsNothing);
    },
  );

  testWidgets(
    'settings decline repeated submissions and do not relabel an old export',
    (t) async {
      final bridge = await _show(t, 'config');
      await tap(t, 'settings_backup_export_btn');
      await tap(t, 'settings_backup_import_btn');
      expect(bridge.importArchiveCalls, 0);
      expect(bridge.exportBackupCalls, ['inst-ubuntu']);
      bridge.pushHostSnapshot(
        copySnapshot(bridge.currentSnapshot, activeInstanceId: 'inst-debian'),
      );
      bridge.pushCommandEvent(
        result(bridge.exportId!, CommandStatus.completed, exported),
      );
      await t.pumpAndSettle();
      expect(find.textContaining(exported), findsNothing);
      await tap(t, 'settings_backup_import_btn');
      bridge.pushCommandEvent(
        result(
          bridge.importId,
          CommandStatus.failed,
          '备份格式错误',
          'IMPORT_FAILED',
        ),
      );
      await t.pumpAndSettle();
      expect(find.text('备份格式错误'), findsOneWidget);
      await tap(t, 'settings_backup_import_btn');
      bridge.pushCommandEvent(
        result(
          bridge.importId,
          CommandStatus.rejected,
          '已取消重复导入',
          'IMPORT_CANCELLED',
        ),
      );
      await t.pumpAndSettle();
      expect(find.text('备份格式错误'), findsNothing);
      expect(find.text('已取消重复导入'), findsOneWidget);
      expect(find.byType(OpticalErrorBanner), findsNothing);
    },
  );

  testWidgets(
    'terminal before receipt wins and unrelated events stay isolated',
    (t) async {
      final bridge = await _show(t, 'distros');
      bridge.reply = Completer<CommandResult>();
      await tap(t, 'distros_import_archive_btn');
      await tap(t, 'distros_import_archive_btn');
      expect(bridge.importArchiveCalls, 1);
      bridge.pushCommandEvent(
        result('distro:import_archive:old', CommandStatus.completed, '较旧结果'),
      );
      bridge.pushCommandEvent(
        result(
          bridge.importId,
          CommandStatus.rejected,
          '已取消导入实例备份',
          'IMPORT_CANCELLED',
        ),
      );
      bridge.pushCommandEvent(
        result(bridge.importId, CommandStatus.completed, '重复结果'),
      );
      bridge.reply!.complete(
        result(bridge.importId, CommandStatus.accepted, importing),
      );
      await t.pumpAndSettle();
      expect(find.text('已取消导入实例备份'), findsOneWidget);
      bridge.pushCommandEvent(
        result(bridge.importId, CommandStatus.completed, '重复结果'),
      );
      await t.pumpAndSettle();
      expect(find.text('已取消导入实例备份'), findsOneWidget);
      expect(find.text('较旧结果'), findsNothing);
      expect(find.text('重复结果'), findsNothing);
      expect(find.text(importing), findsNothing);
    },
  );

  test(
    'unknown receipt is not success and late callbacks cannot reopen it',
    () async {
      final bridge = _Bridge();
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();
      bridge.reply = Completer<CommandResult>()
        ..complete(result('unrelated', CommandStatus.accepted, '已受理'));
      await repo.exportInstanceBackup('inst-debian');
      expect(repo.backups.value!.result!.errorCode, 'ARCHIVE_UNKNOWN');
      bridge.pushCommandEvent(
        result(bridge.exportId!, CommandStatus.completed, exported),
      );
      expect(repo.backups.value!.result!.errorCode, 'ARCHIVE_UNKNOWN');
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.idle);
      for (final status in [CommandStatus.rejected, CommandStatus.failed]) {
        bridge.reply = Completer<CommandResult>()
          ..complete(result('different', status, '旧请求', 'EXPORT_CANCELLED'));
        await repo.exportInstanceBackup('inst-debian');
        expect(repo.backups.value!.result!.errorCode, 'ARCHIVE_UNKNOWN');
      }
    },
  );

  test(
    'disconnect is unknown until the matching late event, without retry',
    () async {
      final bridge = _Bridge();
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();
      await repo.importInstanceArchive();
      bridge.disconnected = true;
      await repo.refresh();
      expect(repo.backups.busy, isFalse);
      expect(repo.backups.value!.result!.errorCode, 'ARCHIVE_UNKNOWN');
      bridge.pushCommandEvent(
        result('distro:import_archive:old', CommandStatus.completed, '错误目标'),
      );
      expect(repo.backups.value!.result!.errorCode, 'ARCHIVE_UNKNOWN');
      bridge.pushCommandEvent(
        result(bridge.importId, CommandStatus.completed, '导入成功'),
      );
      expect(repo.backups.value!.result!.message, '导入成功');
      expect(bridge.importArchiveCalls, 1);
    },
  );

  test('export before reply stays with its requester even across a repeated launch', () async {
    final bridge = _Bridge()..reply = Completer<CommandResult>();
    final repo = WorkspaceRepository(bridge: bridge);
    addTearDown(repo.dispose);
    await repo.initialize();
    final owner = Object();
    final first = repo.exportInstanceBackup('inst-debian', owner: owner);
    final duplicate = await repo.importInstanceArchive(owner: Object());
    expect(duplicate.errorCode, 'ARCHIVE_BUSY');
    expect(bridge.importArchiveCalls, 0);
    final id = bridge.exportId!;
    bridge.pushCommandEvent(result(id, CommandStatus.completed, exported));
    bridge.pushCommandEvent(
      result('distro:import_archive:other', CommandStatus.failed, '导入错误'),
    );
    expect(repo.backups.busy, isTrue);
    bridge.reply!.complete(result(id, CommandStatus.accepted, picker));
    await first;
    expect(repo.backups.value!.owner, same(owner));
    expect(repo.backups.value!.instanceId, 'inst-debian');
    expect(repo.backups.value!.result!.message, exported);
    expect(repo.backups.busy, isFalse);
  });

  test('broken transport and mismatched success remain unconfirmed; dispose ignores late reply', () async {
    final bridge = _Bridge();
    final repo = WorkspaceRepository(bridge: bridge);
    await repo.initialize();
    bridge.reply = Completer<CommandResult>();
    final request = repo.importInstanceArchive();
    bridge.reply!.completeError(StateError('no reply'));
    await request;
    expect(repo.backups.value!.result!.errorCode, 'ARCHIVE_UNKNOWN');
    bridge.reply = Completer<CommandResult>()
      ..complete(result('wrong', CommandStatus.completed, exported));
    await repo.exportInstanceBackup('inst-debian');
    expect(repo.backups.value!.result!.errorCode, 'ARCHIVE_UNKNOWN');
    bridge.reply = Completer<CommandResult>();
    final last = repo.importInstanceArchive();
    repo.dispose();
    bridge.reply!.complete(
      result(bridge.importId, CommandStatus.accepted, importing),
    );
    await last;
    bridge.pushCommandEvent(
      result(bridge.importId, CommandStatus.completed, '已结束'),
    );
  });

  test('progress is nonterminal and cannot migrate between archive receipts', () async {
    final bridge = _Bridge();
    final repo = WorkspaceRepository(bridge: bridge);
    addTearDown(repo.dispose);
    await repo.initialize();
    await repo.importInstanceArchive();
    final id = bridge.importId;
    void progress(String key, String step) =>
        bridge.pushCommandEvent(result(key, CommandStatus.accepted, step));
    progress('$id-old', 'IMPORT_INSPECT');
    progress(id, 'EXPORT_WRITING');
    expect(repo.backups.value!.progress, isNull);
    progress(id, 'IMPORT_INSPECT');
    expect(repo.backups.value!.progress, contains('核验备份'));
    progress(id, 'IMPORT_WRITING');
    progress(id, 'private/provider');
    expect(repo.backups.value!.progress, contains('校验新实例'));
    expect(repo.backups.busy, isTrue);
    bridge.pushCommandEvent(result(id, CommandStatus.completed, '导入成功'));
    progress(id, 'IMPORT_INSPECT');
    expect(repo.backups.value!.progress, isNull);
    expect(repo.backups.busy, isFalse);
  });

  test('sanitizeBackupBannerMessage maps raw English exceptions and strips URIs', () {
    final samples = <String, String>{
      'Archive is truncated (too small to be a ZIP)': 'ARCHIVE_TRUNCATED',
      'Archive is not a valid ZIP (missing EOCD)': 'ARCHIVE_NOT_ZIP',
      'corrupt ZIP local header for metadata': 'ARCHIVE_HEADER_CORRUPT',
      'unsupported ZIP compression method for metadata: 93':
          'ARCHIVE_UNSUPPORTED_METHOD',
      'unexpected EOF reading ZIP archive': 'ARCHIVE_EOF',
      'archive root-volume checksum mismatch': 'ARCHIVE_CHECKSUM_MISMATCH',
      'Archive is missing root-volume.raw': 'ARCHIVE_MISSING_ENTRY',
      'insufficient disk space for archive import: usable=10':
          'ARCHIVE_SPACE_FULL',
      'Permission Denial reading content://com.example/doc/1':
          'SAF_READ_PERMISSION_DENIED',
      'Failed to open input stream for SAF URI: content://com.example/doc/2':
          'SAF_READ_OPEN_FAILED',
      'Some unexpected English failure at /data/user/0/pkg/file':
          'IMPORT_HOST_ERROR',
    };
    final cjk = RegExp(r'[\u4e00-\u9fff]');
    for (final entry in samples.entries) {
      final rendered = sanitizeBackupBannerMessage(
        entry.key,
        isImport: true,
        cancelled: false,
        failed: true,
      );
      expect(cjk.hasMatch(rendered), isTrue, reason: rendered);
      expect(rendered, contains(entry.value));
      expect(rendered, isNot(contains('content://')));
      expect(rendered, isNot(contains('/data/')));
      expect(rendered, isNot(contains('missing EOCD')));
      expect(rendered, isNot(contains('unexpected English')));
    }

    final exportRunning = sanitizeBackupBannerMessage(
      'cannot export a RUNNING instance',
      isImport: false,
      cancelled: false,
      failed: true,
    );
    expect(exportRunning, contains('EXPORT_INSTANCE_RUNNING'));
    expect(exportRunning, contains('完全关机'));

    final mixedWithUri = sanitizeBackupBannerMessage(
      '无法打开 content://com.example/doc/3',
      isImport: true,
      cancelled: false,
      failed: true,
    );
    expect(mixedWithUri, contains('[文件位置]'));
    expect(mixedWithUri, isNot(contains('content://')));

    final normalChinese = sanitizeBackupBannerMessage(
      '实例冷备份导出成功',
      isImport: false,
      cancelled: false,
      failed: false,
    );
    expect(normalChinese, '实例冷备份导出成功');
  });

  testWidgets('BackupBanner never leaks raw English ZIP or SAF errors in UI', (
    t,
  ) async {
    final bridge = await _show(t, 'distros');
    await tap(t, 'distros_import_archive_btn');
    bridge.pushCommandEvent(
      result(
        bridge.importId,
        CommandStatus.failed,
        'Archive is not a valid ZIP (missing EOCD)',
        'IMPORT_FAILED',
      ),
    );
    await t.pumpAndSettle();
    expect(find.byType(OpticalErrorBanner), findsOneWidget);
    expect(find.textContaining('ARCHIVE_NOT_ZIP'), findsOneWidget);
    expect(find.textContaining('missing EOCD'), findsNothing);
    expect(find.textContaining('Archive is not'), findsNothing);

    await tap(t, 'distros_import_archive_btn');
    bridge.pushCommandEvent(
      result(
        bridge.importId,
        CommandStatus.failed,
        'Failed to open input stream for SAF URI: content://com.android/doc/7',
        'IMPORT_FAILED',
      ),
    );
    await t.pumpAndSettle();
    expect(find.textContaining('SAF_READ_OPEN_FAILED'), findsOneWidget);
    expect(find.textContaining('content://'), findsNothing);
    expect(find.textContaining('SAF URI'), findsNothing);
  });

  testWidgets(
    'untrusted mixed-language names cannot turn errors into cancellation',
    (t) async {
      final bridge = await _show(t, 'distros');
      for (final entry in {
        'unsafe archive entry name: ../中 archive import cancelled.zip':
            'ARCHIVE_ENTRY_UNSAFE',
        '错 IOException: provider stopped while copying private notes.zip':
            'IMPORT_HOST_ERROR',
        '不明错误，archive import cancelled': 'IMPORT_HOST_ERROR',
        '导入失败：/opt/private notes.zip': 'IMPORT_HOST_ERROR',
        '读取失败：秘密文件.zip': 'IMPORT_HOST_ERROR',
        '无法读取备份，文件已损坏（错误码：ARCHIVE_CORRUPT_ZIP）': 'ARCHIVE_CORRUPT_ZIP',
      }.entries) {
        await tap(t, 'distros_import_archive_btn');
        bridge.pushCommandEvent(
          result(
            bridge.importId,
            CommandStatus.failed,
            entry.key,
            'IMPORT_FAILED',
          ),
        );
        await t.pumpAndSettle();
        expect(find.byType(OpticalErrorBanner), findsOneWidget);
        expect(find.textContaining(entry.value), findsOneWidget);
        for (final token in ['已取消', 'cancelled', 'private', '.zip', '秘密文件']) {
          expect(find.textContaining(token), findsNothing);
        }
      }
    },
  );

  test('backup fallback follows receipt status and keeps supported host terminology', () {
    String render(String input, {bool cancelled = false, bool failed = true}) =>
        sanitizeBackupBannerMessage(
          input,
          isImport: true,
          cancelled: cancelled,
          failed: failed,
        );
    expect(render('archive import cancelled'), contains('IMPORT_HOST_ERROR'));
    expect(
      render('private file', cancelled: true, failed: false),
      contains('已取消'),
    );
    expect(render('Exception: private.zip', failed: false), '备份导入完成');
    for (final text in [
      '没有匹配的 QEMU 镜像，请保留原 UML 策略（错误码：ARCHIVE_MIGRATION_NO_QEMU）',
      '所选文件不是有效的 ZIP 备份归档，请重新选择（错误码：ARCHIVE_NOT_ZIP）',
      '请先核对 SHA-256（错误码：ARCHIVE_POLICY_VOLUME_FORMAT_CONFLICT）',
      '尚未确认备份结果，请先核对，勿重复操作。',
      '需要 4 GiB 空间，可用 512 MiB，请清理后重试。',
      '可用存储空间不足，当前可用1023 KiB 1023 字节，导入前至少需预留64 MiB，请清理手机存储空间后重新导入（错误码：ARCHIVE_SPACE_FULL）',
      'Debian 13 的 ARM64 备份需要 ext4 卷（错误码：ARCHIVE_POLICY_REFUSED）',
      'Kali 备份中的 code-server 配置不是 UTF-8，请重新导出。',
    ]) {
      expect(render(text), text);
    }
    for (final text in [
      '读取失败，密码为 123456',
      '读取失败，口令为测试文本',
      '验证码为 6 个字符',
      '校验失败，令牌：1234',
      '导入失败，电话 12345678901',
      '无法读取：/data/user/0/私密.txt',
      '备份中包含 ext4.secret',
      '请检查 192.0.2.1',
      '请检查文件（错误码：ARCHIVE_MY_PRIVATE_KEY）',
    ]) {
      expect(render(text), contains('IMPORT_HOST_ERROR'), reason: text);
    }
  });
}
