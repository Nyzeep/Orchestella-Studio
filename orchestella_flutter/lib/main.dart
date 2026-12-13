import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart' show rootBundle;
import 'package:flutter/widgets.dart';

import 'app.dart';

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
