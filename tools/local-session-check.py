#!/usr/bin/env python3
"""Drive an emulator's real Camwich session through the debug loopback peer."""
import argparse
from pathlib import Path
import re
import sys

# External factory fixtures also load this entry point with runpy.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from local_session_cases import CASES, fixture_clip, status
from local_session_transport import Device, PACKAGE, wait


def run_case(dev, output, case):
    try:
        CASES[case](dev)
    finally:
        try:
            (output / f"{case}-events.log").write_text(dev.events() + "\n")
        finally:
            try:
                dev.close_fixture()
            finally:
                dev.shell("am", "force-stop", PACKAGE)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--tap-history", type=Path, help="Optional historical prompt tap trace from the acceptance plan")
    parser.add_argument("--cases", nargs="+", default=tuple(CASES), choices=CASES)
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("Choose a disposable Android emulator")
    args.output.mkdir(parents=True, exist_ok=True)
    dev = Device(args.serial, args.output, tap_history=args.tap_history)
    if args.apk is not None:
        dev.adb("install", "-r", str(args.apk), timeout=45)
    for permission in ("NEARBY_WIFI_DEVICES", "POST_NOTIFICATIONS", "CAMERA", "RECORD_AUDIO"):
        dev.shell("pm", "grant", PACKAGE, f"android.permission.{permission}")
    dev.shell("wm", "dismiss-keyguard")
    for case in args.cases:
        run_case(dev, args.output, case)


if __name__ == "__main__":
    main()
