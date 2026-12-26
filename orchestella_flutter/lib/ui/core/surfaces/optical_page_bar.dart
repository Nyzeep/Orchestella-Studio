import 'package:material_ui/material_ui.dart';

import '../theme/optical_tokens.dart';
import '../glass/optical_glass_host.dart';
import 'optical_surface_card.dart';

/// A shared reading edge for the drill-in pages. Actions are real 48 dp
/// targets; no row of explanatory text is necessary beneath the toolbar.
class OpticalPageBar extends StatelessWidget {
  const OpticalPageBar({
    super.key,
    required this.backKey,
    required this.onBack,
    required this.title,
    this.backLabel = '返回',
    this.subtitle,
    this.subtitleLeading,
    this.leading,
    this.action,
    this.bottom,
  });

  final Key backKey;
  final VoidCallback? onBack;
  final String title;
  final String backLabel;
  final String? subtitle;
  final Widget? subtitleLeading;
  final Widget? leading;
  final Widget? action;

  /// Section controls travel with their parent rather than floating between
  /// the back button and the detail sheet.
  final Widget? bottom;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final compact =
        MediaQuery.sizeOf(context).height -
            MediaQuery.viewInsetsOf(context).bottom <
        450;
    final scale = MediaQuery.textScalerOf(context).scale(16) / 16;
    final showSubtitle = subtitle != null && subtitle!.isNotEmpty;
    final text = Theme.of(context).textTheme;
    final bar = Row(
      spacing: 8,
      children: [
        OpticalGlassPane(
          borderRadius: BorderRadius.circular(theme.cornerRadius),
          child: IconButton(
            style: IconButton.styleFrom(
              minimumSize: const Size.square(48),
              backgroundColor: Colors.transparent,
              foregroundColor: theme.text,
              shape: theme.roundedActionShape,
            ).copyWith(backgroundBuilder: opticalActionLayer),
            key: backKey,
            tooltip: backLabel,
            onPressed: onBack,
            icon: const Icon(Icons.chevron_left_rounded, size: 24),
          ),
        ),
        if (!compact &&
            MediaQuery.sizeOf(context).width >= 320 + 40 * scale &&
            leading != null)
          leading!,
        Expanded(
          child: LayoutBuilder(
            builder: (context, space) {
              final heading = Semantics(
                header: true,
                child: Text(
                  title,
                  maxLines: compact ? 1 : 2,
                  overflow: TextOverflow.ellipsis,
                  style: text.titleLarge?.copyWith(
                    color: theme.text,
                    fontSize: compact ? 16 : 18,
                    fontWeight: FontWeight.w600,
                    height: 1.24,
                    letterSpacing: 0,
                  ),
                ),
              );
              final detail = Row(
                spacing: 6,
                children: [
                  ?subtitleLeading,
                  Flexible(
                    child: Text(
                      subtitle ?? '',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: text.bodySmall?.copyWith(
                        color: OpticalSurfaceCard.inkOnPlane(
                          context,
                          theme.textDim,
                        ),
                      ),
                    ),
                  ),
                ],
              );
              // Measure after cutouts, actions and the real back target.
              final inline = compact && space.maxWidth >= 208 * scale;
              return Tooltip(
                message: showSubtitle ? '$title\n$subtitle' : title,
                excludeFromSemantics: true,
                child: !showSubtitle
                    ? heading
                    : inline
                    ? Row(
                        spacing: 12,
                        children: [
                          Flexible(flex: 3, child: heading),
                          Expanded(flex: 2, child: detail),
                        ],
                      )
                    : Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        mainAxisSize: MainAxisSize.min,
                        children: [heading, detail],
                      ),
              );
            },
          ),
        ),
        if (action != null)
          ConstrainedBox(
            constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
            child: action,
          ),
      ],
    );
    return Align(
      alignment: Alignment.topCenter,
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 912),
        child: Padding(
          padding: EdgeInsets.symmetric(
            horizontal: 16,
            vertical: compact ? 3 : 6,
          ),
          child: KeyedSubtree(
            key: const ValueKey('detail_navigation_panel'),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Padding(
                  padding: EdgeInsetsDirectional.fromSTEB(
                    4,
                    compact ? 0 : 4,
                    action == null ? 16 : 4,
                    compact ? 0 : 4,
                  ),
                  child: bar,
                ),
                if (bottom != null)
                  Padding(
                    padding: const EdgeInsets.fromLTRB(8, 0, 8, 8),
                    child: bottom,
                  ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// A small, non-interactive marker for a group of related controls.
class OpticalSectionHeading extends StatelessWidget {
  const OpticalSectionHeading({
    super.key,
    required this.icon,
    required this.title,
    this.summary,
  });

  final IconData icon;
  final String title;
  final String? summary;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final types = Theme.of(context).textTheme;
    return Semantics(
      header: true,
      child: Row(
        spacing: 10,
        children: [
          Icon(icon, size: 20, color: theme.canvasInk(theme.primaryOnSurface)),
          Expanded(
            child: Text(
              title,
              style: types.titleMedium?.copyWith(
                color: theme.text,
                fontWeight: FontWeight.w700,
              ),
            ),
          ),
          if (summary != null)
            Flexible(
              child: Text(
                summary!,
                textAlign: TextAlign.end,
                style: types.bodySmall?.copyWith(color: theme.textDim),
              ),
            ),
        ],
      ),
    );
  }
}
