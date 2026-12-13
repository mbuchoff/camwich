#!/usr/bin/env python3
"""Assert that Camwich shows Live and a preview image through Android's UI hierarchy."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET


PACKAGE = "com.mbuchoff.camwich"


def adb(serial, *command):
    return subprocess.run(
        [os.getenv("ADB", "adb"), "-s", serial, *command],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=True,
        timeout=8,
    ).stdout


def live_status(xml, role):
    nodes = [
        node for node in ET.fromstring(xml).iter("node")
        if node.get("package") == PACKAGE
    ]
    has_role = any(node.get("text") == role for node in nodes)
    has_preview = False
    for node in nodes:
        if node.get("content-desc") == "Live camera":
            bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
            if bounds:
                left, top, right, bottom = map(int, bounds.groups())
                has_preview = right > left and bottom > top
                if has_preview:
                    break
    return has_role, has_preview


def check_device(serial, role, output, timeout):
    deadline = time.monotonic() + timeout
    status = f"{role} hierarchy unavailable"
    passed = False
    while True:
        try:
            result = adb(serial, "exec-out", "uiautomator", "dump", "/dev/tty")
            start = result.index(b"<?xml")
            end = result.index(b"</hierarchy>", start) + len(b"</hierarchy>")
            xml = result[start:end]
            (output / f"{role.lower()}.xml").write_bytes(xml)
            has_role, has_preview = live_status(xml, role)
            passed = has_role and has_preview
            status = f"{role} Live heading={has_role} preview image={has_preview}"
        except (OSError, ValueError, ET.ParseError, subprocess.SubprocessError) as error:
            status = f"{role} hierarchy unavailable ({type(error).__name__})"
        if passed or time.monotonic() >= deadline:
            break
        time.sleep(0.4)

    try:
        png = adb(serial, "exec-out", "screencap", "-p")
        if not png.startswith(b"\x89PNG\r\n\x1a\n"):
            raise ValueError("invalid PNG")
        (output / f"{role.lower()}.png").write_bytes(png)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        return False, f"{status}, screenshot unavailable ({type(error).__name__})"
    return passed, status


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--camera", metavar="SERIAL")
    parser.add_argument("--remote", metavar="SERIAL")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=15)
    args = parser.parse_args()
    devices = [(serial, role) for serial, role in ((args.camera, "Camera"), (args.remote, "Remote")) if serial]
    if not devices or (args.camera and args.camera == args.remote):
        parser.error("provide at least one device and use different serials for Camera and Remote")
    args.output.mkdir(parents=True, exist_ok=True)
    with ThreadPoolExecutor(max_workers=len(devices)) as executor:
        checks = [
            executor.submit(check_device, serial, role, args.output, args.timeout)
            for serial, role in devices
        ]
        results = [check.result() for check in checks]
    for passed, status in results:
        print(f"{'PASS' if passed else 'FAIL'} {status}")
    return 0 if all(passed for passed, _ in results) else 1


if __name__ == "__main__":
    raise SystemExit(main())
