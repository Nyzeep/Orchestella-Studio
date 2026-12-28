import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';
import 'package:orchestella_flutter/data/services/workspace_bridge_service.dart';

import '../helpers/fake_workspace_bridge.dart';

class _FailingHost extends OrchestellaHostApi {
  @override
  Future<CommandResult> importInstanceArchive() async {
    throw PlatformException(
      code: 'IMPORT_CANCELLED',
      message: 'private.zip',
      details: 'content://example/1',
    );
  }
}

class _RouteFeedbackBridge extends FakeWorkspaceBridgeService {
  _RouteFeedbackBridge()
    : super(
        initialSnapshot: buildSampleSnapshot(
          primaryStatus: InstanceStatus.stopped,
        ),
      );
  CommandStatus routeStatus = CommandStatus.failed;

  @override
  Future<CommandResult> openLegacyRoute(String routeKey) async => CommandResult(
    requestId: 'route:$routeKey',
    status: routeStatus,
    resultingVersion: 1,
    errorCode: 'ROUTE_ERROR',
    message: 'host message for $routeKey',
    retryable: false,
  );
}

void main() {
  group('WorkspaceRepository Pigeon bridge contract', () {
    test('unclaimed stop failures are bounded and consumed once', () async {
      final bridge = FakeWorkspaceBridgeService();
      final repo = WorkspaceRepository(bridge: bridge);
      await repo.initialize();
      for (var i = 0; i < 65; i++) {
        bridge.pushCommandEvent(
          CommandResult(
            requestId: 'stop-$i',
            status: CommandStatus.failed,
            resultingVersion: 1,
            errorCode: 'STOP_FAILED',
            message: '停止未确认 $i',
            retryable: false,
          ),
        );
      }
      expect(repo.takeStopFailure('stop-0'), isNull);
      expect(repo.takeStopFailure('stop-1'), '停止未确认 1');
      expect(repo.takeStopFailure('stop-1'), isNull);
      expect(repo.takeStopFailure('stop-64'), '停止未确认 64');
      repo.dispose();
      expect(repo.takeStopFailure('stop-2'), isNull);
    });

    test('transport exceptions never masquerade as archive receipts', () async {
      final bridge = PigeonWorkspaceBridgeService(hostApi: _FailingHost());
      final result = await bridge.importInstanceArchive();
      expect(result.errorCode, 'BRIDGE_DISCONNECTED');
      expect(result.message, isNot(contains('private.zip')));
      expect(result.message, isNot(contains('content://')));
      expect(
        workspaceFailureMessage('读取失败', TimeoutException('private.zip')),
        contains('BRIDGE_TIMEOUT'),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      final reply = await repo.importInstanceArchive();
      expect(reply.errorCode, 'ARCHIVE_UNKNOWN');
      expect(reply.retryable, isFalse);
    });

    test('detail route preserves pending workstation feedback; other route errors still publish', () async {
      final bridge = _RouteFeedbackBridge();
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();
      await repo.startInstance('inst-ubuntu');
      final pending = repo.commandFeedback;
      expect(pending.phase, CommandFeedbackPhase.pending);
      for (final status in [
        CommandStatus.failed,
        CommandStatus.rejected,
        CommandStatus.completed,
      ]) {
        bridge.routeStatus = status;
        final result = await repo.openLegacyRoute(
          'instance_detail:inst-debian',
        );
        expect(result.status, status);
        expect(repo.commandFeedback, same(pending));
      }
      bridge.routeStatus = CommandStatus.failed;
      await repo.openLegacyRoute('config');
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.failure);
      expect(repo.commandFeedback.message, 'host message for config');
    });

    test('drops stale snapshots with lower monotonic version', () async {
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(version: 10),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      await repo.initialize();
      expect(repo.snapshot?.version, 10);

      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 8, activeInstanceId: 'inst-debian'),
      );
      expect(repo.snapshot?.version, 10);
      expect(repo.snapshot?.activeInstanceId, 'inst-ubuntu');

      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 11, activeInstanceId: 'inst-debian'),
      );
      expect(repo.snapshot?.version, 11);
      expect(repo.snapshot?.activeInstanceId, 'inst-debian');
      repo.dispose();
    });

    test(
      'start request accepted never optimistically marks instance as running',
      () async {
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
          ),
        );
        final repo = WorkspaceRepository(bridge: bridge);
        await repo.initialize();

        final result = await repo.startInstance('inst-ubuntu');
        expect(result.status, CommandStatus.accepted);
        expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);
        // Host moved to preparing, NOT running!
        expect(repo.snapshot!.instances.first.status, InstanceStatus.preparing);
        repo.dispose();
      },
    );

    test(
      'rapid double taps are deduplicated while command is in flight',
      () async {
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
          ),
        );
        final completer = Completer<CommandResult>();
        bridge.startCompleter = completer;

        final repo = WorkspaceRepository(bridge: bridge);
        await repo.initialize();

        final firstFuture = repo.startInstance('inst-ubuntu');
        final secondResult = await repo.startInstance('inst-ubuntu');

        expect(secondResult.status, CommandStatus.deduplicated);
        expect(secondResult.errorCode, 'COMMAND_IN_FLIGHT');
        expect(bridge.startInstanceCalls.length, 1);

        completer.complete(
          CommandResult(
            requestId: 'req-1',
            status: CommandStatus.accepted,
            resultingVersion: 2,
            retryable: false,
          ),
        );
        final firstResult = await firstFuture;
        expect(firstResult.status, CommandStatus.accepted);
        repo.dispose();
      },
    );

    test(
      'handles bridge disconnect honestly and recovers on refresh',
      () async {
        final bridge = FakeWorkspaceBridgeService()..failNextSnapshot = true;
        final repo = WorkspaceRepository(bridge: bridge);
        await repo.initialize();

        expect(repo.bridgeDisconnected, isTrue);
        expect(repo.connectionError, isNotNull);

        await repo.refresh();
        expect(repo.bridgeDisconnected, isFalse);
        expect(repo.snapshot?.activeInstanceId, 'inst-ubuntu');
        repo.dispose();
      },
    );

    test(
      'theme JSON export/import roundtrip forwards to Android ThemeStore',
      () async {
        final bridge = FakeWorkspaceBridgeService();
        final repo = WorkspaceRepository(bridge: bridge);
        await repo.initialize();

        final exported = await repo.exportThemeJson();
        expect(exported.schemaVersion, 1);
        expect(exported.jsonPayload, contains('schemaVersion'));

        final badImport = await repo.importThemeJson('{"invalid":true}');
        expect(badImport.applied, isFalse);
        expect(badImport.errorCode, 'INVALID_SCHEMA');

        final okImport = await repo.importThemeJson(exported.jsonPayload);
        expect(okImport.applied, isTrue);
        expect(okImport.restoredKeyCount, greaterThan(0));
        repo.dispose();
      },
    );

    test('pending start feedback settles to success on running snapshot and failure on error snapshot', () async {
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          version: 5,
          primaryStatus: InstanceStatus.stopped,
        ),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      await repo.initialize();

      await repo.startInstance('inst-ubuntu');
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);

      // Host confirms instance is now genuinely running -> feedback settles to success
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 7, primaryStatus: InstanceStatus.running),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.success);

      expect(repo.commandFeedback.message, '实例已启动运行');

      // Stale refresh response (lower version 6) must NOT regress version 7
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 6, primaryStatus: InstanceStatus.stopped),
      );
      expect(repo.snapshot?.version, 7);

      // Start -> backend error snapshot -> feedback halts immediately with failure
      final errBridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          version: 1,
          primaryStatus: InstanceStatus.stopped,
        ),
      );
      final errRepo = WorkspaceRepository(bridge: errBridge);
      await errRepo.initialize();
      await errRepo.startInstance('inst-ubuntu');
      expect(errRepo.commandFeedback.phase, CommandFeedbackPhase.pending);
      errBridge.pushHostSnapshot(
        buildSampleSnapshot(version: 3, primaryStatus: InstanceStatus.error),
      );
      expect(errRepo.commandFeedback.phase, CommandFeedbackPhase.failure);

      repo.dispose();
      errRepo.dispose();
    });

    test('restart needs a new snapshot and a confirmed running guest', () async {
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          version: 10,
          primaryStatus: InstanceStatus.running,
        ),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();

      await repo.restartInstance('inst-ubuntu');
      // An immediate refresh can still return the old boot.
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);
      bridge.pushHostSnapshot(
        copySnapshot(bridge.currentSnapshot)
          ..pendingCommand = PendingCommandInfo(
            requestId: 'restart',
            instanceId: 'inst-ubuntu',
            action: 'restart',
          ),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);
      bridge.pushHostSnapshot(
        copySnapshot(
          bridge.currentSnapshot,
          lastError: BridgeError(
            instanceId: 'inst-ubuntu',
            code: 'RESTART_FAILED',
            message: '停止未确认',
            retryable: true,
          ),
        ),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.failure);
      expect(repo.commandFeedback.message, '停止未确认');

      await repo.restartInstance('inst-ubuntu');
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 13, primaryStatus: InstanceStatus.stopped),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.failure);
      expect(repo.commandFeedback.errorCode, 'RESTART_NOT_RUNNING');
    });

    test('pending restart reconciles to success/failure when host snapshot settles (never stays stuck in pending)', () async {
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          version: 1,
          primaryStatus: InstanceStatus.disconnected,
        ),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      await repo.initialize();

      final res = await repo.restartInstance('inst-ubuntu');
      expect(res.status, CommandStatus.accepted);
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);

      // Once host boots the restarted instance to RUNNING, ContourSweepArc
      // must settle to success instead of looping forever.
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 2, primaryStatus: InstanceStatus.running),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.success);

      // Failure case: restart transitions to ERROR -> settles to failure.
      final errBridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          version: 1,
          primaryStatus: InstanceStatus.disconnected,
        ),
      );
      final errRepo = WorkspaceRepository(bridge: errBridge);
      await errRepo.initialize();
      await errRepo.restartInstance('inst-ubuntu');
      expect(errRepo.commandFeedback.phase, CommandFeedbackPhase.pending);
      errBridge.pushHostSnapshot(
        buildSampleSnapshot(version: 2, primaryStatus: InstanceStatus.error),
      );
      expect(errRepo.commandFeedback.phase, CommandFeedbackPhase.failure);

      repo.dispose();
      errRepo.dispose();
    });
  });
}
