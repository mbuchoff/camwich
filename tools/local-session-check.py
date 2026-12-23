#!/usr/bin/env python3
"""Drive an emulator's real Camwich session through the debug loopback peer."""
import argparse
import base64
from datetime import datetime, timedelta, timezone
import json
import os
import re
import shlex
import struct
import subprocess
import time
from pathlib import Path

PACKAGE = "com.mbuchoff.camwich"
PEER = "Fixture camera"
OTHER = "Replacement camera"
LOG = f"/sdcard/Android/data/{PACKAGE}/files/camwich-events.log"


class Device:
    def __init__(self, serial, output):
        self.argv = [os.environ.get("ADB", "adb"), "-s", serial]
        self.output = output
        self.fixture_active = False

    def adb(self, *args, timeout=18):
        return subprocess.run(self.argv + list(args), capture_output=True, text=True, timeout=timeout, check=True).stdout.strip()

    def shell(self, *args):
        return self.adb("shell", shlex.join(args))

    def hook(self, action, **extras):
        flags = []
        for key, value in extras.items():
            kind = "--ez" if isinstance(value, bool) else "--el" if key in ("ms", "swaps", "timeUs") else "--ei" if isinstance(value, int) else "--es"
            flags.extend((kind, key, str(value).lower() if isinstance(value, bool) else str(value)))
        result = self.shell("am", "broadcast", "-a", f"{PACKAGE}.DEBUG", "-n", f"{PACKAGE}/.DebugControl",
                            "--es", "operation", action, *flags)
        match = re.search(r'data="([^"]*)"', result)
        if not match or match[1].startswith(("refused", "unknown")):
            raise RuntimeError(f"{action} failed: {result[-270:]}")
        return match[1]

    def data(self, action, **extras):
        return json.loads(base64.b64decode(self.hook(action, **extras)))

    def state(self):
        return self.data("virtual-state")

    def launch(self):
        self.close_fixture()
        self.shell("am", "force-stop", PACKAGE)
        self.hook("virtual-enable", freshPair=True)
        self.fixture_active = True
        previous = self.events()
        self.shell("am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
        wait("session initialization", lambda: "session started" in self.fresh_events(previous), 12)

    def close_fixture(self):
        if self.fixture_active:
            self.hook("virtual-clear")
            self.fixture_active = False

    def send(self, packet_type, body, peer=PEER):
        self.hook("virtual-send", peer=peer, type=packet_type, body=json.dumps(body, separators=(",", ":")))

    def outgoing(self, packet_type, predicate=lambda _: True, peer=PEER):
        def find():
            packets = self.data("virtual-outgoing", peer=peer)
            return next((row for row in packets if row["type"] == packet_type and predicate(row["body"])), None)
        return wait(f"outgoing {packet_type}", find)

    def tap(self, peer=PEER, reader=True):
        def action():
            try:
                return self.data("virtual-tap", peer=peer, appReader=reader)
            except RuntimeError:
                return None
        return wait(f"accepted fixture tap to {peer}", action, 8)

    def link(self, peer=PEER, **extras):
        self.hook("virtual-open", peer=peer, **extras)
        return wait("authenticated application link", lambda: (value if (value := self.state())["linked"] else None), 10)

    def close_peer(self, peer=PEER):
        self.hook("virtual-close", peer=peer)
        wait("application link loss", lambda: not self.state()["linked"])

    def events(self):
        try:
            return self.shell("cat", LOG)
        except subprocess.CalledProcessError:
            return ""

    def fresh_events(self, text):
        return self.events().removeprefix(text)

    def hierarchy(self):
        return self.adb("exec-out", "uiautomator", "dump", "/dev/tty")

    def text_center(self, label):
        pattern = rf'text="{re.escape(label)}"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
        match = re.search(pattern, self.hierarchy())
        if not match:
            raise RuntimeError(f"Camwich UI control missing: {label}")
        l, t, r, b = map(int, match.groups())
        return str((l + r) // 2), str((t + b) // 2)

    def tap_text(self, label):
        self.shell("input", "tap", *self.text_center(label))


def wait(description, predicate, seconds=8):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = predicate()
        if result:
            return result
        time.sleep(0.12)
    raise RuntimeError(f"Timed out waiting for {description}")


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


def capture_recovery(dev):
    created = []
    def camera():
        dev.launch()
        dev.tap(reader=False)
        dev.link()
        wait("Camera ready", lambda: "ready=true" in dev.hook("state"))

    camera()
    prior = dev.hook("virtual-latest-clip")
    dev.hook("virtual-recording-hold", stage="preparation")
    dev.hook("rec")
    wait("recording preparation held", lambda: dev.hook("virtual-recording-held") == "true")
    dev.send("COMMAND", dict(id=501, do="stop"))
    time.sleep(0.2)
    dev.hook("virtual-recording-release")
    dev.outgoing("ANSWER", lambda result: result["id"] == 501)
    assert not dev.state()["rec"]
    recent = dev.hook("virtual-latest-clip")
    if recent and recent != prior:
        created.append(recent)
    print("PASS STOP during preparation completes without leaving a recording running", flush=True)

    for stage in ("finalize", "publication"):
        camera()
        previous = dev.hook("virtual-latest-clip")
        dev.hook("rec")
        wait("active recording", lambda: dev.state()["rec"])
        time.sleep(0.7)
        dev.hook("virtual-recording-hold", stage=stage)
        before = dev.events()
        start = time.monotonic()
        dev.hook("virtual-session-stop")
        wait(f"{stage} held", lambda: dev.hook("virtual-recording-held") == "true")
        if stage == "publication":
            dev.shell("am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
        wait("foreground session stopped", lambda: "session stopped reason=notification" in dev.fresh_events(before))
        assert time.monotonic() - start < 5, "Closing the foreground session exceeded five seconds"
        dev.hook("virtual-recording-release")
        published = wait("recording published after session stopped", lambda: (
            clip if (clip := dev.hook("virtual-latest-clip")) and clip != previous else None))
        created.append(published)
        if stage == "publication":
            wait("reopened session initialized", lambda: "session started" in dev.fresh_events(before))
            dev.link()
        print(f"PASS Session Stop finishes within five seconds and a delayed {stage} still saves", flush=True)
    for clip in created:
        dev.hook("delete-test-clip", clip=clip)

    camera()
    previous = dev.hook("virtual-latest-clip")
    dev.hook("rec")
    wait("recording started", lambda: dev.state()["rec"])
    dev.close_peer()
    try:
        dev.hook("virtual-tap", peer=OTHER, appReader=False)
    except RuntimeError as failure:
        assert "refused" in str(failure)
    else:
        raise AssertionError("A new partner was accepted during offline REC")
    wait("recording refusal shown", lambda: "Stop and save before pairing" in dev.state()["headline"])
    dev.tap_text("Stop and save")
    wait("pairing instructions restored", lambda: "Stop and save" not in dev.state()["headline"] and not dev.state()["rec"])
    recent = dev.hook("virtual-latest-clip")
    if recent and recent != previous:
        dev.hook("delete-test-clip", clip=recent)
    dev.tap(OTHER, reader=False)
    dev.link(OTHER)
    print("PASS Stop and save clears the refusal and allows a different partner", flush=True)


def storage_and_identity(dev):
    dev.launch()
    pending = dev.hook("virtual-pending-row")
    assert dev.hook("virtual-row-exists", uri=pending) == "true"
    dev.launch()
    assert dev.hook("virtual-row-exists", uri=pending) == "false"
    print("PASS Reopen removes an unfinished owned recording with no saved marker", flush=True)

    dev.close_fixture()
    dev.shell("am", "force-stop", PACKAGE)
    dev.hook("virtual-enable", freshPair=True)
    dev.fixture_active = True
    dev.hook("virtual-fail-identity")
    before = dev.events()
    dev.shell("am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    wait("identity error", lambda: "Could not open the Camwich identity" in dev.state()["headline"])
    dev.shell("input", "keyevent", "HOME")
    dev.shell("am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    wait("session initialized after reopen", lambda: "session started" in dev.fresh_events(before))
    dev.tap()
    dev.link()
    print("PASS Reopen retries a transient identity provider failure and links", flush=True)


def media_failure_during_recording(dev):
    dev.launch()
    fixture = fixture_clip(dev.output)
    target = f"/sdcard/Android/data/{PACKAGE}/files/catalog-fixture.mp4"
    dev.adb("push", str(fixture), target)
    seed, = dev.data("virtual-seed-clips", count=1)
    saved = None
    try:
        dev.tap(reader=False)
        dev.link()
        wait("Camera ready", lambda: "ready=true" in dev.hook("state"))
        dev.hook("rec")
        wait("active REC", lambda: dev.state()["rec"])
        dev.hook("virtual-fail-clip-read")
        dev.send("GET", dict(clip=seed, part="video", **{"from": 0}))
        dev.outgoing("CLIP_DATA", lambda data: data["clip"] == seed and data["total"] == 0)
        assert dev.state()["linked"] and dev.state()["rec"]
        print("PASS An unrelated copy read failure leaves the link and REC running", flush=True)

        dev.hook("virtual-storage-full")
        saved = wait("low storage stops and publishes the recording", lambda: (
            clip if (clip := dev.hook("virtual-latest-clip")) and clip != seed else None))
        wait("storage warning survives Finalize", lambda: not dev.state()["rec"] and dev.state()["error"] == "Storage full")
        print("PASS Low storage saves the current recording and leaves its warning visible", flush=True)
    finally:
        for clip in filter(None, (seed, saved)):
            dev.hook("delete-test-clip", clip=clip)
        dev.shell("rm", "-f", target)


def camera_bind_recovery(dev):
    dev.launch()
    dev.hook("virtual-lens-cap", lens="main", profile="1080p")
    dev.hook("virtual-reject-bind", height=1080)
    dev.tap(reader=False)
    dev.link()
    info = dev.outgoing("CAMERA_INFO", lambda value: any(lens["id"] == "main" and lens["video"]["h"] < 1080 for lens in value["lenses"]))
    assert info["body"]["lenses"]
    wait("lower Camera mode ready", lambda: "ready=true" in dev.hook("state"))
    dev.hook("virtual-reject-bind", lens="front")
    dev.send("COMMAND", dict(id=601, do="lens", lens="front"))
    assert not dev.outgoing("ANSWER", lambda row: row["id"] == 601)["body"]["ok"]
    dev.send("COMMAND", dict(id=602, do="lens", lens="main"))
    assert dev.outgoing("ANSWER", lambda row: row["id"] == 602)["body"]["ok"]
    wait("Back Camera ready after rejection", lambda: "ready=true" in dev.hook("state"))
    dev.send("COMMAND", dict(id=603, do="rec"))
    assert dev.outgoing("ANSWER", lambda row: row["id"] == 603)["body"]["ok"]
    wait("Back Camera records", lambda: dev.state()["rec"])
    time.sleep(0.5)
    dev.send("COMMAND", dict(id=604, do="stop"))
    answer = dev.outgoing("ANSWER", lambda row: row["id"] == 604)["body"]
    assert answer["ok"]
    saved = answer["clip"]
    stamp, row = saved.split("-")
    try:
        assert dev.hook("virtual-clip-exists", clip=saved) == "true"
        assert dev.hook("virtual-clip-exists", clip=f"{int(stamp) + 1000}-{row}") == "false"
    finally:
        dev.hook("delete-test-clip", clip=saved)
    print("PASS Rejected 1080p advertises a lower mode, and rejected Front leaves Back able to record", flush=True)


def swaps(dev):
    dev.launch()
    dev.tap()
    original = dev.link()
    first = dict(id=101, do="swap")
    dev.send("COMMAND", first)
    dev.outgoing("ANSWER", lambda body: body["id"] == 101 and body["ok"])
    assert dev.state()["swaps"] == 1
    dev.send("COMMAND", first)
    dev.outgoing("ANSWER", lambda body: body["id"] == 101 and body["ok"])
    assert dev.state()["swaps"] == 1
    # The scripted peer ignores the answer and drops the link before applying its role.
    dev.send("COMMAND", dict(id=102, do="swap"))
    wait("persisted second Swap", lambda: dev.state()["swaps"] == 2)
    dev.close_peer()
    dev.hook("virtual-open", holdHello=True)
    wait("pinned TLS before Hello", lambda: dev.data("virtual-peer")["status"] == "authenticated")
    assert not dev.state()["linked"]
    dev.tap()
    dev.hook("virtual-hello")
    rejoined = wait("link after held Hello", lambda: (value if (value := dev.state())["linked"] else None))
    assert rejoined["pair"] == original["pair"] and rejoined["swaps"] == 2
    assert rejoined["role"] == original["role"]
    dev.hook("virtual-peer-role", role="camera", swaps=2)
    dev.hook("virtual-swap")
    outgoing = dev.outgoing("COMMAND", lambda body: body["do"] == "swap")["body"]
    dev.send("COMMAND", dict(id=103, do="swap"))
    dev.send("ANSWER", dict(id=outgoing["id"], ok=True))
    dev.outgoing("ANSWER", lambda body: body["id"] == 103 and body["ok"])
    assert dev.state()["swaps"] == 3
    print("PASS persisted Swap across loss and retap, duplicate command and simultaneous Swap", flush=True)

    dev.launch()
    dev.tap(reader=False)
    dev.link()
    wait("Camera ready before Swap", lambda: "ready=true" in dev.hook("state"))
    dev.hook("virtual-swap")
    dev.outgoing("COMMAND", lambda body: body["do"] == "swap")
    dev.hook("virtual-peer-role", role="camera", swaps=1)
    dev.send("COMMAND", dict(id=104, do="rec"))
    refused = dev.outgoing("ANSWER", lambda body: body["id"] == 104)["body"]
    assert not refused["ok"] and "Swap" in refused["error"]
    wait("unconfirmed Swap reconnects for Hello", lambda: not dev.state()["linked"])
    assert dev.link()["role"] == "remote" and dev.state()["swaps"] == 1
    print("PASS Pending Swap blocks REC and a lost answer settles the two roles at relink", flush=True)


def replacement(dev):
    dev.launch()
    dev.hook("virtual-select-version", version=0)
    assert 'text="Update Camwich on Fixture camera"' in dev.hierarchy()
    old = dev.tap()
    dev.link()
    dev.close_peer()
    new = dev.tap(OTHER)
    assert new["phone"] != old["phone"] and new["pair"] != old["pair"]
    dev.hook("virtual-open", peer=PEER)
    wait("foreign peer refused by TLS", lambda: "SSL" in dev.data("virtual-peer")["status"])
    current = dev.state()
    assert not current["linked"] and current["peer"] == new["phone"] and current["pair"] == new["pair"]
    dev.hook("virtual-open", peer=OTHER, version=0)
    wait("displayed version mismatch", lambda: "Update Camwich" in dev.state()["headline"])
    hierarchy = dev.adb("exec-out", "uiautomator", "dump", "/dev/tty")
    assert "Update Camwich" in hierarchy
    dev.hook("virtual-close", peer=OTHER)
    dev.hook("virtual-open", peer=OTHER, version=999)
    wait("this phone needs the same protocol as its newer peer", lambda: "Update Camwich on this phone" in dev.state()["headline"])
    dev.hook("virtual-close", peer=OTHER)
    assert dev.link(OTHER)["peer"] == new["phone"]
    dev.hook("stop")
    stop = dev.outgoing("COMMAND", lambda body: body["do"] == "stop", peer=OTHER)["body"]
    dev.close_peer(OTHER)
    wait("STOP not confirmed", lambda: dev.state()["error"] == "STOP not confirmed")
    assert 'text="STOP not confirmed"' in dev.hierarchy()
    dev.link(OTHER)
    dev.send("ANSWER", dict(id=stop["id"], ok=True, clip="1000-1"), peer=OTHER)
    assert dev.state()["screen"] == "LIVE"
    print("PASS new pair, old pin refused, actual version prompt and stale STOP reply ignored", flush=True)

    dev.launch()
    dev.tap()
    dev.link()
    status(dev, recording=True, ms=500)
    wait("old partner is recording", lambda: dev.state()["rec"])
    dev.close_peer()
    dev.tap(OTHER, reader=False)
    wait("new partner makes this phone Camera", lambda: dev.state()["role"] == "camera")
    current = dev.state()
    assert not current["rec"], "The new Camera phone inherited the old Remote recording indication"
    dev.link(OTHER)
    print("PASS A new Camera phone clears the previous partner's recording state", flush=True)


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
    print("PASS Relink restores the previous media screen, and offline selection preserves the existing copy", flush=True)


def open_forget_confirmation(dev, *, reader=True):
    dev.launch()
    saved = dev.tap(reader=reader)["pair"]
    dev.link()
    dev.close_peer()
    x, y = dev.text_center(dev.state()["headline"])
    dev.shell("input", "swipe", x, y, x, y, "850")
    assert 'text="Forget pairing?"' in dev.hierarchy(), "The Forget pairing confirmation did not open"
    return saved


def reopen_link_under_forget_confirmation(dev, saved):
    before = dev.events()
    assert dev.link()["pair"] == saved
    wait("Live view behind the confirmation", lambda: "ui screen=live linked=true" in dev.fresh_events(before))
    assert 'text="Forget pairing?"' in dev.hierarchy(), "The Forget pairing confirmation closed on relink"


def confirm_forget(dev):
    dev.tap_text("Forget pairing")
    assert 'text="Forget pairing?"' not in dev.hierarchy(), "Pressing Forget pairing left its confirmation open"
    result = dev.state()
    assert result.get("pair") is None and not result["linked"], "Forget pairing left a saved pair or link"
    wait("the partner to observe the connection close", lambda: dev.data("virtual-peer")["status"].startswith("closed"))


def forget_pairing(dev):
    open_forget_confirmation(dev)
    confirm_forget(dev)
    print("PASS Confirming Forget pairing clears this phone's saved pair while it stays unlinked", flush=True)

    saved = open_forget_confirmation(dev)
    reopen_link_under_forget_confirmation(dev, saved)
    confirm_forget(dev)
    print("PASS Confirming Forget pairing clears this phone's saved pair if the phones relink while the dialog is open", flush=True)

    saved = open_forget_confirmation(dev, reader=False)
    reopen_link_under_forget_confirmation(dev, saved)
    wait("camera ready", lambda: "ready=true" in dev.hook("state"))
    dev.send("COMMAND", dict(id=1, do="rec"))
    assert dev.outgoing("ANSWER", lambda row: row["id"] == 1)["body"]["ok"]
    wait("Camera phone recording", lambda: dev.state()["rec"])
    dev.tap_text("Forget pairing")
    dialog = dev.hierarchy()
    assert 'text="Forget pairing?"' in dialog and "Stop and save before forgetting pairing." in dialog
    current = dev.state()
    assert current["rec"] and current["linked"] and current["pair"] == saved
    dev.send("COMMAND", dict(id=2, do="stop"))
    stopped = dev.outgoing("ANSWER", lambda row: row["id"] == 2)["body"]
    assert stopped["ok"]
    try:
        confirm_forget(dev)
    finally:
        dev.hook("delete-test-clip", clip=stopped["clip"])
    print("PASS When REC starts with Forget pairing open, confirming keeps it open and asks to stop and save. "
          "After STOP, confirming in the same dialog clears this phone's pair", flush=True)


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
        seeded = dev.data("virtual-seed-clips", count=2)
        dev.tap(reader=False)
        dev.link()

        def page(before):
            dev.send("LIST", dict(before=before, limit=1))
            return dev.outgoing("CLIPS")["body"]

        first = page(None)
        cursor = first["clips"][0]["id"]
        assert first["more"] and cursor == seeded[-1], first
        dev.hook("virtual-fail-clip-page", before=cursor)
        unavailable = page(cursor)
        assert unavailable.get("unavailable") is True, unavailable
        second = page(cursor)
        assert second["clips"][0]["id"] == seeded[0] and not second.get("unavailable"), second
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
        dev.send("CLIPS", exhausted)
        final = wait("successful page exhausts the catalog", lambda: (state if not (state := dev.state())["more"] else None))
        assert all(row in final["clips"] for row in before_retry)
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
            measured = round(datetime.fromisoformat(clip["time"]).timestamp() * 1000)
            evidence[action] = dict(earliest=earliest, latest=latest, released=released, recordedAt=measured, clip=clip_id)
            assert earliest <= measured <= latest, evidence[action]
            assert int(clip_id.split("-")[0]) >= released // 1000 * 1000, evidence[action]

        launch_camera()
        dev.send("LIST", dict(before=None, limit=10))
        listed = {row["id"]: row for row in dev.outgoing("CLIPS")["body"]["clips"]}
        for trial in evidence.values():
            restarted = listed[trial["clip"]]["time"]
            trial["afterRestart"] = round(datetime.fromisoformat(restarted).timestamp() * 1000)
            assert trial["afterRestart"] == trial["recordedAt"], trial
        print("PASS both REC entry points retain the Camera clock through preparation and process restart", flush=True)
    finally:
        (dev.output / "catalog-recorded-time.json").write_text(json.dumps(evidence, indent=2) + "\n")
        for clip_id in saved:
            dev.hook("delete-test-clip", clip=clip_id)


def retaps(dev, baseline):
    dev.launch()
    dev.hook("virtual-group-hold")
    start = 100_000

    def at(ms):
        dev.hook("virtual-clock", ms=start + ms)
        dev.tap()
        return dev.data("virtual-groups")

    wait("join starts", lambda: at(0)["starts"] == 1)
    assert at(4_900)["starts"] == 1
    assert at(5_100)["starts"] == 2
    trains = [("300 ms cadence through 25 s", range(0, 25_001, 300))]
    if baseline:
        moments = [datetime.strptime(line[:18], "%m-%d %H:%M:%S.%f")
                   for line in baseline.read_text().splitlines()[1542:1639] if "prompt tap changed=false" in line]
        if not moments:
            raise RuntimeError("No prompt tap timings found in the supplied historical trace")
        trains.append(("historical tap cadence", [round((t - moments[0]).total_seconds() * 1_000) for t in moments]))
    for label, schedule in trains:
        dev.launch()
        dev.hook("virtual-group-hold")
        background = dev.events()
        accepted = []
        for ms in schedule:
            if not accepted or ms - accepted[-1] >= 5_000:
                accepted.append(ms)
            current = at(ms)
            assert current["maximum"] == 1, current
        assert (current["starts"], current["cancellations"], current["inFlight"]) == (len(accepted), len(accepted) - 1, 1)
        dev.hook("virtual-open")
        dev.hook("virtual-group-release")
        wait("link after the retap train", lambda: dev.state()["linked"])
        final = dev.data("virtual-groups")
        assert final["acknowledged"] == 1 and final["inFlight"] == 0, final
        events = dev.fresh_events(background)
        vibrations = [int(ms) for ms in re.findall(r"Local tap vibration requested elapsedMs=(\d+)", events)]
        assert vibrations == [start + ms for ms in accepted], vibrations
        dev.hook("virtual-frames", count=1)
        print(f"PASS {label}, exact early cutoff, one join in flight and link recovery", flush=True)


def lens_and_rotation(dev):
    dev.launch()
    dev.hook("virtual-lens-cap", lens="main", profile="480p")
    dev.hook("test-pattern", enabled=True)
    dev.tap(reader=False)
    dev.link()
    advertised = dev.outgoing("CAMERA_INFO")["body"]
    main = next(lens for lens in advertised["lenses"] if lens["id"] == "main")
    profile = main["video"]
    assert max(profile["w"], profile["h"]) <= 720, profile

    def orientation(degrees):
        dev.hook("virtual-orientation", degrees=degrees)
        time.sleep(0.45)
        dev.hook("dump-frame")
        output = dev.output / f"orientation-{degrees}-{round(time.monotonic() * 1000)}.jpg"
        dev.adb("pull", f"/sdcard/Android/data/{PACKAGE}/files/debug-live.jpg", str(output))
        pixels = subprocess.check_output(["magick", str(output), "-gravity", "NorthWest", "-crop", "12%x12%+0+0",
                                          "-resize", "1x1!", "-format", "%[pixel:p{0,0}]", "info:"], text=True)
        return pixels, output

    wait("camera ready", lambda: "ready=true" in dev.hook("state"))
    samples = [orientation(degrees) for degrees in (0, 90, 180, 270)]
    assert len({colour for colour, _ in samples}) == 4, samples
    before = orientation(0)
    dev.send("COMMAND", dict(id=1, do="rec"))
    assert dev.outgoing("ANSWER", lambda row: row["id"] == 1)["body"]["ok"]
    wait("real capped recording", lambda: dev.state()["rec"])
    assert orientation(90)[0] == before[0], "Preview orientation changed during REC"
    dev.send("COMMAND", dict(id=2, do="stop"))
    stopped = dev.outgoing("ANSWER", lambda row: row["id"] == 2)["body"]
    clip_id = stopped["clip"]
    try:
        assert orientation(90)[0] == samples[1][0], "Preview orientation did not update after STOP"
        row_id = clip_id.split("-")[-1]
        item = dev.shell("content", "query", "--uri", f"content://media/external_primary/video/media/{row_id}",
                         "--projection", "_display_name")
        match = re.search(r"_display_name=(camwich_[^\s,]+\.mp4)", item)
        assert match, item
        local = dev.output / "capped-lens.mp4"
        dev.adb("pull", f"/sdcard/Movies/Camwich/{match[1]}", str(local))
        probe = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-show_streams", "-of", "json", str(local)],
                                                   text=True))
        video = next(track for track in probe["streams"] if track["codec_type"] == "video")
        assert (video["width"], video["height"]) == (profile["w"], profile["h"]), video
        assert any(track["codec_type"] == "audio" for track in probe["streams"])
        print(f"PASS advertised {profile['w']}×{profile['h']} matches saved media, four orientations and REC hold", flush=True)
    finally:
        dev.hook("delete-test-clip", clip=clip_id)
    display_matrix(dev, [path for _, path in samples], advertised, f"{main['label']} · {profile['h']}p")


def picture_shape(path):
    ppm = subprocess.check_output(["magick", str(path), "-resize", "480x480", "-depth", "8", "ppm:-"], timeout=10)
    magic, geometry, max_colour, data = ppm.split(b"\n", 3)
    assert magic == b"P6" and max_colour == b"255", (magic, max_colour)
    width, height = map(int, geometry.split())

    def sample(x, y):
        offset = (y * width + x) * 3
        red, green, blue = data[offset:offset + 3]
        if red > 180 and blue < 80:
            return "Y" if green > 180 else "R" if green < 80 else None
        if green > 180 and red < 80 and blue < 80:
            return "G"
        if blue > 180 and red < 80 and green < 80:
            return "B"
        return None

    points = [(x, y) for y in range(0, height, 2) for x in range(0, width, 2) if sample(x, y)]
    assert points, path
    left, right = min(x for x, _ in points), max(x for x, _ in points)
    top, bottom = min(y for _, y in points), max(y for _, y in points)
    corners = [sample(round(left + (right - left) * x), round(top + (bottom - top) * y))
               for x, y in ((.08, .08), (.92, .08), (.08, .92), (.92, .92))]
    assert all(corners), (path, corners)
    return (right - left + 1) / (bottom - top + 1), corners


def display_matrix(dev, jpegs, camera_info, lens_label):
    dev.launch()
    dev.tap()
    dev.link()
    dev.send("CAMERA_INFO", camera_info)
    hierarchy = dev.adb("exec-out", "uiautomator", "dump", "/dev/tty")
    assert lens_label in hierarchy, lens_label
    original = dev.shell("wm", "user-rotation").split()
    try:
        for quarter in range(4):
            dev.shell("wm", "user-rotation", "lock", str(quarter))
            wait("Remote display rotation", lambda: re.search(rf"\bmRotation={quarter} mDeferredRotationPauseCount=",
                 dev.shell("dumpsys", "window", "displays")))
            for camera, jpeg in enumerate(jpegs):
                packet = struct.pack(">IqB", camera + 1, round(time.monotonic() * 1_000_000), 0) + jpeg.read_bytes()
                dev.hook("virtual-send", type="FRAME", data=base64.b64encode(packet).decode())
                time.sleep(0.25)
                output = dev.output / f"camera-{camera * 90}-remote-{quarter * 90}.png"
                with output.open("wb") as png:
                    subprocess.run(dev.argv + ["exec-out", "screencap", "-p"], stdout=png, check=True, timeout=10)
                source_aspect, source_corners = picture_shape(jpeg)
                display_aspect, display_corners = picture_shape(output)
                assert source_corners == display_corners and abs(display_aspect / source_aspect - 1) < 0.04, (
                    output, source_aspect, display_aspect, source_corners, display_corners)
        print("PASS all 16 painted camera and Remote display orientations preserve corner order and aspect", flush=True)
    finally:
        dev.shell("wm", "user-rotation", *original)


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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--tap-history", type=Path, help="Optional historical prompt tap trace from the acceptance plan")
    cases = ("replay", "failed-save", "capture-recovery", "storage-identity", "media-failure", "bind-recovery", "swap", "partner",
             "forget", "catalog", "catalog-retry", "catalog-recorded-time", "media-interruption", "retap", "lens", "audio")
    parser.add_argument("--cases", nargs="+", default=cases, choices=cases)
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("Choose a disposable Android emulator")
    args.output.mkdir(parents=True, exist_ok=True)
    dev = Device(args.serial, args.output)
    if args.apk is not None:
        dev.adb("install", "-r", str(args.apk), timeout=45)
    for permission in ("NEARBY_WIFI_DEVICES", "POST_NOTIFICATIONS", "CAMERA", "RECORD_AUDIO"):
        dev.shell("pm", "grant", PACKAGE, f"android.permission.{permission}")
    dev.shell("wm", "dismiss-keyguard")
    for case in args.cases:
        try:
            if case == "replay":
                replay_start(dev, "answer")
                replay_start(dev, "status")
                replay_start(dev, "status", incomplete="missed beginning")
                replay_start(dev, "status", incomplete="missing first frame")
                replay_start(dev, "status", incomplete="mid-recording")
            elif case == "failed-save":
                failed_save_after_relink(dev)
            elif case == "capture-recovery":
                capture_recovery(dev)
            elif case == "storage-identity":
                storage_and_identity(dev)
            elif case == "media-failure":
                media_failure_during_recording(dev)
            elif case == "bind-recovery":
                camera_bind_recovery(dev)
            elif case == "swap":
                swaps(dev)
            elif case == "partner":
                replacement(dev)
            elif case == "forget":
                forget_pairing(dev)
            elif case == "catalog":
                catalog(dev)
            elif case == "catalog-retry":
                catalog_retry(dev)
            elif case == "catalog-recorded-time":
                catalog_recorded_time(dev)
            elif case == "media-interruption":
                media_interruption(dev)
            elif case == "retap":
                retaps(dev, args.tap_history)
            elif case == "lens":
                lens_and_rotation(dev)
            else:
                replay_audio(dev)
        finally:
            (args.output / f"{case}-events.log").write_text(dev.events() + "\n")
            try:
                dev.close_fixture()
            finally:
                dev.shell("am", "force-stop", PACKAGE)


if __name__ == "__main__":
    main()
