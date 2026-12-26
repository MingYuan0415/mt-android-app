package com.microtech.ui.devicelink

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.microtech.BuildConfig
import com.microtech.R
import com.microtech.link.network.NetworkRoute
import com.microtech.link.stream.StreamPurpose
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.NetworkSharingActions
import com.microtech.session.NetworkSharingState

@Composable
internal fun sharingSummary(current: NetworkSharingState): String = stringResource(
    when {
        !current.enabled -> R.string.sharing_disabled
        current.phone == null -> R.string.sharing_offline
        current.metered && !current.allowMetered -> R.string.sharing_metered_paused
        !current.available -> R.string.sharing_starting
        current.busy -> R.string.sharing_busy
        current.active -> R.string.sharing_active
        current.route == NetworkRoute.WIFI -> R.string.sharing_standby
        else -> R.string.sharing_ready
    },
)

@Composable
internal fun NetworkSharingScreen(
    actions: NetworkSharingActions?,
    session: DeviceLinkSessionState,
    reconnect: () -> Unit,
) {
    Page("sharing-screen") {
        if (!session.canControlDevice) {
            Hint(stringResource(R.string.sharing_reconnect))
            Primary(stringResource(R.string.files_reconnect_button), "sharing-reconnect", onClick = reconnect)
            return@Page
        }
        if (actions == null || session.streamInfo?.supports(StreamPurpose.NETWORK) != true) {
            Hint(stringResource(R.string.sharing_unsupported))
            return@Page
        }
        val state by actions.state.collectAsStateWithLifecycle()
        val binding = state.binding ?: return@Page
        Panel {
            ToggleRow(stringResource(R.string.sharing_toggle), state.enabled, "sharing-switch",
                detail = stringResource(R.string.sharing_detail)) { actions.setEnabled(binding, it) }
            ToggleRow(stringResource(R.string.sharing_metered), state.allowMetered, "sharing-metered",
                detail = stringResource(R.string.sharing_metered_detail)) { actions.setAllowMetered(binding, it) }
        }
        Text(state.error ?: sharingSummary(state), Modifier.fillMaxWidth().testTag("sharing-status"),
            style = MaterialTheme.typography.titleMedium,
            color = if (state.error == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        Panel {
            val source = when (state.route) {
                NetworkRoute.WIFI -> stringResource(R.string.wifi)
                NetworkRoute.PHONE -> stringResource(R.string.sharing_phone_route)
                NetworkRoute.OFFLINE -> stringResource(R.string.sharing_no_route)
            }
            Item(stringResource(R.string.sharing_device), Icons.Rounded.Public, source, "sharing-route")
            val phone = when {
                state.phone == null -> stringResource(R.string.sharing_no_route)
                state.metered -> stringResource(R.string.sharing_metered_network, state.phone.orEmpty())
                else -> state.phone
            }
            Item(stringResource(R.string.sharing_phone), Icons.Rounded.PhoneAndroid, phone, "sharing-source")
        }
        if (state.enabled || state.uploaded > 0 || state.downloaded > 0) {
            GroupTitle(stringResource(R.string.sharing_usage))
            Panel {
                Item(stringResource(R.string.sharing_receive), Icons.Rounded.ArrowDownward,
                    stringResource(R.string.sharing_totals, fileSize(state.downloadRate), fileSize(state.downloaded)),
                    "sharing-down")
                Item(stringResource(R.string.sharing_send), Icons.Rounded.ArrowUpward,
                    stringResource(R.string.sharing_totals, fileSize(state.uploadRate), fileSize(state.uploaded)),
                    "sharing-up")
            }
        }
        if (state.enabled && !session.keepConnected) {
            Hint(stringResource(R.string.sharing_background), Modifier.fillMaxWidth())
        }
        if (BuildConfig.DEBUG && session.streamInfo.supports(StreamPurpose.DIAGNOSTICS)) {
            Link(stringResource(R.string.sharing_probe), "sharing-probe", enabled = state.available && !state.active) {
                actions.probe(binding)
            }
        }
    }
}
