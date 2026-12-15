import 'dart:async';
import 'dart:io';
import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/glass/optical_glass_tier.dart';
import '../../../core/theme/optical_tokens.dart';

/// Read-only sample of the Android terminal's appearance, not a live guest or
/// an exact copy of its Canvas row layout. The palette chips are a Studio legend.
class StudioTerminalPreview extends StatelessWidget {
  const StudioTerminalPreview({
    super.key,
    required this.tokens,
    required this.glassTier,
  });

  final ThemeTokens? tokens;
  final OpticalGlassTier glassTier;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final t = tokens;
    // The Android renderer uses these colors verbatim (not the contrast-
    // adjusted UI foreground). Export/import previews must match the session.
    final bg = t == null ? theme.terminalBg : Color(t.terminalBgArgb);
    final fg = t == null ? theme.terminalFg : Color(t.terminalFgArgb);
    final ansi = theme.ansiColors;
    final blink = t?.cursorBlink ?? true;
    final wallPath = t?.terminalBackgroundFilePath;
    final scrim = bg.withAlpha(
      t?.terminalScrimAlpha ?? theme.terminalScrimAlpha,
    );
    final fontSize = (t?.terminalFontSizeSp ?? 14).toDouble();
    final textScaler = MediaQuery.textScalerOf(context);
    final scaledSize = textScaler.scale(fontSize);
    final dpr = MediaQuery.devicePixelRatioOf(context);
    final lineSpacing = (t?.terminalLineSpacingPx ?? 0) / dpr;
    final style = TextStyle(
      fontFamily: 'JetBrains Mono NL',
      fontFamilyFallback: const ['monospace'],
      fontSize: scaledSize,
      letterSpacing: (t?.terminalLetterSpacingEm ?? 0) * scaledSize,
      color: fg,
    );
    final labelStyle = Theme.of(context).textTheme.labelSmall;
    final plain =
        glassTier == OpticalGlassTier.solid ||
        OpticalTheme.plainSurfacesOf(context);
    final chromeFill = t == null
        ? theme.surfaceRaised
        : Color(t.surfaceRaisedArgb);
    final chromeInk = t == null ? theme.text : Color(t.textArgb);

