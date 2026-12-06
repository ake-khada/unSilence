package com.unsilence.app.data.network.transport

import com.unsilence.app.data.network.isAllowedUntrustedHttpUrl
import okhttp3.HttpUrl

internal object TorTargetPolicy {
    @JvmStatic fun allows(host: String): Boolean {
        val normalized = host.removeSuffix(".")
        return runCatching { HttpUrl.Builder().scheme("https").host(normalized).build() }
            .getOrNull()?.let(::isAllowedUntrustedHttpUrl) == true
    }
}
