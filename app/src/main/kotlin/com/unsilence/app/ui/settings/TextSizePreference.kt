package com.unsilence.app.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unsilence.app.domain.model.AppTextSize
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The UI owns the selected stop. A single writer catches up with the latest selection. */
internal class TextSizePreference(
    initial: AppTextSize,
    private val scope: CoroutineScope,
    private val save: suspend (AppTextSize) -> Unit,
) {
    var selected by mutableStateOf(initial)
        private set
    private var persisted = initial
    private var saving = false

    fun select(size: AppTextSize, onFailure: () -> Unit) {
        if (selected == size) return
        selected = size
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
