"""Virtual journeys through Camwich's production catalog and Replay."""
import base64
from datetime import datetime, timedelta, timezone
import json
import re
import struct
import subprocess
import time
import xml.etree.ElementTree as ET

from local_session_transport import PACKAGE, PEER, wait


def status(dev, recording=False, clip=None, ms=0):
    dev.send("STATUS", dict(rec=recording, recMs=ms, lens="main", zoom=1, lastClip=clip, error=None))


def replay_start(dev, source, incomplete=None):
    dev.launch()
    dev.hook("virtual-replay-trace")
    dev.tap()
    dev.link()
    earlier = dev.events()
    if incomplete != "mid-recording":
        status(dev)
    at = round(time.monotonic() * 1_000_000)
    dev.hook("virtual-frames", count=1, timeUs=at)
    status(dev, True, ms=800 if incomplete == "mid-recording" else 0)
    delay = {"missed beginning": 400_000, "missing first frame": 133_334}.get(incomplete, 66_667)
    dev.hook("virtual-frames", count=16, recording=True, timeUs=at + delay, skip=int(incomplete == "missing first frame"))
    clip = "1000-1"
    if source == "answer":
        dev.outgoing("LIST")
        dev.send("CLIPS", dict(clips=[dict(id=clip, time="2026-12-23T20:00:00Z", durMs=1000, bytes=4, phone=PEER)],
                               more=False))
        status(dev, True, ms=250)
        wait("catalog response processed while REC is still observed", lambda: "ms=250 " in dev.hook("state"))
        dev.hook("stop")
        request = dev.outgoing("COMMAND", lambda body: body["do"] == "stop")["body"]
        dev.send("ANSWER", dict(id=request["id"], ok=True, clip=clip))
    else:
        status(dev, clip=clip)
    state = wait("Replay screen", lambda: (value if (value := dev.state())["screen"] == "REPLAY" else None))
    if incomplete:
        assert not state["instant"], state
        dev.outgoing("GET", lambda body: body["clip"] == clip and body["part"] == "video" and body["from"] == 0)
        print(f"PASS {incomplete} opens full Replay from the start", flush=True)
        return
    assert state["instant"], state

    def timing():
        events = dev.fresh_events(earlier)
        receipt = re.search(rf"instant replay receipt source={source} clip={clip} elapsedMs=(\d+)", events)
        commit = re.search(rf"first instant frame committed clip={clip} focused=true elapsedMs=(\d+)", events)
        return int(commit[1]) - int(receipt[1]) if receipt and commit else None

    elapsed = wait("first committed Instant image", timing)
    assert 0 <= elapsed <= 500, (source, elapsed)
    print(f"PASS {source} receipt to first committed Instant image in {elapsed} ms", flush=True)


def failed_save_after_relink(dev):
    dev.launch()
    dev.tap()
    dev.link()
    previous = "1000-1"
    dev.send("STATUS", dict(rec=True, recMs=500, lens="main", zoom=1, lastClip=previous, error=None))
    wait("active recording reported after linking", lambda: dev.state()["rec"])
    dev.send("STATUS", dict(rec=False, recMs=0, lens="main", zoom=1, lastClip=previous, error="Could not save recording"))
    wait("save failure reported", lambda: dev.state()["error"] == "Could not save recording")
    assert dev.state()["screen"] == "LIVE", "The failed recording opened the previous clip"
    print("PASS A save failure after joining during REC keeps Live open", flush=True)


def instant_spool_lifetime(dev):
    def files():
        return set(dev.shell("run-as", PACKAGE, "ls", "cache/instant").splitlines())

    for viewing in (False, True):
        dev.launch()
        dev.tap()
        dev.link()
        status(dev)
        if not viewing:
            dev.tap_text("Clips")
        at = round(time.monotonic() * 1_000_000)
        dev.hook("virtual-frames", count=1, timeUs=at)
        status(dev, True)
        wait("first recording starts", lambda: dev.state()["rec"])
        dev.hook("virtual-frames", count=8, recording=True, timeUs=at + 66_667)
        frozen = wait("first Instant spool", files)
        status(dev, clip="1000-31")
        wait("first recording stopped", lambda: not dev.state()["rec"])
        assert len(frozen) == 1 and frozen == files()
        assert dev.state()["instant"] == viewing

        status(dev, True, clip="1000-31")
        wait("second recording starts", lambda: dev.state()["rec"])
        assert files() == (frozen if viewing else set()), (viewing, files())
        status(dev, clip="1000-31")
        wait("second recording failed to produce a new clip", lambda: not dev.state()["rec"])
        assert files() == (frozen if viewing else set()), (viewing, files())
        if viewing:
            dev.tap_text("Back")
            wait("closed viewer releases its old Instant spool", lambda: not files())
    print("PASS starting another REC releases unused Instant footage and keeps an open viewer", flush=True)


