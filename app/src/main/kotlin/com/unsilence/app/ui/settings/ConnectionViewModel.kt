package com.unsilence.app.ui.settings

import androidx.lifecycle.ViewModel
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
internal class ConnectionViewModel @Inject constructor(routes: NetworkRouteOwner) : ViewModel() {
    val state = routes.state
}
