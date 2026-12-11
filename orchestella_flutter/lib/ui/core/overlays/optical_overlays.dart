import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../icons/orchestella_icon_assets.g.dart';
import '../icons/orchestella_icons.dart';
import '../surfaces/optical_surface_card.dart';
import '../theme/optical_tokens.dart';

/// Unified error banner with crisp semantic contrast and >=48dp retry/dismiss target.
class OpticalErrorBanner extends StatelessWidget {
  const OpticalErrorBanner({
    super.key,
    required this.message,
    this.errorCode,
    this.onRetry,
    this.onDismiss,
  });

  final String message;
  final String? errorCode;
  final VoidCallback? onRetry;
  final VoidCallback? onDismiss;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      container: true,
      liveRegion: true,
      child: DecoratedBox(
        decoration: BoxDecoration(
          color: theme.statusError.withValues(
            alpha: theme.isDark ? 0.14 : 0.10,
          ),
          borderRadius: BorderRadius.circular(14),
          border: Border.all(
            color: theme.statusError.withValues(alpha: 0.55),
            width: 1,
          ),
        ),
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
          child: Row(
            children: [
              OrchestellaIcon(
                OrchestellaIconAssets.icSymWarning,
                size: 20,
                color: theme.statusError,
              ),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(
                      message,
                      style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w500,
                      ),
                      softWrap: true,
                    ),
                    if (errorCode != null && errorCode!.isNotEmpty) ...[
                      const SizedBox(height: 2),
                      Text(
                        errorCode!,
                        style: Theme.of(context).textTheme.labelSmall?.copyWith(
                          color: theme.textDim,
                          fontFamily: 'monospace',
                        ),
                      ),
                    ],
                  ],
                ),
              ),
              if (onRetry != null)
                ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48, minWidth: 48),
                  child: TextButton(
                    onPressed: onRetry,
                    child: Text(
                      '重试',
                      style: TextStyle(color: theme.statusError),
                    ),
                  ),
                ),
              if (onDismiss != null)
                SizedBox(
                  width: 48,
                  height: 48,
                  child: IconButton(
                    tooltip: '关闭提示',
                    onPressed: onDismiss,
                    icon: Icon(
                      Icons.close_rounded,
                      size: 18,
                      color: theme.textDim,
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

/// Unified live-region informational banner with accessible dismiss target (>=48dp).
class OpticalInfoBanner extends StatelessWidget {
  const OpticalInfoBanner({
    super.key,
    required this.message,
    this.onDismiss,
    this.hasBackdropArtwork = false,
  });

  final String message;
  final VoidCallback? onDismiss;
  final bool hasBackdropArtwork;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      container: true,
      liveRegion: true,
      child: OpticalSurfaceCard(
        hasBackdropArtwork: hasBackdropArtwork,
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
        child: Row(
          children: [
            OrchestellaIcon(
              OrchestellaIconAssets.icSymInfo,
              size: 18,
              color: OpticalSurfaceCard.inkOnCard(context, theme.primary),
            ),
            const SizedBox(width: 10),
            Expanded(
              child: Text(
                message,
                style: Theme.of(
                  context,
                ).textTheme.bodySmall?.copyWith(color: theme.text),
                softWrap: true,
              ),
            ),
            if (onDismiss != null)
              SizedBox(
                width: 48,
                height: 48,
                child: IconButton(
                  tooltip: '关闭提示',
                  onPressed: onDismiss,
                  icon: Icon(
                    Icons.close_rounded,
                    size: 18,
                    color: theme.textDim,
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

/// Unified high-contrast empty state card with optional primary CTA (>=48dp).
class OpticalEmptyState extends StatelessWidget {
  const OpticalEmptyState({
    super.key,
    required this.iconAsset,
    required this.title,
    required this.description,
    this.actionLabel,
    this.actionKey,
    this.onAction,
  });

  final String iconAsset;
  final String title;
  final String description;
  final String? actionLabel;
  final Key? actionKey;
  final VoidCallback? onAction;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return OpticalSurfaceCard(
      padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 24),
      hasBackdropArtwork: theme.hasWallpaper,
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          Container(
            width: 52,
            height: 52,
            decoration: BoxDecoration(
              color: theme.primaryContainer,
              borderRadius: BorderRadius.circular(16),
              border: Border.all(color: theme.primary.withValues(alpha: 0.28)),
            ),
            child: Center(
              child: OrchestellaIcon(iconAsset, size: 26, color: theme.primary),
            ),
          ),
          const SizedBox(height: 14),
          Text(
            title,
            textAlign: TextAlign.center,
            style: Theme.of(context).textTheme.titleMedium
                ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
          ),
          const SizedBox(height: 6),
          Text(
            description,
            textAlign: TextAlign.center,
            style: Theme.of(context).textTheme.bodySmall
                ?.copyWith(color: theme.textDim),
          ),
          if (actionLabel != null && onAction != null) ...[
            const SizedBox(height: 16),
            ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 48, minWidth: 160),
              child: FilledButton(
                key: actionKey,
                onPressed: onAction,
                style: FilledButton.styleFrom(
                  backgroundColor: theme.primary,
                  foregroundColor: theme.onPrimary,
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(14),
                  ),
                ),
                child: Text(actionLabel!),
              ),
            ),
          ],
        ],
      ),
    );
  }
}

/// Shows a modal dialog wrapped in [OpticalTheme] with Escape dismissal and
/// clean focus restoration to the triggering control on close.
Future<T?> showOpticalDialog<T>({
  required BuildContext context,
  required WidgetBuilder builder,
}) async {
  final optical = OpticalTheme.of(context);
  final plain = OpticalTheme.plainSurfacesOf(context);
  final triggerFocus = FocusManager.instance.primaryFocus;
  final result = await showDialog<T>(
    context: context,
    builder: (dialogCtx) => OpticalTheme(
      data: optical,
      preferPlainSurfaces: plain,
      child: OpticalDialogShell(child: builder(dialogCtx)),
    ),
  );
  WidgetsBinding.instance.addPostFrameCallback((_) {
    if (triggerFocus != null &&
        triggerFocus.context != null &&
        triggerFocus.canRequestFocus) {
      triggerFocus.requestFocus();
    }
  });
  return result;
}

/// Shared accessible dialog shell supporting Escape dismissal, responsive
/// max-width for 320dp viewports, and zero focus traps.
class OpticalDialogShell extends StatelessWidget {
  const OpticalDialogShell({
    super.key,
    required this.child,
    this.onDismiss,
  });

  final Widget child;
  final VoidCallback? onDismiss;

  @override
  Widget build(BuildContext context) {
    return Shortcuts(
      shortcuts: const <ShortcutActivator, Intent>{
        SingleActivator(LogicalKeyboardKey.escape): DismissIntent(),
      },
      child: Actions(
        actions: <Type, Action<Intent>>{
          DismissIntent: CallbackAction<DismissIntent>(
            onInvoke: (_) {
              if (onDismiss != null) {
                onDismiss!();
              } else {
                Navigator.of(context).maybePop();
              }
              return null;
            },
          ),
        },
        child: FocusScope(autofocus: true, child: child),
      ),
    );
  }
}

/// High-contrast confirmation dialog supporting optional phrase confirmation
/// (e.g., typing "确认删除"), Escape dismissal, and >=48dp action targets.
class OpticalConfirmDialog extends StatefulWidget {
  const OpticalConfirmDialog({
    super.key,
    required this.title,
    required this.message,
    this.confirmLabel = '确认',
    this.cancelLabel = '取消',
    this.destructive = false,
    this.requiredPhrase,
    this.phraseHint,
  });

  final String title;
  final String message;
  final String confirmLabel;
  final String cancelLabel;
  final bool destructive;
  final String? requiredPhrase;
  final String? phraseHint;

  static Future<String?> show(
    BuildContext context, {
    required String title,
    required String message,
    String confirmLabel = '确认',
    String cancelLabel = '取消',
    bool destructive = false,
    String? requiredPhrase,
    String? phraseHint,
  }) {
    return showOpticalDialog<String>(
      context: context,
      builder: (dialogCtx) => OpticalConfirmDialog(
        title: title,
        message: message,
        confirmLabel: confirmLabel,
        cancelLabel: cancelLabel,
        destructive: destructive,
        requiredPhrase: requiredPhrase,
        phraseHint: phraseHint,
      ),
    );
  }

  @override
  State<OpticalConfirmDialog> createState() => _OpticalConfirmDialogState();
}

class _OpticalConfirmDialogState extends State<OpticalConfirmDialog> {
  final TextEditingController _phraseController = TextEditingController();
  String? _mismatchError;

  @override
  void dispose() {
    _phraseController.dispose();
    super.dispose();
  }

  void _submit() {
    final requiredPhrase = widget.requiredPhrase;
    if (requiredPhrase != null) {
      final typed = _phraseController.text.trim();
      if (typed != requiredPhrase) {
        setState(() {
          _mismatchError = '请输入精确口令「$requiredPhrase」';
        });
        return;
      }
      Navigator.of(context).pop(typed);
      return;
    }
    Navigator.of(context).pop('confirmed');
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final accent = widget.destructive ? theme.statusError : theme.primary;
    return Shortcuts(
      shortcuts: const <ShortcutActivator, Intent>{
        SingleActivator(LogicalKeyboardKey.escape): DismissIntent(),
      },
      child: Actions(
        actions: <Type, Action<Intent>>{
          DismissIntent: CallbackAction<DismissIntent>(
            onInvoke: (_) {
              Navigator.of(context).pop(null);
              return null;
            },
          ),
        },
        child: Dialog(
          backgroundColor: theme.surface,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(22),
            side: BorderSide(color: theme.rimBorder),
          ),
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 440),
            child: Padding(
              padding: const EdgeInsets.all(20),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      OrchestellaIcon(
                        widget.destructive
                            ? OrchestellaIconAssets.icSymWarning
                            : OrchestellaIconAssets.icSymInfo,
                        size: 20,
                        color: accent,
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Semantics(
                          header: true,
                          child: Text(
                            widget.title,
                            style: Theme.of(context).textTheme.titleMedium
                                ?.copyWith(
                                  color: theme.text,
                                  fontWeight: FontWeight.w700,
                                ),
                          ),
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 10),
                  Text(
                    widget.message,
                    style: Theme.of(context).textTheme.bodyMedium
                        ?.copyWith(color: theme.textDim),
                  ),
                  if (widget.requiredPhrase != null) ...[
                    const SizedBox(height: 14),
                    TextField(
                      key: const ValueKey('confirm_dialog_phrase_field'),
                      controller: _phraseController,
                      onChanged: (_) {
                        if (_mismatchError != null) {
                          setState(() => _mismatchError = null);
                        }
                      },
                      onSubmitted: (_) => _submit(),
                      decoration: InputDecoration(
                        labelText:
                            widget.phraseHint ??
                            '输入「${widget.requiredPhrase}」确认',
                        errorText: _mismatchError,
                        filled: true,
                        fillColor: theme.surfaceRaised,
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(12),
                        ),
                      ),
                    ),
                  ],
                  const SizedBox(height: 18),
                  Wrap(
                    alignment: WrapAlignment.end,
                    spacing: 10,
                    runSpacing: 8,
                    children: [
                      ConstrainedBox(
                        constraints: const BoxConstraints(
                          minHeight: 48,
                          minWidth: 76,
                        ),
                        child: TextButton(
                          key: const ValueKey('confirm_dialog_cancel_btn'),
                          onPressed: () => Navigator.of(context).pop(null),
                          child: Text(
                            widget.cancelLabel,
                            style: TextStyle(color: theme.textDim),
                          ),
                        ),
                      ),
                      ConstrainedBox(
                        constraints: const BoxConstraints(
                          minHeight: 48,
                          minWidth: 96,
                        ),
                        child: FilledButton(
                          key: const ValueKey('confirm_dialog_confirm_btn'),
                          onPressed: _submit,
                          style: FilledButton.styleFrom(
                            backgroundColor: accent,
                            foregroundColor: widget.destructive
                                ? (theme.isDark
                                      ? const Color(0xFF410E0B)
                                      : Colors.white)
                                : theme.onPrimary,
                            shape: RoundedRectangleBorder(
                              borderRadius: BorderRadius.circular(12),
                            ),
                          ),
                          child: Text(widget.confirmLabel),
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// Action entry for [OpticalActionMenu].
class OpticalMenuAction {
  const OpticalMenuAction({
    required this.id,
    required this.label,
    required this.iconAsset,
    this.destructive = false,
    this.enabled = true,
  });

  final String id;
  final String label;
  final String iconAsset;
  final bool destructive;
  final bool enabled;
}

/// High-contrast bounded action sheet menu with >=48dp rows and Escape/Back dismiss.
class OpticalActionMenu {
  static Future<String?> show(
    BuildContext context, {
    required String title,
    String? subtitle,
    required List<OpticalMenuAction> actions,
  }) {
    final optical = OpticalTheme.of(context);
    return showModalBottomSheet<String>(
      context: context,
      backgroundColor: Colors.transparent,
      isScrollControlled: true,
      builder: (sheetCtx) => OpticalTheme(
        data: optical,
        child: OpticalBottomSheet(
          title: title,
          subtitle: subtitle,
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              for (final act in actions)
                Padding(
                  padding: const EdgeInsets.only(bottom: 6),
                  child: Material(
                    color: optical.surfaceRaised,
                    borderRadius: BorderRadius.circular(14),
                    child: InkWell(
                      key: ValueKey('menu_action_${act.id}'),
                      borderRadius: BorderRadius.circular(14),
                      onTap: act.enabled
                          ? () => Navigator.of(sheetCtx).pop(act.id)
                          : null,
                      child: ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 50),
                        child: Padding(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 14,
                            vertical: 10,
                          ),
                          child: Row(
                            children: [
                              OrchestellaIcon(
                                act.iconAsset,
                                size: 19,
                                color: !act.enabled
                                    ? optical.textDim.withValues(alpha: 0.45)
                                    : (act.destructive
                                          ? optical.statusError
                                          : optical.primary),
                              ),
                              const SizedBox(width: 12),
                              Expanded(
                                child: Text(
                                  act.label,
                                  style: Theme.of(sheetCtx).textTheme.bodyMedium
                                      ?.copyWith(
                                        color: !act.enabled
                                            ? optical.textDim.withValues(
                                                alpha: 0.5,
                                              )
                                            : (act.destructive
                                                  ? optical.statusError
                                                  : optical.text),
                                        fontWeight: FontWeight.w600,
                                      ),
                                ),
                              ),
                            ],
                          ),
                        ),
                      ),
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

/// Shared optical bottom sheet container (solid high-contrast content pane,
/// crisp directional border, safe-area inset, and >=48dp close button).
class OpticalBottomSheet extends StatelessWidget {
  const OpticalBottomSheet({
    super.key,
    required this.title,
    this.subtitle,
    required this.child,
  });

  final String title;
  final String? subtitle;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return SafeArea(
      top: false,
      child: Padding(
        padding: EdgeInsets.fromLTRB(
          12,
          12,
          12,
          MediaQuery.viewInsetsOf(context).bottom + 12,
        ),
        child: Center(
          heightFactor: 1.0,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 540),
            child: DecoratedBox(
              decoration: BoxDecoration(
                color: theme.surface,
                borderRadius: BorderRadius.circular(24),
                border: Border.all(color: theme.rimBorder),
              ),
              child: Padding(
                padding: const EdgeInsets.fromLTRB(18, 14, 18, 18),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Center(
                      child: ExcludeSemantics(
                        child: Container(
                          width: 36,
                          height: 4,
                          decoration: BoxDecoration(
                            color: theme.divider,
                            borderRadius: BorderRadius.circular(2),
                          ),
                        ),
                      ),
                    ),
                    const SizedBox(height: 12),
                    Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Semantics(
                                header: true,
                                child: Text(
                                  title,
                                  style: Theme.of(context).textTheme.titleMedium
                                      ?.copyWith(
                                        color: theme.text,
                                        fontWeight: FontWeight.w700,
                                      ),
                                ),
                              ),
                              if (subtitle != null && subtitle!.isNotEmpty) ...[
                                const SizedBox(height: 2),
                                Text(
                                  subtitle!,
                                  style: Theme.of(context).textTheme.bodySmall
                                      ?.copyWith(color: theme.textDim),
                                ),
                              ],
                            ],
                          ),
                        ),
                        SizedBox(
                          width: 48,
                          height: 48,
                          child: IconButton(
                            tooltip: '关闭',
                            onPressed: () => Navigator.of(context).pop(),
                            icon: Icon(Icons.close_rounded, color: theme.text),
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    Flexible(child: SingleChildScrollView(child: child)),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
