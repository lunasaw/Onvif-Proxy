#!/usr/bin/env python3
"""Run real FFmpeg -> ZLMediaKit -> ONVIF discovery/URI -> RTSP decoding on loopback."""
import argparse
import os
from collections import Counter
import contextlib
import json
import secrets
import socket
import subprocess
import tempfile
import time
import urllib.parse
import urllib.request
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
ROOT = SCRIPTS.parent
VERSION = os.environ.get("ONVIF_BUILD_VERSION", "0.1.0-SNAPSHOT")
HOST = "127.0.0.1"


def free_port():
    with socket.socket() as sock:
        sock.bind((HOST, 0))
        return sock.getsockname()[1]


def retries(effect, timeout=10):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        try:
            result = effect()
            if result:
                return result
        except (OSError, ValueError):
            pass
        time.sleep(.1)
    raise RuntimeError("Timed out waiting for the local media service")


@contextlib.contextmanager
def managed(*args, **kwargs):
    proc = subprocess.Popen(*args, **kwargs)
    try:
        yield proc
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=4)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=4)
        if proc.stdout is not None:
            proc.stdout.close()
        if proc.stderr is not None:
            proc.stderr.close()


def decode(ffmpeg, uri, width, height):
    result = subprocess.run(
        [ffmpeg, "-nostdin", "-v", "error", "-rtsp_transport", "tcp", "-i", uri,
         "-map", "0:v:0", "-frames:v", "12", "-f", "framecrc", "-"],
        capture_output=True, text=True, timeout=18, check=True,
    )
    frames = sum(line.startswith("0,") for line in result.stdout.splitlines())
    if frames != 12 or f"#dimensions 0: {width}x{height}" not in result.stdout:
        raise RuntimeError(f"Expected 12 real frames at {width}x{height} for the selected profile")
    return frames


