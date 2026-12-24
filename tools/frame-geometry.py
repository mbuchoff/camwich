#!/usr/bin/env python3
"""Compare the coloured corner geometry of two Camwich debug JPEGs."""

import argparse
from pathlib import Path
import subprocess


COLOURS = {
    "R": (255, 0, 0),
    "G": (0, 255, 0),
    "B": (0, 0, 255),
    "Y": (255, 255, 0),
}


def geometry(path):
    encoded = subprocess.check_output([
        "ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
        "stream=width,height", "-of", "csv=p=0", path,
    ], text=True)
    width, height = map(int, encoded.strip().split(","))
    pixels = subprocess.check_output([
        "ffmpeg", "-v", "error", "-i", path, "-f", "rawvideo", "-pix_fmt", "rgb24", "-",
    ])
    corners = []
    for x, y in ((0.08, 0.08), (0.92, 0.08), (0.08, 0.92), (0.92, 0.92)):
        start = 3 * (width * int(y * height) + int(x * width))
        sample = pixels[start:start + 3]

        def distance(target):
            return sum((observed - expected) ** 2 for observed, expected in zip(sample, target))

        choice = min(COLOURS, key=lambda colour: distance(COLOURS[colour]))
        if distance(COLOURS[choice]) > 7_500:
            raise ValueError(f"No pattern colour at corner ({x}, {y}) in {Path(path).name}")
        corners.append(choice)
    if len(set(corners)) != 4:
        raise ValueError(f"The pattern in {Path(path).name} does not have four distinct corners.")
    return width, height, "".join(corners)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("camera", help="JPEG dumped on the camera")
    parser.add_argument("remote", nargs="?", help="JPEG dumped on the remote")
    parser.add_argument("--expect", help="corner order, top-left to bottom-right")
    args = parser.parse_args()
    try:
        observed = geometry(args.camera)
        if args.expect and observed[2] != args.expect:
            raise ValueError(f"Expected corners {args.expect}, got {observed[2]}")
        if args.remote and geometry(args.remote) != observed:
            raise ValueError("Camera and remote differ in size or corner order.")
        print(f"PASS {observed[0]} × {observed[1]}, corners {observed[2]}")
    except (ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
