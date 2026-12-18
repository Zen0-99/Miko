package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.Constraints
import androidx.work.NetworkType
import eu.kanade.tachiyomi.util.system.activeNetworkState
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/**
 * Network the download workers wait for. WorkManager stops a running worker
 * when this is lost and starts it again when it is back — also after the
 * app's process was killed.
 */
internal fun downloadConstraints(wifiOnly: Boolean): Constraints {
    val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        // Asked for by default, which would hold downloads back for as long as a VPN is on
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .apply { if (wifiOnly) addTransportType(NetworkCapabilities.TRANSPORT_WIFI) }
        .build()
    return Constraints.Builder()
        // The request needs Android 9+, older versions use the network type.
        .setRequiredNetworkRequest(request, if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .build()
}

/** Why downloads can't run on the current network, or null when they can. */
internal fun Context.downloadBlockedReason(wifiOnly: Boolean): String? {
    val state = activeNetworkState()
    return when {
        !state.isOnline -> stringResource(MR.strings.download_notifier_no_network)
        wifiOnly && !state.isWifi -> stringResource(MR.strings.download_notifier_text_only_wifi)
        else -> null
    }
}
