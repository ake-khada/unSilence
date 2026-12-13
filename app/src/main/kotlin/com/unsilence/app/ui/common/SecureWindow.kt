package com.unsilence.app.ui.common

import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import java.util.WeakHashMap

// Navigation transitions can briefly compose two protected destinations in either order.
// Compose applies these effects on the UI thread, once per holder.
private class Protection(val originallySecure: Boolean, var holders: Int = 0)
private val protectedWindows = WeakHashMap<Window, Protection>()

@Composable
internal fun SecureWindow() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val protection = protectedWindows.getOrPut(window) {
            Protection(window.attributes.flags and flag != 0).also { window.addFlags(flag) }
        }
        protection.holders++
        onDispose {
            if (--protection.holders == 0) {
                protectedWindows.remove(window)
                if (!protection.originallySecure) window.clearFlags(flag)
            }
        }
    }
}
