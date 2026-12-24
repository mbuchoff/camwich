package com.mbuchoff.camwich

import android.Manifest.permission
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.lifecycle.LifecycleService
import com.mbuchoff.camwich.camera.CameraEngine
import com.mbuchoff.camwich.camera.CameraStatus
import com.mbuchoff.camwich.camera.ClipLibrary
import com.mbuchoff.camwich.camera.Lens
import com.mbuchoff.camwich.link.DirectLink
import com.mbuchoff.camwich.link.PeerConnection
import com.mbuchoff.camwich.pairing.Identity
import com.mbuchoff.camwich.pairing.PairStore
import com.mbuchoff.camwich.pairing.Pairing
import com.mbuchoff.camwich.pairing.Role
import com.mbuchoff.camwich.pairing.Tap
import com.mbuchoff.camwich.pairing.resolveRole
import com.mbuchoff.camwich.protocol.LiveFrame
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal data class SessionState(
    val headline: String = "Tap phones to pair",
    val waitingForTap: Boolean = true,
    val linked: Boolean = false,
    val previewEpoch: Long = 0L,
    val recording: Boolean = false,
    val role: Role? = null,
    val peer: String? = null,
    val nfcReady: Boolean = false,
    val needsCamera: Boolean = false,
    val canForget: Boolean = false,
    val recMs: Long = 0,
    val recReceivedAt: Long? = null,
    val remoteStatusFresh: Boolean = false,
    val lens: String = "",
    val lensButtons: List<LensButton> = emptyList(),
    val zoom: Float = 1f,
    val zoomMin: Float = 1f,
    val zoomMax: Float = 1f,
    val cameraReady: Boolean = false,
    val error: String? = null,
    val commandError: String? = null,
    val stopUnconfirmed: Boolean = false,
    val lastClip: String? = null
)

internal fun SessionState.recordingStartError(): String? = when {
    !linked -> "Connect the remote to start recording"
    role == Role.REMOTE && !remoteStatusFresh -> "Wait for the camera status"
    else -> null
}

