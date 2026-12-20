import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart' show BasicMessageChannel, rootBundle;
import 'package:flutter/widgets.dart';

import 'app.dart';
import 'data/bridge/orchestella_bridge.g.dart';

@pragma('vm:entry-point')
Future<void> installMain() async {
  WidgetsFlutterBinding.ensureInitialized();
  const appearance = BasicMessageChannel<Object?>(
    'orchestella/install/theme/v1',
    OrchestellaHostApi.pigeonChannelCodec,
  );
  try {
    final data = await appearance
        .send(null)
        .timeout(const Duration(seconds: 3));
    if (data case [ThemeTokens theme, HostCapabilities capabilities]) {
      runApp(OrchestellaInstallApp(tokens: theme, capabilities: capabilities));
      return;
    }
  } on Exception {
    // A missing appearance reply must not interrupt or resubmit an installation.
  }
  runApp(const OrchestellaInstallApp());
}

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  // Flutter bundles prism_ui's GPL text in NOTICES.Z automatically.
  // Its separate NOTICE and third-party grants are loaded on demand.
  LicenseRegistry.addLicense(() async* {
    for (final name in ['NOTICE', 'THIRD-PARTY']) {
      yield LicenseEntryWithLineBreaks(const [
        'prism_ui',
      ], await rootBundle.loadString('assets/licenses/prism_ui-$name.txt'));
    }
  });
  runApp(const OrchestellaFlutterApp());
}