def deleted_latest(dev):
    dev.launch()
    target = f"/sdcard/Android/data/{PACKAGE}/files/catalog-fixture.mp4"
    dev.adb("push", str(fixture_clip(dev.output)), target)
    older, latest = dev.data("virtual-seed-clips", count=2)
    remaining = [older, latest]
    try:
        dev.tap(reader=False)
        dev.link()
        dev.outgoing("STATUS", lambda body: body.get("lastClip") == latest)
        dev.close_peer()
        dev.hook("delete-test-clip", clip=latest)
        remaining.remove(latest)
        dev.link()
        dev.outgoing("STATUS", lambda body: body.get("lastClip") == older)
        dev.close_peer()
        dev.hook("delete-test-clip", clip=older)
        remaining.remove(older)
        dev.link()
        dev.outgoing("STATUS", lambda body: "lastClip" in body and body["lastClip"] != older and body["lastClip"] != latest)
        print("PASS Camera relink publishes its newest surviving clip after each deletion", flush=True)
    finally:
        for clip in remaining:
            dev.hook("delete-test-clip", clip=clip)
        dev.shell("rm", "-f", target)


def copy_retry(dev):
    def video(clip, offset, total, chunk=b""):
        key = clip.encode()
        packet = bytes([len(key)]) + key + struct.pack(">Bqq", 1, offset, total) + chunk
        dev.hook("virtual-send", type="CLIP_DATA", data=base64.b64encode(packet).decode())

    def open_replay(clip):
        dev.hook("virtual-open-clip", phone=phone, clip=clip)
        return dev.outgoing("GET", lambda body: body["clip"] == clip and body["part"] == "video")["body"]

    dev.launch()
    phone = dev.tap()["phone"]
    dev.link()
    clip = "1000-81"
    payload = fixture_clip(dev.output).read_bytes()
    middle = 4_096
    assert open_replay(clip)["from"] == 0
    video(clip, 0, len(payload), payload[:middle])
    wait("partial copy visible", lambda: "Loading full replay" in dev.hierarchy())
    wait("stalled copy offers retry", lambda: "Retry full replay" in dev.hierarchy(), 9)
    dev.tap_text("Retry full replay")
    retry = dev.outgoing("GET", lambda body: body["clip"] == clip and body["part"] == "video")["body"]
    assert retry["from"] == middle, retry
    for offset in range(middle, len(payload), 4_096):
        video(clip, offset, len(payload), payload[offset:offset + 4_096])
    wait("recovered recording plays", lambda: 'text="Sound off"' in dev.hierarchy())

    deleted = "1000-82"
    assert open_replay(deleted)["from"] == 0
    video(deleted, 0, 4, b"ab")
    wait("deletion trial has a partial", lambda: "50%" in dev.hierarchy())
    video(deleted, 2, 0)
    wait("confirmed deletion reported", lambda: "This clip was deleted" in dev.hierarchy())
    dev.tap_text("Back")
    assert open_replay(deleted)["from"] == 0
    print("PASS stalled copy retries from retained bytes, and a confirmed deletion clears the partial", flush=True)