    Widget chromeKey(String label) => DecoratedBox(
      decoration: BoxDecoration(
        borderRadius: BorderRadius.circular(theme.cornerRadius),
        color: plain ? chromeFill : null,
        gradient: plain
            ? null
            : LinearGradient(
                begin: Alignment.topLeft,
                end: Alignment.bottomRight,
                colors: [
                  Color.lerp(chromeFill, const Color(0xFFFFFFFF), .07)!,
                  chromeFill,
                  Color.lerp(chromeFill, const Color(0xFF000000), .04)!,
                ],
              ),
        border: plain ? null : Border.all(color: theme.rimBorder),
      ),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
        child: Text(label, style: labelStyle?.copyWith(color: chromeInk)),
      ),
    );

    return Semantics(
      container: true,
      label: blink ? '原生终端外观示意，光标闪烁' : '原生终端外观示意，光标常亮',
      excludeSemantics: true,
      child: ClipRRect(
        key: const ValueKey('studio_terminal_palette_preview'),
        borderRadius: BorderRadius.circular(theme.cardCornerRadius),
        child: ColoredBox(
          color: bg,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Stack(
                children: [
                  if (wallPath != null && wallPath.isNotEmpty)
                    Positioned.fill(
                      child: Image.file(
                        File(wallPath),
                        key: const ValueKey('studio_terminal_wallpaper'),
                        fit: BoxFit.cover,
                        excludeFromSemantics: true,
                        errorBuilder: (_, _, _) => const SizedBox.shrink(),
                        frameBuilder: (_, image, frame, synchronous) =>
                            frame == null && !synchronous
                            ? image
                            : Stack(
                                fit: StackFit.expand,
                                children: [
                                  image,
                                  ColoredBox(
                                    key: const ValueKey(
                                      'studio_terminal_scrim',
                                    ),
                                    color: scrim,
                                  ),
                                ],
                              ),
                      ),
                    ),
                  Padding(
                    padding: const EdgeInsets.all(12),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Wrap(
                          spacing: 8,
                          runSpacing: 4,
                          crossAxisAlignment: WrapCrossAlignment.center,
                          children: [
                            chromeKey('UML · Ubuntu'),
                            chromeKey('终端示意'),
                          ],
                        ),
                        const SizedBox(height: 12),
                        DecoratedBox(
                          key: const ValueKey('studio_terminal_command_rail'),
                          decoration: BoxDecoration(
                            border: Border(
                              left: BorderSide(
                                color: t?.terminalPromptAccentArgb != null
                                    ? Color(t!.terminalPromptAccentArgb!)
                                    : (t == null
                                          ? theme.accent
                                          : Color(t.accentArgb)),
                                width: 2,
                              ),
                            ),
                          ),
                          child: Padding(
                            padding: const EdgeInsets.only(left: 8),
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text.rich(
                                  key: const ValueKey('studio_terminal_sample'),
                                  TextSpan(
                                    style: style,
                                    children: [
                                      TextSpan(
                                        text: 'ubuntu',
                                        style: TextStyle(color: ansi[6]),
                                      ),
                                      const TextSpan(text: ':'),
                                      TextSpan(
                                        text: '~',
                                        style: TextStyle(color: ansi[4]),
                                      ),
                                      TextSpan(
                                        text: r'$',
                                        style: TextStyle(
                                          color: ansi[2],
                                          fontWeight: FontWeight.w700,
                                        ),
                                      ),
                                      const TextSpan(text: ' uname'),
                                    ],
                                  ),
                                  textScaler: TextScaler.noScaling,
                                  textDirection: TextDirection.ltr,
                                ),
                                SizedBox(height: lineSpacing),
                                Text(
                                  'Linux',
                                  style: style,
                                  textScaler: TextScaler.noScaling,
                                ),
                              ],
                            ),
                          ),
                        ),
                        // Native Bash integration inserts a blank row between blocks.
                        SizedBox(height: scaledSize + lineSpacing),
                        Padding(
                          padding: const EdgeInsets.only(left: 8),
                          child: Row(
                            textDirection: TextDirection.ltr,
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Text(
                                r'~$ ',
                                style: style,
                                textScaler: TextScaler.noScaling,
                              ),
                              _SampleCursor(
                                enabled:
                                    blink && !OpticalTheme.motionOff(context),
                                color: fg,
                                width: math.max(2 / dpr, scaledSize / 10),
                                height: scaledSize,
                              ),
                            ],
                          ),
                        ),
                        const SizedBox(height: 12),
                        Wrap(
                          spacing: 4,
                          runSpacing: 4,
                          children: [
                            for (final key in [
                              'ESC',
                              'TAB',
                              'CTRL',
                              'ALT',
                              '↑',
                            ])
                              chromeKey(key),
                          ],
                        ),
                      ],
                    ),
                  ),
                ],
              ),
              ColoredBox(
                color: bg,
                child: Padding(
                  padding: const EdgeInsets.fromLTRB(12, 4, 12, 10),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        '命令分组需要 Bash 集成与 Canvas 渲染',
                        style: labelStyle?.copyWith(color: fg),
                      ),
                      const SizedBox(height: 4),
                      Text(
                        'ANSI · 16 色',
                        style: labelStyle?.copyWith(color: fg),
                      ),
                      const SizedBox(height: 4),
                      for (final start in [0, 8])
                        Padding(
                          padding: const EdgeInsets.only(top: 3),
                          child: Row(
                            spacing: 3,
                            children: [
                              for (var i = start; i < start + 8; i++)
                                Expanded(
                                  child: SizedBox(
                                    height: 7,
                                    child: ColoredBox(
                                      key: ValueKey('studio_terminal_ansi_$i'),
                                      color: ansi[i],
                                    ),
                                  ),
                                ),
                            ],
                          ),
                        ),
                    ],
                  ),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _SampleCursor extends StatefulWidget {
  const _SampleCursor({
    required this.enabled,
    required this.color,
    required this.width,
    required this.height,
  });

  final bool enabled;
  final Color color;
  final double width;
  final double height;

  @override
  State<_SampleCursor> createState() => _SampleCursorState();
}

class _SampleCursorState extends State<_SampleCursor> {
  Timer? _timer;
  bool _visible = true;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _schedule();
  }

  @override
  void didUpdateWidget(_SampleCursor oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.enabled != widget.enabled) _schedule();
  }

  void _schedule() {
    _timer?.cancel();
    _visible = true;
    if (widget.enabled && TickerMode.valuesOf(context).enabled) {
      _timer = Timer.periodic(const Duration(milliseconds: 500), (_) {
        setState(() => _visible = !_visible);
      });
    }
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => SizedBox(
    width: widget.width,
    height: widget.height,
    child: ColoredBox(
      key: const ValueKey('studio_terminal_cursor'),
      color: _visible ? widget.color : const Color(0x00000000),
    ),
  );
}
