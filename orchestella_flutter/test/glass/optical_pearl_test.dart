import 'dart:io';
import 'dart:typed_data';
import 'dart:ui' as ui;

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart' show BorderRadius;
import 'package:prism_ui/prism_ui.dart' as prism;

const _frame = ui.Rect.fromLTWH(0, 0, 256, 72);

Future<ui.Image> _record(void Function(ui.Canvas) draw) async {
  final tape = ui.PictureRecorder();
  draw(ui.Canvas(tape));
  final picture = tape.endRecording();
  final image = await picture.toImage(256, 72);
  picture.dispose();
  addTearDown(image.dispose);
  return image;
}

Future<ByteData> _pixels(String name, ui.Image image) async {
  final root = Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'];
  if (root != null) {
    final file = File('$root/glass/fixture_$name.png');
    await file.parent.create(recursive: true);
    final png = await image.toByteData(format: ui.ImageByteFormat.png);
    await file.writeAsBytes(png!.buffer.asUint8List());
  }
  return (await image.toByteData())!;
}

int _v(ByteData frame, int x, int y, [int channel = 1]) =>
    frame.getUint8((256 * y + x) * 4 + channel);

// Exclude the straight background and shoulder from the darkness centroid.
double _line(ByteData frame, int y) {
  var mass = 0.0;
  var moment = 0.0;
  final center = 76 + y;
  final white = _v(frame, center - 22, y);
  for (int x = center - 17; x <= center + 17; x++) {
    final weight = (white - _v(frame, x, y)).clamp(0, 255);
    mass += weight;
    moment += x * weight;
  }
  expect(mass, greaterThan(10));
  return moment / mass;
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  test('Prism bends the crossing on the plate, reverses on lift and softens without steering in frost', () async {
    final input = await _record((canvas) {
      canvas.drawColor(const ui.Color(0xfffafafd), ui.BlendMode.src);
      canvas.drawCircle(
        const ui.Offset(191, 20),
        58,
        ui.Paint()
          ..shader = ui.Gradient.radial(const ui.Offset(191, 20), 58, [
            const ui.Color(0xff96baf8),
            const ui.Color(0x0096baf8),
          ]),
      );
      canvas.drawLine(
        const ui.Offset(73, -3),
        const ui.Offset(151, 75),
        ui.Paint()
          ..color = const ui.Color(0xff252340)
          ..strokeWidth = 3,
      );
    });
    final source = await _pixels('pearl_source', input);
    final program = await ui.FragmentProgram.fromAsset(
      'packages/prism_ui/shaders/liquid_glass.frag',
    );

    // Exercise the locked Prism 0.1.3 shader directly, even on Flutter Test
    // (Skia), where Prism's own widget path deliberately uses frost. One
    // unblurred 1:1 atlas slot; no veil, outline, haze or compound pills.
    Future<ByteData> lens(
      String id, {
      required double depth,
      double blur = 0,
      double bevel = 17,
      double rim = 0,
    }) async {
      final shader = program.fragmentShader();
      final uniforms = <double>[
        256,
        72,
        0,
        0,
        1,
        1,
        0,
        0,
        1,
        1,
        .5,
        .5,
        255.5,
        71.5,
        1,
        0,
        0,
        0,
        1,
        1,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        256,
        72,
        bevel,
        blur,
        32,
        32,
        32,
        32,
        ...prism.liquidGlassCornerCurves(
          _frame.size,
          BorderRadius.circular(32),
        ),
        depth,
        1,
        1,
        0,
        0,
        0,
        0,
        rim,
        1.4,
        0,
        0,
        0,
        0,
        0,
        1,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        ...List<double>.filled(64 + 40 + 68, 0),
      ];
      for (final (index, value) in uniforms.indexed) {
        shader.setFloat(index, value);
      }
      shader.setImageSampler(0, input, filterQuality: ui.FilterQuality.low);
      final result = await _record(
        (c) => c.drawRect(_frame, ui.Paint()..shader = shader),
      );
      shader.dispose();
      return _pixels('prism_$id', result);
    }

    final control = await lens('clear', depth: 0);
    final liquid = await lens('liquid', depth: 30);
    final soft = await lens('frost', depth: 0, blur: 5);
    final edge = await lens('highlight', depth: 0, rim: .55);
    final lifted = await lens('lifted', depth: -4.3, bevel: 5.5);
    final displacement = _line(liquid, 4) - _line(control, 4);
    final frostShift = _line(soft, 4) - _line(source, 4);
    final atCenter = (_line(liquid, 32) - _line(control, 32)).abs();
    final raised = _line(lifted, 6) - _line(control, 6);
    final contrast = _v(soft, 80, 4) - _v(control, 80, 4);
    final glint = _v(edge, 76, 0) - _v(control, 76, 0);
    // ignore: avoid_print
    print(
      'Prism: plate shift=$displacement, lens shift=$raised, frost shift=$frostShift, center drift=$atCenter, softening=$contrast, glint=$glint.',
    );
    expect(displacement, greaterThan(4));
    expect(raised, lessThan(-2));
    expect(frostShift.abs(), lessThan(2));
    expect(atCenter, lessThan(.4));
    expect(contrast, greaterThan(25));
    expect(glint, greaterThan(30));
  });
}
