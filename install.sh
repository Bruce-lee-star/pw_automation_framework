#!/usr/bin/env sh
# Build the framework and install its runtime into $PW_HOME/lib (default ~/.pw/lib).
# pw, pw.cmd and the IDE bridge scripts all read their classpath from that directory,
# so the runtime never lives in target/.
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PW_HOME=${PW_HOME:-$HOME/.pw}
LIB="$PW_HOME/lib"
cd "$ROOT"
mvn -o -am clean install -DskipTests \
    -Dcve.gate.skip=true -Dcheckstyle.skip=true -Dspotbugs.skip=true
mkdir -p "$LIB"
cp "$ROOT"/pw-cli/target/lib/*.jar "$LIB"/
cp "$ROOT"/pw-cli/target/pw-cli-*.jar "$LIB"/
echo "[pw] runtime installed: $LIB"
