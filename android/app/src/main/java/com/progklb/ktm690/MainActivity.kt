package com.progklb.ktm690

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.progklb.ktm690.ui.KtmTheme
import com.progklb.ktm690.ui.LiveScreen
import com.progklb.ktm690.ui.LabScreen
import com.progklb.ktm690.ui.LogSetupScreen
import com.progklb.ktm690.ui.SessionsScreen
import com.progklb.ktm690.ui.SettingsScreen
import com.progklb.ktm690.ui.ViewerScreen
import com.progklb.ktm690.ui.bondedDevices
import com.progklb.ktm690.ui.hasBtPermission

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { KtmTheme { Surface(Modifier.fillMaxSize()) { AppRoot() } } }
    }
}

@Composable
fun AppRoot() {
    val ctx = LocalContext.current
    val graph = KtmApp.graph
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var viewing by rememberSaveable { mutableStateOf<String?>(null) }

    fun startLogging() {
        val s = graph.prefs.value
        if (!s.demo) {
            if (!hasBtPermission(ctx)) {
                Toast.makeText(ctx, "Allow Nearby devices so the app can reach the OBDLink.", Toast.LENGTH_LONG).show()
                return
            }
            if (s.deviceAddress == null) {
                val obd = bondedDevices(ctx).firstOrNull { it.name.contains("OBD", ignoreCase = true) }
                if (obd == null) {
                    Toast.makeText(ctx, "Pair the OBDLink in Android's Bluetooth settings, then pick it in Settings.", Toast.LENGTH_LONG).show()
                    tab = 4
                    return
                }
                graph.prefs.update { it.copy(deviceAddress = obd.address, deviceName = obd.name) }
            }
        }
        LoggerService.send(ctx, LoggerService.ACTION_START)
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        startLogging()
    }

    fun onStart() {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 31 && !graph.prefs.value.demo && !hasBtPermission(ctx)) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (wanted.isEmpty()) startLogging() else permissions.launch(wanted.toTypedArray())
    }

    val open = viewing
    if (open != null) {
        BackHandler { viewing = null }
        ViewerScreen(open, onBack = { viewing = null })
        return
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                val items = listOf("Live" to Icons.Filled.Home, "Sensors" to Icons.Filled.Search,
                    "Log setup" to Icons.Filled.Build, "Sessions" to Icons.Filled.List, "Settings" to Icons.Filled.Settings)
                items.forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i },
                        icon = { Icon(icon, contentDescription = label) }, label = { Text(label) })
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad)) {
            when (tab) {
                0 -> LiveScreen(onStart = ::onStart, onStop = { LoggerService.send(ctx, LoggerService.ACTION_STOP) },
                    onMarker = { LoggerService.send(ctx, LoggerService.ACTION_MARKER) })
                1 -> LabScreen(onStart = ::onStart)
                2 -> LogSetupScreen()
                3 -> SessionsScreen(onOpen = { viewing = it })
                else -> SettingsScreen()
            }
        }
    }
}
