package com.unsilence.app.data

/** Realistic browser UA — many sites (yahoo.co.jp, etc.) 403 bot-like UAs. */
const val BROWSER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

/** The NosFabrica house observer's signed kind 10040 names this key for 30382:rank. */
const val DEFAULT_WOT_PROVIDER_PUBKEY =
    "78ed0837eba0ba244384195ce41d2a21575476a8e99e43f02d6e9729860e29e6"

/** Bootstrap address. A provider can move its scores by publishing a new NIP-65 write list. */
const val DEFAULT_WOT_RELAY = "wss://scores.brainstorm.world"
internal const val DEFAULT_WOT_MIRROR = "wss://nip85.brainstorm.world"

/** Public kind-10040 provider registries may be hosted separately from assertions. */
val WOT_REGISTRY_LOOKUP_RELAYS = listOf(
    DEFAULT_WOT_RELAY,
    DEFAULT_WOT_MIRROR,
    "wss://nos.lol",
)
