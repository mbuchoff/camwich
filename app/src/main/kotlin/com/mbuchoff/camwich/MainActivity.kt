package com.mbuchoff.camwich

import android.Manifest.permission
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import com.mbuchoff.camwich.pairing.PairDuty
import com.mbuchoff.camwich.pairing.Role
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
    private var duty: PairDuty? = null
    private var cameraPrompted = false
    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionDialogOpen = false
        if (resumed) updateSession()
    }

    @OptIn(ExperimentalFoundationApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lifecycleScope.launch {
            CamwichSession.closeScreen.collect { if (!isFinishing) finish() }
        }
        duty = NfcAdapter.getDefaultAdapter(this)?.let { adapter ->
            PairDuty(this, adapter, ComponentName(this, PairCard::class.java)) { transceive ->
                CamwichSession.active?.readTap(transceive)
            }
        }
        lifecycleScope.launch {
            model.state.collect { state ->
                updateNfc(state)
                if (state.needsCamera && resumed) updateSession()
            }
        }
        setContent {
            val state by model.state.collectAsState()
            val media by CamwichSession.mediaState.collectAsState()
            val replayState = rememberSaveableStateHolder()
            BackHandler(media.screen != RemoteScreen.LIVE) { CamwichSession.active?.leaveMedia() }
            var forget by remember { mutableStateOf(false) }
            val surface = colorResource(R.color.camwich_surface)
            val dark = isSystemInDarkTheme()
            val colors = remember(dark, surface) {
                if (dark) {
                    darkColorScheme(background = surface, surface = surface)
                } else {
                    lightColorScheme(background = surface, surface = surface)
                }
            }
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize()) {
                    val screen = Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)
                    if (state.role == Role.REMOTE && media.screen == RemoteScreen.REPLAY && media.viewing != null) {
                        val ref = requireNotNull(media.viewing).ref
                        replayState.SaveableStateProvider("${ref.phoneId}:${ref.id}") {
                            ReplayScreen(state, media, screen)
                        }
                    } else if (state.role == Role.REMOTE && media.screen == RemoteScreen.CLIPS) {
                        ClipsScreen(state, media, screen)
                    } else if (nearby && state.linked && !state.needsCamera) {
                        LiveScreen(state, media, screen)
                    } else Column(
                        modifier = Modifier.safeDrawingPadding().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)
                    ) {
                        Text("Camwich", style = MaterialTheme.typography.headlineLarge)
                        Text(
                            text = when {
                                !nearby -> "Camwich needs nearby devices"
                                state.needsCamera && state.linked -> "Camwich needs the camera and microphone"
                                else -> state.headline
                            },
                            modifier = if (state.canForget) Modifier.combinedClickable(
                                onClick = {}, onLongClick = { forget = true }, onLongClickLabel = "Forget pairing"
                            ) else Modifier,
                            style = MaterialTheme.typography.titleLarge,
                            textAlign = TextAlign.Center
                        )
                        if (!nearby || state.needsCamera && state.linked) {
                            Button(onClick = ::openSettings) { Text("Open settings") }
                        } else if (state.waitingForTap) {
                            if (state.role == Role.CAMERA && state.recording) {
                                Text("● REC  ${recordingTime(state.recMs)}")
                                state.error?.let { Text(it, textAlign = TextAlign.Center) }
                                Button(onClick = { CamwichSession.active?.action("stop") }) { Text("Stop and save") }
                            } else {
                                Text("Open Camwich on both phones and touch them together.", textAlign = TextAlign.Center)
                            }
                        }
                    }
                }
                if (forget) {
                    AlertDialog(
                        onDismissRequest = { forget = false },
                        title = { Text("Forget pairing?") },
                        text = { Text("Tap the phones together again to make a new pair.") },
                        confirmButton = {
                            TextButton(onClick = {
                                forget = false
                                CamwichSession.active?.forgetPairing()
                            }) { Text("Forget pairing") }
                        },
                        dismissButton = { TextButton(onClick = { forget = false }) { Text("Cancel") } }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updateSession()
    }

    override fun onPause() {
        resumed = false
        CamwichSession.onScreen.value = false
        duty?.setMode(PairDuty.Mode.INACTIVE)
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
        val current = model.state.value
        if (current.linked && current.needsCamera && !cameraPrompted) {
            val missing = listOf(permission.CAMERA, permission.RECORD_AUDIO)
                .filterNot { has(it) || permissionHistory.getBoolean(it, false) }
            if (missing.isNotEmpty()) {
                cameraPrompted = true
                permissionDialogOpen = true
                val edit = permissionHistory.edit()
                missing.forEach { edit.putBoolean(it, true) }
                edit.apply()
                requestPermissions.launch(missing.toTypedArray())
                return
            }
        }
        if (nearby) {
            CamwichSession.onScreen.value = true
            startForegroundService(Intent(this, CamwichSession::class.java))
        }
        updateNfc(current)
    }

    private fun updateNfc(state: SessionState) {
        duty?.setMode(when {
            !resumed || permissionDialogOpen || !nearby || !state.nfcReady -> PairDuty.Mode.INACTIVE
            state.linked -> PairDuty.Mode.LINKED
            else -> PairDuty.Mode.PAIR
        })
    }

    private fun has(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

    private fun openSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }
}
