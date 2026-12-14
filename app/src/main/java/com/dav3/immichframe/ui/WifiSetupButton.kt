package com.dav3.immichframe.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.dav3.immichframe.R

enum class FrameNetwork {
    OFFLINE,
    LOCAL,
    ONLINE,
}

@Composable
internal fun rememberFrameNetwork(): FrameNetwork {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }
    var state by remember(manager) { mutableStateOf(manager.frameNetwork()) }

    DisposableEffect(manager) {
        val main = ContextCompat.getMainExecutor(context)
        var observing = true
        fun refresh() {
            main.execute { if (observing) state = manager.frameNetwork() }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = refresh()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            manager.registerDefaultNetworkCallback(callback)
        } else {
            manager.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
        }
        refresh()
        onDispose {
            observing = false
            manager.unregisterNetworkCallback(callback)
        }
    }

    return state
}

@Composable
internal fun WifiSetupButton(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Button(onClick = { openWifiSettings(context) }, modifier = modifier.heightIn(min = 60.dp)) {
        Text(stringResource(R.string.configure_wifi), style = MaterialTheme.typography.titleLarge)
    }
}

private fun ConnectivityManager.frameNetwork(): FrameNetwork {
    val capabilities = getNetworkCapabilities(activeNetwork) ?: return FrameNetwork.OFFLINE
    return if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) FrameNetwork.ONLINE else FrameNetwork.LOCAL
}

@Composable
internal fun DeviceSettingsButtons() {
    val context = LocalContext.current
    OutlinedButton(onClick = { openWifiSettings(context) }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.configure_wifi))
    }
    OutlinedButton(
        onClick = { openSettings(context, listOf(Settings.ACTION_SETTINGS), R.string.system_settings_unavailable) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.open_android_settings))
    }
}

private fun openWifiSettings(context: Context) {
    val actions = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(Settings.Panel.ACTION_WIFI)
        add(Settings.ACTION_WIFI_SETTINGS)
        add(Settings.ACTION_SETTINGS)
    }
    openSettings(context, actions, R.string.wifi_settings_unavailable)
}

private fun openSettings(context: Context, actions: List<String>, errorMessage: Int) {
    for (action in actions) {
        try {
            context.startActivity(Intent(action))
            return
        } catch (_: ActivityNotFoundException) {
            // Frame firmware can omit individual Android settings panels.
        }
    }
    Toast.makeText(context, errorMessage, Toast.LENGTH_LONG).show()
}
