import 'package:material_ui/material_ui.dart';

import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';

/// Every top-level section uses the same reading edge. Keep control surfaces
/// in the content area; only arbitrary user artwork needs a title scrim.
class SectionMasthead extends StatelessWidget {
  const SectionMasthead({
    super.key,
    required this.title,
    required this.compact,
    this.subtitle,
    this.dotColor,
    this.warning = false,
    this.action,
  });
  final String title;
  final bool compact;
  final String? subtitle;
  final Color? dotColor;
  final bool warning;
  final Widget? action;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final type = Theme.of(context).textTheme;
    final name = Semantics(
      header: true,
      child: Text(
        title,
        style: type.headlineSmall?.copyWith(
          color: OpticalSurfaceCard.inkOnPlane(context, theme.text),
          fontWeight: FontWeight.w700,
          fontSize: compact ? 17 : 19,
          height: 1.2,
        ),
      ),
    );
    final note = subtitle == null
        ? null
        : Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (dotColor != null) ...[
                DecoratedBox(
                  decoration: BoxDecoration(
                    shape: BoxShape.circle,
                    color: dotColor,
                  ),
                  child: const SizedBox.square(dimension: 7),
                ),
                const SizedBox(width: 7),
              ],
              Flexible(
                child: Text(
                  subtitle!,
                  style: type.bodySmall?.copyWith(
                    color: OpticalSurfaceCard.inkOnPlane(
                      context,
                      warning ? theme.statusError : theme.textDim,
                    ),
                    fontFeatures: const [FontFeature.tabularFigures()],
                  ),
                ),
              ),
            ],
          );
    final content = ConstrainedBox(
      constraints: const BoxConstraints(minHeight: 48),
      child: LayoutBuilder(
        builder: (context, box) {
          final scale = MediaQuery.textScalerOf(context).scale(12) / 12;
          // A short window has room beside the title, even at large type.
          if (compact && box.maxWidth >= 152 + 170 * scale && note != null) {
            return Row(
              spacing: 12,
              children: [
                name,
                Expanded(child: note),
                ?action,
              ],
            );
          }
          if (box.maxWidth < 152 + 122 * scale) {
            return Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              mainAxisAlignment: MainAxisAlignment.center,
              spacing: 4,
              children: [
                Wrap(
                  alignment: WrapAlignment.spaceBetween,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [name, ?action],
                ),
                ?note,
              ],
            );
          }
          return Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  spacing: 2,
                  children: [name, ?note],
                ),
              ),
              ?action,
            ],
          );
        },
      ),
    );
    if (OpticalTheme.artworkOf(context, fallback: theme.hasWallpaper)) {
      return OpticalSurfaceCard(
        padding: const EdgeInsetsDirectional.fromSTEB(16, 4, 4, 4),
        child: content,
      );
    }
    return Padding(
      padding: const EdgeInsetsDirectional.only(start: 2),
      child: content,
    );
  }
}
