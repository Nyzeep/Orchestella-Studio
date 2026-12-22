import 'package:material_ui/material_ui.dart';

import '../glass/optical_feature_lens.dart';
import '../theme/optical_tokens.dart';

/// Optical feature plates share one clipped lead layer; ordinary lists do
/// not allocate a filter, capture a texture, or duplicate a light field.
class OpticalSurfaceCard extends StatelessWidget {
  const OpticalSurfaceCard({
    super.key,
    required this.child,
    this.padding = const EdgeInsets.all(16),
    this.borderRadius,
    this.emphasized = false,
    this.heroHighlight = false,
    this.focused = false,
    this.flat = false,
    this.backgroundColor,
    this.hasBackdropArtwork = false,
  });

  final Widget child;
  final EdgeInsetsGeometry padding;
  final double? borderRadius;
  final bool emphasized;
  final bool heroHighlight;
  final bool focused;

  /// Low-relief content group. It owns a reading surface even on the tonal
  /// background, without a shadow, filter, or separate refracting layer.
  final bool flat;

  final Color? backgroundColor;
  final bool hasBackdropArtwork;

  static Color inkOnPlane(BuildContext context, Color preferred) {
    if (OpticalTheme.artworkOf(context) ||
        OpticalTheme.plainSurfacesOf(context)) {
      return inkOnCard(context, preferred);
    }
    return OpticalTheme.of(context).canvasInk(preferred);
  }

  // Keep label ink legible across the actual paint stack. The source bitmap
  // can be arbitrary, so bound it with the two extremes after the real scrim.
  static Color inkOnCard(
    BuildContext context,
    Color preferred, {
    bool hero = false,
  }) {
    final theme = OpticalTheme.of(context);
    final plain = OpticalTheme.plainSurfacesOf(context);
    if (plain) {
      return theme.cardInk(
        preferred,
        plain: true,
        art: false,
        hero: false,
        plates: false,
        frosted: false,
      );
    }
    final art = OpticalTheme.artworkOf(context, fallback: theme.hasWallpaper);
    final plates = hero && !art ? OpticalTheme.platesOf(context) : false;
    final frosted = plates ? OpticalTheme.frostedOf(context) : false;
    return theme.cardInk(
      preferred,
      plain: false,
      art: art,
      hero: hero,
      plates: plates,
      frosted: frosted,
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final radius = borderRadius ?? theme.cardCornerRadius;
    final plain = OpticalTheme.plainSurfacesOf(context);
    final art = OpticalTheme.artworkOf(context, fallback: hasBackdropArtwork);
    final feature =
        heroHighlight &&
        !flat &&
        !plain &&
        OpticalTheme.platesOf(context) &&
        !theme.pureBlack;
    final fill =
        backgroundColor ??
        (feature && !art
            ? theme.featureFill
            : theme.effectiveCardSurface(hasBackdropArtwork: art));
    final corners = BorderRadius.circular(radius);
    final relief =
        !plain &&
        !theme.pureBlack &&
        !feature &&
        flat &&
        emphasized &&
        OpticalTheme.platesOf(context);
    final content = Material(
      type: MaterialType.transparency,
      child: Padding(padding: padding, child: child),
    );
    return DecoratedBox(
      position: DecorationPosition.foreground,
      decoration: BoxDecoration(
        borderRadius: corners,
        border: Border.all(
          color: focused
              ? theme.focusRing
              : plain
              ? theme.controlBorder
              : emphasized
              ? theme.signal.withValues(alpha: .36)
              : theme.text.withValues(
                  alpha: relief
                      ? .16
                      : flat
                      ? .07
                      : .115,
                ),
          width: focused ? 2 : .8,
        ),
      ),
      child: ClipRRect(
        borderRadius: corners,
        child: feature
            ? OpticalFeatureLens(radius: radius, fill: fill, child: content)
            : DecoratedBox(
                decoration: BoxDecoration(
                  color: plain ? Color.alphaBlend(fill, theme.surface) : fill,
                  gradient: relief
                      ? LinearGradient(
                          begin: Alignment.topLeft,
                          end: Alignment.bottomRight,
                          colors: [
                            theme.primary.withValues(alpha: .048),
                            theme.text.withValues(alpha: .013),
                            theme.primary.withValues(alpha: .012),
                          ],
                          stops: const [0, .42, 1],
                        )
                      : null,
                ),
                child: content,
              ),
      ),
    );
  }
}

/// Compact disclosure for reference information. Keep the current state in
/// the title even when the detailed explanation is folded away.
class OpticalDisclosure extends StatefulWidget {
  const OpticalDisclosure({
    super.key,
    required this.title,
    required this.detail,
    required this.icon,
    this.status,
    this.initiallyOpen = false,
    this.embedded = false,
  });
  final String title;
  final String detail;
  final IconData icon;
  final String? status;
  final bool initiallyOpen;
  final bool embedded;

