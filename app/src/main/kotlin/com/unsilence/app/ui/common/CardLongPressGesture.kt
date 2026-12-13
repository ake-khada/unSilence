package com.unsilence.app.ui.common

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal fun shouldCancelCardLongPress(
    change: PointerInputChange?,
    downPosition: Offset,
    touchSlop: Float,
): Boolean = change == null || !change.pressed ||
    (change.position - downPosition).getDistance() > touchSlop

/**
 * Observe children without stealing their down event. A system CANCEL becomes a
 * consumed up in Compose: changedToUp() misses it, so inspect pressed directly.
 * pointerInput starts on the first event. A child coroutine (repeatOnLifecycle)
 * can miss that down. Listen inline and invalidate the hold even if Back is
 * cancelled and the screen resumes before the next frame.
 */
internal suspend fun PointerInputScope.detectCardLongPress(
    lifecycle: Lifecycle,
    onLongPress: () -> Unit,
) {
    var interrupted = false
    val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) interrupted = true
    }
    lifecycle.addObserver(observer)
    try {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@awaitEachGesture
            interrupted = false
            val cancelled = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (shouldCancelCardLongPress(change, down.position, viewConfiguration.touchSlop)) {
                        return@withTimeoutOrNull true
                    }
                }
                @Suppress("UNREACHABLE_CODE") true
            }
            if (cancelled == null) {
                if (!interrupted && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) onLongPress()
                // An interrupted hold must not turn into a tap on release.
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        }
    } finally {
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            lifecycle.removeObserver(observer)
        }
    }
}
