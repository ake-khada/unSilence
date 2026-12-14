package com.unsilence.app.data.network.transport

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TransportOwnershipTest {
    @Test fun appNetworkClientsAndPlatformResolutionStayInsideTheSharedTransport() {
        val root = File("src/main")
        assertTrue(root.isDirectory)
        val rawNetwork = Regex(
            """\b(OkHttpClient|DefaultHttpDataSource|DefaultDataSource|HttpURLConnection|HttpsURLConnection|DnsResolver|DownloadManager)\b""" +
                """|\.(openStream|openConnection|getByName|getAllByName)\s*\(""" +
                """|\bjava\.net\.(Socket|DatagramSocket)\b""",
        )
        val implicitPlayerNetwork = Regex("""\bDefaultMediaSourceFactory\s*\(\s*(?:context|\w+Context)\b""", RegexOption.IGNORE_CASE)
        val imageLoader = Regex("""\bImageLoader(?:\.Builder)?\s*\(""")
        val localMedia = mapOf(
            // The granted content is already open. Only the AssetFileDescriptor overload is local here.
            "ui/navigation/SharedMedia.kt" to setOf("extractor.setDataSource(asset)"),
            "ui/feed/VideoThumbnailCache.kt" to setOf(
                "retriever.setDataSource(context, input.raw.toUri())",
                "retriever.setDataSource(input.raw)",
                "retriever.setDataSource(dataSource)",
            ),
            "data/blossom/VideoTranscoder.kt" to setOf(
                "retriever.setDataSource(context, uri)",
                "retriever.setDataSource(file.absolutePath)",
                "extractor.setDataSource(context, uri, null)",
            ),
        )
        val failures = mutableListOf<String>()
        root.walkTopDown().filter { it.extension == "kt" || it.extension == "java" }.forEach { file ->
            val path = file.relativeTo(root).invariantSeparatorsPath.substringAfter("com/unsilence/app/")
            if (path.startsWith("data/network/transport/")) return@forEach
            file.useLines { lines ->
                lines.forEachIndexed { index, text ->
                    val line = text.trim()
                    if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) return@forEachIndexed
                    val literalParser = path == "data/network/UntrustedHttpNetworkGuard.kt" &&
                        line == "return runCatching { InetAddress.getByName(this) }.getOrNull()"
                    val mediaCall = line.substringAfter(" -> ").takeIf { ".setDataSource(" in it }
                    if ((!literalParser && rawNetwork.containsMatchIn(line)) ||
                        implicitPlayerNetwork.containsMatchIn(line) ||
                        (path != "UnsilenceApp.kt" && imageLoader.containsMatchIn(line)) ||
                        (mediaCall != null && mediaCall !in localMedia[path].orEmpty())
                    ) failures += "$path:${index + 1}"
                }
            }
        }
        assertTrue("Use the shared transport for remote data: $failures", failures.isEmpty())
    }
}
