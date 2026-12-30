package io.github.nyzeep.orchestella

import android.util.Base64
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import com.google.android.material.button.MaterialButton
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle
import io.github.nyzeep.orchestella.ui.design.tokens.OeTypeRole
import io.github.nyzeep.orchestella.ui.theme.ThemeStore

internal enum class WebLabExit { CLOSED, RENDERER_GONE }

/** Main-thread callbacks may re-enter during dismissal or provider destruction. */
internal class WebLabWindow<V : Any>(
    view: V,
    private val dispose: (V) -> Unit,
    private val finish: (WebLabExit) -> Unit,
) : AutoCloseable {
    private var current: V? = view
    val active get() = current != null

    fun rendererGone(view: V): Boolean {
        // Other windows sharing this renderer receive their own callbacks.
        if (current === view) end(WebLabExit.RENDERER_GONE)
        return true
    }

    override fun close() = end(WebLabExit.CLOSED)

    private fun end(reason: WebLabExit) {
        val view = current ?: return
        current = null
        try { dispose(view) } catch (_: RuntimeException) {
            // A dead provider must not prevent the service and listener from retiring.
        } finally { finish(reason) }
    }
}

/** The renderer gets exactly the verified bytes. It never sees credentials or connects to the relay. */
internal class WebLabPreview(
    activity: ComponentActivity,
    name: String,
    port: Int,
    page: ByteArray,
    stop: (WebLabExit) -> Unit,
) : AutoCloseable {
    private val dialog = ComponentDialog(activity)
    private val owner: WebLabWindow<WebView>

    init {
        val gap = activity.resources.getDimensionPixelSize(R.dimen.oe_space_md)
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ThemeStore(activity).resolve().background)
        }
        column.addView(TextView(activity).apply {
            OeLegacyViewStyle.text(this, OeTypeRole.Caption)
            text = "$name · 仅本机 · 只读\n127.0.0.1:$port · 已核对网页内容"
            setPadding(gap, gap, gap, gap)
        })
        val view = WebView(activity)
        owner = WebLabWindow(view, ::dispose, stop)
        try {
            attach(view, column, page)
        } catch (failure: RuntimeException) {
            owner.close()
            throw failure
        }
    }

    private fun attach(view: WebView, column: LinearLayout, page: ByteArray) {
        view.settings.apply {
            javaScriptEnabled = false
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest) = true
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) = owner.rendererGone(view)
        }
        column.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        column.addView(MaterialButton(column.context).apply {
            text = "停止预览并返回项目"
            OeLegacyViewStyle.action(this)
            setOnClickListener { owner.close() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        dialog.setContentView(column)
        dialog.setOnDismissListener { owner.close() }
        view.loadData(Base64.encodeToString(page, Base64.NO_WRAP), "text/html; charset=utf-8", "base64")
    }

    fun show() {
        if (!owner.active) return
        dialog.show()
        dialog.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
    }

    override fun close() = owner.close()

    private fun dispose(view: WebView) {
        try {
            dialog.setOnDismissListener(null)
            dialog.dismiss()
        } finally {
            try { (view.parent as? ViewGroup)?.removeView(view) } finally { view.destroy() }
        }
    }
}
