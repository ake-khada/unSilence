package com.unsilence.app.ui.relays

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import coil3.request.CachePolicy
import com.unsilence.app.data.network.transport.MAX_ROOM_IMAGE_BYTES
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.network.transport.cachedRoomPhoto
import com.unsilence.app.data.network.transport.fetchRoomPhoto
import com.unsilence.app.data.relay.ROOM_PAGE_SIZE
import com.unsilence.app.ui.common.AvatarAsyncImage
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.rememberAvatarImageRequest
import com.unsilence.app.ui.theme.*
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import java.io.IOException

/** One photo object per author, shared across their cards. Keep tapped images only for this visit.
 * Keep the source for animations so each visible card owns its drawable and playback lifecycle. */
internal class RoomPhotos {
    private var sources by mutableStateOf(emptyMap<RoomMedia, ByteArray>())

    operator fun get(photo: RoomMedia) = sources[photo]

    fun show(photo: RoomMedia, bytes: ByteArray) {
        val next = sources.toMutableMap()
        next[photo] = bytes
        var size = next.values.sumOf { it.size.toLong() }
        while (size > MAX_ROOM_IMAGE_BYTES || next.size > ROOM_PAGE_SIZE) {
            size -= checkNotNull(next.remove(next.keys.first())).size
        }
        sources = next
    }

    fun discard(photo: RoomMedia, bytes: ByteArray): Boolean {
        if (sources[photo] !== bytes) return false
        sources = sources - photo
        return true
    }
}

@Composable
internal fun RoomAvatar(
    pubkey: String,
    photo: RoomMedia,
    photos: RoomPhotos?,
    modifier: Modifier,
    onMiss: (() -> Unit)? = null,
) {
    // A caller without a room photo session can only read an already cached avatar.
    val bytes = photos?.get(photo)
    val base = rememberAvatarImageRequest(photo.url.toString(), Sizing.avatar, pubkey)
    val request = remember(base, bytes) {
        if (bytes == null) base.cachedRoomPhoto()
        else base.newBuilder().data(bytes).memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED).networkCachePolicy(CachePolicy.DISABLED).build()
    }
    var failed by remember(request) { mutableStateOf(false) }
    val notice = LocalShowSnackbar.current
    Box(modifier.clip(CircleShape)) {
        if (failed) IdentIcon(pubkey, Modifier.fillMaxSize())
        else AvatarAsyncImage(
            request, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            onError = {
                failed = true
                if (bytes == null) onMiss?.invoke()
                else if (photos.discard(photo, bytes)) notice("Couldn’t load this image")
            },
        )
    }
}

@Composable
internal fun RoomAuthorDialog(
    pubkey: String,
    photo: RoomMedia?,
    photos: RoomPhotos,
    online: Boolean,
    calls: (RoomMedia) -> Call.Factory?,
    dismiss: () -> Unit,
) {
    var missing by remember(photo) { mutableStateOf(false) }
    var selected by remember(photo, online) { mutableStateOf<RoomMedia?>(null) }
    val item = selected
    var failure by remember(item) { mutableStateOf<Throwable?>(null) }
    if (item != null && photo != null) {
        LaunchedEffect(item) {
            val client = calls(item) ?: return@LaunchedEffect dismiss()
            try {
                val bytes = withContext(Dispatchers.IO) { client.fetchRoomPhoto(item) }
                photos.show(photo, bytes)
                dismiss()
            } catch (error: IOException) {
                failure = error
            }
        }
        failure?.let {
            RoomMediaError(item, it) { next -> selected = next }
            return
        }
    }
    AlertDialog(
        onDismissRequest = dismiss, containerColor = Surface1,
        title = { Text("Author", color = TextPrimary) },
        text = {
            Column {
                if (photo != null) RoomAvatar(pubkey, photo, photos, Modifier.size(Sizing.avatar)) { missing = true }
                Text(remember(pubkey) { pubkey.hexToByteArray().toNpub() }, color = TextSecondary)
                if (photo != null && missing && online) {
                    TextButton(onClick = { selected = photo }, enabled = item == null) {
                        val label = if (item == null) "Load photo from ${photo.url.toUri().rawAuthority}" else "Loading photo…"
                        Text(label, color = Brand)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("Close", color = Brand) } },
    )
}
