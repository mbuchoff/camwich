package com.mbuchoff.camwich

import android.Manifest.permission
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

internal class SessionViewModel : ViewModel() {
    val state = CamwichSession.state
}

class MainActivity : ComponentActivity() {
    private val model by viewModels<SessionViewModel>()
    private val permissionHistory by lazy { getSharedPreferences("permissions", MODE_PRIVATE) }
    private var permissionDialogOpen = false
    private var resumed = false
    private var nearby by mutableStateOf(false)
    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionDialogOpen = false
        if (resumed) updateSession()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lifecycleScope.launch {
            CamwichSession.closeScreen.collect { if (it && !isFinishing) finish() }
        }
        setContent {
            val state by model.state.collectAsState()
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.safeDrawingPadding().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)
                    ) {
                        Text("Camwich", style = MaterialTheme.typography.headlineLarge)
                        Text(
                            text = if (nearby) state.headline else "Camwich needs nearby devices",
                            style = MaterialTheme.typography.titleLarge,
                            textAlign = TextAlign.Center
                        )
                        if (!nearby) {
                            Button(onClick = ::openSettings) { Text("Open settings") }
                        } else if (state.waitingForTap) {
                            Text("Open Camwich on both phones and touch them together.", textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        CamwichSession.closeScreen.value = false
        updateSession()
    }

    override fun onPause() {
        resumed = false
        CamwichSession.onScreen.value = false
        super.onPause()
    }

    private fun updateSession() {
        nearby = has(permission.NEARBY_WIFI_DEVICES)
        if (permissionDialogOpen) return
        val firstLaunch = listOf(permission.NEARBY_WIFI_DEVICES, permission.POST_NOTIFICATIONS)
            .filterNot { has(it) || permissionHistory.getBoolean(it, false) }
        if (firstLaunch.isNotEmpty()) {
            val edit = permissionHistory.edit()
            firstLaunch.forEach { edit.putBoolean(it, true) }
            edit.apply()
            permissionDialogOpen = true
            requestPermissions.launch(firstLaunch.toTypedArray())
            return
        }
        if (nearby) {
            CamwichSession.onScreen.value = true
            startForegroundService(Intent(this, CamwichSession::class.java))
        }
    }

    private fun has(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

    private fun openSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }
}
