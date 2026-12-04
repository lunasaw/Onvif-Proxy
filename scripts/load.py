#!/usr/bin/env python3
"""Measure ONVIF HTTP reliability, latency, throughput and process RSS on an isolated local fixture."""
import argparse
import contextlib
from collections import Counter
import json
import os
from pathlib import Path
import platform
import secrets
import subprocess
import tempfile
import time

from smoke import ROOT, SCRIPTS, VERSION, managed, ready_event, read_events, retries

JAVA_FLAGS = ["-XX:ActiveProcessorCount=4", "-Xms32m", "-Xmx256m", "-Xss512k"]


def jars():
    result = []
    for kind in ("server", "client"):
        name = f"onvif-{kind}-{VERSION}.jar"
        target = ROOT / f"onvif-{kind}" / "target" / name
        resolved = target if target.exists() else ROOT / "dist" / name
        if not resolved.is_file():
            raise RuntimeError("Build the Maven reactor or supply the two distribution JARs")
        result.append(resolved)
    return result


def proc_kib(pid, field):
    try:
        path = Path(f"/proc/{pid}/status")
        line = next((line for line in path.read_text().splitlines() if line.startswith(field + ":")), None)
        return int(line.split()[1]) if line else None
    except (OSError, ValueError):
        return None


def run_one(java, server_jar, classpath, work, workers, samples):
    trace = work / "server-trace.jsonl"
    client_log = work / "client.json"
    client_err = work / "client.stderr"
    password = secrets.token_urlsafe(20)
    with contextlib.ExitStack() as stack:
        with trace.open("w", encoding="utf-8") as out:
            server = stack.enter_context(managed(
                [java,*JAVA_FLAGS,"-Dsun.net.httpserver.nodelay=true","-jar",str(server_jar),"--username","load-test",
                 "--main-rtsp","rtsp://127.0.0.1:8554/live/main",
                 "--sub-rtsp","rtsp://127.0.0.1:8554/live/sub"],
                stdout=out,stderr=subprocess.DEVNULL,env=dict(os.environ, ONVIF_LAB_PASSWORD=password)))
        ready = retries(lambda: ready_event(trace))
        idle_server_kib = proc_kib(server.pid,"VmRSS")
        client_peak_kib, server_peak_kib = None, proc_kib(server.pid,"VmHWM")
        with client_log.open("w",encoding="utf-8") as out, client_err.open("w",encoding="utf-8") as err:
            client = stack.enter_context(managed(
                [java,*JAVA_FLAGS,"-cp",classpath,"LoadProbe",ready["endpoint"],str(workers),str(samples)],
                stdout=out,stderr=err,env=dict(os.environ, ONVIF_USERNAME="load-test", ONVIF_PASSWORD=password)))
        limit = time.monotonic()+45
        while client.poll() is None:
            if time.monotonic()>limit:
                raise RuntimeError("Load probe exceeded 45 seconds")
            client_hwm = proc_kib(client.pid,"VmHWM")
            server_hwm = proc_kib(server.pid,"VmHWM")
            if client_hwm is not None:
                client_peak_kib = max(client_peak_kib or 0,client_hwm)
            if server_hwm is not None:
                server_peak_kib = max(server_peak_kib or 0,server_hwm)
            time.sleep(.015)
        if client.returncode != 0:
            raise RuntimeError("Java load probe failed")
        output = json.loads(client_log.read_text(encoding="utf-8"))
        all_soap = [e for e in read_events(trace) if e.get("event")=="soap"]
        operations = Counter(e["operation"] for e in all_soap)
        output.update({"serverSoapRequests":dict(operations),"serverFaultReplies":sum(not e["success"] for e in all_soap),
            "serverIdleRssKiB":idle_server_kib,"serverPeakRssKiB":server_peak_kib,
            "clientPeakRssKiB":client_peak_kib or None})
        if password in trace.read_text(encoding="utf-8"):
            raise RuntimeError("Test credential exposed in a trace")
        return output


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--java-home",type=Path,default=Path(os.environ["JAVA_HOME"]) if os.getenv("JAVA_HOME") else None)
    args = p.parse_args()
    java = str(args.java_home/"bin/java") if args.java_home else "java"
    javac = str(args.java_home/"bin/javac") if args.java_home else "javac"
    server_jar,client_jar = jars()
    with tempfile.TemporaryDirectory(prefix="onvif-load-") as tmp:
        root = Path(tmp)
        subprocess.run([javac,"--release","17","-cp",str(client_jar),"-d",str(root),str(SCRIPTS/"LoadProbe.java")],check=True)
        classpath = str(root)+os.pathsep+str(client_jar)
        levels=[]
        for workers, samples in ((1,160),(8,320),(32,640)):
            work=root/str(workers)
            work.mkdir()
            levels.append(run_one(java,server_jar,classpath,work,workers,samples))
    java_info = subprocess.run([java,"-version"],capture_output=True,text=True,check=True).stderr.splitlines()[0]
    answer = {"environment":{"os":platform.system(),"arch":platform.machine(),"logicalCpuIds":len(os.sched_getaffinity(0)) if hasattr(os,"sched_getaffinity") else os.cpu_count(),
                "java":java_info,"clientAndServerJvmArgs":JAVA_FLAGS,"serverJdkTcpNoDelay":True},
              "scope":"isolated Linux loopback, SOAP control-plane only, no FFmpeg/ZLM in this load run",
              "memoryNotes":"Linux /proc VmHWM per separate process, sampled every 15 ms while load ran. RSS includes JVM/native memory, not just heap.",
              "scenarios":levels}
    print(json.dumps(answer,indent=2))
    for row in levels:
        assert row["successes"]==row["samples"] and row["serverFaultReplies"]==0
        assert row["serverSoapRequests"]=={"GetServices":1,"GetProfiles":1,"GetStreamUri":row["samples"]+row["warmup"]}


if __name__ == "__main__":
    main()
