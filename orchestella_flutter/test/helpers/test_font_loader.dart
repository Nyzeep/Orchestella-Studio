import 'dart:io';

import 'package:flutter/services.dart';

bool _fontsLoaded = false;

/// Loads real MaterialIcons + system CJK font in headless `flutter test` runs
/// so exported evidence PNGs display legible Chinese typography and icons
/// instead of Flutter's default square Ahem test font.
Future<void> ensureReadableTestFonts() async {
  if (_fontsLoaded) return;
  _fontsLoaded = true;

  // Load MaterialIcons from unit_test_assets or Flutter SDK cache
  final sep = Platform.pathSeparator;
  final flutterRoot = Platform.environment['FLUTTER_ROOT'];
  final iconCandidates = <String>[
    ['build', 'unit_test_assets', 'fonts', 'MaterialIcons-Regular.otf'].join(sep),
    if (flutterRoot != null && flutterRoot.isNotEmpty)
      [
        flutterRoot,
        'bin',
        'cache',
        'artifacts',
        'material_fonts',
        'MaterialIcons-Regular.otf',
      ].join(sep),
  ];
  for (final path in iconCandidates) {
    final file = File(path);
    if (file.existsSync()) {
      final loader = FontLoader('MaterialIcons')
        ..addFont(Future.value(ByteData.sublistView(file.readAsBytesSync())));
      await loader.load();
      break;
    }
  }

  // Load readable UI + CJK font for Roboto (Material default family in tests)
  final winDir = Platform.environment['WINDIR'];
  final fontsDir = (winDir != null && winDir.isNotEmpty)
      ? [winDir, 'Fonts'].join(sep)
      : null;
  final textCandidates = <String>[
    if (fontsDir != null) ...[
      [fontsDir, 'msyh.ttc'].join(sep),
      [fontsDir, 'segoeui.ttf'].join(sep),
    ],
  ];
  final loadedBytes = <ByteData>[];
  for (final path in textCandidates) {
    final file = File(path);
    if (file.existsSync()) {
      loadedBytes.add(ByteData.sublistView(file.readAsBytesSync()));
    }
  }
  if (loadedBytes.isNotEmpty) {
    final loader = FontLoader('Roboto');
    for (final data in loadedBytes) {
      loader.addFont(Future.value(data));
    }
    await loader.load();
  }

  // Also register readable monospace + CJK fallback for terminal previews.
  final monoCandidates = <String>[
    if (fontsDir != null) ...[
      [fontsDir, 'consola.ttf'].join(sep),
      [fontsDir, 'msyh.ttc'].join(sep),
    ],
  ];
  final monoBytes = <ByteData>[];
  for (final path in monoCandidates) {
    final file = File(path);
    if (file.existsSync()) {
      monoBytes.add(ByteData.sublistView(file.readAsBytesSync()));
    }
  }
  if (monoBytes.isNotEmpty) {
    final monoLoader = FontLoader('monospace');
    for (final data in monoBytes) {
      monoLoader.addFont(Future.value(data));
    }
    await monoLoader.load();
  }
}
