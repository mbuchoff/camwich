# Camwich

Two Android phones working as one camera: one films (for example, gymnastics from a tripod) while the other, a few feet away, controls it, watches it live and replays what it recorded.

## Phones and roles

**Camera phone**:
The phone of a **Pair** that records. It keeps every **Clip**.
_Avoid_: recorder, host, server

**Remote**:
The phone of a **Pair** that controls the **Camera phone**, shows the **Live view** and plays **Replays**.
_Avoid_: controller, viewer, client

**Role**:
Whether a phone is currently the **Camera phone** or the **Remote**. Each phone remembers its role, and **Swap** exchanges them.

**Swap**:
Exchanging the two phones' **Roles**, from a button on either phone.

## Pairing

**Pair**:
Two phones that have been **Tapped** together and remember each other, so they relink on their own when both apps are open.
_Avoid_: session, group, link (a link is the connection, not the relationship)

**Session**:
From opening Camwich until it is swiped away, "Stop" is tapped on its notification, or 10 minutes pass with no link and no recording while Camwich is off screen or the phone is locked. Locking or switching apps doesn't end it. Ending a session keeps the pair.
_Avoid_: connection (that's the link)

**Tap**:
Holding two phones back to back while the phone is unlinked and Camwich is on screen (any screen, including **Replay**), which makes or renews a **Pair**. A linked phone ignores taps. A tap never restarts a reconnect that is under 5 s old, so phones held together don't keep restarting it. The phone that reads the other becomes the **Remote** on a new **Pair**; a tap between phones already paired keeps their **Roles**.
_Avoid_: bump, NFC share

**Pairing prompt**:
The screen an unlinked phone uses to show pairing or reconnecting instructions. For a new pair, it says "Tap phones to pair" and "Open Camwich on both phones and touch them together." On the **Remote** it replaces the **Live view**. **Replay** and the clip browser can stay open if they were already open.

**Forget pairing**:
Long-press on the pairing prompt, then confirm: deletes this phone's pair, network credentials and partner key. The other phone keeps its pair until a tap makes a new one.
_Avoid_: unpair, reset

**Host**:
The phone of a **Pair** that hosts its Wi-Fi Direct network: the one that was the **Camera phone** when the pair was made. It stays the host after a **Swap**, so host is not a **Role**.
_Avoid_: server, group owner (in prose)

**Link**:
The live connection between the two phones of a **Pair**. A **Pair** can exist with no link (one app closed, phones apart).
_Avoid_: session, connection (in prose about pairing)

## Video

**Clip**:
One recording, from REC to STOP, saved on the **Camera phone**.
_Avoid_: video, recording (as a noun), file

**Live view**:
The small, low-latency picture of what the **Camera phone** sees, shown on the **Remote**.
_Avoid_: preview, stream

**Replay**:
Playing a **Clip** back on the **Remote**, at full or reduced speed.

**Instant replay**:
A **Replay** of the **Live view** frames the **Remote** already received during the **Clip**, available the moment recording stops, at **Live view** quality.

**Full replay**:
A **Replay** of the **Clip** itself, at recorded quality, once it has been copied to the **Remote**.

**Lens**:
One of the **Camera phone**'s cameras the **Remote** can choose to record with: ultrawide, main, telephoto or front.
