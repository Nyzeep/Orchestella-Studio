import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';

/// Only static tags are sent to the debug device log. Neither exception details
/// nor user-facing messages are inputs to this logger.
enum DebugUiSignal {
  bridgeBanner('bridge_banner'),
  hostBanner('host_banner'),
  errorWidget('error_widget');

  const DebugUiSignal(this.tag);
  final String tag;
}

final _marked = Expando<DebugUiSignal>();
ErrorWidgetBuilder? _installed;

void _emit(DebugUiSignal signal) {
  try {
    debugPrint('OE_UI ${signal.tag}');
  } catch (_) {
    // A broken debug sink must not interrupt the framework's error renderer.
  }
}

/// Preserve the existing error presentation, including custom builders.
void installDebugUiSignals() {
  if (!kDebugMode || identical(ErrorWidget.builder, _installed)) return;
  final original = ErrorWidget.builder;
  Widget observe(FlutterErrorDetails details) {
    _emit(DebugUiSignal.errorWidget);
    return original(details);
  }

  _installed = observe;
  ErrorWidget.builder = observe;
}

/// Emit at most once per mounted banner, not on every telemetry rebuild.
void debugMarkBanner(BuildContext context, DebugUiSignal signal) {
  if (!kDebugMode || _marked[context] == signal) return;
  _marked[context] = signal;
  _emit(signal);
}
