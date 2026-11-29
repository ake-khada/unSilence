package com.unsilence.app.data.blossom

import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.memory.parseProfileJson
import com.unsilence.app.data.network.parseAllowedUntrustedHttpUrl

internal data class AvatarBlob(val hash: String, val filename: String)

internal object AvatarFallbackPolicy {
    const val MAX_SERVERS = 3
    private val filename = Regex("([0-9a-fA-F]{64})(?:\\.[a-zA-Z0-9]{1,10})?")

    private fun imageUrl(raw: String): okhttp3.HttpUrl? {
        if (raw.length > 4096 || raw.any { it.isWhitespace() || it.code < 32 }) return null
        val url = parseAllowedUntrustedHttpUrl(raw) ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return null
        return url
    }

    fun blob(raw: String): AvatarBlob? {
        val url = imageUrl(raw) ?: return null
        val name = url.pathSegments.lastOrNull() ?: return null
        val match = filename.matchEntire(name) ?: return null
        return AvatarBlob(match.groupValues[1].lowercase(), name)
    }

    /** Server roots only; never forward credentials, query strings or source paths. */
    fun server(raw: String): String? {
        if (raw.length > 2048 || raw.any { it.isWhitespace() || it.code < 32 }) return null
        val url = parseAllowedUntrustedHttpUrl(if ("://" in raw) raw else "https://$raw") ?: return null
        if ('.' !in url.host && ':' !in url.host) return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null || url.encodedPath != "/") return null
        return url.toString().removeSuffix("/")
    }

    fun atServer(server: String, blob: AvatarBlob): String? = server(server)?.let { "$it/${blob.filename}" }

    fun candidates(blob: AvatarBlob, original: String, profile: NostrEvent?, servers: List<String>): List<String> {
        val origin = imageUrl(original)?.toString()
        val urls = linkedSetOf<String>()
        if (profile != null && profile.tags.any { it.firstOrNull() == "imeta" } &&
            parseProfileJson(profile.content)["picture"] == original
        ) {
            for (tag in profile.tags) {
                if (tag.firstOrNull() != "imeta") continue
                if (tag.singleOrNull { it.startsWith("url ") } != "url $original") continue
                if (!tag.singleOrNull { it.startsWith("x ") }.equals("x ${blob.hash}", ignoreCase = true)) continue
                for (field in tag) {
                    if (!field.startsWith("fallback ")) continue
                    val url = imageUrl(field.removePrefix("fallback "))?.toString() ?: continue
                    if (url != origin) urls.add(url)
                    if (urls.size == MAX_SERVERS) break
                }
                if (urls.size == MAX_SERVERS) break
            }
        }
        for (server in servers.take(MAX_SERVERS)) {
            val url = atServer(server, blob) ?: continue
            if (url != origin) urls.add(url)
        }
        return urls.toList()
    }
}
