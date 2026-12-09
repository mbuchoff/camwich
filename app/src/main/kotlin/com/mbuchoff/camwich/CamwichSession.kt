package com.mbuchoff.camwich

import android.Manifest.permission
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.lifecycle.LifecycleService
import com.mbuchoff.camwich.link.DirectLink
import com.mbuchoff.camwich.link.PeerConnection
import com.mbuchoff.camwich.pairing.Identity
import com.mbuchoff.camwich.pairing.PairStore
import com.mbuchoff.camwich.pairing.Pairing
import com.mbuchoff.camwich.pairing.Role
import com.mbuchoff.camwich.pairing.Tap
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class SessionState(
    val headline: String = "Tap phones to pair",
    val waitingForTap: Boolean = true,
    val linked: Boolean = false,
    val recording: Boolean = false,
    val role: Role? = null,
    val peer: String? = null,
    val nfcReady: Boolean = false,
    val needsCamera: Boolean = false,
    val canForget: Boolean = false
)

class CamwichSession : LifecycleService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store by lazy { PairStore(this) }
    private val log by lazy { EventLog(this) }
    private var stopped = false
    @Volatile private var pair: Pairing? = null
    @Volatile private var identity: Identity? = null
    private var direct: DirectLink? = null
    private var connected: PeerConnection? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tapped = false
    private var versionMismatch = false

    override fun onCreate() {
        super.onCreate()
        active = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Camwich session", NotificationManager.IMPORTANCE_LOW)
        )
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Camwich:session")
        scope.launch {
            var idleSince: Long? = null
            while (!stopped) {
                val session = state.value
                val idle = !(session.linked || session.recording || (onScreen.value && power.isInteractive))
                val now = SystemClock.elapsedRealtime()
                idleSince = if (idle) idleSince ?: now else null
                if (idleSince != null && now - idleSince >= 600_000) endSession()
                delay(1_000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == STOP) {
            endSession()
            return START_NOT_STICKY
        }
        if (stopped) return START_NOT_STICKY
        updateForegroundTypes()
        if (identity == null && direct == null) {
            scope.launch { initialize() }
        } else {
            refreshCameraPermission()
        }
        return START_NOT_STICKY
    }

    private var initializing = false

    private suspend fun initialize() {
        if (initializing) return
        initializing = true
        val local = try {
            withContext(Dispatchers.IO) { Identity.open(this@CamwichSession) }
        } catch (_: java.security.GeneralSecurityException) {
            state.update { it.copy(headline = "Could not open the Camwich identity", waitingForTap = false) }
            return
        }
        identity = local
        pair = store.read()
        direct = DirectLink(this, scope, local, ::waiting, ::hello, ::connected, ::receive, ::disconnected)
        state.update { it.copy(nfcReady = true) }
        log.write("session started")
        if (pair != null) {
            holdWakeLock()
            direct?.usePair(pair)
        }
    }

    private fun updateForegroundTypes() {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (has(permission.CAMERA)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (has(permission.RECORD_AUDIO)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val reopen = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CamwichSession::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Camwich")
            .setContentText("Camera session running")
            .setContentIntent(reopen)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        startForeground(1, notification, types)
    }

    private fun has(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

    internal fun card(command: ByteArray): ByteArray {
        val local = identity ?: return Tap.CONDITIONS_NOT_SATISFIED
        val current = pair
        val reply = Tap.respond(local.phone, current, command, acceptingTap(), state.value.recording)
        if (reply.refusedDuringRecording) blockedTap()
        val newPair = reply.pair
        if (newPair != null && !savePair(newPair)) return Tap.CONDITIONS_NOT_SATISFIED
        if (newPair != null || reply.samePair) {
            scope.launch { startPairingLink(reader = false) }
        }
        return reply.response
    }

    internal fun readTap(transceive: (ByteArray) -> ByteArray) {
        runCatching {
            val offer = readerOffer(transceive(Tap.SELECT)) ?: return
            finishRead(offer, transceive(offer.command))
        }
    }

    internal class ReaderOffer(
        val local: Identity,
        val previous: Pairing?,
        val hello: JSONObject,
        val command: ByteArray
    )

    internal fun readerOffer(response: ByteArray): ReaderOffer? {
        val local = identity ?: return null
        if (!acceptingTap()) return null
        val before = pair
        val peer = Tap.body(response)
        if (state.value.recording && (peer.getString("phone") != before?.peer?.id || peer.getString("pair") != before?.id)) {
            scope.launch { blockedTap() }
            return null
        }
        return ReaderOffer(local, before, peer, Tap.request(local.phone, before))
    }

    internal fun finishRead(offer: ReaderOffer, response: ByteArray) {
        val result = Tap.readReply(offer.local.phone, offer.hello, offer.previous, response)
        scope.launch {
            if (!acceptingTap() || pair !== offer.previous) return@launch
            if (result !== offer.previous && (state.value.recording || !savePair(result))) {
                if (state.value.recording) blockedTap()
                return@launch
            }
            startPairingLink(reader = true)
        }
    }

    private fun acceptingTap() = !stopped && onScreen.value && state.value.nfcReady && !state.value.linked

    private fun blockedTap() {
        state.update { it.copy(headline = "Stop and save before pairing a different phone") }
    }

    private fun savePair(next: Pairing?): Boolean {
        if (!store.write(next)) return false
        pair = next
        return true
    }

    private suspend fun startPairingLink(reader: Boolean) {
        val saved = pair ?: return
        holdWakeLock()
        versionMismatch = false
        if (direct?.usePair(saved, tapped = true) == true) {
            tapped = true
            waiting(wifiAvailable = true)
            log.write("tap accepted as ${if (reader) "reader" else "card"}")
            getSystemService(VibratorManager::class.java).defaultVibrator.vibrate(
                VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        }
    }

    internal fun forgetPairing() {
        if (!acceptingTap() || state.value.recording || !savePair(null)) return
        scope.launch {
            direct?.usePair(null)
            releaseWakeLock()
            tapped = false
            versionMismatch = false
            state.value = SessionState(nfcReady = true)
        }
    }

    private fun hello(): Wire.Packet {
        val saved = requireNotNull(pair)
        val phone = requireNotNull(identity).phone
        return Wire.packet(Wire.Type.HELLO, JSONObject()
            .put("v", Wire.VERSION)
            .put("app", "1.0.0")
            .put("name", phone.name)
            .put("role", saved.role.wire)
            .put("swaps", saved.swaps))
    }

    private fun connected(connection: PeerConnection, packet: Wire.Packet): Boolean {
        val saved = pair ?: return false
        val hello = packet.json()
        if (hello.getInt("v") != Wire.VERSION) {
            versionMismatch = true
            val theirVersion = hello.getString("app").take(32)
            state.update {
                it.copy(headline = "Update Camwich on ${saved.peer.name} (it has $theirVersion; this phone has 1.0.0)")
            }
            return false
        }
        val theirs = requireNotNull(Role.parse(hello.getString("role")))
        val theirSwaps = hello.getLong("swaps").also { require(it >= 0) }
        val role = if (theirs != saved.role) saved.role else when {
            theirSwaps > saved.swaps -> theirs.other()
            theirSwaps == saved.swaps && !saved.host -> theirs.other()
            else -> saved.role
        }
        if ((role != saved.role || theirSwaps > saved.swaps) &&
            !savePair(saved.withRole(role, maxOf(saved.swaps, theirSwaps)))) return false
        connected = connection
        tapped = false
        versionMismatch = false
        state.update {
            it.copy(linked = true, role = role, peer = saved.peer.name,
                headline = "Connected to ${saved.peer.name}", waitingForTap = false, canForget = false)
        }
        log.write("linked TLS 1.3 expected peer role=${role.wire} host=${saved.host}")
        refreshCameraPermission()
        return true
    }

    private fun refreshCameraPermission() {
        val needs = state.value.role == Role.CAMERA && !(has(permission.CAMERA) && has(permission.RECORD_AUDIO))
        state.update { it.copy(needsCamera = needs) }
        if (needs) {
            connected?.sendControl(Wire.packet(Wire.Type.STATUS, JSONObject()
                .put("rec", false).put("recMs", 0).put("lens", JSONObject.NULL)
                .put("zoom", 1).put("lastClip", JSONObject.NULL)
                .put("error", "Waiting for camera permission on ${identity?.phone?.name}")))
        }
    }

    private fun receive(connection: PeerConnection, packet: Wire.Packet) {
        if (connection !== connected || packet.type != Wire.Type.STATUS) return
        val json = packet.json()
        val message = if (json.isNull("error")) null else json.getString("error")
        state.update { it.copy(headline = message ?: "Connected to ${it.peer}") }
    }

    private fun disconnected(connection: PeerConnection) {
        if (connection !== connected) return
        connected = null
        log.write("link lost")
        waiting(wifiAvailable = true)
    }

    private fun waiting(wifiAvailable: Boolean) {
        val saved = pair ?: return
        state.update {
            if (versionMismatch) it else it.copy(
                headline = when {
                    !wifiAvailable -> "Turn on Wi-Fi to connect"
                    tapped -> "Paired with ${saved.peer.name} — connecting…"
                    else -> "Reconnecting…"
                },
                linked = false, role = saved.role, peer = saved.peer.name, waitingForTap = true, canForget = true
            )
        }
    }

    private fun holdWakeLock() {
        wakeLock?.let { if (!it.isHeld) it.acquire() }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        endSession()
    }

    private fun endSession() {
        if (stopped) return
        stopped = true
        if (onScreen.value) closeScreen.tryEmit(Unit)
        scope.launch {
            direct?.close()
            log.write("session stopped")
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        active = null
        releaseWakeLock()
        scope.cancel()
        state.value = SessionState()
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "session"
        private const val STOP = "com.mbuchoff.camwich.STOP"
        val state = MutableStateFlow(SessionState())
        val onScreen = MutableStateFlow(false)
        val closeScreen = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        @Volatile var active: CamwichSession? = null
            private set
    }
}
