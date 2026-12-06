package com.unsilence.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.data.network.transport.RoutePhase
import com.unsilence.app.data.network.transport.RouteState
import com.unsilence.app.ui.theme.AppTextStyles
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.TextSecondary

internal val RouteState.connectionLabel: String
    get() {
        if (canRetry && phase != RoutePhase.Blocked) return "Tor hasn’t connected"
        return when (phase) {
            RoutePhase.Restoring -> "Loading connection…"
            RoutePhase.Switching -> if (route == NetworkRoute.Tor) "Connecting to Tor…" else "Switching to Direct…"
            RoutePhase.Connecting -> "Connecting to Tor…"
            RoutePhase.Reconnecting -> "Reconnecting to Tor…"
            RoutePhase.Blocked -> if (route == NetworkRoute.Tor) "Tor is unavailable" else "Connection unavailable"
            RoutePhase.Idle -> "Tor selected"
            RoutePhase.Ready -> when (route) {
                NetworkRoute.Tor -> "Connected through Tor"
                NetworkRoute.Direct -> "Using Direct"
                null -> "Connection unavailable"
            }
        }
    }

@Composable
internal fun SignInConnection(routes: NetworkRouteOwner) {
    val state by routes.state.collectAsStateWithLifecycle()
    val usingTor = state.route == NetworkRoute.Tor
    val showStatus = usingTor || state.phase != RoutePhase.Ready
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (showStatus) Column(Modifier.weight(1f)) { ConnectionStatus(state, routes::select) }
        if (state.phase != RoutePhase.Restoring) {
            TextButton(
                onClick = { routes.select(if (usingTor) NetworkRoute.Direct else NetworkRoute.Tor) },
                modifier = if (showStatus) Modifier else Modifier.fillMaxWidth().semantics {
                    stateDescription = state.connectionLabel
                    liveRegion = LiveRegionMode.Polite
                },
            ) {
                Text(if (usingTor) "Use Direct" else "Connect with Tor", color = TextSecondary, style = AppTextStyles.body)
            }
        }
    }
    if (state.phase == RoutePhase.Blocked && state.route == null) {
        TextButton(onClick = { routes.select(NetworkRoute.Direct) }) {
            Text("Use Direct", color = TextPrimary, style = AppTextStyles.body)
        }
    }
    if (usingTor) {
        Text("Amber and your browser use their own connections.", color = TextSecondary, style = AppTextStyles.caption)
    }
}

@Composable
internal fun ConnectionSettingsScreen(routes: NetworkRouteOwner) {
    val state by routes.state.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxSize().background(Background).statusBarsPadding().navigationBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        Box(Modifier.fillMaxWidth().heightIn(min = Sizing.topBarHeight).padding(horizontal = AppType.card.side), contentAlignment = Alignment.CenterStart) {
            Text("Connection", modifier = Modifier.semantics { heading() }, color = TextPrimary, style = AppTextStyles.subheading, fontWeight = FontWeight.SemiBold)
        }
        Column(Modifier.selectableGroup()) {
            for (route in NetworkRoute.entries) {
                val selected = state.route == route
                Row(
                    Modifier.fillMaxWidth().selectable(
                        selected = selected,
                        enabled = state.phase != RoutePhase.Restoring,
                        role = Role.RadioButton,
                        onClick = { if (!selected || state.phase == RoutePhase.Blocked) routes.select(route) },
                    ).heightIn(min = 48.dp).padding(horizontal = AppType.card.relative(18.dp), vertical = AppType.card.gap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (route == NetworkRoute.Direct) "Direct" else "Tor for all app traffic",
                        Modifier.weight(1f), color = TextPrimary, style = AppTextStyles.body)
                    RadioButton(selected = selected, onClick = null)
                }
            }
        }
        Column(Modifier.padding(horizontal = AppType.card.side, vertical = Spacing.small)) {
            ConnectionStatus(state, routes::select, secondary = state.phase == RoutePhase.Ready && state.route != null)
            Spacer(Modifier.height(Spacing.medium))
            Text("Tor routes unSilence traffic, including relays, media and wallet requests. Signed events still identify your account. Other apps use their own connections.",
                style = AppTextStyles.body, color = TextSecondary)
        }
    }
}

@Composable
private fun ConnectionStatus(state: RouteState, select: (NetworkRoute) -> Unit, secondary: Boolean = false) {
    Text(state.connectionLabel, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (secondary) TextSecondary else TextPrimary,
        style = if (secondary) AppTextStyles.bodySmall else AppTextStyles.body)
    if (state.canRetry && state.route != null) {
        Text("App network traffic is paused.", color = TextSecondary, style = AppTextStyles.caption)
        TextButton(onClick = { select(state.route) }) {
            Text(if (state.route == NetworkRoute.Tor) "Retry Tor" else "Retry Direct",
                color = Brand, style = AppTextStyles.body)
        }
    }
}
