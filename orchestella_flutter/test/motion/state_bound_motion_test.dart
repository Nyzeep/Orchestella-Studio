import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';
import 'package:orchestella_flutter/ui/core/motion/contour_sweep_arc.dart';
import 'package:orchestella_flutter/ui/core/motion/interruptible_detail_sheet.dart';
import 'package:orchestella_flutter/ui/core/motion/optical_breathing_rim.dart';

import '../helpers/fake_workspace_bridge.dart';

void main() {
  group('State-bound motion & repaint isolation', () {
    testWidgets(
      'OpticalBreathingRim animates ONLY when running, visible, resumed, and motion enabled',
      (tester) async {
        var buildCount = 0;

        Widget buildHarness({
          required bool isRunning,
          bool isVisible = true,
          bool reduceMotion = false,
        }) {
          return MaterialApp(
            home: Scaffold(
              body: OpticalBreathingRim(
                key: const ValueKey('rim'),
                isRunning: isRunning,
                isVisible: isVisible,
                reduceMotion: reduceMotion,
                accentColor: Colors.tealAccent,
                staticBorderColor: Colors.grey,
                borderRadius: 18,
                child: Builder(
                  builder: (_) {
                    buildCount++;
                    return const SizedBox(
                      width: 240,
                      height: 120,
                      child: Center(child: Text('Ubuntu 24.04')),
                    );
                  },
                ),
              ),
            ),
          );
        }

        // Running -> animating
        await tester.pumpWidget(buildHarness(isRunning: true));
        final state = tester.state<OpticalBreathingRimState>(
          find.byKey(const ValueKey('rim')),
        );
        expect(state.isAnimating, isTrue);
        final initialBuilds = buildCount;

        // Tick multiple frames: child must NOT rebuild (isolated RepaintBoundary painter)
        for (var i = 0; i < 10; i++) {
          await tester.pump(const Duration(milliseconds: 50));
        }
        expect(buildCount, initialBuilds);

        // App goes to background -> stops burning battery immediately
        tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
        await tester.pump();
        expect(state.isAnimating, isFalse);

        // App resumes -> restarts smoothly
        tester.binding.handleAppLifecycleStateChanged(
          AppLifecycleState.resumed,
        );
        await tester.pump();
        expect(state.isAnimating, isTrue);

        // Scrolled offscreen -> stops immediately
        await tester.pumpWidget(
          buildHarness(isRunning: true, isVisible: false),
        );
        expect(state.isAnimating, isFalse);

        // Reduced motion (0x) -> stops immediately
        await tester.pumpWidget(
          buildHarness(isRunning: true, isVisible: true, reduceMotion: true),
        );
        expect(state.isAnimating, isFalse);

        // Backend stopped / disconnected -> stops immediately
        await tester.pumpWidget(buildHarness(isRunning: false));
        expect(state.isAnimating, isFalse);
      },
    );

    testWidgets(
      'ContourSweepArc sweeps on pending, settles on success, halts on failure or 0x',
      (tester) async {
        Widget buildArc(
          CommandFeedbackPhase phase, {
          bool reduceMotion = false,
        }) {
          return MaterialApp(
            home: Scaffold(
              body: Center(
                child: ContourSweepArc(
                  key: const ValueKey('arc'),
                  phase: phase,
                  arcColor: Colors.lightBlueAccent,
                  successColor: Colors.greenAccent,
                  errorColor: Colors.redAccent,
                  borderRadius: 14,
                  reduceMotion: reduceMotion,
                  child: const SizedBox(
                    width: 180,
                    height: 48,
                    child: Center(child: Text('启动实例')),
                  ),
                ),
              ),
            ),
          );
        }

        await tester.pumpWidget(buildArc(CommandFeedbackPhase.idle));
        final state = tester.state<ContourSweepArcState>(
          find.byKey(const ValueKey('arc')),
        );
        expect(state.isSweeping, isFalse);

        // Pending -> sweeping
        await tester.pumpWidget(buildArc(CommandFeedbackPhase.pending));
        expect(state.isSweeping, isTrue);
        await tester.pump(const Duration(milliseconds: 350));
        expect(state.sweepProgress, greaterThan(0.1));

        // Failure -> halts immediately
        await tester.pumpWidget(buildArc(CommandFeedbackPhase.failure));
        expect(state.isSweeping, isFalse);
        expect(state.isSettling, isFalse);

        // Pending -> Success -> short settle then stops
        await tester.pumpWidget(buildArc(CommandFeedbackPhase.pending));
        expect(state.isSweeping, isTrue);
        await tester.pumpWidget(buildArc(CommandFeedbackPhase.success));
        expect(state.isSweeping, isFalse);
        expect(state.isSettling, isTrue);
        await tester.pump(const Duration(milliseconds: 350));
        expect(state.isSettling, isFalse);

        // Reduced motion -> never spins even while pending
        await tester.pumpWidget(
          buildArc(CommandFeedbackPhase.pending, reduceMotion: true),
        );
        expect(state.isSweeping, isFalse);
      },
    );

    testWidgets(
      'Negative test #4: InterruptibleDetailSheet reverses smoothly at 25%/50%/75% without jumping to frame 0',
      (tester) async {
        Widget buildSheet(bool open) => MaterialApp(
          home: Scaffold(
            body: InterruptibleDetailSheet(
              key: const ValueKey('sheet'),
              isOpen: open,
              onDismiss: () {},
              child: const SizedBox(height: 200, child: Text('Detail')),
            ),
          ),
        );

        await tester.pumpWidget(buildSheet(false));
        final state = tester.state<InterruptibleDetailSheetState>(
          find.byKey(const ValueKey('sheet')),
        );
        expect(state.progress, 0.0);

        // Open to ~50% (130ms of 260ms)
        await tester.pumpWidget(buildSheet(true));
        await tester.pump(const Duration(milliseconds: 130));
        final midForward = state.progress;
        expect(midForward, inInclusiveRange(0.35, 0.65));

        // Immediately reverse mid-flight: must continue downward from midForward, NOT jump to 0 or 1!
        await tester.pumpWidget(buildSheet(false));
        await tester.pump(const Duration(milliseconds: 24));
        final justAfterReverse = state.progress;
        expect(justAfterReverse, lessThan(midForward));
        expect(justAfterReverse, greaterThan(0.15));

        // Rapidly re-open mid-reverse (~25%): must continue upward without resetting to 0!
        await tester.pumpWidget(buildSheet(true));
        await tester.pump(const Duration(milliseconds: 24));
        expect(state.progress, greaterThan(justAfterReverse));
        expect(state.progress, lessThan(0.95));

        await tester.pumpAndSettle();
        expect(state.progress, 1.0);
      },
    );

    testWidgets(
      'WorkstationScreen stops OpticalBreathingRim ticking when PrimaryInstanceDeck scrolls offscreen',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 360));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.running,
            reduceMotion: false,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 50));

        final rimState = tester.state<OpticalBreathingRimState>(
          find.byKey(const ValueKey('primary_breathing_rim')),
        );
        expect(rimState.isAnimating, isTrue);

        // Scroll far down so PrimaryInstanceDeck completely exits viewport
        final scrollView = find.byKey(
          const ValueKey('workstation_scroll_view'),
        );
        await tester.drag(scrollView, const Offset(0, -600));
        await tester.pump();
        await tester.pump();
        expect(rimState.isAnimating, isFalse);

        // Scroll back to top -> resumes breathing rim
        await tester.drag(scrollView, const Offset(0, 600));
        await tester.pump();
        await tester.pump();
        expect(rimState.isAnimating, isTrue);
      },
    );
  });
}
