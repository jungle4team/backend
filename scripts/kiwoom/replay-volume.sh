#!/bin/bash
set -eu
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
javac -encoding UTF-8 -d "$out" src/main/java/com/stock/api/alert/VolumeWindow.java src/test/java/com/stock/api/alert/VolumeReplay.java
java -Xmx256m -cp "$out" com.stock.api.alert.VolumeReplay "$@"
