import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';

import '../helpers/fake_workspace_bridge.dart';

void main() {
  group('WorkspaceRepository Pigeon bridge contract', () {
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
  });
}
