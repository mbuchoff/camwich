package com.mbuchoff.camwich

import android.content.Context
import android.database.StaleDataException
import android.database.sqlite.SQLiteException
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal data class ClipRef(val phoneId: String, val id: String)
internal data class ListedClip(val ref: ClipRef, val clip: Clip)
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
    val thumbnails: Map<ClipRef, ByteArray> = emptyMap(),
    val viewing: ViewingClip? = null,
    val more: Boolean = false,
    val pageUnavailable: Boolean = false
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
    private var localPageJob: Job? = null
    private var loadingFirstLocalPage = false
    private var failedLocalPage: LocalPage? = null
    private var failedRemoteFirstPage: Boolean? = null
    private var listing = false
    private var initialPage = false
    private var refreshQueued = false
    private var observed = false
    private var beganOnLink = false
    private var clipBeforeRecording: String? = null
    private var remembered: Pair<ClipRef, InstantReplay.Movie>? = null
    private var serving: Job? = null
    private var cameraWork: CoroutineScope? = null
    private val thumbnails = Mutex()
    private val pendingThumbnails = mutableSetOf<ClipRef>()
    private val incomingFile = Mutex()
    private var hadStatus = false
    private var lastUnflaggedUs = 0L
    private var lastUnflaggedSequence: Int? = null
    private var firstFlag = true
    private var promptFrom: RemoteScreen = RemoteScreen.LIVE
    private var replayFrom: RemoteScreen = RemoteScreen.LIVE
    private data class LocalPage(val before: String?)

    fun attach(peer: PeerConnection, partnerId: String, isCamera: Boolean) {
        if (peerId != null && peerId != partnerId) resetSelection()
        connection = peer
        peerId = partnerId
        changeRole(isCamera)
    }

    fun changeRole(isCamera: Boolean) {
        cameraWork?.cancel()
        cameraWork = if (isCamera) CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job])) else null
        camera = isCamera
        if (camera) {
            resetSelection()
        } else {
            hadStatus = false
            lastUnflaggedUs = 0
            lastUnflaggedSequence = null
            if (currentState.value.screen == RemoteScreen.PROMPT) currentState.update { it.copy(screen = promptFrom) }
            listing = false
            fetchList(first = true)
            scope.launch { incomingFile.withLock { resumeDownload() } }
        }
    }

    fun disconnected(peer: PeerConnection) {
        if (connection !== peer) return
        connection = null
        listing = false
        cameraWork?.cancel()
        cameraWork = null
        pendingThumbnails.clear()
        catalog()
        if (observed) spool.lostLink()
    }

    fun remoteStatus(recording: Boolean, recentId: String?, elapsedMs: Long) {
        val known = hadStatus
        hadStatus = true
        if (recording && !observed) {
            observed = true
            clipBeforeRecording = recentId
            updateRecent(recentId)
            beganOnLink = known && elapsedMs < 150
            spool.begin(beganOnLink)
            firstFlag = true
        } else if (!recording && observed) {
            observed = false
            if (recentId == null || recentId == clipBeforeRecording) {
                spool.close()
            } else {
                finished(recentId, play = true)
            }
        } else if (!recording) {
            updateRecent(recentId)
        }
    }

    private fun updateRecent(id: String?) {
        if (id != null) {
            val next = ClipRef(peerId ?: return, id)
            if (currentState.value.recent != next) {
                currentState.update { it.copy(recent = next) }
                fetchList(first = true)
            }
        }
    }

    suspend fun frame(frame: LiveFrame) {
        if (observed && beganOnLink && frame.recording) {
            if (firstFlag && (lastUnflaggedSequence?.plus(1) != frame.sequence ||
                    frame.timeUs - lastUnflaggedUs !in 1..170_000)) spool.lostLink()
            firstFlag = false
            withContext(Dispatchers.IO) {
                runCatching { spool.frame(frame) }.onFailure { spool.lostLink() }
            }
        }
        if (!frame.recording) {
            lastUnflaggedUs = frame.timeUs
            lastUnflaggedSequence = frame.sequence
        }
    }

    fun finished(id: String, play: Boolean) {
        val reference = ClipRef(peerId ?: return, id)
        if (currentState.value.recent == reference) return
        val instant = readMedia { spool.finish() }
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
        if (remoteClips.isEmpty()) fetchList(first = true)
        localPageJob?.cancel()
        loadLocalPage(null)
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
                val uri = withContext(Dispatchers.IO) { readMedia { library.uri(ref.id) } }
                setView(ref) { if (uri != null) it.copy(full = uri) else it.copy(error = "This clip was deleted") }
            } else {
                incomingFile.withLock {
                    val cached = withContext(Dispatchers.IO) { copies.cached(ref) }
                    if (currentState.value.viewing?.ref != ref || peerId != ref.phoneId) return@withLock
                    if (cached != null) {
                        setView(ref) { it.copy(full = Uri.fromFile(cached)) }
                    } else if (connection == null) {
                        if (currentState.value.viewing?.instant == null) {
                            setView(ref) { it.copy(error = "Reconnect to play this clip") }
                        }
                    } else {
                        if (download.active != ref) {
                            withContext(Dispatchers.IO) { download.start(ref) }
                            requestPeer = null
                        }
                        download.viewed(ref)
                        resumeDownload()
                    }
                }
            }
        }
    }

    suspend fun availableOffline(ref: ClipRef): Boolean = withContext(Dispatchers.IO) {
        if (ref.phoneId == localId) readMedia { library.uri(ref.id) } != null else copies.has(ref)
    }

    fun nextPage() {
        if (currentState.value.screen != RemoteScreen.CLIPS || currentState.value.pageUnavailable) return
        val localFrontier = localClips.lastOrNull().takeIf { localMore }
        val remoteFrontier = remoteClips.lastOrNull().takeIf { remoteMore && connection != null }
        if (remoteFrontier != null && (localFrontier == null || CLIP_ORDER.compare(remoteFrontier, localFrontier) <= 0)) {
            fetchList(first = false)
        } else if (localFrontier != null && localPageJob?.isActive != true) {
            loadLocalPage(localFrontier.ref.id)
        }
    }

    fun retryPages() {
        if (currentState.value.screen != RemoteScreen.CLIPS) return
        if (localPageJob?.isActive != true) failedLocalPage?.let { loadLocalPage(it.before) }
        if (!listing) failedRemoteFirstPage?.let { fetchList(first = it) }
    }

    private fun loadLocalPage(after: String?) {
        loadingFirstLocalPage = after == null && localClips.isEmpty()
        if (loadingFirstLocalPage) catalog()
        localPageJob = scope.launch {
            val page = withContext(Dispatchers.IO) { readPage(after, PAGE_SIZE + 1) }
            loadingFirstLocalPage = false
            failedLocalPage = if (page == null) LocalPage(after) else null
            if (page != null) {
                localMore = page.size > PAGE_SIZE
                val prefix = if (after == null) emptyList() else localClips
                val listed = page.take(PAGE_SIZE).map { ListedClip(ClipRef(localId, it.id), it) }
                localClips = (prefix + listed).distinctBy(ListedClip::ref)
            }
            catalog()
        }
    }

    fun thumbnail(ref: ClipRef) {
        if (ref in currentState.value.thumbnails || !pendingThumbnails.add(ref)) return
        if (ref.phoneId == localId) scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { readMedia { library.thumbnail(ref.id) } }
                if (bytes != null && !camera) onThumbnail(ref, bytes)
            } finally {
                pendingThumbnails.remove(ref)
            }
        } else if (ref.phoneId != peerId || !request(connection, ref.id, ClipPart.THUMB, 0)) {
            pendingThumbnails.remove(ref)
        }
    }

    private fun catalog() {
        val remotePending = connection != null && (remoteMore || listing)
        val frontier = listOfNotNull(
            localClips.lastOrNull().takeIf { localMore },
            remoteClips.lastOrNull().takeIf { remotePending }
        ).minWithOrNull(CLIP_ORDER)
        val merged = (localClips + remoteClips).distinctBy(ListedClip::ref).sortedWith(CLIP_ORDER)
        val prefix = if (loadingFirstLocalPage || remotePending && remoteClips.isEmpty()) emptyList()
            else if (frontier == null) merged else merged.takeWhile { CLIP_ORDER.compare(it, frontier) <= 0 }
        currentState.update { media ->
            media.copy(clips = prefix, more = localMore || remotePending,
                pageUnavailable = failedLocalPage != null || connection != null && failedRemoteFirstPage != null)
        }
    }

    private fun readPage(before: String?, limit: Int): List<Clip>? = try {
        readMedia { ClipInput.page(library, before, limit) }
    } catch (_: SQLiteException) {
        null
    } catch (_: StaleDataException) {
        null
    }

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
        if (contents.optBoolean("unavailable")) {
            failedRemoteFirstPage = initialPage
            listing = false
            catalog()
            return
        }
        failedRemoteFirstPage = null
        val page = contents.getJSONArray("clips")
        val prefix = if (initialPage) emptyList() else remoteClips
        val previous = prefix.lastOrNull()?.ref?.id
        remoteClips = (prefix + List(page.length()) { index ->
            val clip = Clip.decode(page.getJSONObject(index))
            val ref = ClipRef(owner, clip.id)
            ListedClip(ref, clip)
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
        cameraWork?.launch {
            val clips = withContext(Dispatchers.IO) { readPage(before, limit + 1) }
            if (connection !== link || !camera) return@launch
            val response = JSONObject()
                .put("clips", JSONArray().apply { clips?.take(limit)?.forEach { put(it.json()) } })
                .put("more", clips != null && clips.size > limit)
            if (clips == null) response.put("unavailable", true)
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
        if (connection === link && request(link, ref.id, ClipPart.VIDEO, from)) {
            download.requestFrom(from)
            requestPeer = link
        }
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
            ClipPart.THUMB.wire -> cameraWork?.launch {
                thumbnails.withLock {
                    val bytes = withContext(Dispatchers.IO) { readMedia { library.thumbnail(id) } }
                    if (connection === link && camera) {
                        val jpeg = bytes?.takeIf { it.size <= Wire.MAX_CLIP_CHUNK } ?: ByteArray(0)
                        sendData(link, ClipData(id, ClipPart.THUMB, 0, jpeg.size.toLong(), jpeg))
                    }
                }
            }
            ClipPart.VIDEO.wire -> {
                serving?.cancel()
                serving = cameraWork?.launch(Dispatchers.IO) {
                    var offset = from
                    val success = readMedia {
                        library.open(id)?.use { asset ->
                            val total = asset.length
                            if (total <= 0 || from > total) return@use false
                            if (from == total) return@use sendData(link, ClipData(id, ClipPart.VIDEO, from, total, ByteArray(0)))
                            asset.createInputStream().use { input ->
                                input.channel.position(asset.startOffset + from)
                                while (offset < total) {
                                    val max = minOf(Wire.MAX_CLIP_CHUNK.toLong(), total - offset).toInt()
                                    val bytes = ClipInput.read(input, max)
                                    if (bytes.size != max) return@readMedia false
                                    if (!sendData(link, ClipData(id, ClipPart.VIDEO, offset, total, bytes))) return@launch
                                    offset += bytes.size
                                }
                            }
                            true
                        }
                    } == true
                    if (!success) sendData(link, ClipData(id, ClipPart.VIDEO, offset, 0, ByteArray(0)))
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
            if (pendingThumbnails.remove(ref) && chunk.data.isNotEmpty()) onThumbnail(ref, chunk.data)
            return
        }
        incomingFile.withLock {
            if (connection !== link || download.active != ref) return
            val viewing = currentState.value.viewing?.ref == ref
            val progress = withContext(Dispatchers.IO) { download.receive(ref, chunk, viewing) { currentState.value.viewing?.ref } }
            if (download.active == null) requestPeer = null
            if (progress == null) return
            setView(ref) { current ->
                current.copy(full = progress.file?.let(Uri::fromFile), percent = progress.percent, error = progress.error)
            }
        }
    }

    private fun onThumbnail(ref: ClipRef, data: ByteArray) {
        currentState.update { state ->
            val recent = (state.thumbnails - ref) + (ref to data)
            state.copy(thumbnails = if (recent.size <= MAX_THUMBNAILS) recent else recent - recent.keys.first())
        }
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
        promptFrom = RemoteScreen.LIVE
        replayFrom = RemoteScreen.LIVE
        clipBeforeRecording = null
        hadStatus = false
        lastUnflaggedUs = 0
        lastUnflaggedSequence = null
        remoteClips = emptyList()
        localClips = emptyList()
        localPageJob?.cancel()
        loadingFirstLocalPage = false
        failedLocalPage = null
        failedRemoteFirstPage = null
        pendingThumbnails.clear()
        remoteMore = false
        localMore = false
        listing = false
        refreshQueued = false
        currentState.value = MediaState()
    }

    fun forgetPartner() {
        connection = null
        peerId = null
        cameraWork?.cancel()
        cameraWork = null
        serving?.cancel()
        resetSelection()
    }

    fun close() = forgetPartner()

    companion object {
        private const val PAGE_SIZE = 100
        private const val MAX_THUMBNAILS = 48
        private val CLIP_ORDER = compareByDescending<ListedClip> {
            it.clip.id.substringBefore('-', "").toLongOrNull() ?: it.clip.time
        }
            .thenByDescending { it.clip.id.substringAfterLast('-').toLongOrNull() ?: 0 }
            .thenByDescending { it.clip.id }.thenBy { it.ref.phoneId }
    }
}

private inline fun <T> readMedia(read: () -> T): T? = try {
    read()
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}
