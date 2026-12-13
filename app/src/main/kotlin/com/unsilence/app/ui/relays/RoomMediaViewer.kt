package com.unsilence.app.ui.relays

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.network.transport.RoomMediaFailure
import com.unsilence.app.data.network.transport.roomImageLoader
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.feed.FullScreenImageDialog
import com.unsilence.app.ui.feed.FullScreenVideoDialog
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.Surface1
import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.TextSecondary
import okhttp3.Call

/** One user-selected item. Never mount the public media cache, a pager of siblings or a save action. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun RoomMediaViewer(item: RoomMedia, calls: Call.Factory, onSelect: (RoomMedia?) -> Unit) {
    val context = LocalContext.current.applicationContext
    val dismiss = { onSelect(null) }
    var failure by remember(item) { mutableStateOf<Throwable?>(null) }
    failure?.let {
        RoomMediaError(item, it, onSelect)
        return
    }
    if (item.video) {
        // A progressive stream can seek on this URL but cannot load a playlist or external segments.
        val player = remember(calls) {
            val source = ProgressiveMediaSource.Factory(OkHttpDataSource.Factory(calls))
                // A zero minimum still retries. Let the user handle a new host or a failed tap.
                .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
                    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo) = C.TIME_UNSET
                })
            ExoPlayer.Builder(context)
                .setMediaSourceFactory(source)
                .setAudioAttributes(AudioAttributes.DEFAULT, true)
                .setHandleAudioBecomingNoisy(true)
                .build()
        }
        DisposableEffect(player) {
            player.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) { failure = error }
            })
            player.setMediaItem(MediaItem.fromUri(item.url.toString()))
            player.prepare()
            player.playWhenReady = true
            onDispose { player.release() }
        }
        FullScreenVideoDialog(player, allowSave = false, onDismiss = dismiss)
    } else {
        val loader = remember(calls) { roomImageLoader(context, calls) { failure = it } }
        DisposableEffect(loader) { onDispose { loader.shutdown() } }
        FullScreenImageDialog(listOf(item.url.toString()), allowSave = false, imageLoader = loader, onDismiss = dismiss)
    }
}

@Composable
internal fun RoomMediaError(item: RoomMedia, error: Throwable, onSelect: (RoomMedia?) -> Unit) {
    val notice = LocalShowSnackbar.current
    val dismiss = { onSelect(null) }
    // Media3 wraps transport errors. Never display server-provided text or URLs.
    val reason = generateSequence(error) { it.cause }.filterIsInstance<RoomMediaFailure>().firstOrNull()
    if (reason is RoomMediaFailure.Confirm) {
        AlertDialog(
            onDismissRequest = dismiss, containerColor = Surface1,
            title = { Text("Load media from another host?", color = TextPrimary) },
            text = { Text("The file moved to ${reason.target.url.toUri().rawAuthority}. This host will see your IP address.",
                color = TextSecondary) },
            confirmButton = {
                TextButton(onClick = { onSelect(reason.target) }) { Text("Load", color = Brand) }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text("Cancel", color = TextSecondary) } },
        )
    } else LaunchedEffect(item) {
        dismiss()
        notice(when (reason) {
            is RoomMediaFailure.TooLarge -> "This image exceeds the 8 MB room limit"
            is RoomMediaFailure.Missing -> "This file is no longer available"
            is RoomMediaFailure.Blocked -> "Blocked an unsafe media redirect"
            else -> if (item.video) "Couldn’t play this video" else "Couldn’t load this image"
        })
    }
}
