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

@Composable
internal fun rememberWifiConnected(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }
    var connected by remember(manager) { mutableStateOf(manager.hasWifi()) }

    DisposableEffect(manager) {
        val main = ContextCompat.getMainExecutor(context)
        var observing = true
        fun refresh() {
            main.execute { if (observing) connected = manager.hasWifi() }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        manager.registerNetworkCallback(request, callback)
        refresh()
        onDispose {
            observing = false
            manager.unregisterNetworkCallback(callback)
        }
    }

    return connected
}

@Composable
internal fun WifiSetupButton(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Button(onClick = { openWifiSettings(context) }, modifier = modifier.heightIn(min = 60.dp)) {
        Text(stringResource(R.string.configure_wifi), style = MaterialTheme.typography.titleLarge)
    }
}

// A frame can reach a local photo server on a Wi-Fi network without internet validation.
@Suppress("DEPRECATION")
private fun ConnectivityManager.hasWifi() = allNetworks.any { network ->
    val capabilities = getNetworkCapabilities(network)
    capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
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
