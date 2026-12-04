#!/usr/bin/env python3
"""Exercise the independently built ONVIF Client and Server over loopback HTTP."""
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
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--java", default=Path(os.environ["JAVA_HOME"])/"bin/java" if os.getenv("JAVA_HOME") else "java")
    ff = p.parse_args()
    server_jar,client_jar = jars()
    password = secrets.token_urlsafe(24)
    with tempfile.TemporaryDirectory(prefix="onvif-controls-") as tmp, contextlib.ExitStack() as stack:
        waits = Path(tmp) / "events.jsonl"
        with waits.open("w",encoding="utf-8") as log:
            stack.enter_context(managed([ff.java,"-Dsun.net.httpserver.nodelay=true","-jar",str(server_jar),
                "--username","control","--main-rtsp","rtsp://127.0.0.1:8554/live/main",
                "--sub-rtsp","rtsp://127.0.0.1:8554/live/sub"],stdout=log,stderr=subprocess.DEVNULL,
                env=dict(os.environ,ONVIF_LAB_PASSWORD=password)))
        endpoint = retries(lambda:ready_event(waits))["endpoint"]
        result = subprocess.run([ff.java,"-cp",str(client_jar),str(SCRIPTS/"ControlCheck.java"),endpoint],
            check=True,capture_output=True,text=True,timeout=35,
            env=dict(os.environ,ONVIF_USERNAME="control",ONVIF_PASSWORD=password))
        print(json.dumps(json.loads(result.stdout),indent=2))


if __name__ == "__main__":
    main()
