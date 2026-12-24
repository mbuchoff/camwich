#!/usr/bin/env python3
"""Relay the app's NFC exchange between two foreground debug installations."""

import argparse
import base64
import json
import os
import re
import subprocess
import sys


def broadcast(serial, operation, apdu=None):
    component = "com.mbuchoff.camwich/.DebugControl"
    command = f"am broadcast -n {component} -a com.mbuchoff.camwich.DEBUG --es operation {operation}"
    if apdu is not None:
        command += " --es apdu " + base64.b64encode(apdu).decode("ascii")
    result = subprocess.run(
        [os.environ.get("ADB", "adb"), "-s", serial, "shell"],
        input=command + "\n",
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        timeout=15,
    )
    match = re.search(r'data="([^"]+)"', result.stdout)
    if result.returncode or not match:
        raise RuntimeError(f"The {operation} hook did not answer on {serial}")
    return match[1]


def apdu(serial, operation, payload=None):
    result = broadcast(serial, operation, payload)
    try:
        return base64.b64decode(result, validate=True)
    except ValueError:
        raise RuntimeError(f"The {operation} hook refused the exchange on {serial}") from None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reader", help="adb serial of the reader")
    parser.add_argument("card", help="adb serial of the card")
    parser.add_argument("--withhold-response", action="store_true", help="simulate pulling apart before the reader gets the reply")
    args = parser.parse_args()
    select = apdu(args.card, "select")
    if select[-2:] != b"\x90\x00":
        raise RuntimeError("The card refused SELECT")
    request = apdu(args.reader, "request", select)
    response = apdu(args.card, "pair", request)
    if response[-2:] != b"\x90\x00":
        raise RuntimeError("The card refused PAIR")
    if args.withhold_response:
        print("The card accepted the tap. The reply was withheld from the reader.")
        return
    fields = json.loads(response[:-2])
    if broadcast(args.reader, "finish", response) != "ok":
        raise RuntimeError("The reader refused the reply")
    credentials = "included for new pair" if "ssid" in fields and "pass" in fields else "omitted"
    print(f"Tap completed. Network credentials {credentials}.")


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, subprocess.TimeoutExpired, ValueError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
