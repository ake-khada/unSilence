package com.unsilence.app.ui.compose

import android.content.ContentResolver
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.unsilence.app.ui.feed.FullScreenImageDialog
import com.unsilence.app.ui.feed.FullScreenVideoDialog
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.IOException

internal data class AttachmentPreviewSource(val uri: Uri, val video: Boolean)

/** Called on IO only after a tap. A restored uploaded draft may have only its public URL. */
internal fun AttachmentState.previewSource(resolver: ContentResolver): AttachmentPreviewSource? {
    val blob = (this as? AttachmentState.Uploaded)?.blob
    var localType: String? = null
    val local = if (uri.scheme == ContentResolver.SCHEME_CONTENT) try {
        resolver.openAssetFileDescriptor(uri, "r")?.use {
            localType = resolver.getType(uri)
            uri
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null // The provider may have been removed.
    } else null
    val source = local ?: blob?.url?.let(Uri::parse)?.takeIf { it.scheme == "https" || it.scheme == "http" }
        ?: return null
    val type = listOfNotNull(localType, blob?.mimeType,
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(displayName.substringAfterLast('.', "").lowercase()),
    ).firstOrNull { it.startsWith("image/") || it.startsWith("video/") } ?: return null
    return AttachmentPreviewSource(source, video = type.startsWith("video/"))
}

@EntryPoint
@InstallIn(SingletonComponent::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private interface PreviewMediaEntryPoint {
    fun mediaDataSource(): CacheDataSource.Factory
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun AttachmentPreview(source: AttachmentPreviewSource, onDismiss: () -> Unit) {
    if (!source.video) {
        FullScreenImageDialog(imageUrls = listOf(source.uri.toString()), allowSave = false, onDismiss = onDismiss)
        return
    }

    val context = LocalContext.current.applicationContext
    var player by remember(source) { mutableStateOf<ExoPlayer?>(null) }
    var position by remember(source) { mutableLongStateOf(0L) }
    var shouldPlay by remember(source) { mutableStateOf(true) }
    LifecycleStartEffect(source) {
        // Local content uses Android's resolver. Uploaded URLs use the same guarded cache as feed video.
        val factory = if (source.uri.scheme == ContentResolver.SCHEME_CONTENT) {
            DataSource.Factory { ContentDataSource(context) }
        } else {
            EntryPointAccessors.fromApplication(context, PreviewMediaEntryPoint::class.java).mediaDataSource()
        }
        val active = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(factory))
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        active.setMediaItem(MediaItem.fromUri(source.uri), position)
        active.prepare()
        active.playWhenReady = shouldPlay
        player = active
        onStopOrDispose {
            position = active.currentPosition
            shouldPlay = active.playWhenReady
            player = null
            active.release()
        }
    }
    player?.let { FullScreenVideoDialog(it, allowSave = false, onDismiss = onDismiss) }
}
