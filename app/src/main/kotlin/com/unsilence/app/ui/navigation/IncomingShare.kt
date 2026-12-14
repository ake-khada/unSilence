package com.unsilence.app.ui.navigation

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import com.unsilence.app.data.model.ParseLimits
import com.unsilence.app.ui.shared.PUBLIC_NOSTR_LINK

/** Process-only. Neither a generated toString nor a serialized destination should contain the text. */
internal class SharedItem(
    val link: DeepLinkTarget? = null,
    val text: String? = null,
    val media: SharedMedia? = null,
) : IncomingTarget

/** Parse the handoff only. The signed-in UI checks media after protecting any active editor. */
internal fun readSharedItem(intent: Intent): SharedItem {
    if (intent.action != Intent.ACTION_SEND || intent.data != null) return SharedItem()
    val text = try {
        if (intent.type != "text/plain") return readMediaShare(intent)
        if (intent.hasExtra(Intent.EXTRA_STREAM)) return SharedItem()
        val value = intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: return SharedItem()
        if (value.length > ParseLimits.MAX_NOTE_PARSE_CHARS) return SharedItem()
        intent.clipData?.let { clip ->
            if (clip.itemCount != 1) return SharedItem()
            val item = clip.getItemAt(0)
            if (item.uri != null || item.intent != null || !value.toString().contentEquals(item.text)) return SharedItem()
        }
        value.toString()
    } catch (_: RuntimeException) {
        return SharedItem()
    }
    return resolveSharedText(text)
}

private fun readMediaShare(intent: Intent): SharedItem {
    val type = intent.type ?: return SharedItem()
    if ((!type.startsWith("image/") && !type.startsWith("video/")) ||
        intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0 || intent.hasExtra(Intent.EXTRA_HTML_TEXT)
    ) return SharedItem()
    val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: return SharedItem()
    if (uri.scheme != "content" || uri.authority.isNullOrBlank() || uri.encodedAuthority != uri.authority ||
        '@' in uri.authority.orEmpty() || uri.toString().length > 8192
    ) return SharedItem()
    val caption = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
    if (caption == null && intent.hasExtra(Intent.EXTRA_TEXT)) return SharedItem()
    if (caption != null && caption.length > ParseLimits.MAX_NOTE_PARSE_CHARS) return SharedItem()
    val text = caption?.toString().orEmpty()
    if (!safeShareText(text)) return SharedItem()
    intent.clipData?.let { clip ->
        if (clip.itemCount != 1) return SharedItem()
        val item = clip.getItemAt(0)
        if (item.uri != uri || item.intent != null || item.htmlText != null ||
            (item.text != null && !text.contentEquals(item.text))
        ) return SharedItem()
    }
    // A public identifier in a caption is text. It must not redirect the entire share.
    return SharedItem(text = text, media = SharedMedia(uri, type))
}

private val sensitiveShare = Regex(
    """nsec1|ncryptsec1|nostr\+?walletconnect:|nwc:|bunker://|nostrconnect:|nostrsigner:|""" +
        """lightning:|bitcoin:|lnurl[1:]|ln(?:bc|tb|bcrt)\d|(?:file|content|intent)://|""" +
        """(?<![a-f0-9])[a-f0-9]{64}(?![a-f0-9])""",
    RegexOption.IGNORE_CASE,
)

internal fun containsSensitiveShare(text: String): Boolean = sensitiveShare.containsMatchIn(text)

private val publicIdentifier = Regex("""(?:npub|nprofile|note|nevent|naddr)1[023456789acdefghjklmnpqrstuvwxyz]+""")

private fun safeShareText(text: String): Boolean =
    text.length <= ParseLimits.MAX_NOTE_PARSE_CHARS &&
        text.none { it.isISOControl() && it !in "\n\r\t" } && !containsSensitiveShare(text)

internal fun resolveSharedText(text: String): SharedItem {
    if (!safeShareText(text) || text.isBlank()) return SharedItem()

    val token = text.trim()
    if (token.any(Char::isWhitespace)) return SharedItem(text = text)
    val raw = when {
        token.startsWith(PUBLIC_NOSTR_LINK, ignoreCase = true) -> token.drop(PUBLIC_NOSTR_LINK.length)
        token.startsWith("nostr:", ignoreCase = true) -> token.substringAfter(':')
        else -> token
    }
    val id = raw.lowercase()
    if (publicIdentifier.matches(id) && (raw == id || raw == raw.uppercase())) {
        return SharedItem(link = resolveDeepLink("nostr:$id"))
    }
    // Never turn a malformed public target into a new post by accident.
    if (raw != token || id.startsWith("npub1") || id.startsWith("nprofile1") ||
        id.startsWith("nevent1") || id.startsWith("note1") || id.startsWith("naddr1")
    ) return SharedItem()
    return SharedItem(text = text)
}
