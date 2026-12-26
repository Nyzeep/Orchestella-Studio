import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../core/icons/orchestella_icons.dart';
import '../../core/theme/optical_tokens.dart';

/// Identical control geometry in the current session and in the library.
/// The color, not a change of height or alignment, marks the primary action.
class SessionCommands extends StatelessWidget {
  const SessionCommands({
    super.key,
    required this.primary,
    this.primaryGlyphs = 6,
    required this.tools,
    this.groupKey,
  });

  final Widget primary;
  final int primaryGlyphs;
  final List<SessionTool> tools;
  final Key? groupKey;

  static RoundedRectangleBorder shape(OpticalThemeData theme) =>
      theme.roundedActionShape;

  static prism.ButtonStyle style(
    OpticalThemeData theme, {
    bool active = true,
  }) => prism.ButtonStyle.from(
    minimumSize: const Size(48, 48),
    textStyle: theme.actionLabel,
    foregroundColor: active ? theme.signalInk : theme.tonalInk,
    backgroundColor: active ? theme.signal : theme.tonalAction,
    disabledForegroundColor: theme.text,
    disabledBackgroundColor: theme.surfaceRaised,
    padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 8),
    shape: shape(theme),
    backgroundBuilder: opticalRoundedButtonLayer,
  );

  @override
  Widget build(BuildContext context) {
    if (tools.isEmpty) return primary;
    return LayoutBuilder(
      builder: (context, box) {
        final scale = MediaQuery.textScalerOf(context).scale(14) / 14;
        // Keep equal halves unless the actual primary label needs more room.
        // Two 8 dp insets, 20 dp icon, 8 dp gap and the scaled CJK glyphs.
        final minimum = (44 + 14 * primaryGlyphs * scale).clamp(
          primaryGlyphs <= 2 ? 48.0 : 144.0,
          double.infinity,
        );
        final count = tools.length;
        // Allow breathing room between adjacent two-character actions.
        final toolMin = (28 * scale + 14).clamp(48.0, double.infinity);
        final stack = box.maxWidth < minimum + 8 + toolMin * count;
        final group = OpticalGrip(
          key: groupKey,
          child: Row(
            children: [
              for (var index = 0; index < count; index++)
                Expanded(child: tools[index]),
            ],
          ),
        );
        if (stack) {
          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            spacing: 8,
            children: [primary, group],
          );
        }
        final width = (box.maxWidth - 8) / 2;
        final toolsWidth = width.clamp(
          toolMin * count,
          box.maxWidth - minimum - 8,
        );
        return Row(
          spacing: 8,
          children: [
            Expanded(child: primary),
            SizedBox(width: toolsWidth, child: group),
          ],
        );
      },
    );
  }
}

class SessionTool extends StatelessWidget {
  const SessionTool({
    super.key,
    required this.label,
    required this.hint,
    required this.asset,
    required this.onPressed,
    this.destructive = false,
  });
  final String label;
  final String hint;
  final String asset;
  final VoidCallback? onPressed;
  final bool destructive;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final color = OpticalThemeData.legibleOn(
      onPressed == null
          ? theme.textDim
          : destructive
          ? theme.statusError
          : theme.gripInk,
      theme.grip,
      minimum: 4.5,
    );
    return LayoutBuilder(
      builder: (context, box) {
        final showIcon =
            box.maxWidth >= 36 + MediaQuery.textScalerOf(context).scale(28);
        return Tooltip(
          message: hint,
          excludeFromSemantics: true,
          child: prism.TextButton(
            onPressed: onPressed,
            style: prism.ButtonStyle.from(
              minimumSize: const Size(48, 48),
              foregroundColor: color,
              backgroundColor: Colors.transparent,
              padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 6),
              shape: SessionCommands.shape(theme),
              textStyle: theme.actionLabel,
              backgroundBuilder: opticalActionLayer,
            ),
            child: Semantics(
              label: hint,
              excludeSemantics: true,
              child: Row(
                mainAxisAlignment: MainAxisAlignment.center,
                children: [
                  if (showIcon) ...[
                    OrchestellaIcon(asset, size: 18, color: color),
                    const SizedBox(width: 6),
                  ],
                  Flexible(child: Text(label, textAlign: TextAlign.center)),
                ],
              ),
            ),
          ),
        );
      },
    );
  }
}
