package com.unsilence.app.ui.feed

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class TrustedOpeningFillTest {
    @get:Rule val ui = createComposeRule()

    @Test fun delayedAcceptedHeadIsVisibleAtRestAndPreservesTheReadingAnchorAfterScroll() {
        var rows by mutableStateOf(emptyList<String>())
        var opened by mutableStateOf(true)
        lateinit var list: LazyListState
        lateinit var scope: CoroutineScope
        ui.setContent {
            list = rememberLazyListState()
            scope = rememberCoroutineScope()
            LazyColumn(Modifier.height(180.dp), state = list) {
                items(rows.size, key = { rows[it] }) { Text(rows[it], Modifier.height(60.dp)) }
            }
            PinFeedHead(list, rows.firstOrNull()?.takeIf { opened }, opened)
        }
        ui.runOnIdle { rows = (1..10).map(Int::toString) }
        ui.waitForIdle()
        ui.runOnIdle { rows = listOf("newly verified") + rows }
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals("newly verified", list.layoutInfo.visibleItemsInfo.first().key)
            opened = false
            scope.launch { list.scrollToItem(4, 9) }
        }
        ui.waitForIdle()
        val anchor = ui.runOnIdle { list.layoutInfo.visibleItemsInfo.first().key }
        ui.runOnIdle { rows = listOf("later verified") + rows }
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals(anchor, list.layoutInfo.visibleItemsInfo.first().key)
            assertEquals(9, list.firstVisibleItemScrollOffset)
        }
    }

    @Test fun stationaryShortListFillsAfterFirstScoreBatchEvenWithOtherAuthorsPending() {
        val checking = MutableStateFlow(false)
        var count by mutableIntStateOf(1)
        var fills = 0
        ui.setContent {
            val list = rememberLazyListState()
            LazyColumn(Modifier.height(180.dp), state = list) {
                items(count, key = { it.toString() }) { Text("Accepted", Modifier.height(60.dp)) }
            }
            TrustedOpeningFill(list, (count - 1).toString(), true, checking, 1) {
                fills++
                count = 8
            }
        }
        ui.runOnIdle { assertEquals(0, fills); checking.value = true }
        ui.waitForIdle()
        ui.runOnIdle { checking.value = false }
        ui.waitUntil(4_000) { fills == 1 }
        ui.runOnIdle { assertEquals(8, count); checking.value = true }
        ui.waitForIdle()
        ui.runOnIdle { checking.value = false }
        ui.waitForIdle()
        assertEquals(1, fills)
    }
}
