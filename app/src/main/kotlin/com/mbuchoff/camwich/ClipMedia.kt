package com.mbuchoff.camwich

import android.content.Context
import android.net.Uri
import com.mbuchoff.camwich.camera.Clip
import com.mbuchoff.camwich.camera.ClipLibrary
import com.mbuchoff.camwich.link.PeerConnection
import com.mbuchoff.camwich.protocol.ClipData
import com.mbuchoff.camwich.protocol.ClipPart
import com.mbuchoff.camwich.protocol.LiveFrame
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class ClipRef(val phoneId: String, val id: String)
internal data class ListedClip(val ref: ClipRef, val clip: Clip, val thumbnail: ByteArray? = null)
internal data class ViewingClip(
    val ref: ClipRef,
    val instant: InstantReplay.Movie? = null,
    val full: Uri? = null,
    val percent: Int = 0,
    val error: String? = null
)

internal enum class RemoteScreen { LIVE, REPLAY, CLIPS, PROMPT }

internal data class MediaState(
    val screen: RemoteScreen = RemoteScreen.LIVE,
    val recent: ClipRef? = null,
    val clips: List<ListedClip> = emptyList(),
    val viewing: ViewingClip? = null,
    val more: Boolean = false
)

internal class ClipMedia(
    context: Context,
    private val scope: CoroutineScope,
    private val library: ClipLibrary,
    private val localId: String,
    private val currentState: MutableStateFlow<MediaState>
) {
    private val copies = ClipCopies(context.cacheDir.resolve("clip-copies"))
    private val download = ClipDownload(copies)
    private var requestPeer: PeerConnection? = null
    private val spool = InstantReplay(context.cacheDir.resolve("instant"))
    private var connection: PeerConnection? = null
    private var peerId: String? = null
    private var camera = false
    private var remoteClips = emptyList<ListedClip>()
    private var localClips = emptyList<ListedClip>()
    private var remoteMore = false
    private var localMore = false
    private var listing = false
    private var initialPage = false
    private var refreshQueued = false
    private var observed = false
    private var beganOnLink = false
    private var remembered: Pair<ClipRef, InstantReplay.Movie>? = null
    private var serving: Job? = null
    private val thumbnails = Mutex()
    private val incomingFile = Mutex()
    private var hadStatus = false
    private var lastUnflaggedUs = 0L
    private var firstFlag = true
    private var promptFrom: RemoteScreen = RemoteScreen.LIVE
    private var replayFrom: RemoteScreen = RemoteScreen.LIVE

    fun attach(peer: PeerConnection, partnerId: String, isCamera: Boolean) {
        if (peerId != null && peerId != partnerId) resetSelection()
        connection = peer
        peerId = partnerId
        changeRole(isCamera)
    }

    fun changeRole(isCamera: Boolean) {
        camera = isCamera
        if (camera) {
            resetSelection()
        } else {
            hadStatus = false
            listing = false
            fetchList(first = true)
            scope.launch { incomingFile.withLock { resumeDownload() } }
        }
    }

    fun disconnected(peer: PeerConnection) {
        if (connection !== peer) return
        connection = null
        listing = false
        serving?.cancel()
        if (observed) spool.lostLink()
    }

    fun remoteStatus(recording: Boolean, recentId: String?, elapsedMs: Long) {
        val known = hadStatus
        hadStatus = true
        if (recording && !observed) {
            observed = true
            beganOnLink = known && elapsedMs < 150
            spool.begin(beganOnLink)
            firstFlag = true
        } else if (!recording && observed) {
            observed = false
            if (recentId == null) spool.close() else finished(recentId, play = true)
        } else if (!recording && recentId != null) {
            val next = ClipRef(peerId ?: return, recentId)
            if (currentState.value.recent != next) {
                currentState.update { it.copy(recent = next) }
                fetchList(first = true)
            }
        }
    }

    suspend fun frame(frame: LiveFrame) {
        if (observed && beganOnLink && frame.recording) {
            if (firstFlag && (lastUnflaggedUs == 0L || frame.timeUs - lastUnflaggedUs > 170_000)) spool.lostLink()
            firstFlag = false
            withContext(Dispatchers.IO) {
                runCatching { spool.frame(frame) }.onFailure { spool.lostLink() }
            }
        }
        if (!frame.recording) lastUnflaggedUs = frame.timeUs
    }

    fun finished(id: String, play: Boolean) {
        val reference = ClipRef(peerId ?: return, id)
        if (currentState.value.recent == reference) return
        val instant = spool.finish()
        observed = false
        releaseRemembered()
        remembered = instant?.let { reference to it }
        val automatically = play && currentState.value.screen == RemoteScreen.LIVE
        currentState.update { it.copy(recent = reference) }
        fetchList(first = true)
        if (automatically) select(reference)
    }

    fun showRecent() {
        currentState.value.recent?.let(::select)
    }

    fun showClips() {
        if (camera) return
        leaveViewer()
        currentState.update { it.copy(screen = RemoteScreen.CLIPS) }
        scope.launch {
            val page = withContext(Dispatchers.IO) { localPage(null) }
            localMore = page.size > PAGE_SIZE
            localClips = page.take(PAGE_SIZE)
            catalog()
        }
        if (remoteClips.isEmpty()) fetchList(first = true)
    }

    fun showPrompt() {
        promptFrom = currentState.value.screen
        currentState.update { it.copy(screen = RemoteScreen.PROMPT) }
    }

    fun leave(linked: Boolean) {
        if (currentState.value.screen == RemoteScreen.PROMPT) {
            currentState.update { it.copy(screen = promptFrom) }
        } else {
            val back = if (linked && currentState.value.screen == RemoteScreen.REPLAY) replayFrom else RemoteScreen.LIVE
            leaveViewer()
            currentState.update { it.copy(screen = back) }
        }
    }

    fun select(ref: ClipRef) {
        if (camera) return
        if (currentState.value.viewing?.ref == ref) return
        if (currentState.value.screen != RemoteScreen.REPLAY) replayFrom = currentState.value.screen
        leaveViewer()
        val instant = remembered?.takeIf { it.first == ref }?.second
        currentState.update {
            it.copy(screen = RemoteScreen.REPLAY, viewing = ViewingClip(ref, instant = instant))
        }
        scope.launch {
            if (ref.phoneId == localId) {
                val uri = withContext(Dispatchers.IO) { library.uri(ref.id) }
                setView(ref) { if (uri != null) it.copy(full = uri) else it.copy(error = "This clip was deleted") }
            } else {
                incomingFile.withLock {
                    val cached = withContext(Dispatchers.IO) { copies.cached(ref) }
                    if (currentState.value.viewing?.ref != ref || peerId != ref.phoneId) return@withLock
                    if (cached != null) {
                        setView(ref) { it.copy(full = Uri.fromFile(cached)) }
                    } else {
                        if (download.active != ref) {
                            withContext(Dispatchers.IO) { download.start(ref) }
                            requestPeer = null
                        }
                        resumeDownload()
                    }
                }
            }
        }
    }

    suspend fun availableOffline(ref: ClipRef): Boolean = withContext(Dispatchers.IO) {
        if (ref.phoneId == localId) library.uri(ref.id) != null else copies.has(ref)
    }

    fun nextPage() {
        if (currentState.value.screen != RemoteScreen.CLIPS) return
        if (remoteMore) fetchList(first = false)
        if (localMore) scope.launch {
            val after = localClips.lastOrNull()?.ref?.id ?: return@launch
            val page = withContext(Dispatchers.IO) { localPage(after) }
            localMore = page.size > PAGE_SIZE
            localClips = (localClips + page.take(PAGE_SIZE)).distinctBy(ListedClip::ref)
            catalog()
        }
    }

    fun thumbnail(ref: ClipRef) {
        if (currentState.value.clips.firstOrNull { it.ref == ref }?.thumbnail != null) return
        if (ref.phoneId == localId) scope.launch {
            val bytes = withContext(Dispatchers.IO) { runCatching { library.thumbnail(ref.id) }.getOrNull() }
            if (bytes != null) onThumbnail(ref, bytes)
        } else if (ref.phoneId == peerId) {
            request(connection, ref.id, ClipPart.THUMB, 0)
        }
    }

    private fun catalog() {
        currentState.update { media ->
            media.copy(
                clips = (localClips + remoteClips).distinctBy(ListedClip::ref)
                    .sortedWith(compareByDescending<ListedClip> { it.clip.time }.thenByDescending { it.clip.id }),
                more = localMore || remoteMore
            )
        }
    }

    private fun localPage(before: String?) =
        library.page(before, PAGE_SIZE + 1).map { ListedClip(ClipRef(localId, it.id), it) }

    private fun fetchList(first: Boolean) {
        val link = connection ?: return
        if (camera) return
        if (listing) {
            if (first) refreshQueued = true
            return
        }
        val cursor = if (first) null else remoteClips.lastOrNull()?.ref?.id
        val query = JSONObject().put("before", cursor ?: JSONObject.NULL).put("limit", PAGE_SIZE)
        listing = link.sendControl(Wire.packet(Wire.Type.LIST, query))
        initialPage = first && listing
    }

    private fun list(packet: Wire.Packet) {
        val owner = peerId ?: return
        val contents = packet.json()
        val page = contents.getJSONArray("clips")
        val existing = remoteClips.associateBy(ListedClip::ref)
        val prefix = if (initialPage) emptyList() else remoteClips
        val previous = prefix.lastOrNull()?.ref?.id
        remoteClips = (prefix + List(page.length()) { index ->
            val clip = Clip.decode(page.getJSONObject(index))
            val ref = ClipRef(owner, clip.id)
            ListedClip(ref, clip, existing[ref]?.thumbnail)
        }).distinctBy(ListedClip::ref)
        remoteMore = contents.getBoolean("more") && previous != remoteClips.lastOrNull()?.ref?.id
        listing = false
        catalog()
        if (refreshQueued) {
            refreshQueued = false
            fetchList(first = true)
        }
    }

    private fun serveList(link: PeerConnection, packet: Wire.Packet) {
        val query = packet.json()
        val limit = query.getInt("limit").also { require(it in 1..200) }
        val before = if (query.isNull("before")) null else query.getString("before")
        scope.launch {
            val clips = withContext(Dispatchers.IO) { runCatching { library.page(before, limit + 1) }.getOrDefault(emptyList()) }
            if (connection !== link || !camera) return@launch
            val response = JSONObject()
                .put("clips", JSONArray().apply { clips.take(limit).forEach { put(it.json()) } })
                .put("more", clips.size > limit)
            try {
                link.sendClip(Wire.packet(Wire.Type.CLIPS, response))
            } catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) {
                // The remote refreshes the catalog after reconnecting.
            }
        }
    }

    // Called with incomingFile held, so the resume offset cannot race a write or cleanup.
    private suspend fun resumeDownload() {
        val link = connection ?: return
        val ref = download.active ?: return
        if (camera || ref.phoneId != peerId || requestPeer === link) return
        val from = withContext(Dispatchers.IO) { copies.resume(ref) }
        if (connection === link && request(link, ref.id, ClipPart.VIDEO, from)) requestPeer = link
    }

    private fun request(link: PeerConnection?, id: String, part: ClipPart, from: Long): Boolean {
        val json = JSONObject().put("clip", id).put("part", part.wire).put("from", from)
        return link?.sendControl(Wire.packet(Wire.Type.GET, json)) == true
    }

    private fun serve(link: PeerConnection, packet: Wire.Packet) {
        val request = packet.json()
        val id = request.getString("clip")
        val from = request.getLong("from").also { require(it >= 0) }
        when (request.getString("part")) {
            ClipPart.THUMB.wire -> scope.launch {
                thumbnails.withLock {
                    val bytes = withContext(Dispatchers.IO) { runCatching { library.thumbnail(id) }.getOrNull() }
                    if (connection === link && camera) {
                        val jpeg = bytes?.takeIf { it.size <= Wire.MAX_CLIP_CHUNK } ?: ByteArray(0)
                        sendData(link, ClipData(id, ClipPart.THUMB, 0, jpeg.size.toLong(), jpeg))
                    }
                }
            }
            ClipPart.VIDEO.wire -> {
                serving?.cancel()
                serving = scope.launch(Dispatchers.IO) {
                    val file = runCatching { library.open(id) }.getOrNull()
                    if (file == null) {
                        sendData(link, ClipData(id, ClipPart.VIDEO, from, 0, ByteArray(0)))
                        return@launch
                    }
                    file.use { asset ->
                        val total = asset.length
                        if (total <= 0 || from > total) {
                            sendData(link, ClipData(id, ClipPart.VIDEO, from, 0, ByteArray(0)))
                            return@launch
                        }
                        if (from == total) {
                            sendData(link, ClipData(id, ClipPart.VIDEO, from, total, ByteArray(0)))
                            return@launch
                        }
                        asset.createInputStream().use { input ->
                            input.channel.position(asset.startOffset + from)
                            var offset = from
                            while (offset < total) {
                                val max = minOf(Wire.MAX_CLIP_CHUNK.toLong(), total - offset).toInt()
                                val bytes = input.readNBytes(max)
                                if (bytes.size != max) {
                                    sendData(link, ClipData(id, ClipPart.VIDEO, offset, 0, ByteArray(0)))
                                    return@launch
                                }
                                if (!sendData(link, ClipData(id, ClipPart.VIDEO, offset, total, bytes))) return@launch
                                offset += bytes.size
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun sendData(link: PeerConnection, data: ClipData): Boolean = try {
        link.sendClip(data.packet())
        true
    } catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) {
        false
    }

    suspend fun receive(link: PeerConnection, packet: Wire.Packet) {
        if (connection !== link) return
        when (packet.type) {
            Wire.Type.LIST -> if (camera) serveList(link, packet)
            Wire.Type.CLIPS -> if (!camera) list(packet)
            Wire.Type.GET -> if (camera) serve(link, packet)
            Wire.Type.CLIP_DATA -> if (!camera) onData(link, ClipData.decode(packet))
            else -> Unit
        }
    }

    private suspend fun onData(link: PeerConnection, chunk: ClipData) {
        val ref = ClipRef(peerId ?: return, chunk.clip)
        if (chunk.part == ClipPart.THUMB) {
            if (chunk.data.isNotEmpty()) onThumbnail(ref, chunk.data)
            return
        }
        incomingFile.withLock {
            if (connection !== link || download.active != ref) return
            val viewing = currentState.value.viewing?.ref == ref
            val progress = withContext(Dispatchers.IO) { download.receive(ref, chunk, viewing) }
            if (download.active == null) requestPeer = null
            if (progress == null) return
            setView(ref) { current ->
                current.copy(full = progress.file?.let(Uri::fromFile), percent = progress.percent, error = progress.error)
            }
        }
    }

    private fun onThumbnail(ref: ClipRef, data: ByteArray) {
        val attach: (ListedClip) -> ListedClip = { if (it.ref == ref) it.copy(thumbnail = data) else it }
        localClips = localClips.map(attach)
        remoteClips = remoteClips.map(attach)
        catalog()
    }

    private fun setView(ref: ClipRef, update: (ViewingClip) -> ViewingClip) {
        currentState.update { media ->
            val viewer = media.viewing
            if (viewer?.ref == ref) media.copy(viewing = update(viewer)) else media
        }
    }

    private fun leaveViewer() {
        val viewer = currentState.value.viewing ?: return
        val ref = viewer.ref
        currentState.update { it.copy(viewing = null) }
        if (viewer.instant !== remembered?.second) viewer.instant?.close()
        scope.launch {
            incomingFile.withLock {
                if (currentState.value.viewing?.ref != ref) {
                    val activeBefore = download.active
                    withContext(Dispatchers.IO) { download.leaveViewer(ref) }
                    if (activeBefore != download.active) requestPeer = null
                }
            }
        }
    }

    private fun releaseRemembered() {
        val movie = remembered?.second ?: return
        if (currentState.value.viewing?.instant !== movie) movie.close()
        remembered = null
    }

    private fun resetSelection() {
        leaveViewer()
        scope.launch {
            incomingFile.withLock {
                withContext(Dispatchers.IO) { download.cancel() }
                requestPeer = null
            }
        }
        releaseRemembered()
        spool.close()
        observed = false
        remoteClips = emptyList()
        localClips = emptyList()
        remoteMore = false
        localMore = false
        listing = false
        refreshQueued = false
        currentState.value = MediaState()
    }

    fun close() {
        resetSelection()
        serving?.cancel()
    }

    companion object {
        private const val PAGE_SIZE = 100
    }
}