  @override
  State<OpticalDisclosure> createState() => _OpticalDisclosureState();
}

class _OpticalDisclosureState extends State<OpticalDisclosure> {
  late bool _open = widget.initiallyOpen;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final ink = OpticalSurfaceCard.inkOnCard(context, theme.textDim);
    final duration = OpticalTheme.motionOff(context)
        ? Duration.zero
        : const Duration(milliseconds: 180);
    final details = _open
        ? Padding(
            padding: const EdgeInsetsDirectional.fromSTEB(56, 0, 18, 16),
            child: Text(
              widget.detail,
              style: Theme.of(context).textTheme.bodyMedium
                  ?.copyWith(color: ink, height: 1.6),
            ),
          )
        : const SizedBox.shrink();
    final body = Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Semantics(
          button: true,
          expanded: _open,
          child: InkWell(
            onTap: () => setState(() => _open = !_open),
            borderRadius: BorderRadius.circular(theme.cardCornerRadius),
            focusColor: theme.focusRing.withValues(alpha: .24),
            child: Container(
              constraints: const BoxConstraints(minHeight: 58),
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 10),
              child: Row(
                spacing: 12,
                children: [
                  DecoratedBox(
                    decoration: BoxDecoration(
                      color: _open ? theme.primaryContainer : theme.bubble,
                      shape: BoxShape.circle,
                    ),
                    child: SizedBox.square(
                      dimension: 36,
                      child: Icon(
                        widget.icon,
                        size: 19,
                        color: _open
                            ? theme.primaryOnContainer
                            : theme.bubbleAccent,
                      ),
                    ),
                  ),
                  Expanded(
                    child: Wrap(
                      crossAxisAlignment: WrapCrossAlignment.center,
                      spacing: 10,
                      runSpacing: 3,
                      children: [
                        Text(
                          widget.title,
                          style: Theme.of(context).textTheme.titleSmall
                              ?.copyWith(
                                color: theme.text,
                                fontWeight: FontWeight.w600,
                                height: 1.4,
                              ),
                        ),
                        if (widget.status != null)
                          Text(
                            widget.status!,
                            style: Theme.of(context).textTheme.bodySmall
                                ?.copyWith(color: ink),
                          ),
                      ],
                    ),
                  ),
                  AnimatedRotation(
                    turns: _open ? .5 : 0,
                    duration: duration,
                    curve: Curves.easeOutCubic,
                    child: Icon(
                      Icons.keyboard_arrow_down_rounded,
                      color: ink,
                      size: 21,
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
        if (duration == Duration.zero)
          details
        else
          AnimatedSize(
            duration: duration,
            alignment: Alignment.topCenter,
            curve: Curves.easeOutCubic,
            child: details,
          ),
      ],
    );
    if (widget.embedded) return body;
    return Padding(
      padding: const EdgeInsets.only(bottom: 6),
      child: OpticalSurfaceCard(
        padding: const EdgeInsets.symmetric(horizontal: 6),
        child: body,
      ),
    );
  }
}
