package com.unsilence.app.ui.theme

import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.settings.TextSizePreference
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TextSizePreferenceTest {
    @Test fun supersededFailureCannotUndoNewerInputAndFinalFailureRestoresLastSave() = runTest {
        val first = CompletableDeferred<Unit>()
        val writes = mutableListOf<AppTextSize>()
        var notices = 0
        val preference = TextSizePreference(AppTextSize.Default, this) { size ->
            writes += size
            if (size == AppTextSize.Smaller) {
                first.await()
                throw IOException()
            }
        }
        preference.select(AppTextSize.Smaller) { notices++ }
        runCurrent()
        preference.select(AppTextSize.Default) { notices++ }
        preference.select(AppTextSize.Larger) { notices++ }
        assertEquals(AppTextSize.Larger, preference.selected)
        first.complete(Unit)
        runCurrent()
        assertEquals(listOf(AppTextSize.Smaller, AppTextSize.Larger), writes)
        assertEquals(0, notices)
        preference.select(AppTextSize.Smaller) { notices++ }
        runCurrent()
        assertEquals(AppTextSize.Larger, preference.selected)
        assertEquals(1, notices)
        preference.select(AppTextSize.Larger) { notices++ }
        runCurrent()
        assertEquals(3, writes.size)
    }
}
