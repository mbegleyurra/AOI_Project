#!/bin/sh
# Headless player that measures REAL latency to a host started with run-host.sh (same LAN or over the internet).
# Usage: ./run-player.sh <host-ip> [port=7777] [seconds=30] [label=<host>-real]
# Env:   SIM_DELAY_MS=N   add N ms SIMULATED latency each way (default 0 = real network only; recorded in the CSV)
#        PLAYER_ARGS=""   extra NetLatencyClient args, e.g. "--still --ping-ms 50 --warmup-s 3"
#        BUILD=0          skip the Maven build (classes already built)
# Output: bench/net-latency-summary.csv (stats per metric) and bench/net-reveals.csv (one row per reveal).

ROOT=$(cd "$(dirname "$0")" && pwd) || exit 1
cd "$ROOT" || exit 1

HOST=${1:?usage: run-player.sh <host-ip> [port=7777] [seconds=30] [label]}
PORT=${2:-7777}
SECS=${3:-30}
LABEL=${4:-$HOST-real}
SIM=${SIM_DELAY_MS:-0}

[ -f /home/kali/tools/env.sh ] && . /home/kali/tools/env.sh
command -v java >/dev/null 2>&1 || { echo "java not found on PATH" >&2; exit 1; }
if [ ! -f client/target/classes/aoi/client/NetLatencyClient.class ] || [ "${BUILD:-1}" = 1 ]; then
  command -v mvn >/dev/null 2>&1 || { echo "mvn not found on PATH" >&2; exit 1; }
  echo "== building"
  mvn -q -DskipTests install || { echo "build failed" >&2; exit 1; }
fi

mkdir -p bench
# shellcheck disable=SC2086
exec java -cp "client/target/classes:common/target/classes" aoi.client.NetLatencyClient --host "$HOST" --port "$PORT" \
  --seconds "$SECS" --label "$LABEL" --out-dir bench --sim-delay-ms "$SIM" ${PLAYER_ARGS:-}
