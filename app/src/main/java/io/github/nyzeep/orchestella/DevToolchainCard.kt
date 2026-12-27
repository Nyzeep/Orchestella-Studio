package io.github.nyzeep.orchestella

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle
import io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle.ButtonSize
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier

/** Uses the same read-only draft as the Flutter guest feature screen. */
object DevToolchainCard {

    fun commandFor(distro: String): String = DevToolchainPolicy.guide(distro).command

    /** Builds the card and appends it to [container]; returns the created root view. */
    fun attach(
        activity: Activity,
        container: LinearLayout,
        distro: String,
        instanceId: String,
        bridgeToken: String?,
        atTop: Boolean = false,
    ): View {
        val guide = DevToolchainPolicy.guide(distro)
        val command = guide.command
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 16, 0, 8)
        }
        root.addView(TextView(activity).apply {
            text = "检查开发工具"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
        })
        val selected = instanceId.isNotBlank() && ExecutionSessionRegistry.getLiveSession(instanceId)?.isAlive == true
        root.addView(TextView(activity).apply {
            text = if (selected) guide.description else "请先选择并启动实例，再检查开发工具。"
            textSize = 13f
            setPadding(0, 6, 0, 6)
        })
        if (!selected) {
            if (atTop) container.addView(root, 0) else container.addView(root)
            return root
        }
        root.addView(TextView(activity).apply {
            text = command
            textSize = 12f
            typeface = OeLegacyViewStyle.monoTypeface(activity)
            setPadding(0, 4, 0, 8)
            setTextIsSelectable(true)
        })
        val actionHeight = activity.resources.getDimensionPixelSize(R.dimen.oe_btn_h_secondary)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
        }
        fun toolchainButton() = MaterialButton(activity).apply {
            val labelTypeface = typeface
            val spacing = lineSpacingExtra
            val multiplier = lineSpacingMultiplier
            OeLegacyViewStyle.action(this, ButtonSize.COMPACT)
            typeface = labelTypeface
            textSize = 11f
            setLineSpacing(spacing, multiplier)
        }
        val fillIn = toolchainButton().apply {
            text = "预填检查命令"
            setOnClickListener {
                if (ExecutionSessionRegistry.get(instanceId) == null) {
                    Toast.makeText(activity, "实例未运行：先开机，再把命令粘贴到终端", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                activity.startActivity(
                    DualModeNavigation.createTerminalIntent(activity, instanceId, bridgeToken ?: "")
                        .putExtra(TerminalActivity.EXTRA_COMMAND_DRAFT, command)
                )
            }
        }
        ThemeApplier.setRole(fillIn, ThemeApplier.Role.SECONDARY_ACTION)
        val copy = toolchainButton().apply {
            text = "复制检查命令"
            setOnClickListener {
                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Orchestella 开发工具链", command))
                Toast.makeText(activity, "命令已复制", Toast.LENGTH_SHORT).show()
            }
        }
        ThemeApplier.setRole(copy, ThemeApplier.Role.SECONDARY_ACTION)
        row.addView(fillIn, LinearLayout.LayoutParams(0, actionHeight, 1f))
        row.addView(copy, LinearLayout.LayoutParams(0, actionHeight, 1f).apply {
            marginStart = activity.resources.getDimensionPixelSize(R.dimen.oe_space_xs)
        })
        root.addView(row)
        if (atTop) container.addView(root, 0) else container.addView(root)
        return root
    }
}
