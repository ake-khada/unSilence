package com.unsilence.app.ui.navigation

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.AssetFileDescriptor
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import com.unsilence.app.data.blossom.MAX_IMAGE_SOURCE_BYTES
import com.unsilence.app.data.blossom.SizeLimitedInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Never put a sender's URI in the navigation state, a generated toString or a log. */
internal class SharedMedia(val uri: Uri, val mime: String, val size: Long = 0L) {
    val video get() = mime.startsWith("video/")
}

/** A SEND intent is untrusted even when Android resolved it through a MIME filter. */
internal suspend fun SharedItem.checkedForEditor(context: Context): SharedItem? {
    val source = media ?: return this
    return withContext(Dispatchers.IO) {
        try {
            val uri = source.uri
            val provider = context.packageManager.resolveContentProvider(uri.authority ?: return@withContext null, 0)
                ?: return@withContext null
            if (provider.packageName == context.packageName || provider.applicationInfo.uid == Process.myUid() ||
                context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) !=
                    PackageManager.PERMISSION_GRANTED
            ) return@withContext null

            val resolver = context.contentResolver
            val type = resolver.getType(uri) ?: return@withContext null
            if (!type.startsWith(if (source.video) "video/" else "image/")) return@withContext null
            val file = resolver.openAssetFileDescriptor(uri, "r") ?: return@withContext null
            try {
                val size = file.length
                if (size == 0L) return@withContext null
                if (source.video) {
                    if (!hasVideoTrack(file)) return@withContext null
                } else {
                    if (size > MAX_IMAGE_SOURCE_BYTES) return@withContext null
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    SizeLimitedInputStream(file.createInputStream(), MAX_IMAGE_SOURCE_BYTES).use {
                        BitmapFactory.decodeStream(it, null, bounds)
                    }
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                        bounds.outMimeType?.startsWith("image/") != true
                    ) return@withContext null
                }
                SharedItem(text = text, media = SharedMedia(uri, type, size.coerceAtLeast(0L)))
            } finally {
                file.close()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Includes a revoked grant, a removed provider or unreadable media.
            null
        }
    }
}

private fun hasVideoTrack(asset: AssetFileDescriptor): Boolean {
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(asset)
        (0 until extractor.trackCount).any { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
    } finally {
        extractor.release()
    }
}
