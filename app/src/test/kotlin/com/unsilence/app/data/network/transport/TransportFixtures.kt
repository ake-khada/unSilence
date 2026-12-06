package com.unsilence.app.data.network.transport

import okhttp3.OkHttpClient

internal fun OkHttpClient.withTransportPolicies() = TransportClients(this) {
    error("Provide a temporary cache for link-preview tests")
}
