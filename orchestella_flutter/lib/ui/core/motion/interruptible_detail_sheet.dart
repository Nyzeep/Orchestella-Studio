import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

/// Interruptible continuous transition container for Workstation -> Instance
/// Details overlay. Preserves position, corner radius, and elevation continuity
/// across mid-flight reversals (25%/50%/75%) and rapid taps without ever
/// snapping back to frame 0.
class InterruptibleDetailSheet extends StatefulWidget {
  const InterruptibleDetailSheet({
    super.key,
    required this.isOpen,
    required this.onDismiss,
    required this.child,
    this.reduceMotion = false,
  });

  final bool isOpen;
  final VoidCallback onDismiss;
  final Widget child;
  final bool reduceMotion;

  @override
  State<InterruptibleDetailSheet> createState() =>
      InterruptibleDetailSheetState();
}

@visibleForTesting
class InterruptibleDetailSheetState extends State<InterruptibleDetailSheet>
    with SingleTickerProviderStateMixin {
  late final AnimationController _controller;
  FocusNode? _previousFocus;
  final FocusScopeNode _sheetFocusScope = FocusScopeNode(
    debugLabel: 'interruptible_detail_sheet_scope',
  );

  double get progress => _controller.value;

  @override
  void initState() {
    super.initState();
    _controller = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 260),
      reverseDuration: const Duration(milliseconds: 210),
      value: widget.isOpen ? 1.0 : 0.0,
    );
  }

  @override
  void didUpdateWidget(covariant InterruptibleDetailSheet oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.isOpen != widget.isOpen) {
      if (widget.isOpen) {
        _previousFocus = FocusManager.instance.primaryFocus;
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted && widget.isOpen) {
            _sheetFocusScope.requestFocus();
          }
        });
      } else {
        final restore = _previousFocus;
        _previousFocus = null;
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (restore != null &&
              restore.context != null &&
              restore.canRequestFocus) {
            restore.requestFocus();
          }
        });
      }
      final disableAnim =
          widget.reduceMotion ||
          (MediaQuery.maybeDisableAnimationsOf(context) ?? false);
      if (disableAnim) {
        _controller.value = widget.isOpen ? 1.0 : 0.0;
      } else if (widget.isOpen) {
        // Animate smoothly from current value (never reset to 0 on reversal).
        _controller.forward();
      } else {
        _controller.reverse();
      }
    }
  }

  @override
  void dispose() {
    _sheetFocusScope.dispose();
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: _controller,
      builder: (context, child) {
        final t = Curves.easeOutCubic.transform(_controller.value);
        if (t <= 0.001 && !widget.isOpen) {
          return const SizedBox.shrink();
        }
        return ExcludeFocus(
          excluding: !widget.isOpen,
          child: Shortcuts(
            shortcuts: const <ShortcutActivator, Intent>{
              SingleActivator(LogicalKeyboardKey.escape): DismissIntent(),
            },
            child: Actions(
              actions: <Type, Action<Intent>>{
                DismissIntent: CallbackAction<DismissIntent>(
                  onInvoke: (_) {
                    if (widget.isOpen) {
                      widget.onDismiss();
                    }
                    return null;
                  },
                ),
              },
              child: FocusScope(
                node: _sheetFocusScope,
                autofocus: widget.isOpen,
                canRequestFocus: widget.isOpen,
                child: BlockSemantics(
                  blocking: widget.isOpen,
                  child: IgnorePointer(
                    ignoring: !widget.isOpen,
                    child: Stack(
                      fit: StackFit.expand,
                      children: [
                        Semantics(
                          button: true,
                          enabled: widget.isOpen,
                          excludeSemantics: true,
                          label: '关闭详情弹层',
                          onTap: widget.onDismiss,
                          child: GestureDetector(
                            key: const ValueKey('detail_sheet_scrim'),
                            onTap: widget.onDismiss,
                            child: ColoredBox(
                              color: Colors.black.withValues(alpha: 0.42 * t),
                            ),
                          ),
                        ),
                        SafeArea(
                          top: false,
                          child: Align(
                            alignment: Alignment.bottomCenter,
                            child: Transform.translate(
                              offset: Offset(0, (1.0 - t) * 72.0),
                              child: Opacity(
                                opacity: t.clamp(0.0, 1.0),
                                child: child,
                              ),
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
      },
      child: widget.child,
    );
  }
}
