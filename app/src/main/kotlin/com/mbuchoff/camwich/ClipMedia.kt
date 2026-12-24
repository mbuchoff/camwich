package com.mbuchoff.camwich

import android.content.Context
import android.database.StaleDataException
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.SystemClock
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

internal data class ClipRef(val phoneId: String, val id: String)
internal data class ListedClip(val ref: ClipRef, val clip: Clip)
internal data class ViewingClip(
    val ref: ClipRef,
    val sessionId: Long,
    val instant: InstantReplay.Movie? = null,
    val full: Uri? = null,
    val percent: Int = 0,
    val error: String? = null,
    val retry: Boolean = false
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
    private var copyWatch: Job? = null
    private var copyProgressAt = 0L
    private val spool = InstantReplay(context.cacheDir.resolve("instant"))
    private var connection: PeerConnection? = null
    private var peerId: String? = null
    private var camera = false
    private var remoteClips = emptyList<ListedClip>()
    private var localClips = emptyList<ListedClip>()
    private var remoteMore = false
    private var localMore = false
    private var localCatalogKnown = false
    private var remoteCatalogKnown = false
    private var localPageJob: Job? = null
    private var failedLocalPage: LocalPage? = null
    private var failedRemotePage: RemotePage? = null
    private var remoteRequest: RemotePage? = null
    private var refreshingRemote = emptyList<ListedClip>()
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
    private var reportedRecent: String? = null
    private var lastUnflaggedUs = 0L
    private var lastUnflaggedSequence: Int? = null
    private var firstFlag = true
    private var promptFrom: RemoteScreen = RemoteScreen.LIVE
    private var replayFrom: RemoteScreen = RemoteScreen.LIVE
    private data class LocalPage(val before: String?)
    private data class RemotePage(val before: String?, val refresh: Boolean, val recentAtStart: ClipRef?)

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
            remoteRequest = null
            refreshingRemote = emptyList()
            fetchList(first = true)
            if (!localCatalogKnown && failedLocalPage == null && localPageJob?.isActive != true) {
                loadLocalPage(null)
            }
            scope.launch {
                incomingFile.withLock {
                    val viewing = currentState.value.viewing
                    if (viewing != null && viewing.ref.phoneId == peerId && viewing.full == null) {
                        loadRemoteViewer(viewing.ref, replaceActive = false)
                    }
                    resumeDownload()
                }
            }
        }
    }

    fun disconnected(peer: PeerConnection) {
        if (connection !== peer) return
        connection = null
        clearCopyRequest()
        remoteRequest = null
        refreshingRemote = emptyList()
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
            releaseRemembered()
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
        val previous = reportedRecent
        reportedRecent = id
        if (id == null && previous != null) fetchList(first = true)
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
        val ref = currentState.value.recent ?: return
        scope.launch {
            if ((connection != null || availableOffline(ref)) && currentState.value.recent == ref) select(ref)
        }
    }

    fun showClips() {
        if (camera) return
        leaveViewer()
        currentState.update { it.copy(screen = RemoteScreen.CLIPS) }
        if (!remoteCatalogKnown && remoteRequest == null && failedRemotePage == null) fetchList(first = true)
        if (failedLocalPage == null && localPageJob?.isActive != true) loadLocalPage(null)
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
        val sessionId = replaySessions.incrementAndGet()
        currentState.update {
            it.copy(screen = RemoteScreen.REPLAY, viewing = ViewingClip(ref, sessionId, instant = instant))
        }
        scope.launch {
            if (ref.phoneId == localId) {
                val uri = withContext(Dispatchers.IO) { readMedia { library.uri(ref.id) } }
                setView(ref) { if (uri != null) it.copy(full = uri) else it.copy(error = "This clip was deleted") }
            } else {
                incomingFile.withLock { loadRemoteViewer(ref, replaceActive = true) }
            }
        }
    }

    fun retryViewer() {
        val ref = currentState.value.viewing?.takeIf { it.retry }?.ref ?: return
        scope.launch { incomingFile.withLock { loadRemoteViewer(ref, replaceActive = true) } }
    }

    // Called with incomingFile held.
    private suspend fun loadRemoteViewer(ref: ClipRef, replaceActive: Boolean) {
        val cached = withContext(Dispatchers.IO) { copies.cached(ref) }
        val viewing = currentState.value.viewing
        if (viewing?.ref != ref || peerId != ref.phoneId || camera) return
        if (cached != null) {
            setView(ref) { it.copy(full = Uri.fromFile(cached), error = null, retry = false) }
            return
        }
        if (connection == null) {
            setView(ref) { it.copy(error = if (it.instant == null) "Reconnect to play this clip" else null, retry = false) }
            return
        }
        if (download.active != ref) {
            if (download.active != null && !replaceActive) {
                setView(ref) { it.copy(error = null, retry = true) }
                return
            }
            val listedBytes = remoteClips.firstOrNull { it.ref == ref }?.clip?.bytes?.coerceAtLeast(0) ?: 0
            val fits = listedBytes == 0L || withContext(Dispatchers.IO) { copies.fits(listedBytes, copies.resume(ref)) }
            if (currentState.value.viewing?.ref != ref || connection == null) return
            if (!fits) {
                setView(ref) { it.copy(error = "Not enough space on this phone", retry = true) }
                return
            }
            withContext(Dispatchers.IO) { download.start(ref, listedBytes) }
            clearCopyRequest()
        }
        setView(ref) { it.copy(error = null, retry = false) }
        download.viewed(ref)
        resumeDownload()
    }

    suspend fun availableOffline(ref: ClipRef): Boolean = remembered?.first == ref || withContext(Dispatchers.IO) {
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
        if (remoteRequest == null) failedRemotePage?.let(::requestRemotePage)
    }

    private fun loadLocalPage(after: String?) {
        if (!localCatalogKnown) catalog()
        localPageJob = scope.launch {
            val page = withContext(Dispatchers.IO) { readPage(after, PAGE_SIZE + 1) }
            failedLocalPage = if (page == null) LocalPage(after) else null
            if (page != null) {
                localCatalogKnown = true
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
        val remotePending = connection != null && remoteMore
        val frontier = listOfNotNull(
            localClips.lastOrNull().takeIf { localMore },
            remoteClips.lastOrNull().takeIf { remotePending }
        ).minWithOrNull(CLIP_ORDER)
        val merged = (localClips + remoteClips).distinctBy(ListedClip::ref).sortedWith(CLIP_ORDER)
        val prefix = if (connection != null && (!localCatalogKnown || !remoteCatalogKnown)) emptyList()
            else if (frontier == null) merged else merged.takeWhile { CLIP_ORDER.compare(it, frontier) <= 0 }
        currentState.update { media ->
            media.copy(clips = prefix, more = localMore || remotePending,
                pageUnavailable = failedLocalPage != null || connection != null && failedRemotePage != null)
        }
    }

    private fun readPage(before: String?, limit: Int): List<Clip>? =
        readMedia { ClipInput.page(library, before, limit) }

    private fun fetchList(first: Boolean) {
        if (connection == null || camera) return
        if (remoteRequest != null) {
            if (first) refreshQueued = true
            return
        }
        val cursor = if (first) null else remoteClips.lastOrNull()?.ref?.id
        if (first) refreshingRemote = emptyList()
        requestRemotePage(RemotePage(cursor, first, currentState.value.recent))
    }

    private fun requestRemotePage(page: RemotePage) {
        val link = connection ?: return
        val query = JSONObject().put("before", page.before ?: JSONObject.NULL).put("limit", PAGE_SIZE)
        if (link.sendControl(Wire.packet(Wire.Type.LIST, query))) remoteRequest = page
    }

    private fun list(packet: Wire.Packet) {
        val owner = peerId ?: return
        val request = remoteRequest ?: return
        remoteRequest = null
        val contents = packet.json()
        if (contents.optBoolean("unavailable")) {
            failedRemotePage = request
            catalog()
            return
        }
        failedRemotePage = null
        val page = contents.getJSONArray("clips")
        val listed = List(page.length()) { index ->
            val clip = Clip.decode(page.getJSONObject(index))
            ListedClip(ClipRef(owner, clip.id), clip)
        }
        val boundary = listed.lastOrNull()
        val more = contents.getBoolean("more") && boundary != null && boundary.ref.id != request.before
        if (request.refresh) {
            val fresh = (refreshingRemote + listed).distinctBy(ListedClip::ref)
            if (more && boundary != null && remoteClips.isNotEmpty() &&
                CLIP_ORDER.compare(boundary, remoteClips.first()) < 0
            ) {
                // A full page of newer clips does not yet reach the saved viewing range.
                refreshingRemote = fresh
                requestRemotePage(request.copy(before = boundary.ref.id))
                return
            }
            val suffix = if (more && boundary != null) remoteClips.filter { CLIP_ORDER.compare(it, boundary) > 0 }
                else emptyList()
            remoteClips = (fresh + suffix).distinctBy(ListedClip::ref)
            if (suffix.isEmpty()) remoteMore = more
            refreshingRemote = emptyList()
            currentState.update { state ->
                if (!observed && state.recent == request.recentAtStart) state.copy(recent = fresh.firstOrNull()?.ref) else state
            }
        } else {
            remoteClips = (remoteClips + listed).distinctBy(ListedClip::ref)
            remoteMore = more
        }
        remoteCatalogKnown = true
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
            trackCopyProgress(link, ref)
        }
    }

    private fun trackCopyProgress(link: PeerConnection, ref: ClipRef) {
        copyProgressAt = SystemClock.elapsedRealtime()
        if (copyWatch?.isActive == true) return
        copyWatch = scope.launch {
            while (true) {
                delay((COPY_STALL_MS + copyProgressAt - SystemClock.elapsedRealtime()).coerceAtLeast(1))
                val finished = incomingFile.withLock {
                    if (requestPeer !== link || download.active != ref) return@withLock true
                    if (SystemClock.elapsedRealtime() - copyProgressAt < COPY_STALL_MS) return@withLock false
                    requestPeer = null
                    setView(ref) { it.copy(error = "Full replay paused", retry = true) }
                    true
                }
                if (finished) return@launch
            }
        }
    }

    private fun clearCopyRequest() {
        requestPeer = null
        copyWatch?.cancel()
        copyWatch = null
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
                    repeat(2) { attempt ->
                        val complete = readMedia {
                            val asset = library.open(id)
                            if (asset == null) {
                                sendData(link, ClipData(id, ClipPart.VIDEO, offset, 0, ByteArray(0)))
                                return@launch
                            }
                            asset.use {
                                val total = asset.length
                                if (total <= 0 || offset > total) return@launch
                                if (offset == total) {
                                    sendData(link, ClipData(id, ClipPart.VIDEO, offset, total, ByteArray(0)))
                                    return@launch
                                }
                                asset.createInputStream().use { input ->
                                    input.channel.position(asset.startOffset + offset)
                                    while (offset < total) {
                                        ensureActive()
                                        val max = minOf(Wire.MAX_CLIP_CHUNK.toLong(), total - offset).toInt()
                                        val bytes = ClipInput.read(input, max)
                                        if (bytes.size != max) return@readMedia false
                                        if (!sendData(link, ClipData(id, ClipPart.VIDEO, offset, total, bytes))) return@launch
                                        offset += bytes.size
                                    }
                                }
                            }
                            true
                        } == true
                        if (complete) return@launch
                        if (attempt == 0) delay(150)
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
            if (pendingThumbnails.remove(ref) && chunk.data.isNotEmpty()) onThumbnail(ref, chunk.data)
            return
        }
        incomingFile.withLock {
            if (connection !== link || download.active != ref) return
            val viewing = currentState.value.viewing?.ref == ref
            val progress = withContext(Dispatchers.IO) { download.receive(ref, chunk, viewing) { currentState.value.viewing?.ref } }
            if (download.active == null) {
                if ((progress == null || progress.error != null) && chunk.total > 0 && connection === link) {
                    request(link, ref.id, ClipPart.VIDEO, chunk.total)
                }
                clearCopyRequest()
            }
            if (progress == null) return
            if (download.active == ref) {
                requestPeer = link
                trackCopyProgress(link, ref)
            }
            setView(ref) { current ->
                current.copy(full = progress.file?.let(Uri::fromFile), percent = progress.percent,
                    error = progress.error, retry = false)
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
                    val total = download.total
                    val link = connection
                    withContext(Dispatchers.IO) { download.leaveViewer(ref) }
                    if (activeBefore != download.active) {
                        // A replacement GET at EOF ends the old stream on the Camera.
                        if (total > 0 && link != null && connection === link) {
                            request(link, ref.id, ClipPart.VIDEO, total)
                        }
                        clearCopyRequest()
                    }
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
                clearCopyRequest()
            }
        }
        releaseRemembered()
        spool.close()
        observed = false
        promptFrom = RemoteScreen.LIVE
        replayFrom = RemoteScreen.LIVE
        clipBeforeRecording = null
        hadStatus = false
        reportedRecent = null
        lastUnflaggedUs = 0
        lastUnflaggedSequence = null
        remoteClips = emptyList()
        localClips = emptyList()
        localPageJob?.cancel()
        localCatalogKnown = false
        remoteCatalogKnown = false
        failedLocalPage = null
        failedRemotePage = null
        refreshingRemote = emptyList()
        pendingThumbnails.clear()
        remoteMore = false
        localMore = false
        remoteRequest = null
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
        private const val COPY_STALL_MS = 4_000L
        private val replaySessions = AtomicLong()
        private val CLIP_ORDER = compareByDescending<ListedClip> { it.clip.saveOrder.insertedAt }
            .thenByDescending { it.clip.saveOrder.row }
            .thenByDescending { it.clip.id }.thenBy { it.ref.phoneId }
    }
}

private inline fun <T> readMedia(read: () -> T): T? = try {
    read()
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
} catch (_: SQLiteException) {
    null
} catch (_: StaleDataException) {
    null
}
