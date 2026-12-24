package com.mbuchoff.camwich

import android.Manifest.permission
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.mbuchoff.camwich.pairing.PairDuty
import com.mbuchoff.camwich.pairing.Role
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val presentation by viewModels<SessionViewModel>()
    private val permissionHistory by lazy { getSharedPreferences("permissions", MODE_PRIVATE) }
    private var permissionDialogOpen = false
    private var resumed = false
    private var nearby by mutableStateOf(false)
    private var duty: PairDuty? = null
    private var nfcMode: PairDuty.Mode? = null
    private var lastScreenEvent: String? = null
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
            CamwichSession.state.collect { state ->
                val orientation = if (state.role == Role.CAMERA && state.recording) {
                    ActivityInfo.SCREEN_ORIENTATION_LOCKED
                } else ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                if (requestedOrientation != orientation) requestedOrientation = orientation
                updateNfc(state)
                if (state.needsCamera && resumed) updateSession()
            }
        }
        setContent {
            val state by presentation.session.collectAsState()
            val media by presentation.media.collectAsState()
            val fillPreview by presentation.fill.collectAsState()
            val replayState = rememberSaveableStateHolder()
            val viewingSession = media.viewing?.sessionId
            var previousViewing by rememberSaveable { mutableStateOf<Long?>(null) }
            LaunchedEffect(viewingSession) {
                previousViewing?.takeIf { it != viewingSession }?.let(replayState::removeState)
                previousViewing = viewingSession
            }
            BackHandler(media.screen != RemoteScreen.LIVE) { presentation.leaveMedia() }
            var forgetTarget by remember { mutableStateOf<String?>(null) }
            var forgetError by remember { mutableStateOf<String?>(null) }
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
                    val route = sessionScreen(state, media, nearby)
                    SideEffect { recordScreen(route, state) }
                    if (route == SessionScreen.REPLAY) {
                        replayState.SaveableStateProvider(requireNotNull(viewingSession)) {
                            ReplayScreen(state, media, presentation, screen)
                        }
                    } else if (route == SessionScreen.CLIPS) {
                        ClipsScreen(state, media, presentation, screen)
                    } else if (route == SessionScreen.LIVE) {
                        key(state.previewEpoch) {
                            LiveScreen(state, media, presentation.frames, presentation, fillPreview, presentation::toggleFill, screen)
                        }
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
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.then(if (state.canForget) Modifier.combinedClickable(
                                onClick = {},
                                onLongClick = {
                                    forgetError = null
                                    forgetTarget = presentation.forgetTarget()
                                },
                                onLongClickLabel = "Forget pairing"
                            ) else Modifier),
                            style = MaterialTheme.typography.titleLarge,
                            textAlign = TextAlign.Center
                        )
                        val needsSettings = !nearby || state.needsCamera && state.linked
                        if (needsSettings) {
                            Button(onClick = ::openSettings) { Text("Open settings") }
                        }
                        if (state.role == Role.CAMERA && state.recording) {
                            Text("● REC  ${recordingTime(state.recMs)}")
                            Button(onClick = { presentation.action("stop") }) { Text("Stop and save") }
                        } else if (!needsSettings && state.waitingForTap) {
                            Text("Open Camwich on both phones and touch them together.", textAlign = TextAlign.Center)
                        }
                        SessionWarnings(state, presentation::dismissStopWarning)
                    }
                }
                val target = forgetTarget
                if (target != null) {
                    AlertDialog(
                        onDismissRequest = { forgetTarget = null },
                        title = { Text("Forget pairing?") },
                        text = { Text(forgetError ?: "Tap the phones together again to make a new pair.") },
                        confirmButton = {
                            TextButton(onClick = {
                                val error = presentation.forgetPairing(target)
                                if (error == null) forgetTarget = null else forgetError = error
                            }) { Text("Forget pairing") }
                        },
                        dismissButton = { TextButton(onClick = { forgetTarget = null }) { Text("Cancel") } }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        PairCard.duty = duty
        lastScreenEvent = null
        CamwichSession.active?.recordUi("ui activity resumed")
        updateSession()
    }

    override fun onPause() {
        resumed = false
        if (PairCard.duty === duty) PairCard.duty = null
        CamwichSession.onScreen.value = false
        updateNfc(CamwichSession.state.value)
        CamwichSession.active?.recordUi("ui activity paused")
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        CamwichSession.active?.recordUi("ui window focused=$hasFocus")
    }

    private fun recordScreen(screen: SessionScreen, state: SessionState) {
        val session = CamwichSession.active ?: return
        val event = "ui screen=${screen.name.lowercase()} linked=${state.linked} role=${state.role?.wire} " +
            "nearby=$nearby needsCamera=${state.needsCamera} epoch=${state.previewEpoch} resumed=$resumed"
        if (event != lastScreenEvent) {
            lastScreenEvent = event
            session.recordUi(event)
        }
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
        val current = CamwichSession.state.value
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
        val pairingDuty = duty ?: return
        val next = when {
            !resumed || permissionDialogOpen || !nearby || !state.nfcReady -> PairDuty.Mode.INACTIVE
            state.linked -> PairDuty.Mode.LINKED
            else -> PairDuty.Mode.PAIR
        }
        if (next == nfcMode) return
        nfcMode = next
        val session = CamwichSession.active
        val mode = next.name.lowercase()
        session?.recordUi("ui NFC mode begin mode=$mode epoch=${state.previewEpoch}")
        pairingDuty.setMode(next)
        session?.recordUi("ui NFC mode applied mode=$mode epoch=${state.previewEpoch}")
    }

    private fun has(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

    private fun openSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }
}
