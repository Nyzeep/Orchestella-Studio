import 'dart:io';

import 'package:flutter/services.dart';

bool _fontsLoaded = false;

/// Loads real MaterialIcons + system CJK font in headless `flutter test` runs
/// so exported evidence PNGs display legible Chinese typography and icons
/// instead of Flutter's default square Ahem test font.
Future<void> ensureReadableTestFonts() async {
  if (_fontsLoaded) return;
  _fontsLoaded = true;

  // Load MaterialIcons from Flutter SDK cache or unit_test_assets
  final iconCandidates = [
    r'build\unit_test_assets\fonts\MaterialIcons-Regular.otf',
    r'D:\orchestella-local\flutter-3.50.2\bin\cache\artifacts\material_fonts\MaterialIcons-Regular.otf',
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
  final textCandidates = [
    r'C:\Windows\Fonts\msyh.ttc',
    r'C:\Windows\Fonts\segoeui.ttf',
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
  final monoCandidates = [
    r'C:\Windows\Fonts\consola.ttf',
    r'C:\Windows\Fonts\msyh.ttc',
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
