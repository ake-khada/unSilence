package com.unsilence.app.data.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.drawable.Animatable
import android.os.SystemClock
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import coil3.asDrawable
import coil3.decode.DataSource
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CachedAnimatedImageTest {
    @Test
    @SdkSuppress(minSdkVersion = 34)
    fun cachedGifKeepsAnimatingAfterEvictionWithoutAnOpenFile() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loader = SingletonImageLoader.get(context)
        val cache = checkNotNull(loader.diskCache)
        val url = "https://fixture.invalid/two-frames.gif"
        // A looping red/blue 1×1 GIF, 100 ms per frame.
        val gif = "47494638396101000100800000ff00000000ff21ff0b4e45545343415045322e300301000000" +
            "21f904000a0000002c000000000100010000020244010021f904000a0000002c00000000010001000002024c01003b"
        val editor = checkNotNull(cache.openEditor(url))
        cache.fileSystem.write(editor.data) { write(gif.chunked(2).map { it.toInt(16).toByte() }.toByteArray()) }
        editor.commit()
        try {
            // Android exposes the same app directory under /data/user/0 and /data/data.
            val fileSuffix = checkNotNull(cache.openSnapshot(url)).use { "/${it.data.name}" }
            val request = ImageRequest.Builder(context).data(url).size(1, 1)
                .memoryCachePolicy(CachePolicy.DISABLED).allowHardware(false).build()
            val result = loader.execute(request) as SuccessResult
            assertEquals(DataSource.DISK, result.dataSource)
            val drawable = result.image.asDrawable(context.resources)
            check(drawable is Animatable)
            assertTrue("The drawable must use the mapped encoded file", File("/proc/self/maps").useLines { lines ->
                lines.any { it.endsWith(fileSuffix) }
            })
            assertTrue("The decoder must close the cache file", File("/proc/self/fd").listFiles().orEmpty().none {
                runCatching { Os.readlink(it.path) }.getOrNull()?.endsWith(fileSuffix) == true
            })
            assertTrue(cache.remove(url))
            val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val main = InstrumentationRegistry.getInstrumentation()
            val colors = mutableSetOf<Int>()
            main.runOnMainSync {
                drawable.setBounds(0, 0, 1, 1)
                drawable.start()
            }
            try {
                val deadline = SystemClock.elapsedRealtime() + 2_000
                while (colors.size < 2 && SystemClock.elapsedRealtime() < deadline) {
                    main.runOnMainSync {
                        drawable.draw(canvas)
                        colors.add(bitmap.getPixel(0, 0))
                    }
                    SystemClock.sleep(20)
                }
                assertEquals(setOf(Color.RED, Color.BLUE), colors)
            } finally {
                main.runOnMainSync { drawable.stop() }
            }
        } finally {
            cache.remove(url)
        }
    }
}
