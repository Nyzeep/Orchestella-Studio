package io.github.nyzeep.orchestella.ui.theme

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.database.DataSetObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckedTextView
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListAdapter
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.SpinnerAdapter
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.navigation.NavigationView
import com.google.android.material.progressindicator.BaseProgressIndicator
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.textfield.TextInputLayout
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Shapes
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.Executors
import io.github.nyzeep.orchestella.ui.theme.ThemeColors.Role as ColorRole
import io.github.nyzeep.orchestella.ui.theme.ThemeColors.SurfaceTier as CardTier

/**
 * Recolors existing Android Views without replacing their layout, corners, or typography.
 * ThemeStore installs the lifecycle bridge; bind() also covers the first Activity immediately.
 * Terminal renderers consume ThemeStore separately; guest surfaces and brand artwork are excluded.
 */
object ThemeApplier {
    enum class Role { AUTO, PRIMARY_ACTION, SECONDARY_ACTION, DANGER_ACTION, DIALOG_TEXT_ACTION, NAVIGATION, PRESERVE }

    private val main = Handler(Looper.getMainLooper())
    private val bindings = WeakHashMap<View, ViewBinding>()
    private val roles = WeakHashMap<View, Role>()
    private val surfaceTiersByView = WeakHashMap<View, CardTier>()
    private val dialogs = WeakHashMap<Dialog, RootBinding>()
    private var registration: Registration? = null

    @JvmStatic
    internal fun isComposeOnlyHost(activity: Activity): Boolean =
        activity is io.github.nyzeep.orchestella.MainActivity ||
            activity is io.github.nyzeep.orchestella.ConnectionPagesActivity ||
            activity is io.github.nyzeep.orchestella.AboutActivity ||
            activity is io.github.nyzeep.orchestella.GuestFeaturesActivity

    /** Safe to call repeatedly. Uses only application context and existing appearance preferences. */
    @JvmStatic
    fun install(context: Context) {
        val app = context.applicationContext as? Application ?: return
        if (registration?.app === app) return
        registration = Registration(app).also { it.start() }
        if (context is Activity && !isComposeOnlyHost(context)) {
            val reference = WeakReference(context)
            main.post { reference.get()?.takeUnless { it.isDestroyed }?.let(::bind) }
        }
    }

    /** Call before super.onCreate when possible, so light/dark resources inflate consistently. */
    @JvmStatic
    fun prepare(activity: Activity) {
        install(activity)
        if (activity is AppCompatActivity) registration?.store?.applyNightMode(activity)
    }

    /** Call after setContentView and initial View binding. Later Activities are bound automatically. */
    @JvmStatic
    fun bind(activity: Activity) {
        install(activity)
        if (isComposeOnlyHost(activity)) return
        registration?.bind(activity)
    }

    /** Apply to a new card, navigation group or other subtree after updating its UI state. */
    @JvmStatic
    @JvmOverloads
    fun apply(root: View, theme: AppTheme = ThemeStore(root.context).resolve(root.context)) {
        val store = ThemeStore(root.context)
        walk(root, theme, force = true,
            surfacePct = store.surfaceOpacityPercent(),
            hasBackdrop = store.backgroundUri() != null)
    }

