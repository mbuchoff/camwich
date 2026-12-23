#!/usr/bin/env python3
"""Drive an emulator's real Camwich session through the debug loopback peer."""
import argparse
import base64
from datetime import datetime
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
        self.shell("am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
        wait("session initialization", lambda: "session started" in self.events(), 12)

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
    first = at + (400_000 if incomplete == "missed beginning" else 66_667)
    dev.hook("virtual-frames", count=16, recording=True, timeUs=first)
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


def replacement(dev):
    dev.launch()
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
    assert dev.link(OTHER)["peer"] == new["phone"]
    dev.hook("stop")
    stop = dev.outgoing("COMMAND", lambda body: body["do"] == "stop", peer=OTHER)["body"]
    dev.close_peer(OTHER)
    wait("STOP not confirmed", lambda: dev.state()["error"] == "STOP not confirmed")
    dev.link(OTHER)
    dev.send("ANSWER", dict(id=stop["id"], ok=True, clip="1000-1"), peer=OTHER)
    assert dev.state()["screen"] == "LIVE"
    print("PASS new pair, old pin refused, actual version prompt and stale STOP reply ignored", flush=True)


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
            return dict(id=clip_id, time=cursor(clip_id)[0], durMs=1_000, bytes=file.stat().st_size, phone=PEER)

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
        wait("two first catalog pages", lambda: len(dev.state()["clips"]) >= 200)
        deleted = first[-1]["id"]
        remote[:] = [row for row in remote if row["id"] != deleted]
        inserted = entry(f"{anchor + 300_000}-20000")
        remote.append(inserted)
        dev.hook("virtual-next-page")
        before, _ = answer_page()
        assert before == deleted, (before, deleted)
        result = wait("catalog exhausted", lambda: (row if not (row := dev.state())["more"] else None))
        visible = [(row["phone"], row["id"]) for row in result["clips"]]
        assert len(visible) == len(set(visible)), visible
        assert set(visible) - {(partner, deleted)} == (
            {(own, clip_id) for clip_id in seeded} |
            {(partner, row["id"]) for row in remote if row != inserted})
        assert visible == sorted(visible, key=lambda ref: (cursor(ref[1])[0], ref[1]), reverse=True)
        assert (own, duplicate_id) in visible and (partner, duplicate_id) in visible
        print(f"PASS {len(visible)} interleaved clips, deleted cursor advanced, distinct phone IDs retained", flush=True)
    finally:
        for clip_id in seeded:
            dev.hook("delete-test-clip", clip=clip_id)
        dev.shell("rm", "-f", target)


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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--tap-history", type=Path, help="Optional historical prompt tap trace from the acceptance plan")
    cases = ("replay", "swap", "partner", "forget", "catalog", "retap", "lens", "audio")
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
                replay_start(dev, "status", incomplete="mid-recording")
            elif case == "swap":
                swaps(dev)
            elif case == "partner":
                replacement(dev)
            elif case == "forget":
                forget_pairing(dev)
            elif case == "catalog":
                catalog(dev)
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
