package io.aipassport.selfie

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun UpdatePanel(updater: PassportUpdater) {
    SectionPanel("应用更新") {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("当前版本 ${BuildConfig.VERSION_NAME}", Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium)
            if (updater.ignored) Box(Modifier.size(7.dp).background(MaterialTheme.colorScheme.error, CircleShape))
            TextButton(onClick = { updater.check(manual = true) }, modifier = Modifier.widthIn(min = 106.dp)) {
                Box(Modifier.size(width = 72.dp, height = 24.dp), contentAlignment = Alignment.Center) {
                    if (updater.checking) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Text("检查更新")
                }
            }
        }
        updater.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpdateDialog(updater: PassportUpdater, install: () -> Unit) {
    val update = updater.dialog ?: return
    val required = update.required(BuildConfig.VERSION_CODE.toLong())
    val dismissible = !required && !updater.working
    val limit = (LocalConfiguration.current.screenHeightDp * .50f).dp
    val published = remember(update.published) {
        update.published?.let {
            DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                .withZone(ZoneId.systemDefault()).format(it)
        }
    }
    PassportTheme {
        BasicAlertDialog(onDismissRequest = { updater.dismiss(skip = false) },
            properties = DialogProperties(dismissOnBackPress = dismissible, dismissOnClickOutside = dismissible)) {
            Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (required) "需要更新" else "发现新版本", style = MaterialTheme.typography.titleLarge)
                    Column(Modifier.fillMaxWidth().heightIn(min = minOf(limit, 100.dp), max = limit)
                        .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(update.versionName, style = MaterialTheme.typography.titleMedium)
                        published?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        UpdateNotes(update.notes)
                        updater.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (!required) {
                            TextButton(enabled = dismissible, onClick = { updater.dismiss(skip = true) }) { Text("跳过此版本") }
                            TextButton(enabled = dismissible, onClick = { updater.dismiss(skip = false) }) { Text("忽略") }
                        }
                        Button(onClick = install, enabled = !updater.working && !updater.checking,
                            modifier = Modifier.widthIn(min = 126.dp).heightIn(min = 44.dp)) {
                            val progress = updater.percent
                            if (updater.working) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (progress == null) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    else CircularProgressIndicator({ progress }, Modifier.size(20.dp), strokeWidth = 2.dp)
                                    Text(progress?.let { "${(it * 100).toInt()}%" } ?: "处理中")
                                }
                            } else {
                                Text(when {
                                    updater.ready -> "安装"
                                    updater.error != null -> "重试下载"
                                    else -> "下载安装"
                                })
                            }
                        }
                    }
                }
            }
        }
    }
}

private val MarkdownInline = Regex("""\[([^\]\n]+)]\((https?://[^\s)]+)\)|`([^`]+)`|\*\*([^*]+)\*\*|__([^_]+)__|\*([^*]+)\*|_([^_]+)_""")
private val MarkdownHeading = Regex("""^#{1,6}\s+(.+)$""")
private val MarkdownList = Regex("""^[-+*]\s+""")
private val MarkdownRule = Regex("""^(?:-\s*){3,}$|^(?:\*\s*){3,}$|^(?:_\s*){3,}$""")

@Composable
private fun UpdateNotes(notes: String) {
    val links = TextLinkStyles(style = SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            var fenced = false
            notes.ifBlank { "此版本没有附带更新说明。" }.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("```")) {
                    fenced = !fenced
                } else if (fenced) {
                    Text(line, fontFamily = FontFamily.Monospace)
                } else if (MarkdownRule.matches(trimmed)) {
                    HorizontalDivider()
                } else {
                    val heading = MarkdownHeading.matchEntire(trimmed)?.groupValues?.get(1)
                    val quote = trimmed.startsWith('>')
                    val content = heading ?: if (quote) "│ " + trimmed.drop(1).trimStart() else
                        trimmed.replaceFirst(MarkdownList, "• ")
                    val styled = buildAnnotatedString {
                        var start = 0
                        for (token in MarkdownInline.findAll(content)) {
                            append(content.substring(start, token.range.first))
                            val values = token.groupValues
                            when {
                                values[1].isNotEmpty() -> withLink(LinkAnnotation.Url(values[2], links)) { append(values[1]) }
                                values[3].isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(values[3]) }
                                values[4].isNotEmpty() || values[5].isNotEmpty() ->
                                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(values[4].ifEmpty { values[5] }) }
                                else -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(values[6].ifEmpty { values[7] }) }
                            }
                            start = token.range.last + 1
                        }
                        append(content.substring(start))
                    }
                    Text(styled, style = if (heading != null) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