def copy_abandon(dev):
    dev.launch()
    phone = dev.tap()["phone"]
    dev.link()
    dev.outgoing("LIST")
    sid = "1000-84"
    dev.send("CLIPS", dict(clips=[dict(id=sid, time="2026-12-23T20:00:00Z", durMs=1000,
                                      bytes=99_000_000_000, phone=PEER)], more=False))
    dev.tap_text("Clips")
    wait("clip size listed", lambda: any(row["id"] == sid for row in dev.state()["clips"]))
    temporary = "1000-83"
    dev.hook("virtual-open-clip", phone=phone, clip=temporary)
    dev.outgoing("GET", lambda body: body["clip"] == temporary and body["part"] == "video")
    key = temporary.encode()
    total = 2_000_000_001
    fragment = bytes([len(key)]) + key + struct.pack(">Bqq", 1, 0, total) + b"ab"
    dev.hook("virtual-send", type="CLIP_DATA", data=base64.b64encode(fragment).decode())
    wait("temporary copy has received bytes",
         lambda: "temporary-" in dev.shell("run-as", PACKAGE, "ls", "cache/clip-copies"))
    dev.tap_text("Back")
    ended = dev.outgoing("GET", lambda body: body["clip"] == temporary and body["part"] == "video")["body"]
    assert ended["from"] == total, ended
    dev.hook("virtual-open-clip", phone=phone, clip=sid)
    wait("oversized clip rejected before copying", lambda: "Not enough space on this phone" in dev.hierarchy())
    assert not any(row["type"] == "GET" and row["body"]["part"] == "video" for row in dev.data("virtual-outgoing"))

    dev.launch()
    target = f"/sdcard/Android/data/{PACKAGE}/files/catalog-fixture.mp4"
    expanded = dev.output / "expanded-fixture.mp4"
    expanded.write_bytes(fixture_clip(dev.output).read_bytes() * 32)
    dev.adb("push", str(expanded), target)
    seed, = dev.data("virtual-seed-clips", count=1)
    try:
        dev.tap(reader=False)
        dev.link()
        dev.hook("virtual-clip-read-pause", pauseMs=100)
        dev.send("GET", dict(clip=seed, part="video", **{"from": 0}))
        first = dev.outgoing("CLIP_DATA", lambda row: row["clip"] == seed and row["bytes"] > 0)["body"]
        dev.send("GET", dict(clip=seed, part="video", **{"from": first["total"]}))
        residual = []

        def at_end():
            residual.extend(row["body"] for row in dev.data("virtual-outgoing")
                            if row["type"] == "CLIP_DATA" and row["body"]["clip"] == seed)
            return any(row["offset"] == first["total"] and row["bytes"] == 0 for row in residual)

        wait("Camera acknowledges empty EOF request", at_end)
        time.sleep(0.35)
        at_end()
        remaining = [row for row in residual if row["bytes"] > 0]
        assert len(remaining) <= 3 and all(row["offset"] + row["bytes"] < first["total"] for row in remaining), remaining
        print(f"PASS abandoned copy stops at EOF request with {len(remaining)} in-flight data chunks", flush=True)
    finally:
        dev.hook("delete-test-clip", clip=seed)
        dev.shell("rm", "-f", target)


def video_chunk(dev, clip, offset, total, data):
    key = clip.encode()
    chunk = bytes([len(key)]) + key + struct.pack(">Bqq", 1, offset, total) + data
    dev.hook("virtual-send", type="CLIP_DATA", data=base64.b64encode(chunk).decode())


def copy_shutdown(dev):
    dev.launch()
    partner = dev.tap()["phone"]
    dev.link()
    clip, total = "1000-85", 2_000_000_001
    dev.hook("virtual-open-clip", phone=partner, clip=clip)
    dev.outgoing("GET", lambda body: body["clip"] == clip and body["part"] == "video")
    video_chunk(dev, clip, 0, total, b"ab")
    wait("temporary copy file while viewing", lambda: "temporary-" in dev.shell("run-as", PACKAGE, "ls", "cache/clip-copies"))
    dev.hook("virtual-copy-append-hold")
    try:
        video_chunk(dev, clip, 2, total, b"cd")
        wait("the second append is held", lambda: dev.hook("virtual-copy-append-held") == "true")
        events = dev.events()
        dev.hook("virtual-session-stop")
        stop = dev.outgoing("COMMAND", lambda row: row["do"] == "stop")["body"]
        dev.send("ANSWER", dict(id=stop["id"], ok=True))
        time.sleep(0.45)
    finally:
        dev.hook("virtual-copy-append-release")
    wait("foreground session stopped", lambda: "session stopped reason=notification" in dev.fresh_events(events))
    assert "temporary-" not in dev.shell("run-as", PACKAGE, "ls", "cache/clip-copies")
    print("PASS Stop removes the large temporary copy after a held append without reopening Camwich", flush=True)


