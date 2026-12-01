package com.unsilence.app.data.media

import android.os.Build
import androidx.annotation.RequiresApi
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.ByteBufferMetadata
import coil3.decode.DecodeUtils
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.gif.AnimatedImageDecoder
import coil3.gif.isGif
import coil3.request.Options
import okio.FileSystem
import okio.Path
import java.nio.channels.FileChannel

/** Give Android a buffer so an animated drawable never owns an open file descriptor. */
@RequiresApi(28)
internal class DirectBufferAnimatedImageDecoderFactory : Decoder.Factory {
    private val formatDetector = AnimatedImageDecoder.Factory()

    override fun create(
        result: SourceFetchResult,
        options: Options,
        imageLoader: ImageLoader,
    ): Decoder? {
        if (formatDetector.create(result, options, imageLoader) == null) return null

        val source = result.source
        // On older Android versions Coil rewrites GIF frame delays as it reads the stream.
        val rewritesGif = Build.VERSION.SDK_INT < 34 && DecodeUtils.isGif(source.source())
        val cacheDirectory = if (rewritesGif) null else imageLoader.diskCache?.directory
        return AnimatedImageDecoder(directBufferAnimatedSource(source, cacheDirectory), options)
    }
}

@OptIn(ExperimentalCoilApi::class)
internal fun directBufferAnimatedSource(source: ImageSource, cacheDirectory: Path?): ImageSource {
    val file = source.fileOrNull()
    // Coil replaces or unlinks cache entries. Other files can be truncated under a live mapping.
    val metadata = if (file != null && cacheDirectory != null && file.parent == cacheDirectory &&
        source.fileSystem === FileSystem.SYSTEM
    ) {
        file.toFile().inputStream().channel.use { channel ->
            ByteBufferMetadata(channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size()))
        }
    } else null

    return ImageSource(source.source(), source.fileSystem, metadata)
}
