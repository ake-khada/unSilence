package com.unsilence.app.ui.feed

import org.junit.Assert.assertEquals
import org.junit.Test

class ArticleReadingTimeParityTest {
    @Test fun androidWordBoundariesMatchTheExistingReader() {
        val whitespace = Regex("\\s+")
        val prefix = "word ".repeat(199)
        val separators = listOf(" ", "\t", "\r\n", "\u000B", "\u000C", "\u001C", "\u001F", "\u0085",
            "\u00A0", "\u1680", "\u180E", "\u2007", "\u2028", "\u2029", "\u202F", "\u3000", "\u200B", "\uFEFF")
        for (separator in separators) {
            for (body in listOf(separator, "${prefix}猫${separator}🌱", "${prefix}猫 $separator 🌱")) {
                val words = body.split(whitespace).count { it.isNotBlank() }
                val expected = if (words == 0) null else (words + 199) / 200
                assertEquals("Separator ${separator.map { it.code }}", expected, articleReadingMinutes(body))
            }
        }
    }
}