def copy_space_retry(dev):
    dev.launch()
    partner = dev.tap()["phone"]
    dev.link()
    clip = f"{time.time_ns() // 1_000_000}-86"
    payload = fixture_clip(dev.output).read_bytes()
    starting = 4096
    dev.hook("virtual-open-clip", phone=partner, clip=clip)
    assert dev.outgoing("GET", lambda body: body["clip"] == clip and body["part"] == "video")["body"]["from"] == 0
    video_chunk(dev, clip, 0, len(payload), payload[:starting])
    wait("first chunk written", lambda: ".part" in dev.shell("run-as", PACKAGE, "ls", "cache/clip-copies"))
    try:
        dev.hook("virtual-copy-space", bytes=0)
        video_chunk(dev, clip, starting, len(payload), payload[starting:starting + 4096])
        wait("not enough space and actionable retry", lambda: all(
            label in dev.hierarchy() for label in ("Not enough space on this phone", "Retry full replay")))
    finally:
        dev.hook("virtual-copy-space")
    abandoned = dev.outgoing("GET", lambda body: body["clip"] == clip and body["from"] == len(payload))
    assert abandoned["body"]["part"] == "video"
    dev.tap_text("Retry full replay")
    begin = dev.outgoing("GET", lambda body: body["clip"] == clip and body["part"] == "video")["body"]
    assert begin["from"] == starting, begin
    for offset in range(starting, len(payload), 4096):
        video_chunk(dev, clip, offset, len(payload), payload[offset:offset + 4096])
    wait("full Replay plays when space returns", lambda: 'text="Sound off"' in dev.hierarchy())
    print("PASS a copy that runs out of space offers Retry and resumes from the saved bytes", flush=True)


def media_interruption(dev):
    dev.launch()
    peer = dev.tap()["phone"]
    dev.link()
    first, second = "1000-1", "2000-2"
    dev.outgoing("LIST")
    clips = [dict(id=clip, time=datetime.fromtimestamp(int(clip.split("-")[0]) / 1000, tz=timezone.utc).isoformat(),
                  durMs=1000, bytes=4, phone=PEER) for clip in (second, first)]
    dev.send("CLIPS", dict(clips=clips, more=False))
    status(dev, recording=True, ms=10_000)
    wait("Remote recording timer advances between Status packets", lambda: re.search(r'● REC\s+0:1[1-9]', dev.hierarchy()))
    status(dev)
    dev.tap_text("Clips")
    dev.send("STATUS", dict(rec=True, recMs=1000, lens="main", zoom=1, lastClip=None, error="Microphone interrupted · still filming"))
    assert "Microphone interrupted" in dev.hierarchy()
    status(dev)
    dev.hook("virtual-open-clip", phone=peer, clip=first)
    assert dev.outgoing("GET", lambda request: request["clip"] == first and request["part"] == "video")["body"]["from"] == 0
    identifier = first.encode()
    packet = bytes([len(identifier)]) + identifier + struct.pack(">Bqq", 1, 0, 4) + b"12"
    dev.hook("virtual-send", type="CLIP_DATA", data=base64.b64encode(packet).decode())
    wait("copy is half complete", lambda: "50%" in dev.hierarchy())
    dev.tap_text("Back")
    dev.close_peer()
    dev.tap_text(dev.state()["headline"])
    assert dev.state()["screen"] == "PROMPT"
    dev.link()
    wait("Clips restored after relink", lambda: dev.state()["screen"] == "CLIPS")
    assert dev.outgoing("GET", lambda request: request["part"] == "video")["body"]["from"] == 2
    dev.close_peer()
    dev.hook("virtual-open-clip", phone=peer, clip=second)
    wait("unavailable offline clip shown", lambda: "Reconnect to play this clip" in dev.hierarchy())
    dev.tap_text(dev.state()["headline"])
    assert dev.state()["screen"] == "PROMPT"
    dev.link()
    wait("Replay restored after relink", lambda: dev.state()["screen"] == "REPLAY")
    request = dev.outgoing("GET", lambda body: body["part"] == "video")["body"]
    assert request["clip"] == first and request["from"] == 2, request
    assert "Retry full replay" in dev.hierarchy()
    dev.tap_text("Retry full replay")
    replacement = dev.outgoing("GET", lambda body: body["part"] == "video")["body"]
    assert replacement["clip"] == second and replacement["from"] == 0, replacement
    print("PASS Relink restores the previous media screen, and offline selection preserves the existing copy", flush=True)

    dev.launch()
    peer = dev.tap()["phone"]
    dev.link()
    dev.close_peer()
    dev.hook("virtual-open-clip", phone=peer, clip=second)
    wait("unavailable offline clip shown", lambda: "Reconnect to play this clip" in dev.hierarchy())
    dev.link()
    request = dev.outgoing("GET", lambda body: body["part"] == "video")["body"]
    assert request["clip"] == second and request["from"] == 0, request
    assert "Reconnect to play this clip" not in dev.hierarchy()
    print("PASS Relink automatically opens the selected Replay when there is no other copy", flush=True)


