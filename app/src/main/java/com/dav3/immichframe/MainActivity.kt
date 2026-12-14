package com.dav3.immichframe

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.dav3.immichframe.domain.system.isDefaultLauncher
import com.dav3.immichframe.domain.system.openLauncherSettings
import com.dav3.immichframe.ui.WifiSetupButton
import com.dav3.immichframe.ui.nav.ImmichNavHost
import com.dav3.immichframe.ui.nav.Routes
import com.dav3.immichframe.ui.rememberWifiConnected
import com.dav3.immichframe.ui.settings.SettingsViewModel
import com.dav3.immichframe.ui.theme.ImmichFrameTheme
import com.dav3.immichframe.ui.update.UpdateViewModel
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ImmichFrameTheme {
                val updateVm: UpdateViewModel = hiltViewModel()

                val settingsVm: SettingsViewModel = hiltViewModel()
                val settingsState by settingsVm.uiState.collectAsState()
                val s = settingsState.settings

                // ---- Launcher-monitor: detect if another app became the
                // default Home while launcher mode is enabled. ----
                var showLauncherLostDialog by remember { mutableStateOf(false) }
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(s.launcherMode) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME && s.launcherMode) {
                            // Check on every resume (covers returning from the
                            // home-chooser, task switch, etc.)
                            showLauncherLostDialog = !isDefaultLauncher(this@MainActivity)
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                val navController = rememberNavController()
                val entry by navController.currentBackStackEntryAsState()
                val wifiConnected = rememberWifiConnected()
                Box(Modifier.fillMaxSize()) {
                    ImmichNavHost(navController, wifiConnected)
                    if (!wifiConnected && entry?.destination?.route != Routes.SLIDESHOW) {
                        WifiSetupButton(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp))
                    }
                }

                // Update check on startup (non-blocking, background download)
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    updateVm.checkForUpdate()
                }

                // Launcher-lost dialog: another app is the default Home while
                // launcher mode is enabled.
                if (showLauncherLostDialog) {
                    AlertDialog(
                        onDismissRequest = { showLauncherLostDialog = false },
                        title = { Text(getString(R.string.launcher_lost_title)) },
                        text = { Text(getString(R.string.launcher_lost_message)) },
                        confirmButton = {
                            TextButton(onClick = {
                                showLauncherLostDialog = false
                                openLauncherSettings(this@MainActivity)
                            }) {
                                Text(getString(R.string.set_as_launcher))
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showLauncherLostDialog = false }) {
                                Text(getString(android.R.string.cancel))
                            }
                        },
                    )
                }
            }
        }
    }
}
