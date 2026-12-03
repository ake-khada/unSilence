package com.unsilence.app.ui.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArticleReadingTimeTest {
    @Test fun emptyBodyHasNoEstimate() {
        for (body in listOf(null, "", " \t\r\n ")) assertNull(articleReadingMinutes(body))
    }

    @Test fun roundsUpAtTwoHundredWordsPerMinute() {
        assertEquals(1, articleReadingMinutes("one"))
        assertEquals(1, articleReadingMinutes("  word\t\r\n".repeat(200)))
        assertEquals(2, articleReadingMinutes("  word\t\r\n".repeat(201)))
    }

    @Test fun fullLengthEstimateUsesBoundedTemporaryMemory() {
        val body = "word ".repeat(100_000)
        // The JVM test launcher supports HotSpot allocation counters. Resolve them
        // reflectively because the Android compile-time API omits java.management.
        val bean = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        val counter = Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes")
        repeat(5) { articleReadingMinutes(body) }
        val before = counter.invoke(bean) as Long
        val minutes = articleReadingMinutes(body)
        val bytes = (counter.invoke(bean) as Long) - before
        println("Article estimate: ${body.length} characters, $bytes allocated bytes")
        assertEquals(500, minutes)
        assertTrue("Reading time allocated $bytes bytes for a 500,000-character article", bytes < 16 * 1024)
    }
}
