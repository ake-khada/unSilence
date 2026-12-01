package com.unsilence.app.data.media

import coil3.annotation.ExperimentalCoilApi
import coil3.decode.ByteBufferMetadata
import coil3.decode.ImageSource
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DirectBufferAnimatedImageDecoderFactoryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `caller-owned files keep the stream path`() {
        val file = folder.newFile().apply { writeText("GIF") }
        val cacheDirectory = folder.newFolder().toOkioPath()
        ImageSource(file.toOkioPath(), FileSystem.SYSTEM).use { original ->
            directBufferAnimatedSource(original, cacheDirectory).use { source ->
                assertNull(source.fileOrNull())
                assertNull(source.metadata)
                assertEquals("GIF", source.source().readUtf8())
            }
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    @Test
    fun `cached file provides a read-only direct buffer without exposing the file`() {
        val file = folder.newFile().apply { writeText("GIF") }
        ImageSource(file.toOkioPath(), FileSystem.SYSTEM).use { original ->
            directBufferAnimatedSource(original, folder.root.toOkioPath()).use { source ->
                assertNull(source.fileOrNull())
                val buffer = (source.metadata as ByteBufferMetadata).byteBuffer
                assertTrue(buffer.isDirect)
                assertTrue(buffer.isReadOnly)
                assertEquals(file.length().toInt(), buffer.capacity())
            }
        }
    }
}