    /** Call after show(); Dialog windows are separate from the Activity content tree. */
    @JvmStatic
    @JvmOverloads
    fun apply(dialog: Dialog, destructiveConfirmation: Boolean = false) {
        val theme = ThemeStore(dialog.context).resolve(dialog.context)
        if (dialog is AlertDialog) {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.let { confirmation ->
                if (destructiveConfirmation) {
                    setRole(confirmation, Role.DANGER_ACTION)
                } else if (roles[confirmation] == null) {
                    setRole(confirmation, Role.DIALOG_TEXT_ACTION)
                }
            }
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.let { setRole(it, Role.DIALOG_TEXT_ACTION) }
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.let { setRole(it, Role.DIALOG_TEXT_ACTION) }
        }
        dialog.window?.let { window ->
            window.setBackgroundDrawable(ColorDrawable(theme.surface))
            val root = window.decorView as? ViewGroup ?: return@let
            val binding = dialogs[dialog]?.takeIf { it.root.get() === root } ?: RootBinding(root, theme).also {
                dialogs[dialog] = it
                // ListView choice rows are often inflated after show(); catch those on the first layout.
                val layout = ViewTreeObserver.OnGlobalLayoutListener {
                    it.root.get()?.let { root -> walk(root, it.theme, false, surfacePct = it.surfaceOpacity) }
                }
                it.listener = layout
                root.viewTreeObserver.addOnGlobalLayoutListener(layout)
                root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(view: View) = Unit
                    override fun onViewDetachedFromWindow(view: View) {
                        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnGlobalLayoutListener(layout)
                        view.removeOnAttachStateChangeListener(this)
                    }
                })
            }
            binding.theme = theme
            val dialogStore = ThemeStore(dialog.context)
            binding.surfaceOpacity = dialogStore.surfaceOpacityPercent()
            walk(root, theme, force = true,
                surfacePct = binding.surfaceOpacity,
                hasBackdrop = dialogStore.backgroundUri() != null)
        }
    }

    /** An explicit role takes precedence over legacy color inference. PRESERVE excludes a subtree. */
    @JvmStatic
    fun setRole(view: View, role: Role) {
        if (roles[view] == role) return
        roles[view] = role
        bindings.remove(view)
    }

    /**
     * Explicit surface-tier registration, mirroring [setRole]: the extension point
     * future UI rounds use instead of growing name-sniffing arms. Overrides the
     * id-keyed archive table ([ThemeColors.surfaceTierFor]); applies on the next
     * walk of the view.
     */
    @JvmStatic
    fun setSurfaceTier(view: View, tier: CardTier) {
        if (surfaceTiersByView[view] == tier) return
        surfaceTiersByView[view] = tier
        bindings.remove(view)
    }

    private class ViewBinding(
        var textRole: ColorRole,
        var backgroundRole: ColorRole,
        var buttonRole: Role,
    ) {
        var theme: AppTheme? = null
        var background = WeakReference<Drawable>(null)
        var backgroundColor: Int? = null
        var textColor: Int? = null
        var selected = false
        var enabled = true
        var checked = false
        var containerFill: Int? = null
        var surfaceTier: CardTier? = null
    }

    private class RootBinding(root: ViewGroup, var theme: AppTheme) {
        val root = WeakReference(root)
        var wallpaper: String? = null
        var applied = false
        var cornerRadius = -1
        var surfaceOpacity = SurfaceOpacity.MAX_PERCENT
        var listener: ViewTreeObserver.OnGlobalLayoutListener? = null
    }

    private class Registration(val app: Application) : Application.ActivityLifecycleCallbacks {
        val prefs = app.getSharedPreferences(ThemeStore.PREFS_NAME, Context.MODE_PRIVATE)
        val store = ThemeStore(prefs, app)
        val activities = WeakHashMap<Activity, RootBinding>()
        private var imageUri: String? = null
        private var image: Bitmap? = null
        private var imageGeneration = 0
        private val imageExecutor by lazy { Executors.newSingleThreadExecutor() }
        // SharedPreferences retains weak listener references; this owner retains it strongly.
        private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            main.post {
                activities.keys.toList().filterNot { it.isDestroyed }.forEach(::bind)
                dialogs.keys.toList().filter { it.isShowing }.forEach { apply(it) }
            }
        }

        fun start() {
            app.registerActivityLifecycleCallbacks(this)
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }

        fun bind(activity: Activity) {
            if (activity.isDestroyed || isComposeOnlyHost(activity)) return
            // Live changes only repaint: changing the delegate here would recreate in-flight editors/wizards.
            val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
            val theme = store.resolve(app)
            val binding = activities[activity]?.takeIf { it.root.get() === content } ?: RootBinding(content, theme).also {
                activities.remove(activity)?.let(::detach)
                activities[activity] = it
                val weakRoot = it.root
                val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
                    weakRoot.get()?.let { root ->
                        walk(
                            root,
                            it.theme,
                            force = false,
                            surfacePct = it.surfaceOpacity,
                            hasBackdrop = it.wallpaper != null,
                        )
                    }
                }
                it.listener = layoutListener
                content.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
            }
            val changed = binding.theme != theme
            binding.theme = theme
            val radius = store.cornerRadiusDp()
            val radiusChanged = binding.cornerRadius != radius
            binding.cornerRadius = radius
            val opacity = store.surfaceOpacityPercent()
            val opacityChanged = binding.surfaceOpacity != opacity
            binding.surfaceOpacity = opacity
            val terminal = activity.javaClass.simpleName == "TerminalActivity"
            // Wallpaper belongs behind app chrome, never over terminal or guest pixels.
            val uri = if (terminal || activity.javaClass.simpleName == "DesktopActivity") null else store.backgroundUri()
            walk(content, theme, force = changed || radiusChanged || opacityChanged,
                surfacePct = opacity, hasBackdrop = uri != null)
            val background = if (terminal) theme.terminalBackground else theme.background
            activity.window.setBackgroundDrawable(ColorDrawable(background))
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            controller.isAppearanceLightStatusBars = !theme.isDark
            controller.isAppearanceLightNavigationBars = !theme.isDark
            activity.window.statusBarColor = background
            activity.window.navigationBarColor = background
            val page = content.getChildAt(0) ?: return
            if (!binding.applied || changed || binding.wallpaper != uri || page.background == null) {
                binding.applied = true
                binding.wallpaper = uri
                page.setBackgroundColor(background)
                bindings[page]?.let {
                    it.backgroundRole = ColorRole.BACKGROUND
                    it.background = WeakReference(page.background)
                    it.backgroundColor = background
                }
                if (uri != null) requestImage(uri)
            }
            if (uri != null && imageUri == uri && image != null && page.background !is LayerDrawable) {
                setWallpaper(page, image!!, theme)
            }
        }

        private fun requestImage(uri: String) {
            if (uri == imageUri) return // One attempt per selection; revoked access does not retry in a layout loop.
            imageUri = uri
            image = null
            val generation = ++imageGeneration
            if (!uri.startsWith("content://")) return
            imageExecutor.execute {
                val decoded = try {
                    val parsed = Uri.parse(uri)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    app.contentResolver.openInputStream(parsed)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
                        var sample = 1
                        while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) sample *= 2
                        val options = BitmapFactory.Options().apply { inSampleSize = sample }
                        app.contentResolver.openInputStream(parsed)?.use { BitmapFactory.decodeStream(it, null, options) }
                    }
                } catch (_: Exception) {
                    null // Keep the user's saved selection; fall back to the theme's solid background.
                } catch (_: OutOfMemoryError) {
                    null
                }
                main.post {
                    if (generation == imageGeneration) {
                        image = decoded
                        activities.keys.toList().filterNot { it.isDestroyed }.forEach(::bind)
                    }
                }
            }
        }

        private fun detach(binding: RootBinding) {
            binding.root.get()?.viewTreeObserver?.takeIf { it.isAlive }?.let { observer ->
                binding.listener?.let(observer::removeOnGlobalLayoutListener)
            }
        }

        override fun onActivityCreated(activity: Activity, state: Bundle?) = bind(activity)
        override fun onActivityStarted(activity: Activity) = bind(activity)
        override fun onActivityResumed(activity: Activity) = bind(activity)
        override fun onActivityDestroyed(activity: Activity) { activities.remove(activity)?.let(::detach) }
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    }

    private fun setWallpaper(page: View, bitmap: Bitmap, theme: AppTheme) {
        // Same cover-crop contract as the terminal background: fill the page, never stretch.
        val image = io.github.nyzeep.orchestella.CoverCropDrawable(page.resources, bitmap)
        page.background = LayerDrawable(arrayOf(image, ColorDrawable((theme.background and 0x00FFFFFF) or 0xB0000000.toInt())))
        // The root is an intentional composite, not a legacy solid to remap on the next layout.
        bindings[page]?.let { it.background = WeakReference(page.background); it.backgroundColor = null }
    }

    private fun walk(view: View, theme: AppTheme, force: Boolean, containerFill: Int? = null,
        surfacePct: Int = SurfaceOpacity.MAX_PERCENT, hasBackdrop: Boolean = false) {
        val name = resourceName(view)
        if (roles[view] == Role.PRESERVE || view is SurfaceView || view is TextureView ||
            view.javaClass.simpleName.contains("TerminalView") || name.contains("wayland_surface")) return
        val currentBackground = backgroundColor(view)
        val currentText = (view as? TextView)?.currentTextColor
        val checked = (view as? CompoundButton)?.isChecked ?: (view as? MaterialButton)?.isChecked ?: false
        val selected = view.isSelected || checked
        val state = bindings.getOrPut(view) {
            ViewBinding(
                inferTextRole(view, currentText ?: theme.text, theme),
                inferBackgroundRole(currentBackground ?: theme.surface, theme),
                roles[view]?.takeUnless { it == Role.AUTO } ?: when {
                    listOf("delete", "force_stop", "emergency_stop").any(name::contains) -> Role.DANGER_ACTION
                    view is Button && (currentBackground == Color.TRANSPARENT ||
                        (view is MaterialButton && view.strokeWidth > 0)) -> Role.SECONDARY_ACTION
                    else -> Role.PRIMARY_ACTION
                },
            ).also { it.surfaceTier = surfaceTiersByView[view] ?: ThemeColors.surfaceTierFor(name) }
        }
        val backgroundChanged = state.background.get() !== view.background || state.backgroundColor != currentBackground
        if (state.theme == null || backgroundChanged) {
            state.backgroundRole = inferBackgroundRole(currentBackground ?: theme.surface, theme)
        }
        if (force || state.theme != theme || backgroundChanged || state.textColor != currentText ||
            state.selected != selected || state.enabled != view.isEnabled || state.checked != checked ||
            state.containerFill != containerFill) {
            colorView(view, name, theme, state, containerFill, surfacePct, hasBackdrop)
            state.theme = theme
            state.background = WeakReference(view.background)
            state.backgroundColor = backgroundColor(view)
            state.textColor = (view as? TextView)?.currentTextColor
            state.selected = selected
            state.enabled = view.isEnabled
            state.checked = checked
            state.containerFill = containerFill
        }
        // Material navigation manages its own checked state and internal item backgrounds.
        if (view is NavigationBarView || view is NavigationView) return
        if (view is ViewGroup) {
            val childFill = when {
                roles[view] == Role.NAVIGATION -> if (selected) theme.primary else theme.surface
                view is MaterialCardView && view.strokeWidth == 0 -> view.cardBackgroundColor.defaultColor
                currentBackground != null && Color.alpha(currentBackground) > 200 &&
                    state.backgroundRole in setOf(ColorRole.PRIMARY, ColorRole.ACCENT, ColorRole.TEXT) ->
                    ThemeColors.color(theme, state.backgroundRole)
                else -> containerFill
            }
            for (index in 0 until view.childCount) walk(view.getChildAt(index), theme, force, childFill, surfacePct, hasBackdrop)
        }
    }

    private fun colorView(view: View, name: String, theme: AppTheme, binding: ViewBinding,
        containerFill: Int?, surfacePct: Int = SurfaceOpacity.MAX_PERCENT,
        hasBackdrop: Boolean = false) {
        val outline = ThemeColors.color(theme, ColorRole.OUTLINE)
        val hairline = ThemeColors.hairline(theme)
        val muted = ThemeColors.color(theme, ColorRole.MUTED)
        val disabled = ThemeColors.disabledInk(theme)
        val actionColor = if (binding.buttonRole == Role.DANGER_ACTION) Oe3Colors.resolve(theme).error else theme.primary
        val primaryInk = ThemeColors.onColor(actionColor)
        val effectiveSurface = SurfaceOpacity.resolveSurfaceColor(
            theme.surface, theme.background, theme.text, surfacePct, hasBackdrop)
        val normalInk = ThemeColors.readable(theme.text, containerFill ?: theme.surface)
        when (view) {
            is MaterialCardView -> {
                val fill = if (view.strokeWidth == 0) {
                    val store = ThemeStore(view.context)
                    val colors = Oe3Colors.resolve(theme, pureBlack = theme.isDark && store.uiPureBlack())
                    val radius = (store.cornerRadiusDpOrNull()?.toFloat() ?: Oe3Shapes.xl.value) *
                        view.resources.displayMetrics.density
                    if (view.radius != radius) view.radius = radius
                    SurfaceOpacity.resolveSurfaceColor(
                        colors.surface, colors.background, colors.onSurface, surfacePct, hasBackdrop,
                    )
                } else {
                    if (!ThemeColors.isSemanticStrokeName(name)) {
                        view.strokeColor = hairline
                        view.strokeWidth = view.resources.displayMetrics.density.toInt().coerceAtLeast(1)
                    }
                    val existing = existingCardCornerPx(view)
                    val target = ThemeColors.clampCornerRadius(existing, cornerRadiusPx(view))
                    if (target > existing) {
                        view.shapeAppearanceModel = view.shapeAppearanceModel.toBuilder()
                            .setAllCornerSizes(target).build()
                    }
                    effectiveSurface
                }
                view.setCardBackgroundColor(ThemeColors.cardSurfaceFill(binding.surfaceTier, theme, fill))
            }
            is MaterialButton -> {
                val secondary = binding.buttonRole == Role.SECONDARY_ACTION
                val dialogText = binding.buttonRole == Role.DIALOG_TEXT_ACTION
                val face = when {
                    dialogText -> theme.surface
                    secondary && hasBackdrop -> theme.surface
                    secondary -> ColorUtils.compositeColors(effectiveSurface, theme.background)
                    else -> actionColor
                }
                val ink = when {
                    dialogText -> ThemeColors.readable(theme.primary, face)
                    secondary -> ThemeColors.readable(theme.text, face)
                    else -> primaryInk
                }
                val fill = if (dialogText) Color.TRANSPARENT else face
                val activeFill = if (dialogText) Color.TRANSPARENT else actionColor
                val activeInk = if (dialogText) ink else primaryInk
                val disabledFill = if (dialogText) Color.TRANSPARENT else ThemeColors.disabledFill(theme, face)
                // A single state layer gives focus/press feedback and keeps the paired ink readable.
                val emphasizedFill = ThemeColors.pressedFill(face, ink)
                val activeEmphasizedFill = ThemeColors.pressedFill(if (dialogText) face else actionColor, activeInk)
                val textTint = materialButtonStates(
                    disabled, activeInk, ink,
                    ThemeColors.readable(activeInk, activeEmphasizedFill), ThemeColors.readable(ink, emphasizedFill),
                )
                view.backgroundTintList = materialButtonStates(
                    disabledFill, activeFill, fill, activeEmphasizedFill, emphasizedFill,
                )
                view.setTextColor(textTint)
                view.iconTint = textTint
                view.strokeColor = states(hairline, actionColor,
                    if (secondary) ThemeColors.actionEdge(theme) else fill)
                val transparent = ColorStateList.valueOf(Color.TRANSPARENT)
                view.rippleColor = transparent
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (view.background as? RippleDrawable)?.effectColor = transparent
                }
            }
            is MaterialToolbar -> {
                val ink = if (backgroundColor(view) == Color.TRANSPARENT) {
                    ThemeColors.readable(theme.text, theme.background)
                } else {
                    view.setBackgroundColor(theme.background)
                    normalInk
                }
                view.setTitleTextColor(ink)
                view.setSubtitleTextColor(ThemeColors.readable(theme.textDim, theme.background))
                view.navigationIcon = view.navigationIcon?.mutate()?.apply { setTint(ink) }
                view.overflowIcon = view.overflowIcon?.mutate()?.apply { setTint(ink) }
                for (index in 0 until view.menu.size()) {
                    val item = view.menu.getItem(index)
                    item.icon = item.icon?.mutate()?.apply { setTint(ink) }
                }
            }
            is NavigationBarView -> {
                view.setBackgroundColor(effectiveSurface)
                view.itemIconTintList = states(disabled, ThemeColors.readable(theme.primary, theme.surface), muted)
                view.itemTextColor = view.itemIconTintList
            }
            is NavigationView -> {
                view.setBackgroundColor(effectiveSurface)
                view.itemIconTintList = states(disabled, ThemeColors.readable(theme.primary, theme.surface), normalInk)
                view.itemTextColor = view.itemIconTintList
            }
            is TextInputLayout -> {
                // Fields sit one tonal step above their container card
                // (M3 surfaceContainerHigh tactic), still opacity-resolved.
                view.boxBackgroundColor = ThemeColors.surfaceHigh(effectiveSurface, theme.text)
                view.boxStrokeColor = theme.primary
                view.defaultHintTextColor = ColorStateList.valueOf(muted)
                view.hintTextColor = ColorStateList.valueOf(ThemeColors.readable(theme.primary, theme.surface))
            }
            else -> {
                if (hasWallpaperWrapperAncestor(view, name)) {
                    // root_coordinator alone owns page color/wallpaper. Keep theming the wrapper's children.
                    view.backgroundTintList = null
                    view.setBackgroundColor(Color.TRANSPARENT)
                } else if (!ThemeColors.isStatusName(name)) {
                    recolorBackground(view, binding.backgroundRole, theme, outline, effectiveSurface)
                }
            }
        }
        if (view is TextView && view !is MaterialButton && !ThemeColors.isStatusName(name)) {
            val backgroundRole = binding.backgroundRole
            val filled = view.background != null && backgroundColor(view)?.let { Color.alpha(it) > 200 } == true &&
                backgroundRole in setOf(ColorRole.PRIMARY, ColorRole.ACCENT, ColorRole.TEXT)
            val foreground = when {
                filled -> ThemeColors.onColor(ThemeColors.color(theme, backgroundRole))
                view is Button && view !is CompoundButton -> if (binding.buttonRole == Role.SECONDARY_ACTION) normalInk else primaryInk
                else -> ThemeColors.readable(ThemeColors.color(theme, binding.textRole), containerFill ?: theme.surface)
            }
            view.setTextColor(states(disabled, foreground, foreground))
            view.setHintTextColor(muted)
            view.highlightColor = (theme.primary and 0x00FFFFFF) or 0x50000000
            view.compoundDrawableTintList = ColorStateList.valueOf(foreground)
            if (view is Button && view !is CompoundButton) {
                val fill = if (binding.buttonRole == Role.SECONDARY_ACTION) effectiveSurface else actionColor
                val ink = if (binding.buttonRole == Role.SECONDARY_ACTION) normalInk else primaryInk
                // Ghost fill when disabled: the old outline-grey slab read as "broken".
                view.backgroundTintList = pressableStates(
                    ThemeColors.disabledFill(theme, fill), ThemeColors.pressedFill(fill, ink),
                    actionColor, fill)
            }
        }
        if (view is CheckedTextView) view.checkMarkTintList = states(disabled, theme.primary, muted)
        if (view is EditText) view.backgroundTintList = states(outline, theme.primary, outline)
        if (view is CompoundButton) {
            view.buttonTintList = states(disabled, theme.primary, muted)
            if (view is SwitchCompat) {
                view.thumbTintList = states(disabled, primaryInk, normalInk)
                view.trackTintList = states(outline, theme.primary, outline)
            }
        }
        if (view is ProgressBar) {
            if (view is BaseProgressIndicator<*>) {
                view.setIndicatorColor(theme.primary)
                view.trackColor = outline
            } else {
                view.progressTintList = ColorStateList.valueOf(theme.primary)
                view.progressBackgroundTintList = ColorStateList.valueOf(outline)
                view.indeterminateTintList = ColorStateList.valueOf(theme.primary)
            }
        }
        if (view is ImageView && !ThemeColors.isArtworkName(name) && (view is ImageButton || view.imageTintList != null)) {
            view.imageTintList = states(disabled, normalInk, normalInk)
        }
        if (view is Spinner) {
            // Menus pop ABOVE everything: the highest surface tier (M3 menus use
            // surfaceContainerHigh), still derived from the opacity-resolved surface.
            view.setPopupBackgroundDrawable(ColorDrawable(ThemeColors.surfaceHigh(effectiveSurface, theme.text)))
            val adapter = view.adapter
            if (adapter != null && adapter !is ThemeSpinnerAdapter) {
                val selection = view.selectedItemPosition
                view.adapter = ThemeSpinnerAdapter(adapter, view.context)
                if (selection >= 0) view.setSelection(selection, false)
            }
        }
        if (roles[view] == Role.NAVIGATION) {
            view.backgroundTintList = states(outline, theme.primary, effectiveSurface)
            if (view is TextView) view.setTextColor(states(disabled, primaryInk, muted))
        }
    }

    /**
     * Repaints an inflated XML background in the resolved theme role.
     *
     * [surfaceFill] is the already-opacity-resolved SURFACE color: before
     * session 19 every surface role was repainted fully opaque, which is why
     * the opacity slider only moved the three call sites that composed the
     * color themselves. Every surface-role fill now goes through this value,
     * so the slider reaches cards, pills, bars and drawer rows alike.
     */
    private fun recolorBackground(view: View, role: ColorRole, theme: AppTheme, outline: Int, surfaceFill: Int) {
        val drawable = view.background?.mutate() ?: return
        // Wells (banners/info strips sitting directly on the page) take the
        // surfaceLow tier instead of the full card surface, completing the
        // background → well → card → raised-control ladder (oe_design_tokens).
        val resolvedFill = when {
            isWell(view) -> ThemeColors.surfaceLow(theme.background, surfaceFill)
            role == ColorRole.SURFACE -> surfaceFill
            else -> ThemeColors.color(theme, role)
        }
        fun update(background: Drawable) {
            when (background) {
                is RippleDrawable -> {
                    background.setColor(ColorStateList.valueOf((theme.primary and 0x00FFFFFF) or 0x30000000))
                    for (index in 0 until background.numberOfLayers) update(background.getDrawable(index))
                }
                is ColorDrawable -> if (Color.alpha(background.color) != 0) background.color = resolvedFill
                is GradientDrawable -> {
                    val fill = background.color?.defaultColor
                    if (fill != null && Color.alpha(fill) != 0) background.setColor(resolvedFill)
                    background.colors?.let { colors ->
                        background.colors = colors.map { ThemeColors.color(theme, inferBackgroundRole(it, theme)) }.toIntArray()
                    }
                    // 1dp on-palette hairline: the legacy 1.5dp grey outline band was the
                    // "cheap grey border" the dashboard cards showed on every theme.
                    background.setStroke(view.resources.displayMetrics.density.toInt().coerceAtLeast(1), ThemeColors.hairline(theme))
                    val radiusPx = cornerRadiusPx(view)
                    if (radiusPx > 0f) {
                        background.cornerRadius = ThemeColors.clampCornerRadius(existingCornerPx(background), radiusPx)
                    }
                }
                is MaterialShapeDrawable -> {
                    background.fillColor = ColorStateList.valueOf(resolvedFill)
                    background.strokeColor = ColorStateList.valueOf(outline)
                }
                // Includes custom image composites: keep the picked bitmap intact.
                is LayerDrawable -> if ((0 until background.numberOfLayers).none { background.getDrawable(it) is BitmapDrawable }) {
                    for (index in 0 until background.numberOfLayers) update(background.getDrawable(index))
                }
            }
        }
        update(drawable)
        view.backgroundTintList?.let { view.backgroundTintList = ColorStateList.valueOf(resolvedFill) }
    }

    /**
     * Corner-radius token in pixels; zero means "keep the current geometry untouched".
     *
     * Session 25 raised the default from 0dp to 16dp, so every consumer merges the
     * token through [ThemeColors.clampCornerRadius]: only-grow, never shrink. That
     * keeps pill status badges, circular icon bases and oversized cards intact while
     * button-like geometry still picks up the product's rounded look.
     */
    private fun cornerRadiusPx(view: View): Float =
        ThemeStore(view.context).cornerRadiusDp() * view.resources.displayMetrics.density

    /** Widest existing corner on an inflated drawable; per-corner radii use their maximum. */
    private fun existingCornerPx(background: GradientDrawable): Float {
        val radii = background.cornerRadii
        return if (radii != null && radii.isNotEmpty()) radii.maxOrNull() ?: 0f else background.cornerRadius
    }

    /** Widest existing card corner. Relative sizes need bounds, so fall back to the screen size. */
    private fun existingCardCornerPx(view: MaterialCardView): Float {
        val width = if (view.width > 0) view.width else view.resources.displayMetrics.widthPixels
        val height = if (view.height > 0) view.height else view.resources.displayMetrics.heightPixels
        val bounds = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val model = view.shapeAppearanceModel
        return listOf(model.topLeftCornerSize, model.topRightCornerSize,
            model.bottomRightCornerSize, model.bottomLeftCornerSize).maxOf { it.getCornerSize(bounds) }
    }

    private fun backgroundColor(view: View): Int? = view.backgroundTintList?.defaultColor ?: when (val drawable = view.background) {        is ColorDrawable -> drawable.color
        is GradientDrawable -> drawable.color?.defaultColor
        is MaterialShapeDrawable -> drawable.fillColor?.defaultColor
        else -> null
    }

    private fun inferBackgroundRole(color: Int, theme: AppTheme): ColorRole = when {
        color == Color.TRANSPARENT -> ColorRole.SURFACE
        color == theme.background -> ColorRole.BACKGROUND
        color == theme.surface || color == theme.surfaceTranslucent -> ColorRole.SURFACE
        color == theme.primary -> ColorRole.PRIMARY
        color == theme.accent -> ColorRole.ACCENT
        // Legacy XML surface hexes (e.g. #16171D) collide with light themes' text ink;
        // the explicit surface table must win over the text-ink exact match below or
        // light-mode cold starts paint dashboard cards with dark ink (session 17).
        ThemeColors.isLegacySurfaceHex(color) -> ColorRole.SURFACE
        color == theme.text -> ColorRole.TEXT
        else -> ThemeColors.backgroundRole(color)
    }

    private fun inferTextRole(view: View, color: Int, theme: AppTheme): ColorRole {
        when (color) {
            theme.text -> return ColorRole.TEXT
            theme.textDim -> return ColorRole.MUTED
            theme.primary -> return ColorRole.PRIMARY
            theme.accent -> return ColorRole.ACCENT
        }
        val attrs = listOf(
            com.google.android.material.R.attr.colorOnSurface to ColorRole.TEXT,
            com.google.android.material.R.attr.colorOnSurfaceVariant to ColorRole.MUTED,
            com.google.android.material.R.attr.colorOutline to ColorRole.MUTED,
            com.google.android.material.R.attr.colorPrimary to ColorRole.PRIMARY,
            com.google.android.material.R.attr.colorSecondary to ColorRole.ACCENT,
        )
        val value = TypedValue()
        for ((attr, role) in attrs) {
            if (view.context.theme.resolveAttribute(attr, value, true) && value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT && value.data == color) return role
        }
        return ThemeColors.textRole(color)
    }

    private fun states(disabled: Int, active: Int, normal: Int) = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked),
            intArrayOf(android.R.attr.state_selected), intArrayOf()),
        intArrayOf(disabled, active, active, normal),
    )

    private val materialButtonStateSpecs = arrayOf(
        intArrayOf(-android.R.attr.state_enabled),
        intArrayOf(android.R.attr.state_checked, android.R.attr.state_pressed),
        intArrayOf(android.R.attr.state_selected, android.R.attr.state_pressed),
        intArrayOf(android.R.attr.state_checked, android.R.attr.state_focused),
        intArrayOf(android.R.attr.state_selected, android.R.attr.state_focused),
        intArrayOf(android.R.attr.state_checked),
        intArrayOf(android.R.attr.state_selected),
        intArrayOf(android.R.attr.state_pressed),
        intArrayOf(android.R.attr.state_focused),
        intArrayOf(),
    )

    private fun materialButtonStates(disabled: Int, active: Int, normal: Int, activeEmphasized: Int, emphasized: Int) =
        ColorStateList(materialButtonStateSpecs, intArrayOf(
            disabled, activeEmphasized, activeEmphasized, activeEmphasized, activeEmphasized,
            active, active, emphasized, emphasized, normal,
        ))

    /**
     * Control states with an explicit pressed layer for non-selected controls.
     * Checked/selected win over pressed so an already-active toggle tab never
     * flashes back to a surface fill mid-press (the ripple carries that feedback).
     */
    private fun pressableStates(disabled: Int, pressed: Int, active: Int, normal: Int) = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked),
            intArrayOf(android.R.attr.state_selected), intArrayOf(android.R.attr.state_pressed),
            intArrayOf()),
        intArrayOf(disabled, active, active, pressed, normal),
    )

    private fun resourceName(view: View): String = if (view.id == View.NO_ID) "" else try {
        view.resources.getResourceEntryName(view.id)
    } catch (_: android.content.res.Resources.NotFoundException) { "" }

    /**
     * Renamed from isWallpaperContentWrapper (2026-11-11 U1): the old name collided
     * with [ThemeColors.isWallpaperContentWrapper] while meaning a different thing
     * (view + ancestors vs pure name pair). This one walks the live tree.
     */
    private fun hasWallpaperWrapperAncestor(view: View, name: String): Boolean {
        if (name != "root_container") return false
        var ancestor = view.parent as? View
        while (ancestor != null) {
            if (ThemeColors.isWallpaperContentWrapper(name, resourceName(ancestor))) return true
            ancestor = ancestor.parent as? View
        }
        return false
    }

    /** Wells are page-level banners/strips: ids prefixed "well_" take the surfaceLow tier. */
    private fun isWell(view: View): Boolean = ThemeColors.isWellId(resourceName(view))

    /** Applies both selected rows and popup rows without replacing custom distro artwork/layouts. */
    private class ThemeSpinnerAdapter(private val source: SpinnerAdapter, private val context: Context) : BaseAdapter() {
        init {
            source.registerDataSetObserver(object : DataSetObserver() {
                override fun onChanged() = notifyDataSetChanged()
                override fun onInvalidated() = notifyDataSetInvalidated()
            })
        }
        override fun getCount() = source.count
        override fun getItem(position: Int): Any? = source.getItem(position)
        override fun getItemId(position: Int) = source.getItemId(position)
        override fun hasStableIds() = source.hasStableIds()
        override fun getItemViewType(position: Int) = source.getItemViewType(position)
        override fun getViewTypeCount() = source.viewTypeCount
        override fun isEnabled(position: Int) = (source as? ListAdapter)?.isEnabled(position) ?: true
        override fun areAllItemsEnabled() = (source as? ListAdapter)?.areAllItemsEnabled() ?: true
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            source.getView(position, convertView, parent).also { apply(it, ThemeStore(context).resolve(context)) }
        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
            source.getDropDownView(position, convertView, parent).also {
                val theme = ThemeStore(context).resolve(context)
                apply(it, theme)
                it.setBackgroundColor(theme.surface)
            }
    }
}
