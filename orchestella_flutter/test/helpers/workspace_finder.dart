import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/floating_glass_dock.dart';

/// Prism paints two copies of a dock label while lifting its lens. The
/// semantic destination is unique and remains at the actual hit target.
Finder workspaceTarget(String id) {
  const prefix = 'dock_item_';
  if (!id.startsWith(prefix)) return find.byKey(ValueKey(id));
  final label = kWorkstationDockItems
      .singleWhere((item) => item.keyId == id.substring(prefix.length))
      .label;
  return find.descendant(
    of: find.byType(FloatingGlassDock),
    matching: find.byWidgetPredicate(
      (w) =>
          w is Semantics &&
          w.properties.button == true &&
          w.properties.label == label,
    ),
  );
}
