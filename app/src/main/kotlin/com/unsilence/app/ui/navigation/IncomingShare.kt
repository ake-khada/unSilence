package com.unsilence.app.ui.navigation

import android.content.Intent
import com.unsilence.app.data.model.ParseLimits
import com.unsilence.app.ui.shared.PUBLIC_NOSTR_LINK

/** Process-only. Neither a generated toString nor a serialized destination should contain the text. */
internal class SharedItem(val link: DeepLinkTarget? = null, val text: String? = null) : IncomingTarget

/** Read plain text only. Never open a URI, nested intent, stream or HTML supplied by another app. */
internal fun readSharedItem(intent: Intent): SharedItem {
    if (intent.action != Intent.ACTION_SEND || intent.type != "text/plain" || intent.data != null) return SharedItem()
    val text = try {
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

private val sensitiveShare = Regex(
    """nsec1|ncryptsec1|nostr\+?walletconnect:|nwc:|bunker://|nostrconnect:|nostrsigner:|""" +
        """lightning:|bitcoin:|lnurl[1:]|ln(?:bc|tb|bcrt)\d|(?:file|content|intent)://|""" +
        """(?<![a-f0-9])[a-f0-9]{64}(?![a-f0-9])""",
    RegexOption.IGNORE_CASE,
)

internal fun containsSensitiveShare(text: String): Boolean = sensitiveShare.containsMatchIn(text)

private val publicIdentifier = Regex("""(?:npub|nprofile|note|nevent|naddr)1[023456789acdefghjklmnpqrstuvwxyz]+""")

internal fun resolveSharedText(text: String): SharedItem {
    if (text.length > ParseLimits.MAX_NOTE_PARSE_CHARS || text.isBlank() ||
        text.any { it.isISOControl() && it !in "\n\r\t" } || containsSensitiveShare(text)
    ) return SharedItem()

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
