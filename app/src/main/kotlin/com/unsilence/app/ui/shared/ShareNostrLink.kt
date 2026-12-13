package com.unsilence.app.ui.shared

import android.content.Context
import android.content.Intent

internal const val PUBLIC_NOSTR_LINK = "https://njump.me/"

internal fun publicNostrLink(identifier: String): String = PUBLIC_NOSTR_LINK + identifier

internal fun shareNostrLink(context: Context, identifier: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, publicNostrLink(identifier))
    }
    context.startActivity(Intent.createChooser(send, null))
}
