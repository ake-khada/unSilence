package com.unsilence.app.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The UI owns the selected value. A single writer catches up with the latest selection. */
internal class DevicePreference<T>(
    initial: T,
    private val scope: CoroutineScope,
    private val save: suspend (T) -> Unit,
) {
    var selected by mutableStateOf(initial)
        private set
    private var persisted = initial
    private var saving = false

    fun select(value: T, onFailure: () -> Unit) {
        if (selected == value) return
        selected = value
        if (saving) return
        saving = true
        scope.launch {
            try {
                while (persisted != selected) {
                    val next = selected
                    try {
                        save(next)
                        persisted = next
                    } catch (_: IOException) {
                        if (selected == next) {
                            selected = persisted
                            onFailure()
                        }
                    }
                }
            } finally {
                saving = false
            }
        }
    }
}
