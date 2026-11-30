#!/bin/sh
# Live REAL-latency view. The window connects as a player (any machine), measures RTT, clock offset and the
# server-decision -> on-client time of every withheld entity, and shows them on screen.
#   LEFT  = what the server decided to send to this player (spectator port feed)
#   RIGHT = what this client has actually received
#
# Usage:
#   ./run-latency-view.sh <host> [port=7777] [simDelayMs=0]
#       connect to a server that is already running (e.g. started with run-host.sh on another computer)
#   ./run-latency-view.sh --local [algo=ray] [simDelayMs=0] [bots=300] [radius=150] [seed=42] [port=7777]
#       start a server here too, then connect to it through this machine's LAN address
# simDelayMs > 0 adds SIMULATED latency (each way) and is labeled as such on screen. Default 0 = real network only.
# Needs a display (DISPLAY set) and java + mvn (sources /home/kali/tools/env.sh when present).

ROOT=$(cd "$(dirname "$0")" && pwd) || exit 1
cd "$ROOT" || exit 1

[ -f /home/kali/tools/env.sh ] && . /home/kali/tools/env.sh
command -v java >/dev/null 2>&1 || { echo "java not found on PATH" >&2; exit 1; }
command -v mvn  >/dev/null 2>&1 || { echo "mvn not found on PATH" >&2; exit 1; }

SERVER_PID=""
trap '[ -n "$SERVER_PID" ] && kill "$SERVER_PID" 2>/dev/null' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

echo "== building"
mvn -q -DskipTests install || { echo "build failed" >&2; exit 1; }

if [ "${1:-}" = "--local" ]; then
  ALGO=${2:-ray}; DELAY=${3:-0}; BOTS=${4:-300}; RADIUS=${5:-150}; SEED=${6:-42}; PORT=${7:-7777}
  mkdir -p bench/logs
  java -cp "common/target/classes:server/target/classes" aoi.server.ServerMain "$BOTS" "$RADIUS" "$PORT" "$SEED" \
    "--algo=$ALGO" >bench/logs/server-view.log 2>&1 &
  SERVER_PID=$!
  sleep 2
  kill -0 "$SERVER_PID" 2>/dev/null || { echo "server died, see bench/logs/server-view.log" >&2; exit 1; }
  HOST=$(hostname -I 2>/dev/null | awk '{print $1}')
  [ -n "$HOST" ] || HOST=127.0.0.1
else
  HOST=${1:?usage: run-latency-view.sh <host> [port] [simDelayMs]   or   run-latency-view.sh --local [algo] ...}
  PORT=${2:-7777}; DELAY=${3:-0}
fi

echo "== opening the latency view on $HOST:$PORT (close the window to stop)"
mvn -q -pl client javafx:run@latencyview -Djavafx.args="$HOST $PORT $DELAY"
