package io.github.nyzeep.orchestella

import android.util.Base64
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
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

/** The renderer gets exactly the verified bytes. It never sees credentials or connects to the relay. */
internal class WebLabPreview(
    activity: ComponentActivity,
    name: String,
    port: Int,
    page: ByteArray,
    stop: () -> Unit,
) : AutoCloseable {
    private val dialog = ComponentDialog(activity)
    private val view = WebView(activity)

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
        }
        view.loadData(Base64.encodeToString(page, Base64.NO_WRAP), "text/html; charset=utf-8", "base64")
        column.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        column.addView(MaterialButton(activity).apply {
            text = "停止预览并返回项目"
            OeLegacyViewStyle.action(this)
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        dialog.setContentView(column)
        dialog.setOnDismissListener { stop() }
    }

    fun show() {
        dialog.show()
        dialog.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
    }

    override fun close() {
        dialog.setOnDismissListener(null)
        dialog.dismiss()
        (view.parent as? LinearLayout)?.removeView(view)
        view.destroy()
    }
}
