package com.mbuchoff.camwich

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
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
                withContext(Dispatchers.IO) { peer.frames(count, intent.getBooleanExtra("recording", false), start) }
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
                    .put("rec", state.recording).put("error", state.error).put("screen", media.screen.name)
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
                            checkNotNull(library.finish(target, save = true, durationMs = 1_000)).id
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
            "virtual-audio" -> encode(ReplayFixture.status())
            "virtual-clear" -> {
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
