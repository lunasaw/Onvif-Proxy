#!/usr/bin/env python3
"""Verify a configured ONVIF archive via the published SDK and decode its returned RTSP URI."""
import argparse
import contextlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile

from load import jars
from smoke import SCRIPTS, managed, ready_event, retries


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default=Path(os.environ["JAVA_HOME"])/"bin/java" if os.getenv("JAVA_HOME") else "java")
    parser.add_argument("--archive-rtsp", required=True, help="Separate same-host RTSP URL serving a pre-recorded video fixture")
    parser.add_argument("--from-utc", required=True)
    parser.add_argument("--to-utc", required=True)
    parser.add_argument("--compare-mp4", type=Path, help="Verify actual decoded RTSP frame hashes against the source archive")
    args = parser.parse_args()
    server, client = jars()
    password = secrets.token_urlsafe(24)
    server_args = [args.java, "-jar", str(server), "--username", "archive-check",
                   "--main-rtsp", "rtsp://127.0.0.1:8554/no-live-main",
                   "--sub-rtsp", "rtsp://127.0.0.1:8554/no-live-sub",
                   "--replay-rtsp", args.archive_rtsp,
                   "--archive-start", args.from_utc, "--archive-end", args.to_utc]
    with tempfile.TemporaryDirectory(prefix="onvif-archive-") as tmp, contextlib.ExitStack() as stack:
        events = Path(tmp) / "devices.jsonl"
        with events.open("w", encoding="utf-8") as log:
            stack.enter_context(managed(server_args, stdout=log, stderr=subprocess.DEVNULL,
                                        env=dict(os.environ, ONVIF_LAB_PASSWORD=password)))
        endpoint = retries(lambda: ready_event(events))["endpoint"]
        uri = subprocess.check_output([args.java, "-cp", str(client), str(SCRIPTS/"RecordingSearchCheck.java"),
                                       endpoint, args.from_utc, args.to_utc],
                                      text=True, timeout=40,
                                      env=dict(os.environ, ONVIF_USERNAME="archive-check", ONVIF_PASSWORD=password)).strip()
        if uri != args.archive_rtsp:
            raise AssertionError("Replay returned an unexpected URI")
        actual = frames(uri, ["-rtsp_transport", "tcp"])
        if len(actual) != 12:
            raise AssertionError("Expected 12 frames decoded from device archive")
        if args.compare_mp4 and actual != frames(args.compare_mp4, []):
            raise AssertionError("Returned replay stream does not match the supplied source clip")
        print(json.dumps({"searchWindows": "passed", "sessionsReleased": True,
                          "decodedFrames": len(actual), "sourceFrameHashMatch": bool(args.compare_mp4)}))


def frames(source, options):
    output = subprocess.check_output(["ffmpeg", "-hide_banner", "-loglevel", "error", *options, "-i", str(source),
                                      "-map", "0:v:0", "-frames:v", "12", "-f", "framemd5", "-"],
                                     text=True, timeout=20)
    return [line.rsplit(",", 1)[1].strip() for line in output.splitlines() if line and not line.startswith("#")]


if __name__ == "__main__":
    main()
