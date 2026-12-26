package com.byd.extend

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Test

class MailMarkdownTest {
    private val palette = com.byd.extend.ui.palette(com.byd.extend.ui.UiTheme.Dark)

    private fun render(text: String) = mailMarkdown(text, palette) { LinkAnnotation.Url(it) }

    private fun AnnotatedString.links() = getLinkAnnotations(0, length)
        .map { text.substring(it.start, it.end) to (it.item as LinkAnnotation.Url).url }

    @Test
    fun keepsThePlainLetterUnchanged() {
        val letter = "Hello!\n\n  5 * 3 = 15, a_b_c\n1. Restart\n2. Reply [soon] (today)"
        assertEquals(letter, render(letter).text)
    }

    @Test
    fun opensBareAddressesWithoutTheSentencePunctuation() {
        val letter = render("See https://example.com/a_(b)/c.apk?x=1, or (https://example.com/d). **https://example.com/e**")
        assertEquals("See https://example.com/a_(b)/c.apk?x=1, or (https://example.com/d). https://example.com/e", letter.text)
        assertEquals(listOf("https://example.com/a_(b)/c.apk?x=1", "https://example.com/d", "https://example.com/e"),
            letter.links().map { it.second })
        letter.links().forEach { assertEquals(it.second, it.first) }
    }

    @Test
    fun rendersTheSharedMarkdownSubsetAsOneCopyableText() {
        val letter = render("# Waze\r\n- **Remove** the [old app](https://example.com/old)\r\n---\r\nRun `adb`")
        assertEquals("Waze\n•  Remove the old app\n" + "─".repeat(24) + "\nRun adb", letter.text)
        assertEquals(listOf("old app" to "https://example.com/old"), letter.links())
        assertEquals(listOf("Waze", "Remove"), letter.spanStyles.filter { it.item.fontWeight == FontWeight.Bold }
            .map { letter.text.substring(it.start, it.end) })
    }

    @Test
    fun ignoresOtherSchemesAndUnfinishedMarks() {
        val letter = "[x](javascript:alert) intent://a **open `code"
        assertEquals(letter, render(letter).text)
        assertEquals(emptyList<Any>(), render(letter).links())
    }

    @Test
    fun releaseNotesKeepLinksAsText() {
        val note = "**Bold** `code` [a](https://example.com) https://example.com."
        val rendered = buildAnnotatedString { appendMarkdown(note, palette) }
        assertEquals("Bold code [a](https://example.com) https://example.com.", rendered.text)
        assertEquals(0, rendered.links().size)
    }
}
