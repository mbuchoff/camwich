package com.mbuchoff.camwich

import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.net.Uri
import android.provider.MediaStore
import com.mbuchoff.camwich.camera.CameraFixtures
import com.mbuchoff.camwich.camera.ClipLibrary
import com.mbuchoff.camwich.link.LocalDirectFixture
import com.mbuchoff.camwich.pairing.PairStore
import com.mbuchoff.camwich.pairing.Role
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

internal object LocalFixtureControl {
    private val peers = mutableMapOf<String, LocalPeerFixture>()

    suspend fun handle(context: Context, intent: Intent, action: String): String {
        val app = CamwichSession.active
        val name = intent.getStringExtra("peer") ?: "Fixture camera"
        val peer by lazy { peers.getOrPut(name) { LocalPeerFixture(name) } }
        check(action == "virtual-enable" || LocalDirectFixture.enabled)
        return when (action) {
            "virtual-enable" -> {
                check(app == null) { "Enable the fixture before starting Camwich" }
                check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Use a disposable Android emulator" }
                LocalDirectFixture.reset()
                if (intent.getBooleanExtra("freshPair", false)) check(PairStore(context).write(null))
                LocalDirectFixture.enabled = true
                "ok"
            }
            "virtual-recording-hold" -> CameraFixtures.holdRecording(requireNotNull(intent.getStringExtra("stage"))).let { "ok" }
            "virtual-recording-held" -> CameraFixtures.recordingHeld().toString()
            "virtual-recording-release" -> CameraFixtures.releaseRecording().let { "ok" }
            "virtual-refresh-camera" -> checkNotNull(app).refreshCameraPermission().let { "ok" }
            "virtual-reject-bind" -> {
                CameraFixtures.rejectBinding(intent.getStringExtra("lens"), intent.getIntExtra("height", -1).takeIf { it >= 0 })
                "ok"
            }
            "virtual-fail-clip-read" -> {
                ClipInput.failNextRead = true
                "ok"
            }
            "virtual-clip-read-pause" -> {
                ClipInput.readPauseMs = intent.getIntExtra("pauseMs", 0).toLong().also { require(it in 0..250) }
                "ok"
            }
            "virtual-copy-space" -> {
                ClipInput.copyBytes = intent.getIntExtra("bytes", -1).takeIf { it >= 0 }?.toLong()
                "ok"
            }
            "virtual-copy-append-hold" -> {
                check(ClipInput.appendGate == null)
                ClipInput.appendGate = java.util.concurrent.CountDownLatch(1)
                "ok"
            }
            "virtual-copy-append-held" -> ClipInput.appendHeld.toString()
            "virtual-copy-append-release" -> {
                ClipInput.appendGate?.countDown()
                ClipInput.appendGate = null
                "ok"
            }
            "virtual-fail-clip-page" -> {
                ClipInput.unavailablePage.set(intent.getStringExtra("before").orEmpty())
                "ok"
            }
            "virtual-fail-clip-publication" -> {
                CameraFixtures.failClipPublication = true
                "ok"
            }
            "virtual-fail-publication-row" -> {
                CameraFixtures.failingPublicationRow = intent.getStringExtra("uri")
                "ok"
            }
            "virtual-fail-published-metadata" -> {
                CameraFixtures.failingPublishedMetadata = intent.getStringExtra("uri")
                "ok"
            }
            "virtual-fail-completion-marker" -> {
                CameraFixtures.failCompletionMarker = true
                "ok"
            }
            "virtual-fail-recovery-row" -> {
                CameraFixtures.failingRecoveryRow = intent.getStringExtra("uri")
                "ok"
            }
            "virtual-fail-clip-query" -> {
                CameraFixtures.clipQueryFailure = intent.getStringExtra("fault")
                    .also { require(it in setOf("sqlite", "stale")) }
                "ok"
            }
            "virtual-storage-full" -> {
                CameraFixtures.storageFull = intent.getBooleanExtra("enabled", true)
                "ok"
            }
            "virtual-session-stop" -> {
                context.startForegroundService(Intent(context, CamwichSession::class.java).setAction("com.mbuchoff.camwich.STOP"))
                "ok"
            }
            "virtual-preview-fill" -> {
                if (intent.hasExtra("fill")) CamwichSession.fillPreview.value = intent.getBooleanExtra("fill", false)
                CamwichSession.fillPreview.value.toString()
            }
            "virtual-fail-identity" -> {
                SessionLimits.identityFailure = (intent.getStringExtra("fault") ?: "provider")
                    .also { require(it in setOf("provider", "io")) }
                "ok"
            }
            "virtual-fail-camera-construction" -> {
                CameraFixtures.failCameraConstruction = true
                "ok"
            }
            "virtual-preview-workers" -> Thread.getAllStackTraces().keys.count { it.name == "Camwich preview" }.toString()
            "virtual-lose-camera" -> {
                CameraFixtures.interruptRecording = true
                "ok"
            }
            "virtual-camera-reopened" -> checkNotNull(CameraFixtures.opened).invoke().let { "ok" }
            "virtual-unavailable-telephoto" -> {
                CameraFixtures.virtualTelephoto = intent.getBooleanExtra("enabled", true)
                "ok"
            }
            "virtual-pending-row" -> {
                val path = if (intent.getBooleanExtra("outsideLibrary", false)) "Movies/CamwichFixture/" else "Movies/Camwich/"
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "camwich_fixture_${System.nanoTime()}.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, path)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                checkNotNull(context.contentResolver.insert(collection, values)).toString()
            }
            "virtual-remove-outside-fixture" -> {
                val row = Uri.parse(requireNotNull(intent.getStringExtra("uri")))
                val where = "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.Video.Media.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.Video.Media.IS_PENDING} = 1"
                check(context.contentResolver.delete(row, where, arrayOf("Movies/CamwichFixture/", context.packageName)) == 1)
                "ok"
            }
            "virtual-row-exists" -> {
                val row = Uri.parse(requireNotNull(intent.getStringExtra("uri")))
                (context.contentResolver.query(row, arrayOf(MediaStore.Video.Media._ID), null, null, null)
                    ?.use { it.moveToFirst() } == true).toString()
            }
            "virtual-latest-clip" -> withContext(Dispatchers.IO) {
                ClipLibrary(context, "Local fixture").page(null, 1).firstOrNull()?.id.orEmpty()
            }
            "virtual-clip-exists" -> withContext(Dispatchers.IO) {
                (app?.savedClipUri(requireNotNull(intent.getStringExtra("clip"))) != null).toString()
            }
            "virtual-open-clip" -> {
                checkNotNull(app).selectClip(ClipRef(requireNotNull(intent.getStringExtra("phone")),
                    requireNotNull(intent.getStringExtra("clip"))))
                "ok"
            }
            "virtual-select-version" -> {
                val hello = JSONObject().put("v", intent.getIntExtra("version", 0)).put("name", "Fixture camera")
                    .toString().encodeToByteArray() + byteArrayOf(0x90.toByte(), 0)
                check(checkNotNull(app).readerOffer(hello) == null)
                "ok"
            }
            "virtual-group-hold" -> {
                LocalDirectFixture.holdGroups()
                "ok"
            }
            "virtual-group-release" -> {
                LocalDirectFixture.releaseGroups()
                "ok"
            }
            "virtual-clock" -> {
                LocalDirectFixture.clock = intent.getLongExtra("ms", -1L).takeIf { it >= 0 }
                "ok"
            }
            "virtual-groups" -> encode(LocalDirectFixture.status())
            "virtual-tap" -> encode(peer.tap(checkNotNull(app), intent.getBooleanExtra("appReader", true)))
            "virtual-peer" -> encode(peer.info())
            "virtual-open" -> {
                val target = peer
                withContext(Dispatchers.IO) {
                    target.open(context.applicationContext, intent.getBooleanExtra("holdHello", false),
                        intent.getIntExtra("version", Wire.VERSION))
                }
                "ok"
            }
            "virtual-hello" -> {
                val target = peer
                withContext(Dispatchers.IO) {
                    target.hello(intent.getIntExtra("version", Wire.VERSION), intent.getStringExtra("role")?.let(Role::parse),
                        intent.getLongExtra("swaps", -1).takeIf { it >= 0 })
                }
                "ok"
            }
            "virtual-peer-role" -> {
                peer.rememberRole(requireNotNull(Role.parse(requireNotNull(intent.getStringExtra("role")))),
                    intent.getLongExtra("swaps", -1).also { require(it >= 0) })
                "ok"
            }
            "virtual-close" -> {
                val target = peer
                withContext(Dispatchers.IO) { target.disconnect() }
                "ok"
            }
            "virtual-send" -> {
                val type = Wire.Type.valueOf(requireNotNull(intent.getStringExtra("type")))
                val packet = intent.getStringExtra("data")?.let { Wire.Packet(type, Base64.getDecoder().decode(it)) }
                    ?: Wire.packet(type, JSONObject(requireNotNull(intent.getStringExtra("body"))))
                withContext(Dispatchers.IO) { peer.send(packet) }
                "ok"
            }
            "virtual-outgoing" -> encode(peer.drain())
            "virtual-frames" -> {
                val count = intent.getIntExtra("count", 15).also { require(it in 1..90) }
                val start = intent.getLongExtra("timeUs", SystemClock.elapsedRealtimeNanos() / 1_000)
                withContext(Dispatchers.IO) {
                    peer.frames(count, intent.getBooleanExtra("recording", false), start, intent.getIntExtra("skip", 0))
                }
                "ok"
            }
            "virtual-state" -> {
                val saved = PairStore(context).read()
                val state = CamwichSession.state.value
                val media = CamwichSession.mediaState.value
                val localPhone = context.getSharedPreferences("identity", Context.MODE_PRIVATE).getString("phone", null)
                encode(JSONObject().put("phone", localPhone).put("peer", saved?.peer?.id)
                    .put("pair", saved?.id).put("host", saved?.host).put("role", saved?.role?.wire)
                    .put("swaps", saved?.swaps).put("linked", state.linked).put("headline", state.headline)
                    .put("nfcReady", state.nfcReady)
                    .put("rec", state.recording)
                    .put("error", if (state.stopUnconfirmed) "STOP not confirmed" else state.commandError ?: state.error)
                    .put("screen", media.screen.name)
                    .put("instant", media.viewing?.instant != null).put("more", media.more)
                    .put("clips", JSONArray(media.clips.map {
                        JSONObject().put("id", it.ref.id).put("phone", it.ref.phoneId).put("time", it.clip.time)
                    })))
            }
            "virtual-next-page" -> {
                checkNotNull(app).nextClips()
                "ok"
            }
            "virtual-swap" -> {
                checkNotNull(app).action("swap")
                "ok"
            }
            "virtual-seed-clips" -> {
                val count = intent.getIntExtra("count", 1).also { require(it in 1..130) }
                val file = checkNotNull(context.getExternalFilesDir(null)).resolve("catalog-fixture.mp4")
                check(file.isFile)
                val ids = withContext(Dispatchers.IO) {
                    val library = ClipLibrary(context, "Local fixture")
                    List(count) {
                        val target = library.begin()
                        try {
                            file.inputStream().use { source ->
                                val copy = ParcelFileDescriptor.dup(target.descriptor.fileDescriptor)
                                ParcelFileDescriptor.AutoCloseOutputStream(copy).use { source.copyTo(it) }
                            }
                            checkNotNull(library.finish(target, save = true, durationMs = 1_000)?.clip).id
                        } catch (error: Exception) {
                            runCatching { library.finish(target, save = false, durationMs = 0) }
                            throw error
                        }
                    }
                }
                encode(JSONArray(ids))
            }
            "virtual-lens-cap" -> {
                CameraFixtures.capLens(intent.getStringExtra("lens") ?: "main", intent.getStringExtra("profile"))
                "ok"
            }
            "virtual-orientation" -> {
                CameraFixtures.setOrientation(intent.getIntExtra("degrees", -1).takeIf { it >= 0 })
                "ok"
            }
            "virtual-replay-trace" -> {
                ReplayFixture.enabled = intent.getBooleanExtra("enabled", true)
                ReplayFixture.reset()
                "ok"
            }
            "virtual-hold-replay-index" -> ReplayFixture.holdIndex(intent.getBooleanExtra("held", true)).let { "ok" }
            "virtual-audio" -> encode(ReplayFixture.status())
            "virtual-clear" -> {
                CameraFixtures.releaseRecording()
                ReplayFixture.holdIndex(false)
                CameraFixtures.rejectBinding(null, null)
                CameraFixtures.capLens("main", null)
                CameraFixtures.storageFull = false
                ClipInput.failNextRead = false
                ClipInput.readPauseMs = 0
                val setup = peers.values.toList()
                peers.clear()
                withContext(Dispatchers.IO) { setup.forEach(LocalPeerFixture::close) }
                LocalDirectFixture.releaseGroups()
                "ok"
            }
            else -> error("Unknown virtual operation")
        }
    }

    private fun encode(value: Any): String = Base64.getEncoder().encodeToString(value.toString().encodeToByteArray())

}
