package com.unsilence.app.ui.shared

import org.junit.Assert.assertEquals
import org.junit.Test

class PublicNostrLinkTest {
    @Test fun profileLinksKeepTheFullPublicId() {
        val npub = "npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqzqujme"
        assertEquals("https://njump.me/$npub", publicNostrLink(npub))
    }
}
