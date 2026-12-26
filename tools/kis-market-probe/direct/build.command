#!/bin/zsh
set -eu
umask 077
cd "${0:A:h}/.."
mkdir -p .direct
cp -R .java-a/{jdk,revision,lib,com} .direct/
"$(cat .direct/jdk)/bin/javac" --release 21 -cp '.direct:.direct/lib/*' -d .direct direct/*.java
