package com.mbuchoff.camwich

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

@Composable
internal fun ClipsScreen(session: SessionState, media: MediaState, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MediaHeader("Clips", session, media)
        if (media.pageUnavailable) {
            TextButton(onClick = { CamwichSession.active?.retryClips() }) { Text("Retry loading clips") }
        } else if (media.clips.isEmpty()) {
            Text(if (session.linked) "No saved clips" else "Clips will be available when reconnected")
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed(media.clips, key = { _, item -> "${item.ref.phoneId}:${item.ref.id}" }) { index, item ->
                LaunchedEffect(item.ref, session.linked) { CamwichSession.active?.thumbnail(item.ref) }
                val accessible = clipAccessible(item.ref, session.linked)
                if (index + 5 >= media.clips.size && media.more && !media.pageUnavailable) {
                    LaunchedEffect(media.clips.size) { CamwichSession.active?.nextClips() }
                }
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable(enabled = session.linked || accessible) { CamwichSession.active?.selectClip(item.ref) },
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        val thumbnail = media.thumbnails[item.ref]
                        val image = remember(thumbnail) {
                            thumbnail?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
                        }
                        Box(Modifier.size(width = 96.dp, height = 54.dp)) {
                            image?.let { Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize()) }
                        }
                        Column {
                            Text(DateFormat.getDateTimeInstance().format(Date(item.clip.time)), style = MaterialTheme.typography.titleSmall)
                            Text("${item.clip.phone} · ${recordingTime(item.clip.durationMs)}", style = MaterialTheme.typography.bodySmall)
                            if (!accessible && !session.linked) Text("Available when reconnected", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MediaHeader(title: String, session: SessionState, media: MediaState) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = { CamwichSession.active?.leaveMedia() }) { Text("Back") }
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        if (session.recording) {
            if (!session.linked) Text("● REC · not connected")
            else if (session.remoteStatusFresh) Text("● REC  ${recordingTime(recordingElapsed(session))}")
        }
        if (!session.linked) {
            AssistChip(onClick = { CamwichSession.active?.showPrompt() }, label = { Text(session.headline) })
        }
        val recent = media.recent
        if (recent != null && recent != media.viewing?.ref) {
            TextButton(onClick = { CamwichSession.active?.openLatestClip() },
                enabled = clipAccessible(recent, session.linked)) { Text("Replay") }
        }
    }
    SessionWarnings(session)
}

@Composable
private fun clipAccessible(ref: ClipRef, linked: Boolean): Boolean {
    val offline by produceState(false, ref, linked) {
        value = !linked && CamwichSession.active?.availableOffline(ref) == true
    }
    return linked || offline
}
