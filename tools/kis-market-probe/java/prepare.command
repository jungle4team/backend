#!/bin/zsh
set -eu
umask 077
cd "${0:A:h}/.."
probe=$PWD
cd "$probe/../.."
./gradlew --offline --max-workers=2 -I "$probe/java/prepare.gradle" "-PprobeDir=$probe" stageMarketTrial
git rev-parse --short HEAD > "$probe/.java-a/revision"
/usr/libexec/java_home -v 21 > "$probe/.java-a/jdk"