class CamwichSession : LifecycleService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store by lazy { PairStore(this) }
    private val log by lazy { EventLog(this) }
    private val appVersion by lazy { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() }
    private enum class StopReason { NOTIFICATION, TASK_REMOVED, SHUTDOWN, IDLE }

    @Volatile private var stopReason: StopReason? = null
    private var stopCompleted = false
    private var reopenRequested = false
    @Volatile private var pair: Pairing? = null
    @Volatile private var identity: Identity? = null
    private var direct: DirectLink? = null
    @Volatile private var connected: PeerConnection? = null
    @Volatile private var camera: CameraEngine? = null
    private var openingCamera: CameraEngine? = null
    private var clips: ClipLibrary? = null
    private var media: ClipMedia? = null
    private var firstLiveFrame = true
    private var lastStatusAt = 0L
    private var previousStatus: CameraStatus? = null
    private val commands = SessionCommands({ pair }, ::swap, ::runIncomingCommand,
        reconcile = { if (connected === it) connected?.close() }, admitStop = ::admitRecordingStop,
        recordingActive = ::localRecording)
    private val platformEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> endSession(StopReason.SHUTDOWN)
                WifiManager.WIFI_STATE_CHANGED_ACTION -> if (!state.value.linked) showUnpairedWifiState()
            }
        }
    }
    private var wakeLock: PowerManager.WakeLock? = null
    private var tapped = false
    private var versionMismatch = false
    private var commandNumber = 0L
    private val commandFeedback = CommandFeedback()

    override fun onCreate() {
        super.onCreate()
        fillPreview.value = false
        active = this
        registerReceiver(platformEvents, IntentFilter(Intent.ACTION_SHUTDOWN).apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
        }, Context.RECEIVER_NOT_EXPORTED)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Camwich session", NotificationManager.IMPORTANCE_LOW)
        )
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Camwich:session")
        scope.launch {
            val idle = SessionIdle()
            while (stopReason == null) {
                if (idle.expired(SystemClock.elapsedRealtime(), state.value.linked, localRecording(),
                        onScreen.value && power.isInteractive, SessionLimits.idleMs)) endSession(StopReason.IDLE)
                delay(1_000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == STOP) {
            endSession(StopReason.NOTIFICATION)
            return START_NOT_STICKY
        }
        if (stopReason != null) {
            reopenRequested = reopenRequested || onScreen.value
            return START_NOT_STICKY
        }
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
            withContext(Dispatchers.IO) { SessionLimits.openIdentity(this@CamwichSession) }
        } catch (error: Exception) {
            if (error !is java.security.GeneralSecurityException && error !is java.security.ProviderException &&
                error !is java.io.IOException && error !is SecurityException
            ) throw error
            initializing = false
            state.update { it.copy(headline = "Could not open the Camwich identity", waitingForTap = false) }
            return
        }
        if (stopReason != null) return
        identity = local
        val library = ClipLibrary(this, local.phone.name, log::write)
        withContext(Dispatchers.IO) { library.recover() }
        if (stopReason != null) return
        clips = library
        media = ClipMedia(this, scope, library, local.phone.id, mediaState)
        pair = store.read()
        direct = DirectLink(
            this, scope, local, SessionLimits::canConnect,
            ::waiting, ::hello, ::connected, ::receive, ::disconnected, ::recordPreviewCounts,
            log::write
        )
        state.update { it.copy(nfcReady = true) }
        log.write("session started")
        log.write("session clock wallMs=${System.currentTimeMillis()}")
        logPreviousProcessExit()
        if (pair != null) {
            holdWakeLock()
            direct?.usePair(pair)
        } else {
            showUnpairedWifiState()
        }
    }

    private fun logPreviousProcessExit() {
        if (loggedPreviousProcessExit) return
        loggedPreviousProcessExit = true
        runCatching {
            getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull()
        }.getOrNull()?.let { exit ->
            log.write("previous process exit wallMs=${exit.timestamp} reason=${exit.reason} status=${exit.status}")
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
        val reply = Tap.respond(local.phone, current, command, acceptingTap(), localRecording())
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
        val version = peer.getInt("v")
        if (version != Tap.VERSION) {
            val name = Tap.shortName(peer.optString("name")).ifBlank { "the other phone" }
            scope.launch {
                if (!acceptingTap()) return@launch
                val saved = pair
                val samePair = saved != null && peer.optString("phone") == saved.peer.id &&
                    peer.optString("pair") == saved.id
                if (localRecording() && !samePair) blockedTap() else showVersionMismatch(name, version)
            }
            return null
        }
        if (localRecording() && (peer.getString("phone") != before?.peer?.id || peer.getString("pair") != before?.id)) {
            scope.launch { blockedTap() }
            return null
        }
        return ReaderOffer(local, before, peer, Tap.request(local.phone, before))
    }

    internal fun finishRead(offer: ReaderOffer, response: ByteArray) {
        val result = Tap.readReply(offer.local.phone, offer.hello, offer.previous, response)
        scope.launch {
            if (!acceptingTap() || pair !== offer.previous) return@launch
            if (result !== offer.previous && (localRecording() || !savePair(result))) {
                if (localRecording()) blockedTap()
                return@launch
            }
            startPairingLink(reader = true)
        }
    }

    private fun acceptingTap() = stopReason == null && onScreen.value && state.value.nfcReady && !state.value.linked

    private fun localRecording() = camera?.isRecording() == true

    private fun showUnpairedWifiState() {
        if (pair != null || !state.value.nfcReady) return
        val enabled = getSystemService(WifiManager::class.java)?.isWifiEnabled == true
        state.update { it.copy(headline = if (enabled) "Tap phones to pair" else "Turn on Wi-Fi to connect") }
    }

    private fun blockedTap() {
        state.update { it.copy(headline = PAIR_BLOCKED) }
    }

    private fun commandOutcome(number: Long, action: String, result: CommandResult) {
        val error = result.error
        if (error == "STOP not confirmed") {
            state.update { it.copy(stopUnconfirmed = true) }
        } else {
            commandFeedback.complete(number, action, error, skipped = result.skipped)
            state.update { it.copy(commandError = commandFeedback.message) }
        }
    }

    internal fun dismissStopWarning() {
        state.update { it.copy(stopUnconfirmed = false) }
    }

    private fun savePair(next: Pairing?): Boolean {
        if (!store.write(next)) return false
        val changingPartner = pair?.id != next?.id
        pair = next
        if (changingPartner) {
            commandFeedback.reset(commandNumber)
            media?.forgetPartner()
            frame.value = null
            previousStatus = null
            state.update { SessionState(nfcReady = it.nfcReady, previewEpoch = it.previewEpoch + 1) }
            if (next != null) {
                val previous = camera
                camera = null
                scope.launch { previous?.close() }
            }
        }
        return true
    }

    private suspend fun startPairingLink(reader: Boolean) {
        val saved = pair ?: return
        holdWakeLock()
        if (direct?.usePair(saved, tapped = true) == true) {
            versionMismatch = false
            tapped = true
            waiting(wifiAvailable = true)
            log.write("tap accepted as ${if (reader) "reader" else "card"}")
            getSystemService(VibratorManager::class.java).defaultVibrator.vibrate(
                VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE)
            )
            SessionLimits.pairingFeedback(log::write)
        }
    }

    internal fun forgetTarget(): String? = pair?.id

    internal fun forgetPairing(target: String): String? {
        if (pair?.id != target) return "The saved pair changed. Close this dialog and try again."
        if (stopReason != null || !onScreen.value || !state.value.nfcReady) {
            return "Could not forget pairing. Try again."
        }
        if (localRecording()) return "Stop and save before forgetting pairing."
        if (!savePair(null)) return "Could not forget pairing. Try again."
        state.value = SessionState()
        scope.launch {
            direct?.usePair(null)
            camera?.close()
            camera = null
            releaseWakeLock()
            tapped = false
            versionMismatch = false
            state.value = SessionState(nfcReady = true)
            showUnpairedWifiState()
        }
        return null
    }

    private fun hello(): Wire.Packet {
        val saved = requireNotNull(pair)
        return Wire.packet(Wire.Type.HELLO, JSONObject()
            .put("v", Wire.VERSION)
            .put("app", appVersion)
            .put("name", Identity.currentName(this))
            .put("role", saved.role.wire)
            .put("swaps", saved.swaps))
    }

    private fun connected(connection: PeerConnection, packet: Wire.Packet): Boolean {
        val saved = pair ?: return false
        val hello = packet.json()
        val name = Tap.shortName(hello.optString("name")).ifBlank { saved.peer.name }
        val version = hello.getInt("v")
        if (version != Wire.VERSION) {
            showVersionMismatch(name, version, hello.optString("app").take(32).filterNot(Char::isISOControl))
            return false
        }
        val theirs = requireNotNull(Role.parse(hello.getString("role")))
        val theirSwaps = hello.getLong("swaps").also { require(it >= 0) }
        val resolved = resolveRole(saved.role, saved.swaps, saved.host, theirs, theirSwaps)
        val role = resolved.role
        if ((role != saved.role || resolved.swaps != saved.swaps) &&
            !savePair(saved.withRole(role, resolved.swaps))) return false
        connected = connection
        commands.open(connection)
        commandFeedback.reset(commandNumber)
        media?.attach(connection, saved.peer.id, role == Role.CAMERA)
        firstLiveFrame = true
        frame.value = null
        tapped = false
        versionMismatch = false
        state.update {
            val current = if (it.role == role) it else SessionState(nfcReady = it.nfcReady, previewEpoch = it.previewEpoch)
            current.copy(linked = true, role = role, peer = name, previewEpoch = current.previewEpoch + 1,
                headline = "Connected to $name", waitingForTap = false, canForget = false, commandError = null,
                remoteStatusFresh = false, cameraReady = role == Role.CAMERA && current.cameraReady,
                error = current.error.takeIf { role == Role.CAMERA })
        }
        log.write("linked TLS 1.3 expected peer role=${role.wire} host=${saved.host} epoch=${state.value.previewEpoch}")
        refreshCameraPermission(refreshSavedClip = true)
        return true
    }

    private fun showVersionMismatch(name: String, otherProtocol: Int, theirApp: String = "") {
        versionMismatch = true
        val target = if (otherProtocol < Wire.VERSION) name else "this phone"
        val detail = if (theirApp.isBlank()) "" else " ($name has $theirApp, this phone has $appVersion)"
        state.update { it.copy(headline = "Update Camwich on $target$detail", waitingForTap = false) }
    }

    internal fun refreshCameraPermission(refreshSavedClip: Boolean = false) {
        val isCamera = state.value.role == Role.CAMERA
        val needs = isCamera && !(has(permission.CAMERA) && has(permission.RECORD_AUDIO))
        state.update { it.copy(needsCamera = needs) }
        if (!isCamera) {
            val previous = camera
            if (previous != null) {
                camera = null
                scope.launch { previous.close() }
            }
            return
        }
        if (needs) {
            sendStatus(CameraStatus(error = "Waiting for camera permission on ${identity?.phone?.name}"))
        } else if (state.value.linked) {
            val library = clips ?: return
            val engine = camera ?: createCamera(library).also {
                camera = it
                sendStatus(it.currentStatus())
            }
            if (openingCamera === engine) return
            openingCamera = engine
            scope.launch {
                try {
                    engine.open(refreshSavedClip)
                    if (ownsCamera(engine)) {
                        engine.sendLenses()
                        sendStatus(engine.currentStatus())
                    }
                } finally {
                    if (openingCamera === engine) openingCamera = null
                }
            }
        }
    }

    private fun ownsCamera(engine: CameraEngine) = camera === engine && state.value.role == Role.CAMERA

    private fun createCamera(library: ClipLibrary): CameraEngine {
        lateinit var engine: CameraEngine
        engine = CameraEngine(
            this, this, scope, library,
            { if (ownsCamera(engine)) cameraStatus(it) },
            { list, min, max -> if (ownsCamera(engine)) lenses(list, min, max) },
            { if (ownsCamera(engine)) localFrame(it) },
            log::write
        )
        return engine
    }

    internal fun recordUi(event: String) {
        if (active === this) log.write(event)
    }

    internal fun openClips() = media?.showClips()
    internal fun openLatestClip() = media?.showRecent()
    internal fun retryReplay() = media?.retryViewer()
    internal fun selectClip(ref: ClipRef) = media?.select(ref)
    internal fun nextClips() = media?.nextPage()
    internal fun retryClips() = media?.retryPages()
    internal suspend fun availableOffline(ref: ClipRef) = media?.availableOffline(ref) == true
    internal fun savedClipUri(id: String) = clips?.uri(id)
    internal fun closeConnection() = connected?.close()

    internal fun isDirectJoiner() = pair?.host == false
    internal fun thumbnail(ref: ClipRef) = media?.thumbnail(ref)
    internal fun showPrompt() = media?.showPrompt()
    internal fun leaveMedia() = media?.leave(state.value.linked)

    internal fun action(action: String, lens: String? = null, zoom: Float? = null, finalZoom: Boolean = false) {
        val pressedAt = System.currentTimeMillis()
        scope.launch {
            val number = ++commandNumber
            val current = state.value
            val startError = current.recordingStartError().takeIf { action == "rec" }
            val result = when {
                startError != null -> CommandResult(startError)
                action == "stop" && current.role == Role.REMOTE && !current.remoteStatusFresh ->
                    CommandResult("Wait for the camera status")
                action == "swap" && (current.recording || localRecording()) -> CommandResult("Stop recording before swapping")
                action == "swap" || current.role == Role.REMOTE -> commands.send(action, lens, zoom, finalZoom)
                else -> runCommand(action, pressedAt, lens, zoom)
            }
            commandOutcome(number, action, result)
            if (action == "stop" && current.role == Role.REMOTE && result.error == null) {
                state.update { it.copy(stopUnconfirmed = false) }
                result.clip?.let { media?.finished(it, play = true) }
            }
        }
    }

    private suspend fun runIncomingCommand(body: JSONObject, requestedAt: Long): CommandResult {
        val action = body.getString("do")
        return when (action) {
            "lens" -> runCommand(action, requestedAt, lens = body.getString("lens"))
            "zoom" -> runCommand(action, requestedAt, zoom = body.getDouble("zoom").toFloat())
            else -> runCommand(action, requestedAt)
        }
    }

    private suspend fun runCommand(action: String, requestedAt: Long, lens: String? = null, zoom: Float? = null): CommandResult {
        val engine = camera
        if (action == "swap") {
            if (state.value.recording || engine?.isRecording() == true) return CommandResult("Stop recording before swapping")
            val snapshot = pair ?: return CommandResult("Connection lost")
            return swap(snapshot)
        }
        if (state.value.role != Role.CAMERA) return CommandResult("This phone is the remote")
        return when (action) {
            "rec" -> CommandResult(state.value.recordingStartError() ?: when {
                stopReason != null -> "Camwich is closing"
                commands.swapping -> "Wait for Swap before recording"
                engine == null -> "Camera is unavailable"
                else -> engine.startRecording(requestedAt)
            })
            "stop" -> admitRecordingStop().invoke()
            "lens" -> CommandResult(engine?.let { it.select(requireNotNull(lens)) }
                ?: if (engine == null) "Camera is unavailable" else null)
            "zoom" -> CommandResult(engine?.let { it.zoom(requireNotNull(zoom)) }
                ?: if (engine == null) "Camera is unavailable" else null)
            else -> CommandResult("Unknown command")
        }
    }

    private fun admitRecordingStop(): suspend () -> CommandResult {
        if (state.value.role != Role.CAMERA) return { CommandResult("This phone is the remote") }
        val pending = camera?.requestRecordingStop() ?: return { CommandResult() }
        return {
            val saved = pending.await()
            if (saved != null) CommandResult(clip = saved.clip?.id) else CommandResult(CameraStatus.SAVE_FAILED)
        }
    }

    private suspend fun swap(snapshot: Pairing): CommandResult {
        val current = pair ?: return CommandResult("Connection lost")
        if (current.id != snapshot.id) return CommandResult("Connection lost")
        if (current.swaps > snapshot.swaps) return CommandResult()
        if (camera?.isRecording() == true) return CommandResult("Stop recording before swapping")
        if (current.swaps == Long.MAX_VALUE) return CommandResult("Couldn't save the new role")
        val updated = current.withRole(current.role.other(), current.swaps + 1)
        if (!savePair(updated)) return CommandResult("Couldn't save the new role")
        commandFeedback.reset(commandNumber)
        commands.invalidatePendingZoom()
        val previousCamera = camera
        camera = null
        previousCamera?.close()
        frame.value = null
        previousStatus = null
        firstLiveFrame = true
        state.update {
            it.copy(role = updated.role, lensButtons = emptyList(), cameraReady = false, recording = false,
                error = null, commandError = null, remoteStatusFresh = false, lastClip = null, needsCamera = false,
                previewEpoch = it.previewEpoch + 1)
        }
        log.write("roles swapped; role=${updated.role.wire} host=${updated.host}")
        return CommandResult(afterReply = {
            if (pair === updated) {
                media?.changeRole(updated.role == Role.CAMERA)
                refreshCameraPermission()
            }
        })
    }

    private fun cameraStatus(status: CameraStatus) {
        if (status.recording && !state.value.recording) commandFeedback.recordingStarted(commandNumber)
        state.update {
            it.copy(recording = status.recording, recMs = status.recordingMs, lens = status.lens,
                zoom = status.zoom, cameraReady = status.ready, error = status.displayError(),
                lastClip = status.lastClip?.id, commandError = commandFeedback.message)
        }
        if (!status.recording && !state.value.linked && state.value.headline == PAIR_BLOCKED) {
            waiting(getSystemService(WifiManager::class.java)?.isWifiEnabled == true)
        }
        val now = SystemClock.elapsedRealtime()
        val prior = previousStatus
        if (prior?.copy(recordingMs = status.recordingMs) != status || now - lastStatusAt >= 1_000) {
            sendStatus(status)
            lastStatusAt = now
            previousStatus = status
        }
    }

    private fun sendStatus(status: CameraStatus) {
        connected?.sendControl(Wire.packet(Wire.Type.STATUS, JSONObject()
            .put("rec", status.recording).put("recMs", status.recordingMs)
            .put("lens", status.lens).put("zoom", status.zoom.toDouble())
            .put("lastClip", status.lastClip?.id ?: JSONObject.NULL)
            .put("error", status.displayError() ?: JSONObject.NULL)))
    }

    private fun lenses(list: List<Lens>, min: Float, max: Float) {
        val choices = list.map { LensButton.from(it.json()) }
        state.update { it.copy(lensButtons = choices, zoomMin = min, zoomMax = max) }
        connected?.sendControl(Wire.packet(Wire.Type.CAMERA_INFO, JSONObject()
            .put("lenses", JSONArray().apply { list.forEach { put(it.json()) } })
            .put("zoomMin", min.toDouble()).put("zoomMax", max.toDouble())))
    }

    private fun localFrame(next: LiveFrame) {
        if (state.value.role != Role.CAMERA) return
        frame.value = next.jpeg
        if (!next.recording || SessionLimits.keepRecordingFrame()) connected?.sendFrame(next.packet())
    }

    private fun recordPreviewCounts(second: Long, sent: Int, received: Int) {
        if (state.value.recording) log.write("preview frames second=$second sent=$sent received=$received")
    }

    private suspend fun receive(connection: PeerConnection, packet: Wire.Packet) {
        if (connection !== connected) return
        when (packet.type) {
            Wire.Type.COMMAND -> {
                val receivedAt = System.currentTimeMillis()
                scope.launch {
                    try {
                        commands.receive(connection, packet, receivedAt)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        direct?.commandFailed(error)
                        connection.close()
                    }
                }
            }
            // Apply a confirmed Swap before the packet after its answer is read.
            Wire.Type.ANSWER -> commands.receive(connection, packet) { clip -> replayReceipt("answer", clip, log::write) }
            Wire.Type.CAMERA_INFO -> {
                if (state.value.role != Role.REMOTE) return
                val info = packet.json()
                val list = info.getJSONArray("lenses")
                val choices = List(list.length()) { LensButton.from(list.getJSONObject(it)) }
                state.update { it.copy(lensButtons = choices,
                    zoomMin = info.getDouble("zoomMin").toFloat(), zoomMax = info.getDouble("zoomMax").toFloat()) }
            }
            Wire.Type.STATUS -> {
                if (state.value.role != Role.REMOTE) return
                val status = packet.json()
                val error = if (status.isNull("error")) null else status.getString("error")
                val latest = if (status.isNull("lastClip")) null else status.getString("lastClip")
                val recording = status.getBoolean("rec")
                if (recording && !state.value.recording) commandFeedback.recordingStarted(commandNumber)
                val saveFailed = CameraStatus.saveFailed(error)
                if (!recording && !saveFailed && state.value.recording && latest != null && latest != state.value.lastClip) {
                    replayReceipt("status", latest, log::write)
                }
                media?.remoteStatus(recording, latest, status.getLong("recMs"), saveFailed,
                    error?.endsWith(CameraStatus.CLIP_DETAILS_UNAVAILABLE) == true)
                state.update {
                    it.copy(recording = recording, recMs = status.getLong("recMs"),
                        recReceivedAt = if (recording) SystemClock.elapsedRealtime() else null,
                        lens = status.getString("lens"), zoom = status.getDouble("zoom").toFloat(),
                        remoteStatusFresh = true,
                        cameraReady = recording || CameraStatus.canStartFromPeer(error),
                        error = error, lastClip = latest, commandError = commandFeedback.message,
                        stopUnconfirmed = it.stopUnconfirmed && (recording || latest == null || latest == it.lastClip))
                }
            }
            Wire.Type.FRAME -> {
                if (state.value.role != Role.REMOTE) return
                val incoming = LiveFrame.decode(packet)
                frame.value = incoming.jpeg
                if (firstLiveFrame) {
                    firstLiveFrame = false
                    log.write("first live frame received epoch=${state.value.previewEpoch}")
                }
                media?.frame(incoming)
            }
            Wire.Type.LIST, Wire.Type.CLIPS, Wire.Type.GET, Wire.Type.CLIP_DATA -> media?.receive(connection, packet)
            else -> Unit
        }
    }

    private fun disconnected(connection: PeerConnection) {
        if (connection !== connected) return
        connected = null
        commands.close(connection)
        media?.disconnected(connection)
        frame.value = null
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
                linked = false, role = saved.role, peer = it.peer ?: saved.peer.name, recReceivedAt = null,
                remoteStatusFresh = false,
                waitingForTap = true, canForget = true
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
        endSession(StopReason.TASK_REMOVED)
    }

    private fun endSession(reason: StopReason) {
        if (stopReason != null) return
        stopReason = reason
        val code = reason.name.lowercase()
        log.write(
            "session stopping reason=$code linked=${state.value.linked} recording=${localRecording()} " +
                "visible=${onScreen.value} idleLimitMs=${SessionLimits.idleMs}"
        )
        if (onScreen.value) closeScreen.tryEmit(Unit)
        scope.launch {
            try {
                withTimeoutOrNull(4_500) {
                    if (state.value.role == Role.REMOTE && state.value.linked) commands.send("stop")
                    coroutineScope {
                        launch { withTimeoutOrNull(3_000) { camera?.close() } }
                        launch { direct?.close() }
                        launch { media?.close()?.join() }
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                log.write("session cleanup failed reason=$code type=${error.javaClass.simpleName}")
            } finally {
                connected?.close()
                releaseWakeLock()
                stopCompleted = true
                log.write("session stopped reason=$code")
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        if (!stopCompleted) {
            val reason = stopReason?.name?.lowercase() ?: "framework"
            log.write("session destroyed before completed stop reason=$reason")
        }
        active = null
        unregisterReceiver(platformEvents)
        connected?.close()
        media?.close()
        frame.value = null
        releaseWakeLock()
        scope.cancel()
        state.value = SessionState()
        super.onDestroy()
        if (reopenRequested && onScreen.value) {
            try {
                startForegroundService(Intent(this, CamwichSession::class.java))
            } catch (_: android.app.ForegroundServiceStartNotAllowedException) {
                log.write("session reopen deferred until Camwich is visible")
            }
        }
    }

    internal companion object {
        private var loggedPreviousProcessExit = false
        private const val CHANNEL = "session"
        private const val STOP = "com.mbuchoff.camwich.STOP"
        private const val PAIR_BLOCKED = "Stop and save before pairing a different phone"
        val state = MutableStateFlow(SessionState())
        val fillPreview = MutableStateFlow(false)
        val frame = MutableStateFlow<ByteArray?>(null)
        val mediaState = MutableStateFlow(MediaState())
        val onScreen = MutableStateFlow(false)
        val closeScreen = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        @Volatile var active: CamwichSession? = null
            private set
    }
}
