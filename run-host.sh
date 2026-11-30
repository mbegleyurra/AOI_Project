#!/bin/sh
# Starts the AOI server so players on OTHER computers can connect (binds 0.0.0.0) and prints the addresses to use.
# Usage: ./run-host.sh [algo=distance|ray|all] [port=7777] [bots=300] [radius=150] [seed=42]
# Spectator/view port is port+1 (only needed by run-latency-view.sh; run-player.sh needs just the main port).
# Internet: forward TCP <port> (and <port+1> for the view) on your router to this machine; allow it in the firewall.

ROOT=$(cd "$(dirname "$0")" && pwd) || exit 1
cd "$ROOT" || exit 1

ALGO=${1:-distance}
PORT=${2:-7777}
BOTS=${3:-300}
RADIUS=${4:-150}
SEED=${5:-42}

[ -f /home/kali/tools/env.sh ] && . /home/kali/tools/env.sh
command -v java >/dev/null 2>&1 || { echo "java not found on PATH" >&2; exit 1; }
if [ ! -f server/target/classes/aoi/server/ServerMain.class ] || [ "${BUILD:-1}" = 1 ]; then
  command -v mvn >/dev/null 2>&1 || { echo "mvn not found on PATH" >&2; exit 1; }
  echo "== building"
  mvn -q -DskipTests install || { echo "build failed" >&2; exit 1; }
fi

echo "== host: --algo=$ALGO port $PORT (spectator $((PORT + 1))), Ctrl+C to stop"
exec java -cp "common/target/classes:server/target/classes" aoi.server.ServerMain "$BOTS" "$RADIUS" "$PORT" "$SEED" \
  "--algo=$ALGO" --bind 0.0.0.0