def run(binary, ffmpeg, java):
    with tempfile.TemporaryDirectory(prefix="onvif-lab-") as tmp, contextlib.ExitStack() as stack:
        work = Path(tmp)
        http, rtsp, rtmp = (free_port() for _ in range(3))
        secret = secrets.token_hex(20)
        config = work / "config.ini"
        config.write_text(f"""[api]
secret={secret}
[general]
listen_ip={HOST}
[http]
port={http}
sslport=0
[rtsp]
port={rtsp}
sslport=0
[rtmp]
port={rtmp}
sslport=0
[rtc]
port=0
tcpPort=0
signalingPort=0
signalingSslPort=0
[rtp_proxy]
port=0
[shell]
port=0
[hook]
enable=0
[srt]
port=0
""", encoding="utf-8")
        stderr = stack.enter_context((work / "zlm.log").open("w", encoding="utf-8"))
        stack.enter_context(managed(
            [str(binary), "-c", str(config), "-t", "2", "--affinity=0", "--log-dir", str(work / "logs")],
            cwd=work, stdout=stderr, stderr=subprocess.STDOUT))

        def api(name, **query):
            params = urllib.parse.urlencode({"secret": secret, **query})
            request = urllib.request.Request(f"http://{HOST}:{http}/index/api/{name}?{params}")
            with urllib.request.urlopen(request, timeout=4) as reply:
                payload = json.load(reply)
            return payload if payload.get("code") == 0 else None

        version = retries(lambda: api("version"))
        for profile, size, fps in (("main", "640x360", "15"), ("sub", "320x180", "10")):
            stack.enter_context(managed(
                [ffmpeg, "-nostdin", "-v", "error", "-re", "-f", "lavfi", "-i",
                 f"testsrc2=size={size}:rate={fps}", "-c:v", "libx264", "-threads", "1",
                 "-g", fps, "-tune", "zerolatency", "-an", "-f", "flv", f"rtmp://{HOST}:{rtmp}/live/{profile}"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))
        for profile in ("main", "sub"):
            retries(lambda: (api("getMediaList", schema="rtsp", app="live", stream=profile) or {}).get("data"))
        archive_start, archive_end = "2026-01-01T00:00:00Z", "2026-01-01T00:00:03Z"
        archive = work / "known-recorded-source.mp4"
        subprocess.run([ffmpeg,"-nostdin","-v","error","-f","lavfi","-i","testsrc2=size=352x288:rate=12",
             "-t","3","-c:v","libx264","-threads","1","-g","12","-movflags","+faststart",str(archive)],
             check=True,capture_output=True,timeout=20)
        server_jar = ROOT / "onvif-server" / "target" / f"onvif-server-{VERSION}.jar"
        client_jar = ROOT / "onvif-client" / "target" / f"onvif-client-{VERSION}.jar"
        server_jar = server_jar if server_jar.is_file() else ROOT / "dist" / server_jar.name
        client_jar = client_jar if client_jar.is_file() else ROOT / "dist" / client_jar.name
        for jar in (server_jar,client_jar):
            if not jar.is_file():
                raise RuntimeError("Build ONVIF modules first: mvn package")
        password = secrets.token_urlsafe(20)
        auth = dict(os.environ, ONVIF_USERNAME="lab", ONVIF_PASSWORD=password)
        trace = work / "server-events.jsonl"
        with trace.open("w",encoding="utf-8") as out:
            server = stack.enter_context(managed(
                [java, "-jar", str(server_jar), "--username", "lab", "--main-rtsp", f"rtsp://{HOST}:{rtsp}/live/main",
                 "--sub-rtsp", f"rtsp://{HOST}:{rtsp}/live/sub",
                 "--replay-rtsp", f"rtsp://{HOST}:{rtsp}/vod/archive",
                 "--archive-start", archive_start, "--archive-end", archive_end],
                stdout=out, stderr=subprocess.DEVNULL, env=dict(os.environ, ONVIF_LAB_PASSWORD=password)))
        ready = retries(lambda: ready_event(trace))

        def client(*args, env=auth, check=True):
            return subprocess.run([java,"-jar",str(client_jar),*args],capture_output=True,text=True,
                check=check,timeout=15,env=env)

        found = json.loads(client("discover",HOST,str(ready["discovery"]["port"]),"400").stdout)
        assert len(found)==1 and found[0]["endpoint"]==ready["endpoint"]
        endpoint = found[0]["endpoint"]
        inspect = json.loads(client("inspect",endpoint).stdout)
        assert [p["token"] for p in inspect["profiles"]]==["main","sub"]
        cap = json.loads(client("capabilities",endpoint).stdout)
        assert cap["mediaEndpoint"] == inspect["mediaEndpoint"]
        decoded = {}
        for token,width,height in (("main",640,360),("sub",320,180)):
            stream = json.loads(client("uri",inspect["mediaEndpoint"],token).stdout)["streamUri"]
            decoded[token] = {"frames":decode(ffmpeg,stream,width,height),"width":width,"height":height}
        replay_url = subprocess.run([java,"-cp",str(client_jar),str(SCRIPTS/"ReplayCheck.java"),endpoint],
            capture_output=True,text=True,check=True,timeout=15,env=auth).stdout.strip()
        searched_url = subprocess.run([java, "-cp", str(client_jar), str(SCRIPTS/"RecordingSearchCheck.java"),
            endpoint, archive_start, archive_end], capture_output=True, text=True, check=True,
            timeout=40, env=auth).stdout.strip()
        assert searched_url == replay_url, "The time-window result must resolve to the actual archive"
        replay_loaded = api("loadMP4File", vhost="__defaultVhost__", app="vod", stream="archive",
            file_path=str(archive), file_repeat=1)
        assert replay_loaded is not None and replay_loaded.get("data",{}).get("duration_ms",0)>0
        decoded["recordedReplay"] = {"frames":decode(ffmpeg,replay_url,352,288),"width":352,"height":288}
        wrong = client("inspect",endpoint,env=dict(auth,ONVIF_PASSWORD="wrong-lab-password"),check=False)
        assert wrong.returncode != 0 and "authentication denied" in wrong.stderr

        before = read_events(trace)
        perf = json.loads(subprocess.run([java,"-cp",str(client_jar),str(SCRIPTS/"HotPath.java"),endpoint,"80"],
            capture_output=True,text=True,timeout=30,check=True,env=auth).stdout)
        expected = Counter({"GetServices":1,"GetProfiles":1,"GetStreamUri":perf["warmup"] + perf["samples"]})
        actual = retries(lambda: matched_count(trace,len(before),expected))
        assert password not in trace.read_text(encoding="utf-8")
        print(json.dumps({"zlmCommit":version["data"]["commitHash"],"javaServerIndependentJar":True,
            "javaClientIndependentJar":True,"mediaCapability":True,"unicastDiscovery":True,"wrongPasswordRejected":True,
            "decoded":decoded,"httpRequestCounts":dict(actual),
            "warmUriHttpRequestsPerOperation":1,"benchmark":perf,
            "benchmarkScope":"loopback, sequential, Java SOAP round trips only"},indent=2))


def read_events(path):
    events = []
    for line in path.read_text(encoding="utf-8").splitlines():
        try: events.append(json.loads(line))
        except ValueError: continue
    return events


def ready_event(path):
    return next((e for e in read_events(path) if e.get("event")=="ready"),None)


def matched_count(path, start, expected):
    actual = Counter(e["operation"] for e in read_events(path)[start:] if e.get("event")=="soap" and e["success"])
    return actual if actual==expected else None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zlm-bin", type=Path, required=True, help="ZLMediaKit MediaServer built with ONVIF resolver")
    parser.add_argument("--ffmpeg", default="ffmpeg", help="FFmpeg build with libx264 and RTMP+RTSP support")
    parser.add_argument("--java", default=str(Path(os.environ["JAVA_HOME"]) / "bin" / "java") if os.getenv("JAVA_HOME") else "java")
    args = parser.parse_args()
    run(args.zlm_bin.resolve(strict=True), args.ffmpeg, args.java)


def archive_frames(source, options):
    output = subprocess.check_output(["ffmpeg", "-hide_banner", "-loglevel", "error", *options, "-i", str(source),
                                      "-map", "0:v:0", "-frames:v", "12", "-f", "framemd5", "-"],
                                     text=True, timeout=20)
    return [line.rsplit(",", 1)[1].strip() for line in output.splitlines() if line and not line.startswith("#")]


if __name__ == "__main__":
    main()
