package com.unsilence.app.ui.feed

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unsilence.app.UnsilenceApp
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.model.VideoRenderModel
import com.unsilence.app.ui.shared.VideoPlaybackScope
import com.unsilence.app.ui.shared.rememberVideoPlaybackScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InlineAutoplayScrollTest {
    private val holder = ApplicationProvider.getApplicationContext<UnsilenceApp>().sharedPlayerHolder
    private val list = LazyListState()
    private val allowVideos = mutableStateOf(false)
    private lateinit var playback: VideoPlaybackScope
    private val rows = (0..5).map { i ->
        FeedRow("row-$i", "author", 1, "", 0L, "[]", "", null, null, false, null,
            0L, null, null, null, null, 0, 0, 0, 0)
    }
    // The test observes media-item transitions and preparation. A loopback URL keeps it offline.
    private val videos = rows.filterIndexed { i, _ -> i % 2 == 1 }.associate { row ->
        row.id to listOf(VideoRenderModel("https://127.0.0.1:1/${row.id}.mp4", 1f, null, 180, 180))
    }

    @After fun awaitBackgroundPlayerCleanup() {
        // Closing the last activity posts the process stop that releases the shared codec.
        runBlocking(Dispatchers.Main) {
            withTimeout(5_000) {
                ProcessLifecycleOwner.get().lifecycle.currentStateFlow.first { it == Lifecycle.State.CREATED }
            }
        }
    }

    private fun withFeed(test: (ActivityScenario<ComponentActivity>) -> Unit) {
        ActivityScenario.launch(ComponentActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                activity.setContent {
                    playback = rememberVideoPlaybackScope("scroll-test", holder, rows, list,
                        videoModelProvider = { videos[it].orEmpty() })
                    LazyColumn(state = list, modifier = Modifier.height(180.dp)) {
                        items(rows, key = { it.id }) { row ->
                            val models = videos[row.id]
                            if (allowVideos.value && models != null) {
                                DisposableEffect(row.id) {
                                    val unregister = playback.registerVideoModels(row.id, models)
                                    onDispose(unregister)
                                }
                            }
                            Spacer(Modifier.height(180.dp))
                        }
                    }
                }
            }
            try {
                waitFor(screen) { list.layoutInfo.visibleItemsInfo.isNotEmpty() }
                test(screen)
            } finally {
                screen.onActivity { holder.releaseOwnership("scroll-test") }
            }
        }
    }

    private fun waitFor(screen: ActivityScenario<ComponentActivity>, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var done = false
            screen.onActivity { done = check() }
            if (done) return
            SystemClock.sleep(20)
        }
        fail("Timed out waiting for feed playback")
    }

    @Test fun passingVideosStayUnpreparedUntilTheScrollSettles() = withFeed { screen ->
        val continueScroll = CompletableDeferred<Unit>()
        val finishScroll = CompletableDeferred<Unit>()
        var scrollEndedAt = 0L
        var settledItemAt = 0L
        var itemsDuringScroll = 0
        var preparesDuringScroll = 0
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mediaItem == null) return
                if (list.isScrollInProgress) itemsDuringScroll++
                else settledItemAt = SystemClock.elapsedRealtime()
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (list.isScrollInProgress && playbackState == Player.STATE_BUFFERING) preparesDuringScroll++
            }
        }
        screen.onActivity { activity ->
            holder.player.addListener(listener)
            allowVideos.value = true
            activity.lifecycleScope.launch {
                val rowHeight = list.layoutInfo.visibleItemsInfo.first().size.toFloat()
                list.scroll(MutatePriority.UserInput) {
                    scrollBy(rowHeight)
                    continueScroll.await()
                    scrollBy(rowHeight)
                    delay(100)
                    scrollBy(rowHeight)
                    finishScroll.await()
                    scrollEndedAt = SystemClock.elapsedRealtime()
                }
            }
        }
        try {
            waitFor(screen) { list.isScrollInProgress && list.firstVisibleItemIndex == 1 }
            SystemClock.sleep(800) // Longer than the ordinary 400 ms visibility confirmation.
            continueScroll.complete(Unit)
            waitFor(screen) { list.isScrollInProgress && list.firstVisibleItemIndex == 3 }
            SystemClock.sleep(800)
            screen.onActivity {
                assertEquals("Set a media item mid-scroll", 0, itemsDuringScroll)
                assertEquals("Prepared a passing video", 0, preparesDuringScroll)
                assertNull(playback.activeVideoNoteId)
            }
            finishScroll.complete(Unit)
            waitFor(screen) { playback.activeVideoNoteId == "row-3" && settledItemAt != 0L }
            screen.onActivity {
                assertTrue("Autoplay skipped the quiet interval",
                    settledItemAt - scrollEndedAt >= VideoPlaybackScope.SCROLL_SETTLE_MS - 1)
            }
        } finally {
            continueScroll.complete(Unit)
            finishScroll.complete(Unit)
            screen.onActivity { holder.player.removeListener(listener) }
        }
    }

    @Test fun lateFirstVideoAndResumePlayWithoutAnotherScroll() = withFeed { screen ->
        screen.onActivity { activity -> activity.lifecycleScope.launch { list.scrollToItem(1) } }
        waitFor(screen) { list.firstVisibleItemIndex == 1 && !list.isScrollInProgress }
        screen.onActivity { allowVideos.value = true }
        waitFor(screen) { playback.activeVideoNoteId == "row-1" && holder.isOwner("scroll-test") }
        screen.moveToState(Lifecycle.State.STARTED)
        screen.onActivity { assertFalse(holder.isOwner("scroll-test")) }
        screen.moveToState(Lifecycle.State.RESUMED)
        waitFor(screen) { playback.activeVideoNoteId == "row-1" && holder.isOwner("scroll-test") }
    }
}