def fixture_clip(output):
    file = output / "fixture.mp4"
    if not file.is_file():
        subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
                        "testsrc2=size=320x180:rate=30", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                        "-t", "12", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-b:v", "100k", "-c:a", "aac",
                        "-movflags", "+faststart", str(file)], check=True, timeout=35)
    return file


def catalog(dev):
    dev.launch()
    seeded = []
    file = fixture_clip(dev.output)
    target = f"/sdcard/Android/data/{PACKAGE}/files/catalog-fixture.mp4"
    dev.adb("push", str(file), target)
    try:
        for _ in range(7):
            seeded.extend(dev.data("virtual-seed-clips", count=15))
        assert len(set(seeded)) == 105
        old = dev.tap()
        state = dev.link()
        own = state["phone"]
        partner = old["phone"]

        def cursor(clip_id):
            return tuple(map(int, clip_id.split("-")))

        def entry(clip_id):
            stamp = datetime.fromtimestamp(cursor(clip_id)[0] / 1000, tz=timezone.utc).isoformat()
            return dict(id=clip_id, time=stamp, durMs=1_000, bytes=file.stat().st_size, phone=PEER)

        duplicate_id = seeded[len(seeded) // 2]
        anchor = cursor(duplicate_id)[0]
        remote = [entry(f"{anchor + (index - 52) * 1000}-{10_000 + index}") for index in range(105)]
        remote.append(entry(duplicate_id))

        def answer_page():
            packet = dev.outgoing("LIST")["body"]
            ordered = sorted(remote, key=lambda row: cursor(row["id"]), reverse=True)
            before = packet.get("before")
            candidates = [row for row in ordered if before is None or cursor(row["id"]) < cursor(before)]
            dev.send("CLIPS", dict(clips=candidates[:packet["limit"]], more=len(candidates) > packet["limit"]))
            return before, candidates[:packet["limit"]]

        _, first = answer_page()
        dev.tap_text("Clips")
        def order(ref):
            return (-cursor(ref[1])[0], -cursor(ref[1])[1], ref[0])

        def refs(state):
            return [(row["phone"], row["id"]) for row in state["clips"] if row["phone"] != own or row["id"] in seeded]

        expected = sorted([(own, clip_id) for clip_id in seeded] + [(partner, row["id"]) for row in remote], key=order)
        def check_prefix(seen):
            for index, (actual, wanted) in enumerate(zip(seen, expected)):
                assert actual == wanted, f"Catalog reordered at {index}/{len(seen)}: {actual} != {wanted}"
            assert len(seen) <= len(expected)

        initial = wait("first safely ordered catalog entries", lambda: refs(dev.state()))
        check_prefix(initial)
        deleted = first[-1]["id"]
        remote[:] = [row for row in remote if row["id"] != deleted]
        inserted = entry(f"{anchor + 300_000}-20000")
        remote.append(inserted)
        for _ in range(3):
            current = refs(dev.state())
            check_prefix(current)
            if not dev.state()["more"]:
                break
            dev.hook("virtual-next-page")
            packets = dev.data("virtual-outgoing", peer=PEER)
            request = next((packet["body"] for packet in packets if packet["type"] == "LIST"), None)
            if request:
                before = request.get("before")
                assert before == deleted, (before, deleted)
                candidates = sorted((row for row in remote if cursor(row["id"]) < cursor(before)),
                                    key=lambda row: cursor(row["id"]), reverse=True)
                dev.send("CLIPS", dict(clips=candidates[:request["limit"]], more=len(candidates) > request["limit"]))
            time.sleep(0.3)
        result = wait("catalog exhausted", lambda: (row if not (row := dev.state())["more"] else None))
        visible = refs(result)
        assert len(visible) == len(set(visible)), visible
        assert set(visible) - {(partner, deleted)} == (
            {(own, clip_id) for clip_id in seeded} |
            {(partner, row["id"]) for row in remote if row != inserted})
        assert visible == expected
        assert (own, duplicate_id) in visible and (partner, duplicate_id) in visible
        print(f"PASS {len(visible)} interleaved clips, deleted cursor advanced, distinct phone IDs retained", flush=True)
    finally:
        for clip_id in seeded:
            dev.hook("delete-test-clip", clip=clip_id)
        dev.shell("rm", "-f", target)


def catalog_retry(dev):
    dev.launch()
    target = f"/sdcard/Android/data/{PACKAGE}/files/catalog-fixture.mp4"
    dev.adb("push", str(fixture_clip(dev.output)), target)
    seeded = []
    try:
        seeded = dev.data("virtual-seed-clips", count=3)
        dev.tap(reader=False)
        dev.link()

        def page(before):
            dev.send("LIST", dict(before=before, limit=1))
            return dev.outgoing("CLIPS")["body"]

        def only_clip(reply):
            assert set(reply) == {"clips", "more"} and isinstance(reply["more"], bool), reply
            item, = reply["clips"]
            assert set(item) == {"id", "time", "durMs", "bytes", "phone"}, item
            return item["id"]

        oldest, cursor, newest = seeded
        first = page(None)
        assert first["more"] and only_clip(first) == newest, first
        middle = page(newest)
        assert middle["more"] and only_clip(middle) == cursor, middle
        dev.hook("virtual-fail-clip-page", before=cursor)
        unavailable = page(cursor)
        assert unavailable.get("unavailable") is True, unavailable
        dev.hook("delete-test-clip", clip=cursor)
        seeded.remove(cursor)
        second = page(cursor)
        assert only_clip(second) == oldest, second
        assert only_clip(page(None)) == newest
        exhausted = page("0-0")
        assert exhausted == {"clips": [], "more": False}, exhausted

        dev.launch()
        dev.tap()
        dev.link()
        dev.outgoing("LIST")
        timestamp = (datetime.now(timezone.utc) - timedelta(days=1)).isoformat()
        remote_cursor = f"{int(time.time() + 86_400) * 1000}-1"
        first_clip = dict(id=remote_cursor, time=timestamp, durMs=1000, bytes=100, phone=PEER)
        dev.send("CLIPS", dict(clips=[first_clip], more=True))
        dev.tap_text("Clips")
        wait("first remote clip", lambda: any(row["id"] == remote_cursor for row in dev.state()["clips"]))
        dev.hook("virtual-next-page")
        assert dev.outgoing("LIST")["body"]["before"] == remote_cursor
        dev.send("CLIPS", unavailable)
        wait("catalog retry appears", lambda: "Retry loading clips" in dev.hierarchy())
        before_retry = dev.state()["clips"]
        assert before_retry[0]["id"] == remote_cursor, before_retry
        dev.tap_text("Retry loading clips")
        assert dev.outgoing("LIST")["body"]["before"] == remote_cursor
        remote_older = [
            dict(first_clip, id=f"{int(time.time() + 86_300 - delta) * 1000}-1")
            for delta in range(3)
        ]
        dev.send("CLIPS", dict(clips=remote_older, more=False))
        final = wait("successful page exhausts the catalog", lambda: (state if not (state := dev.state())["more"] else None))
        assert all(row in final["clips"] for row in before_retry)
        after_ids = [row["id"] for row in final["clips"]]
        assert all(after_ids.count(row["id"]) == 1 for row in remote_older)
        assert "Retry loading clips" not in dev.hierarchy()

        dev.tap_text("Back")
        dev.hook("virtual-fail-clip-page")
        dev.tap_text("Clips")
        wait("local first-page retry appears", lambda: "Retry loading clips" in dev.hierarchy())
        assert dev.state()["clips"] == final["clips"]
        dev.tap_text("Retry loading clips")
        wait("local first-page retry succeeds", lambda: "Retry loading clips" not in dev.hierarchy())
        assert dev.state()["clips"] == final["clips"]
        print("PASS failed camera query retains the prior page and retries its exact cursor before exhaustion", flush=True)
    finally:
        for clip_id in seeded:
            dev.hook("delete-test-clip", clip=clip_id)
        dev.shell("rm", "-f", target)


def clip_time_ms(value):
    pattern = "%Y-%m-%dT%H:%M:%S.%f%z" if "." in value else "%Y-%m-%dT%H:%M:%S%z"
    return round(datetime.strptime(value, pattern).timestamp() * 1000)


def catalog_recorded_time(dev):
    def clock():
        return int(dev.shell("date", "+%s%3N"))

    def launch_camera():
        dev.launch()
        dev.tap(reader=False)
        dev.link()
        wait("Camera ready", lambda: "ready=true" in dev.hook("state"))

    def find_clip(clip_id):
        dev.send("LIST", dict(before=None, limit=10))
        clips = dev.outgoing("CLIPS")["body"]["clips"]
        return next(row for row in clips if row["id"] == clip_id)

    saved = []
    evidence = {}
    try:
        launch_camera()
        for action, rec_id in (("local", 0), ("remote", 2)):
            dev.hook("virtual-recording-hold", stage="preparation")
            try:
                earliest = clock()
                if action == "local":
                    dev.hook("rec")
                else:
                    dev.send("COMMAND", dict(id=rec_id, do="rec"))
                wait("preparation hold", lambda: dev.hook("virtual-recording-held") == "true")
                latest = clock()
                time.sleep(3)
                released = clock()
            finally:
                dev.hook("virtual-recording-release")
            wait("recording active", lambda: dev.state()["rec"])
            time.sleep(0.8)
            stop_id = rec_id + 1
            dev.send("COMMAND", dict(id=stop_id, do="stop"))
            result = dev.outgoing("ANSWER", lambda row: row["id"] == stop_id)["body"]
            assert result["ok"], result
            clip_id = result["clip"]
            saved.append(clip_id)
            clip = find_clip(clip_id)
            measured = clip_time_ms(clip["time"])
            evidence[action] = dict(earliest=earliest, latest=latest, released=released, recordedAt=measured, clip=clip_id)
            assert earliest <= measured <= latest, evidence[action]
            assert int(clip_id.split("-")[0]) >= released // 1000 * 1000, evidence[action]

        launch_camera()
        dev.send("LIST", dict(before=None, limit=10))
        listed = {row["id"]: row for row in dev.outgoing("CLIPS")["body"]["clips"]}
        for trial in evidence.values():
            restarted = listed[trial["clip"]]["time"]
            trial["afterRestart"] = clip_time_ms(restarted)
            assert trial["afterRestart"] == trial["recordedAt"], trial
        print("PASS both REC entry points retain the Camera clock through preparation and process restart", flush=True)
    finally:
        (dev.output / "catalog-recorded-time.json").write_text(json.dumps(evidence, indent=2) + "\n")
        for clip_id in saved:
            dev.hook("delete-test-clip", clip=clip_id)


def replay_audio(dev):
    dev.launch()
    dev.hook("virtual-replay-trace")
    dev.tap()
    dev.link()
    file = fixture_clip(dev.output).read_bytes()
    clip = "1000-20"
    status(dev, clip=clip)
    time.sleep(0.4)
    dev.tap_text("Replay")
    dev.outgoing("GET", lambda body: body["clip"] == clip and body["part"] == "video")
    for offset in range(0, len(file), 12_000):
        identifier = clip.encode()
        chunk = bytes([len(identifier)]) + identifier + struct.pack(">Bqq", 1, offset, len(file)) + file[offset:offset + 12_000]
        dev.hook("virtual-send", type="CLIP_DATA", data=base64.b64encode(chunk).decode())
    wait("muted PCM reaches the Replay sink", lambda: dev.data("virtual-audio")["mutedPcm"] > 0)
    assert dev.data("virtual-audio")["audiblePcm"] == 0
    dev.tap_text("Sound off")
    wait("speaker at 1× enables PCM output", lambda: dev.data("virtual-audio")["audiblePcm"] > 0)
    playback = wait("first viewing advances past the start", lambda: (
        screen if re.search(r'text="0:(?:0[5-9]|1\d)"', screen := dev.hierarchy()) else None))
    if 'text="Pause"' in playback:
        dev.tap_text("Pause")
    dev.tap_text("Back")
    dev.tap_text("Replay")
    assert 'text="Sound off"' in dev.hierarchy(), "A fresh viewing reused the previous speaker setting"
    wait("fresh viewing starts near the beginning", lambda: bool(re.search(r'text="0:0[0-4]"', dev.hierarchy())))
    dev.tap_text("Sound off")
    dev.tap_text("0.5×")
    wait("slower Replay mutes sink", lambda: dev.data("virtual-audio")["volume"] == 0)
    muted = dev.data("virtual-audio")["audiblePcm"]
    dev.tap_text("0.25×")
    time.sleep(0.4)
    assert dev.data("virtual-audio")["audiblePcm"] == muted
    dev.tap_text("Next frame")
    time.sleep(0.4)
    assert dev.data("virtual-audio")["audiblePcm"] == muted
    print("PASS known-tone Replay muted by default, audible at 1×, muted at both slow rates and on a frame step", flush=True)

    dev.launch()
    dev.tap()
    dev.link()
    clip = "1000-21"
    status(dev, clip=clip)
    dev.tap_text("Replay")
    dev.outgoing("GET", lambda body: body["clip"] == clip and body["part"] == "video")
    payload = b"invalid video fixture"
    identifier = clip.encode()
    packet = bytes([len(identifier)]) + identifier + struct.pack(">Bqq", 1, 0, len(payload)) + payload
    dev.hook("virtual-send", type="CLIP_DATA", data=base64.b64encode(packet).decode())
    wait("playback error visible", lambda: "Could not play the full recording" in dev.hierarchy())
    print("PASS Full Replay visibly reports an unreadable video", flush=True)


def replay_steps(dev):
    def step_nodes(label):
        raw = dev.hierarchy()
        (dev.output / f"{label}.xml").write_text(raw + "\n")
        root = ET.fromstring(raw[raw.index("<hierarchy"):raw.index("</hierarchy>") + len("</hierarchy>")])
        parents = {child: node for node in root.iter() for child in node}
        step = next((node for node in root.iter("node") if node.get("text") == "Next frame"), None)
        nodes = []
        while step is not None:
            nodes.append(step)
            step = parents.get(step)
        return nodes

    dev.launch()
    target = f"/sdcard/Android/data/{PACKAGE}/files/catalog-fixture.mp4"
    dev.adb("push", str(fixture_clip(dev.output)), target)
    seed, = dev.data("virtual-seed-clips", count=1)
    try:
        dev.tap()
        phone = dev.link()["phone"]
        dev.hook("virtual-hold-replay-index")
        dev.hook("virtual-open-clip", phone=phone, clip=seed)
        nodes = wait("Next frame displayed", lambda: step_nodes("step-disabled"))
        assert any(node.get("enabled") == "false" for node in nodes), [node.attrib for node in nodes]
        dev.tap_text("Next frame")
        assert 'text="Pause"' in dev.hierarchy()
        dev.hook("virtual-hold-replay-index", held=False)
        wait("Next frame enabled after indexing", lambda: any(
            node.get("clickable") == "true" and node.get("enabled") == "true" for node in step_nodes("step-enabled")))
        dev.tap_text("Next frame")
        wait("stepping pauses Replay", lambda: 'text="Play"' in dev.hierarchy())
        print("PASS Full Replay exposes an available frame step once the index is ready", flush=True)
    finally:
        dev.hook("virtual-hold-replay-index", held=False)
        dev.hook("delete-test-clip", clip=seed)
        dev.shell("rm", "-f", target)


def replay(dev):
    replay_start(dev, "answer")
    replay_start(dev, "status")
    for incomplete in ("missed beginning", "missing first frame", "mid-recording"):
        replay_start(dev, "status", incomplete=incomplete)
