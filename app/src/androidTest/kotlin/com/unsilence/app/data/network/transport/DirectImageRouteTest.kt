package com.unsilence.app.data.network.transport

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.unsilence.app.UnsilenceApp
import dagger.hilt.android.EntryPointAccessors
import okhttp3.Request
import org.junit.Assert.assertThrows
import org.junit.Test

class DirectImageRouteTest {
    @Test fun applicationImageLoaderFactoryRefusesOnionLocally() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val entry = EntryPointAccessors.fromApplication(context, UnsilenceApp.ImageClientEntryPoint::class.java)
        val request = Request.Builder().url("https://image-fixture.onion/picture.jpg").build()
        assertThrows(RouteUnavailableException::class.java) {
            entry.imageClient().newCall(request).execute().close()
        }
    }
}
