#!/usr/bin/env python3
"""Run SDK camera recording start/stop/search/RTSP replay against an external local fixture."""
import argparse
import contextlib
import json
import os
from pathlib import Path
import secrets
import subprocess

from load import jars
from smoke import SCRIPTS, archive_frames, managed, ready_event, retries


def verify(args):
    server, client = jars()
    archive = Path(args.record_directory).resolve() / "onvif-device-archive.mp4"
    if archive.exists():
        raise AssertionError("Expected an isolated, initially empty recording directory")
    password = secrets.token_urlsafe(24)
    event_trace = archive.parent / "device-events.jsonl"
    with contextlib.ExitStack() as stack:
        with event_trace.open("w", encoding="utf-8") as output:
            stack.enter_context(managed([args.java, "-jar", str(server), "--username", "archive-check",
                "--main-rtsp", "rtsp://127.0.0.1:8554/no-live-main", "--sub-rtsp", "rtsp://127.0.0.1:8554/no-live-sub",
                "--replay-rtsp", args.archive_rtsp, "--record-directory", str(archive.parent)],
                stdout=output, stderr=subprocess.DEVNULL, env=dict(os.environ, ONVIF_LAB_PASSWORD=password)))
        endpoint = retries(lambda: ready_event(event_trace))["endpoint"]
        uri = subprocess.check_output([args.java, "-cp", str(client), str(SCRIPTS/"RecordingJobCheck.java"),
            endpoint, str(archive)], text=True, timeout=30,
            env=dict(os.environ, ONVIF_USERNAME="archive-check", ONVIF_PASSWORD=password)).strip()
        if uri != args.archive_rtsp:
            raise AssertionError("Replay URI differs from the configured archive")
        actual = archive_frames(uri, ["-rtsp_transport", "tcp"])
        if len(actual) != 12 or actual != archive_frames(archive, []):
            raise AssertionError("RTSP decoder did not receive the exact freshly recorded MP4 frames")
        print(json.dumps({"jobStarted": True, "jobFinalized": True, "searchWindows": "passed",
                          "decodedFrames": len(actual), "sourceFrameHashMatch": True}))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default=Path(os.environ["JAVA_HOME"])/"bin/java" if os.getenv("JAVA_HOME") else "java")
    parser.add_argument("--archive-rtsp", required=True)
    parser.add_argument("--record-directory", required=True)
    verify(parser.parse_args())
