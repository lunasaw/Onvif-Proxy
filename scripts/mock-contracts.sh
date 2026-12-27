#!/usr/bin/env bash
# JDK 17 only. No listener, service process, media or external endpoint.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p target
out=$(mktemp -d target/mock-XXXXXXXX)
trap 'rm -rf "$out"' EXIT
javac --release 17 -proc:none -d "$out" \
    onvif-{client,server}/src/main/java/io/github/lunasaw/onvif/*/*.java \
    scripts/{CameraContract,DigestClientFixture,EventClientPeer,SharedControlsContract,RecordingProviderCheck}.java
if [[ $# -eq 1 && $1 == --events ]]; then
    java -cp "$out" io.github.lunasaw.onvif.server.SharedControlsContract --events
    exit 0
fi
for test in CameraContract SharedControlsContract RecordingProviderCheck; do
    java -cp "$out" "io.github.lunasaw.onvif.server.$test"
done
