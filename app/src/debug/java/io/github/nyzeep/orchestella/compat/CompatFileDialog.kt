package io.github.nyzeep.orchestella.compat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.github.nyzeep.orchestella.ui.design.tokens.OeFonts
import io.github.nyzeep.orchestella.ui.design.tokens.OeShape
import io.github.nyzeep.orchestella.ui.design.tokens.OeSpacing
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3DialogButton
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Sizes
import java.util.UUID
import kotlinx.coroutines.Job

internal sealed interface FileStep {
    class Choose(val names: List<String>) : FileStep
    class Offer(val html: CompatExport) : FileStep
    class Working(val label: String, val onCancel: Message? = null) : FileStep {
        var job: Job? = null
    }
    class Message(val title: String, val text: String) : FileStep

    // The snapshot lives only in the session's ViewModel. Rotation must not
    // launch a second picker or switch the bytes after the user chose a file.
    class Picker(private val owner: CompatSession, val export: CompatExport? = null) : FileStep {
        val key = "lite-document-" + UUID.randomUUID()
        private enum class State { READY, LAUNCHED, FINISHED }
        private var state = State.READY

        fun launchOnce(): Boolean {
            if (state != State.READY) return false
            state = State.LAUNCHED
            return true
        }

        fun takeResult(session: CompatSession, current: FileStep?): Boolean {
            if (state != State.LAUNCHED) return false
            state = State.FINISHED
            return session === owner && current === this
        }
    }
}

@Composable
internal fun FileDialog(step: FileStep, onPick: (String) -> Unit, saveHtml: () -> Unit, dismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        shape = RoundedCornerShape(OeShape.alert),
        title = {
            Text(when (step) {
                is FileStep.Message -> step.title
                is FileStep.Choose -> "从 /home 导出"
                is FileStep.Offer -> "HTML 已在工作区生成"
                else -> "文件交换"
            })
        },
        text = {
            when (step) {
                is FileStep.Offer -> Text(
                    "${step.html.name} · ${step.html.size} 字节\n\n尚未保存到手机。另存时如遇同名，文件服务可能改名。" +
                        "进入后台会断开手机目录的只读共享。",
                    Modifier.verticalScroll(rememberScrollState()),
                )
                is FileStep.Choose -> LazyColumn(Modifier.fillMaxWidth()) {
                    item {
                        val hint = if (step.names.isEmpty()) "还没有可导出的文件。可先点「文件」导入。"
                            else "请选择已保存的文件（共 ${step.names.size} 个）。"
                        Text(hint, Modifier.padding(bottom = OeSpacing.xs))
                    }
                    items(step.names, key = { it }) { name ->
                        Text(
                            name,
                            Modifier.fillMaxWidth().heightIn(min = Oe3Sizes.minTouchTarget)
                                .clickable(role = Role.Button, onClickLabel = "选择保存位置") { onPick(name) }
                                .padding(vertical = OeSpacing.sm),
                            color = MaterialTheme.colorScheme.onSurface,
                            fontFamily = OeFonts.JetBrainsMono,
                        )
                    }
                    item {
                        Text("只列出 /home 下的普通文件，不含子目录。文件名限 60 个字符，以英文字母或数字开头，" +
                            "可含下划线、连字符和不连续的点，不能以点结尾。", Modifier.padding(top = OeSpacing.xs))
                    }
                }
                is FileStep.Message -> SelectionContainer {
                    Text(step.text, Modifier.verticalScroll(rememberScrollState()))
                }
                is FileStep.Working -> Text(step.label, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                is FileStep.Picker -> Unit
            }
        },
        confirmButton = {
            if (step is FileStep.Offer) {
                Oe3DialogButton("保存到手机", onClick = saveHtml)
                return@AlertDialog
            }
            val label = when (step) {
                is FileStep.Working -> if (step.onCancel != null) "停止等待" else null
                is FileStep.Choose -> if (step.names.isEmpty()) "返回终端" else "取消"
                else -> "返回终端"
            }
            if (label != null) Oe3DialogButton(label, onClick = dismiss)
        },
        dismissButton = if (step is FileStep.Offer) {
            { Oe3DialogButton("返回终端", onClick = dismiss) }
        } else null,
    )
}
