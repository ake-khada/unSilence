package com.unsilence.app.data.blossom

import org.junit.Assert.assertEquals
import org.junit.Test

class BlossomDefaultsTest {
    @Test fun `Ditto is the first preset and Primal is the selected upload server`() {
        assertEquals(listOf("https://blossom.ditto.pub", "https://blossom.primal.net",
            "https://blossom.band", "https://blossom.yakihonne.com"), DEFAULT_BLOSSOM_SERVERS.map { it.url })
        assertEquals("https://blossom.primal.net", DEFAULT_BLOSSOM_SERVERS.single { it.isDefaultSelected }.url)
    }
}
