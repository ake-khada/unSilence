package com.unsilence.app.data.storage

import java.io.IOException

internal class FakeSecretRecordStore(
    var values: Map<String, String> = emptyMap(),
    var writable: Boolean = true,
) : SecretRecordStore {
    override var generation = 0L
    var reads = 0

    override fun read(): Map<String, String> {
        reads++
        return values
    }

    override fun write(values: Map<String, String>, replaceUnreadable: Boolean) {
        if (!writable) throw IOException("Test write failure")
        this.values = values.toMap()
        generation++
    }
}
