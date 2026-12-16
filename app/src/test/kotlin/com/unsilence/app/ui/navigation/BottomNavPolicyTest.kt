package com.unsilence.app.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

class BottomNavPolicyTest {
    @Test
    fun `reselecting feed or profile scrolls that tab to top`() {
        assertEquals(TabTapAction.FEED_TOP, tabTapAction(tappedTab = 0, selectedTab = 0))
        assertEquals(TabTapAction.PROFILE_TOP, tabTapAction(tappedTab = 3, selectedTab = 3))
    }

    @Test
    fun `explicit bell taps always open the newest notification`() {
        for (selected in 0..3) {
            assertEquals(TabTapAction.NOTIFICATIONS_TOP, tabTapAction(tappedTab = 2, selectedTab = selected))
        }
    }

    @Test
    fun `switching to home or profile or reselecting search leaves the position alone`() {
        assertEquals(TabTapAction.NONE, tabTapAction(tappedTab = 3, selectedTab = 0))
        assertEquals(TabTapAction.NONE, tabTapAction(tappedTab = 1, selectedTab = 1))
        assertEquals(TabTapAction.NONE, tabTapAction(tappedTab = 0, selectedTab = 2))
    }
}
