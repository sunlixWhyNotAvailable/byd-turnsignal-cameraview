package com.byd.extend

import com.byd.extend.ui.UiPalette

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp

private const val URL = """https?://[^\s()<>`]+(?:\([^\s()<>`]*\)[^\s()<>`]*)*"""
private val INLINE = Regex("""\[([^\[\]]+)]\(($URL)\)|\*\*(.+?)\*\*|`([^`]+)`|$URL""")
private val HEADING = Regex("""(#{1,3})\s+(.+)""")

/** Bold, code and, when [link] is given, web links. Used by release notes and letters. */
internal fun AnnotatedString.Builder.appendMarkdown(
    text: String, palette: UiPalette, link: ((String) -> LinkAnnotation)? = null
) {
    var index = 0
    while (index < text.length) {
        val match = INLINE.find(text, index) ?: break
        append(text.substring(index, match.range.first))
        index = match.range.last + 1
        val (label, target, bold, code) = match.destructured
        when {
            bold.isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendMarkdown(bold, palette, link) }
            code.isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace,
                background = palette.disabled, color = palette.text)) { append(code) }
            link == null -> append(match.value)
            target.isNotEmpty() -> withLink(link(target)) { append(label) }
            else -> {
                // Punctuation after a bare address belongs to the sentence.
                val address = match.value.trimEnd('.', ',', ';', ':', '!', '?', ']', '}', '*', '"', '\'', '»', '”')
                withLink(link(address)) { append(address) }
                index = match.range.first + address.length
            }
        }
    }
    append(text.substring(index))
}

/** One text keeps line breaks when the reader selects and copies a letter. */
internal fun mailMarkdown(text: String, palette: UiPalette, link: (String) -> LinkAnnotation) = buildAnnotatedString {
    text.lines().forEachIndexed { number, line ->
        if (number > 0) append('\n')
        val content = line.trim()
        val heading = HEADING.matchEntire(content)
        when {
            heading != null -> {
                val (marks, title) = heading.destructured
                withStyle(SpanStyle(fontSize = (21.5 - 1.5 * marks.length).sp, fontWeight = FontWeight.Bold)) {
                    appendMarkdown(title, palette, link)
                }
            }
            content == "---" -> append("─".repeat(24))
            content.startsWith("- ") || content.startsWith("* ") -> {
                append(line.takeWhile { it.isWhitespace() } + "•  ")
                appendMarkdown(content.drop(2).trim(), palette, link)
            }
            else -> appendMarkdown(line, palette, link)
        }
    }
}
