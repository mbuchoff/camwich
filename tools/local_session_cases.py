"""Virtual journeys through Camwich's production session."""
import base64
from datetime import datetime, timezone
import json
import re
import struct
import subprocess
import time

from local_session_transport import PACKAGE, PEER, OTHER, wait
from local_session_media import (
    catalog,
    catalog_recorded_time,
    catalog_retry,
    copy_abandon,
    copy_retry,
    deleted_latest,
    failed_save_after_relink,
    fixture_clip,
    instant_spool_lifetime,
    media_interruption,
    replay,
    replay_audio,
    replay_steps,
    status,
)


def fill_session(dev):
    dev.launch()
    dev.tap()
    dev.link()
    assert dev.hook("virtual-preview-fill") == "false"
    assert dev.hook("virtual-preview-fill", fill=True) == "true"
    dev.shell("input", "keyevent", "HOME")
    dev.shell("am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    assert dev.hook("virtual-preview-fill") == "true"
    dev.shell("input", "keyevent", "HOME")
    before = dev.events()
    dev.hook("virtual-session-stop")
    wait("background Stop completed", lambda: "session stopped reason=notification" in dev.fresh_events(before))
    dev.shell("am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    dev.link()
    assert dev.hook("virtual-preview-fill") == "false"
    print("PASS Fill survives Home during a session and resets after notification Stop", flush=True)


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
    target = f"/sdcard/Android/data/{PACKAGE}/files/catalog-fixture.mp4"
    dev.adb("push", str(fixture_clip(dev.output)), target)
    published, = dev.data("virtual-seed-clips", count=1)
    published_row = "content://media/external_primary/video/media/" + published.rsplit("-", 1)[1]
    pending = dev.hook("virtual-pending-row")
    outside = dev.hook("virtual-pending-row", outsideLibrary=True)
    rows = [published_row, pending, outside]

    def survivors():
        return {row for row in rows if dev.hook("virtual-row-exists", uri=row) == "true"}

    try:
        assert survivors() == set(rows)
        dev.launch()
        assert survivors() == {published_row, outside}
        print("PASS Recovery removes the unfinished owned recording and keeps the exact published and out-of-path rows", flush=True)
    finally:
        if dev.hook("virtual-row-exists", uri=outside) == "true":
            dev.hook("virtual-remove-outside-fixture", uri=outside)
        if dev.hook("virtual-row-exists", uri=published_row) == "true":
            dev.hook("delete-test-clip", clip=published)
        dev.shell("rm", "-f", target)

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


def identity_storage_retry(dev):
    dev.hook("virtual-enable", freshPair=True)
    dev.fixture_active = True
    dev.hook("virtual-fail-identity", fault="io")
    dev.shell("am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    wait("identity storage failure shown", lambda: "Could not open the Camwich identity" in dev.state()["headline"])
    assert not dev.state()["nfcReady"] and not dev.state()["linked"]
    before = dev.events()
    dev.shell("input", "keyevent", "HOME")
    dev.shell("am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    wait("identity storage retry initialized", lambda: "session started" in dev.fresh_events(before))
    dev.tap()
    phone = dev.link()["phone"]
    assert phone
    dev.launch()
    assert dev.state()["phone"] == phone
    print("PASS identity storage retry links with an ID that survives process restart", flush=True)


def camera_construction_retry(dev):
    dev.launch()
    dev.hook("virtual-fail-camera-construction")
    dev.tap(reader=False)
    dev.link()
    wait("Camera returns from candidate failure", lambda: (
        "ready=true" in (state := dev.hook("state")) or "Camera is unavailable" in state))
    assert "ready=true" in dev.hook("state"), dev.hook("state")
    wait("only the bound candidate owns a preview worker", lambda: dev.hook("virtual-preview-workers") == "1")
    print("PASS a pre-bind failure releases its preview worker and a fallback Camera opens", flush=True)


def camera_recording_loss(dev):
    dev.launch()
    dev.tap(reader=False)
    dev.link()
    wait("Camera ready", lambda: "ready=true" in dev.hook("state"))
    previous = dev.hook("virtual-latest-clip")
    dev.hook("rec")
    wait("recording active", lambda: dev.state()["rec"])
    time.sleep(1)
    dev.hook("virtual-lose-camera")
    wait("Camera error stops and finalizes the recording", lambda: not dev.state()["rec"])
    saved = dev.hook("virtual-latest-clip")
    try:
        assert saved and saved != previous
        warning = dev.state().get("error")
        assert warning == "Camera in use by another app", warning
        print("PASS Camera-loss warning survives a normal Finalize and the recording is saved", flush=True)
    finally:
        if saved and saved != previous:
            dev.hook("delete-test-clip", clip=saved)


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
        dev.outgoing("CLIP_DATA", lambda data: data["clip"] == seed and data["total"] > 0)
        assert dev.state()["linked"] and dev.state()["rec"]
        print("PASS An unrelated copy read failure retries and leaves the link and REC running", flush=True)

        dev.hook("virtual-storage-full")
        saved = wait("low storage stops and publishes the recording", lambda: (
            clip if (clip := dev.hook("virtual-latest-clip")) and clip != seed else None))
        wait("storage warning survives Finalize", lambda: not dev.state()["rec"] and dev.state()["error"] == "Storage full")
        print("PASS Low storage saves the current recording and leaves its warning visible", flush=True)
    finally:
        for clip in filter(None, (seed, saved)):
            dev.hook("delete-test-clip", clip=clip)
        dev.shell("rm", "-f", target)


def clip_publication_retry(dev):
    def rows():
        result = dev.shell("content", "query", "--uri",
                           "content://media/external_primary/video/media?includePending=1",
                           "--projection", "_id:is_pending", "--where", "relative_path='Movies/Camwich/'")
        return {row: pending == "1" for row, pending in re.findall(r"_id=(\d+), is_pending=(\d+)", result)}

    def camera():
        dev.launch()
        dev.tap(reader=False)
        dev.link()
        wait("Camera ready", lambda: "ready=true" in dev.hook("state"))

    camera()
    baseline = rows()
    saved = []
    try:
        dev.hook("rec")
        wait("recording active", lambda: dev.state()["rec"])
        time.sleep(0.8)
        dev.hook("virtual-fail-clip-publication")
        dev.hook("stop")
        wait("failed publication reported", lambda: not dev.state()["rec"] and dev.state()["error"])
        pending = [row for row, state in rows().items() if row not in baseline and state]
        assert len(pending) == 1, pending

        camera()
        row = pending[0]
        assert rows().get(row) is False, f"Finalized row {row} did not survive process restart and publication retry"
        recovered = dev.hook("virtual-latest-clip")
        assert recovered.endswith("-" + row), recovered
        saved.append(recovered)
        assert dev.hook("virtual-clip-exists", clip=recovered) == "true"

        dev.hook("rec")
        wait("another recording active", lambda: dev.state()["rec"])
        time.sleep(0.8)
        dev.hook("virtual-fail-clip-query", fault="sqlite")
        dev.send("COMMAND", dict(id=41, do="stop"))
        answer = dev.outgoing("ANSWER", lambda body: body["id"] == 41)["body"]
        assert answer["ok"] and not answer.get("clip"), answer
        next_clip = wait("next recording saved", lambda: (
            value if (value := dev.hook("virtual-latest-clip")) != recovered else None))
        saved.append(next_clip)
        assert rows().get(row) is False
        print("PASS finalized recording publishes after restart, and metadata lookup failure leaves the next save successful", flush=True)
    finally:
        for clip in saved:
            dev.hook("delete-test-clip", clip=clip)


def clip_query_faults(dev):
    dev.launch()
    target = f"/sdcard/Android/data/{PACKAGE}/files/catalog-fixture.mp4"
    dev.adb("push", str(fixture_clip(dev.output)), target)
    seed, = dev.data("virtual-seed-clips", count=1)
    saved = None
    try:
        dev.tap(reader=False)
        dev.link()
        wait("Camera ready", lambda: "ready=true" in dev.hook("state"))
        dev.hook("rec")
        wait("recording active", lambda: dev.state()["rec"])
        for part, failure in (("thumb", "sqlite"), ("video", "stale")):
            dev.hook("virtual-fail-clip-query", fault=failure)
            dev.send("GET", dict(clip=seed, part=part, **{"from": 0}))
            dev.outgoing("CLIP_DATA", lambda answer: answer["clip"] == seed and (answer["total"] == 0) == (part == "thumb"))
            current = dev.state()
            assert current["linked"] and current["rec"]
        dev.hook("stop")
        saved = wait("REC saves after both item-query failures", lambda: (
            value if (value := dev.hook("virtual-latest-clip")) != seed else None))
        print("PASS thumbnail and video item-query failures leave the running REC able to save", flush=True)
    finally:
        dev.shell("rm", "-f", target)
        if saved is None:
            dev.fixture_active = False
            dev.launch()
        for clip in filter(None, (seed, saved)):
            dev.hook("delete-test-clip", clip=clip)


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


def offline_stop_version(dev):
    failures = []
    for path in ("SELECT", "Hello"):
        dev.launch()
        dev.tap(reader=False)
        dev.link()
        wait("Camera ready", lambda: "ready=true" in dev.hook("state"))
        previous = dev.hook("virtual-latest-clip")
        dev.hook("rec")
        wait("recording active", lambda: dev.state()["rec"])
        time.sleep(0.8)
        try:
            dev.close_peer()
            if path == "SELECT":
                dev.hook("virtual-select-version", version=0)
                expected = "Stop and save before pairing a different phone"
            else:
                dev.hook("virtual-open", version=0)
                expected = "Update Camwich on"
            state = wait("version or recording notice", lambda: (
                value if (value := dev.state())["headline"].startswith(("Update Camwich on", expected)) else None
            ))
            ui = dev.hierarchy()
            if expected not in state["headline"] or 'text="Stop and save"' not in ui:
                failures.append((path, state["headline"], 'text="Stop and save"' in ui))
                continue
            dev.tap_text("Stop and save")
            wait("recording stopped", lambda: not dev.state()["rec"])
            saved = dev.hook("virtual-latest-clip")
            assert saved and saved != previous
            print(f"PASS {path} notice leaves the offline Camera able to stop and save", flush=True)
        finally:
            if dev.state()["rec"]:
                dev.hook("stop")
                wait("fixture recording stopped", lambda: not dev.state()["rec"])
            saved = dev.hook("virtual-latest-clip")
            if saved and saved != previous:
                dev.hook("delete-test-clip", clip=saved)
    assert not failures, failures


def camera_open_ownership(dev):
    dev.launch()
    dev.hook("virtual-recording-hold", stage="camera-open")
    try:
        dev.tap(reader=False)
        dev.link()
        wait("Camera opening held", lambda: dev.hook("virtual-recording-held") == "true")
        dev.hook("virtual-refresh-camera")
        time.sleep(0.3)
        early = [packet["type"] for packet in dev.data("virtual-outgoing") if packet["type"] in ("CAMERA_INFO", "STATUS")]
        dev.send("COMMAND", dict(id=801, do="swap"))
        packets = []

        def swapped():
            packets.extend(dev.data("virtual-outgoing"))
            return any(packet["type"] == "LIST" for packet in packets)

        wait("swapped Remote requests Clips", swapped)
        assert any(packet["type"] == "ANSWER" and packet["body"]["id"] == 801 and packet["body"]["ok"]
                   for packet in packets)
        assert dev.state()["role"] == "remote"
    finally:
        dev.hook("virtual-recording-release")
    time.sleep(0.4)
    late = [packet["type"] for packet in dev.data("virtual-outgoing") if packet["type"] in ("CAMERA_INFO", "STATUS")]
    assert not early and not late, (early, late)
    print("PASS Camera opening publishes neither incomplete state nor state from before Swap", flush=True)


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
    dev.send("STATUS", dict(rec=True, recMs=500, lens="main", zoom=1, lastClip=None, error=None), peer=OTHER)
    wait("replacement Camera reports its recording", lambda: dev.state()["rec"])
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
    original = re.search(r"acceleration = (\S+)", dev.adb("emu", "sensor", "get", "acceleration"))[1]
    orientations = ("0:9.78:0.81", "9.78:0:0.81", "0:-9.78:0.81", "-9.78:0:0.81")
    try:
        for quarter, acceleration in enumerate(orientations):
            assert "OK" in dev.adb("emu", "sensor", "set", "acceleration", acceleration)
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
        dev.adb("emu", "sensor", "set", "acceleration", original)



CASES = {
    "replay": replay,
    "failed-save": failed_save_after_relink,
    "instant-spool-lifetime": instant_spool_lifetime,
    "fill-session": fill_session,
    "capture-recovery": capture_recovery,
    "storage-identity": storage_and_identity,
    "identity-storage-retry": identity_storage_retry,
    "media-failure": media_failure_during_recording,
    "clip-publication-retry": clip_publication_retry,
    "clip-query-faults": clip_query_faults,
    "bind-recovery": camera_bind_recovery,
    "camera-construction-retry": camera_construction_retry,
    "camera-recording-loss": camera_recording_loss,
    "swap": swaps,
    "offline-stop-version": offline_stop_version,
    "camera-open-ownership": camera_open_ownership,
    "deleted-latest": deleted_latest,
    "copy-retry": copy_retry,
    "copy-abandon": copy_abandon,
    "partner": replacement,
    "forget": forget_pairing,
    "catalog": catalog,
    "catalog-retry": catalog_retry,
    "catalog-recorded-time": catalog_recorded_time,
    "media-interruption": media_interruption,
    "retap": lambda dev: retaps(dev, dev.tap_history),
    "lens": lens_and_rotation,
    "audio": replay_audio,
    "replay-steps": replay_steps,
}
