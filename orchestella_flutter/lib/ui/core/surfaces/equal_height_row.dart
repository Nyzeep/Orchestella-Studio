import 'package:flutter/rendering.dart';
import 'package:flutter/widgets.dart';

/// Equal columns whose height follows the tallest card, including when a
/// disclosure opens, a reading arrives or the system font size changes.
class EqualHeightRow extends Row {
  EqualHeightRow({
    super.key,
    required List<Widget> children,
    super.spacing = 16,
  }) : super(
         crossAxisAlignment: CrossAxisAlignment.start,
         children: [for (final child in children) Expanded(child: child)],
       );

  @override
  RenderFlex createRenderObject(BuildContext context) => _CardRow(
    textDirection: getEffectiveTextDirection(context),
    spacing: spacing,
  );
}

class _CardRow extends RenderFlex {
  _CardRow({required super.textDirection, required super.spacing})
    : super(crossAxisAlignment: CrossAxisAlignment.start);

  @override
  void performLayout() {
    // Flex handles widths, RTL and natural heights without querying intrinsic
    // sizes on LayoutBuilders. Only shorter cards need a second layout. Leave
    // height loose so changes within those subtrees still invalidate the row.
    super.performLayout();
    for (var child = firstChild; child != null; child = childAfter(child)) {
      if (child.size.height < size.height) {
        child.layout(
          BoxConstraints.tightFor(
            width: child.size.width,
          ).copyWith(minHeight: size.height, maxHeight: constraints.maxHeight),
          parentUsesSize: true,
        );
      }
    }
  }
}
