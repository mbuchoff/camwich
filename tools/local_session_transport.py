"""ADB transport for the disposable Camwich session fixtures."""
import base64
from collections import defaultdict
import json
import os
import re
import shlex
import subprocess
import time

PACKAGE = "com.mbuchoff.camwich"
PEER = "Fixture camera"
OTHER = "Replacement camera"
LOG = f"/sdcard/Android/data/{PACKAGE}/files/camwich-events.log"


class Device:
    def __init__(self, serial, output, tap_history=None):
        self.argv = [os.environ.get("ADB", "adb"), "-s", serial]
        self.output = output
        self.tap_history = tap_history
        self.fixture_active = False
        self.replies = defaultdict(list)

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

    def read_data(self, action, **extras):
        return json.loads(base64.b64decode(self.hook(action, **extras)))

    def data(self, action, **extras):
        fresh = self.read_data(action, **extras)
        if action == "virtual-outgoing":
            return self.replies.pop(extras.get("peer", PEER), []) + fresh
        return fresh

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
        self.replies.clear()
        if self.fixture_active:
            self.hook("virtual-clear")
            self.fixture_active = False

    def send(self, packet_type, body, peer=PEER):
        self.hook("virtual-send", peer=peer, type=packet_type, body=json.dumps(body, separators=(",", ":")))

    def outgoing(self, packet_type, predicate=lambda _: True, peer=PEER):
        def find():
            packets = self.replies[peer]
            packets.extend(self.read_data("virtual-outgoing", peer=peer))
            for index, row in enumerate(packets):
                if row["type"] == packet_type and predicate(row["body"]):
                    return packets.pop(index)
            return None
        return wait(f"outgoing {packet_type}", find)

    def tap(self, peer=PEER, reader=True):
        def action():
            try:
                return self.data("virtual-tap", peer=peer, appReader=reader)
            except RuntimeError:
                return None
        return wait(f"accepted fixture tap to {peer}", action, 8)

    def link(self, peer=PEER, **extras):
        self.replies.pop(peer, None)
        self.hook("virtual-open", peer=peer, **extras)
        return wait("authenticated application link", lambda: (value if (value := self.state())["linked"] else None), 10)

    def close_peer(self, peer=PEER):
        self.replies.pop(peer, None)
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
