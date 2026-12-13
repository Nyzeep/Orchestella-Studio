import 'package:flutter/widgets.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../theme/optical_tokens.dart';
import 'optical_glass_host.dart';

/// Compact lead cards and the studio preview use Prism's regular material.
/// Keep the child mounted when the system changes its transparency policy.
class OpticalFeatureLens extends StatelessWidget {
  const OpticalFeatureLens({
    super.key,
    required this.radius,
    required this.fill,
    required this.child,
  });

  final double radius;
  final Color fill;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final frost =
        OpticalTheme.frostedOf(context) ||
        OrchestellaGlassHost.usesFrost(context);
    final glass = OrchestellaGlassHost.admitsFrost(context);
    return Stack(
      children: [
        Positioned.fill(
          child: IgnorePointer(
            child: glass
                ? prism.LiquidGlass(
                    key: const ValueKey('prism_feature_pane'),
                    borderRadius: BorderRadius.circular(radius),
                    style: frost
                        ? frostedStyle(theme, tint: theme.frostFill)
                        : prism.LiquidGlassStyle.regular(
                            prism.Theme.of(context).colorScheme,
                          ),
                  )
                : ColoredBox(color: theme.surface),
          ),
        ),
        // The adjustable scrim is inside Prism's rim.
        if (glass)
          Positioned.fill(
            left: 1,
            right: 1,
            top: 1,
            bottom: 1,
            child: IgnorePointer(
              child: DecoratedBox(
                decoration: BoxDecoration(
                  color: fill,
                  borderRadius: BorderRadius.circular(radius - 1),
                ),
              ),
            ),
          ),
        child,
      ],
    );
  }
}
