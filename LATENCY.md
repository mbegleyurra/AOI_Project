# Latency comparison: client knows everyone vs. server tells the client

## What is measured
A probe client (`aoi.client.LatencyProbe`) connects as one player plus the spectator port.
The spectator port reports which entities the server considers visible to that player, tick by tick (ground truth).

- `new_entity_delay_ms`: time the player connection first delivered an entity minus the time the spectator first
  reported it visible to the player. An entity the player already held counts as 0 (counted as "preknown").
- `new_entity_delay_ticks`: the same delay in server ticks (not affected by network jitter).
- `snapshot_skew_ms`: player receipt of tick T minus spectator receipt of tick T.
- `snapshot_interval_ms`: time between player snapshots.
- `snapshot_latency_ms`: client receive time minus the server's per-tick TIMESTAMP message (opt-in, byte 10 request,
  byte 11 reply, sent just before each SNAPSHOT). Valid only when client and server share a clock (same machine).
  Count 0 and NaN if the server sends no timestamps; NaN differences are left blank in the table.

Probe CSV columns: `label,metric,count,mean,median,p95,max` (ms, except `_ticks`).

Modes (same bots, seed, radius, probe duration):
- `all` (`--algo=all`): baseline. The server sends every entity to every client, so the client already knows where
  everyone is. New-entity delay should be about 0.
- `distance` (`--algo=distance`): AOI. The client learns of an entity only when the server sends it.
- `ray` (`--algo=ray`): AOI with line of sight.

The difference column is `<mode> minus all`. Positive means slower than baseline: the extra latency from
not knowing about other players until the server tells you.

## How to run
```
. /home/kali/tools/env.sh
cd /home/kali/Documents/AOI_Project
./run-latency-compare.sh [seconds=20] [bots=300] [radius=150] [seed=42] [port=7777]
```
Optional env: `MODES="all distance"` to pick modes (first is the baseline); `PROBE_ARGS="--still"` to keep the
player stationary. On Windows use `run-latency-compare.cmd` (needs `sh`, e.g. Git for Windows).

The script builds with `mvn -q -DskipTests install`, starts the server per mode, runs the probe, and always stops
the server on exit. Outputs: `bench/latency-compare.csv` (table), `bench/latency-raw.csv` (probe rows),
`bench/logs/` (server and probe logs).

## Reading the numbers
- mean / median: typical delay. p95 / max: tail. Compare the same metric and stat across columns.
- `new_entity_delay_*` is the headline number. Baseline near 0 and AOI above 0 means the AOI delay is real.
- `snapshot_skew_ms` is a sanity check on the measurement itself; if it is large, treat small delays as noise.
- Run to run variance exists (the probe random-walks). Use longer runs (`60`) or `--still` for steadier numbers.

## Limits
- Server is started as `java -cp common/target/classes:server/target/classes aoi.server.ServerMain <bots> <radius>
  <port> <seed> <port+1> --algo=<mode>`; the probe as `java -cp client/target/classes:common/target/classes
  aoi.client.LatencyProbe ...`. If a mode's server fails to start it is skipped; if `all` fails there is no baseline
  and the script exits 2.
- With `--algo=all` the radius argument only sets the drawn AOI circle; every entity is still sent.
- Nothing here has been compiled or run yet by the authors of the script; first run may reveal compile errors.
- The probe takes no seed argument; the server world is seeded identically, the probe walk is not.
- The table parser expects the probe CSV header to contain label/mode, metric/name, mean, median, p95, max columns.
  If it does not, the script exits 3 and the raw files remain.

## Real latency between two computers (LAN or internet)

The sections above use a simulated delay. This section measures the REAL time from "the server decides to stop
withholding an entity" to "the player's client has it", over a real network connection by IP and port.

### What is measured
The player (`aoi.client.NetLatencyClient`, or the `LatencyViewApp` window) connects to the main port only and opts in to
two protocol extensions (see `Protocol.java`, bytes 12-15; old clients and servers are unaffected):
- PING/PONG every 100 ms: four timestamps give `rtt_ms` and an NTP-style clock offset (server minus client), taken
  from the lowest-RTT exchange of the last 64.
- REVEAL, sent right before the snapshot that first contains a previously withheld entity: server decision time (the
  interest manager finished this tick) and server send time.

Per withheld -> sent reveal (`bench/net-reveals.csv`, one row each; stats in `bench/net-latency-summary.csv`):

| metric | meaning |
|---|---|
| `decision_to_send_ms` | server send - server decision (one clock, exact) |
| `oneway_offset_ms` | client receive - server send, corrected by the clock offset |
| `oneway_rtt2_ms` | median recent RTT / 2 (no clock sync needed; assumes a symmetric path) |
| `total_offset_ms` | withheld -> on client: client receive - server decision (offset-corrected). Headline number |
| `total_rtt2_ms` | `decision_to_send_ms + oneway_rtt2_ms`, cross-check of the above |
| `peek_units` | entity speed x `total_offset_ms`: how far it moved while the player could not know about it |
| `preknown_count` | entities that became visible (radius + line of sight) while the client already held them: 0 wait |

Client receive time is taken after the whole snapshot is read (the moment it could be drawn).

### Run it across two computers
Host (the server machine):
```
./run-host.sh ray 7777          # algo: all | distance | ray, then port; Windows: run-host.cmd ray 7777
```
It binds `0.0.0.0` and prints `players connect with: --host <ip> --port 7777` for each network interface.

Player (the other machine):
```
./run-player.sh <host-ip> 7777 30 my-label      # Windows: run-player.cmd <host-ip> 7777 30 my-label
./run-latency-view.sh <host-ip> 7777             # live window with the same numbers (also uses port 7778)
```
`run-player.sh` needs only TCP 7777. The view's left panel needs the spectator port (7777 + 1) too; without it the
right panel and all numbers still work.

Network notes:
- Same LAN: use the host's LAN address printed at start (e.g. `192.168.x.y`). Do not use `127.0.0.1`.
- Internet: on the host's router forward TCP 7777 (and 7778 for the view) to the host's LAN address, and give the
  player the router's public IP (e.g. from `curl ifconfig.me` on the host). Carrier-grade NAT (common on mobile and
  some ISPs) blocks inbound ports; then use a VPN overlay such as Tailscale/ZeroTier and its 100.x address instead.
- Firewall on the host: Linux `sudo ufw allow 7777:7778/tcp` (or the iptables/nft equivalent); Windows: allow
  inbound TCP 7777-7778 for `java.exe` in Windows Defender Firewall (the first-run prompt, tick "Private"/"Public").
- A VM with NAT networking (like this Kali box, `10.0.2.15`) is not reachable from other machines unless the
  hypervisor forwards the port or the VM uses bridged networking.
- Both machines need the same build (the protocol must match).

Simulation (only when asked for): `SIM_DELAY_MS=50 ./run-player.sh ...` adds 50 ms each way on the player and is
written to the `sim_delay_ms` column, so simulated rows can never be mistaken for real ones. `tc netem` on the
host's interface is the more realistic alternative (needs root). `LatencyProbe --net-delay-ms` and
`run-latency-compare.sh NET_DELAY_MS` are also simulations and default to 0.

### Measured on this machine (2026-11-29, host and player on one Kali VM via its LAN IP 10.0.2.15, 20 s each)
300 bots, radius 150, seed 42, 24 obstacles, wandering player. ms; peek in world units (bots move 40 units/s).

| run | reveals | preknown | RTT mean / p95 | total_offset mean / p95 / max | decision->send mean | peek mean / p95 |
|---|---|---|---|---|---|---|
| all, real | 0 | 127 | 0.895 / 2.332 | - (nothing withheld) | - | - |
| distance, real | 167 | 35 | 0.891 / 1.729 | 0.925 / 3.489 / 8.990 | 0.057 | 0.037 / 0.140 |
| ray, real | 140 | 0 | 0.729 / 1.948 | 0.529 / 1.163 / 2.557 | 0.040 | 0.021 / 0.047 |
| distance, SIMULATED 50 ms each way | 133 | 31 | 101.855 / 104.151 | 50.598 / 51.429 / 54.766 | 0.125 | 2.024 / 2.057 |
| ray, SIMULATED 50 ms each way | 141 | 0 | 102.363 / 105.598 | 50.630 / 51.208 / 54.119 | 0.044 | 2.025 / 2.048 |

Clock offset estimates were 0.007 to 0.115 ms (same machine, so the true offset is 0: a check on the method). With
the simulated 50 ms the RTT rose by ~100 ms and the withheld -> on-client time by ~50 ms, as it should.
Logs: `bench/logs/net-player-*.log`, `bench/logs/net-host-*.log`. Screenshot: `bench/shots/latency-view-real.png`.

### Limits of the real measurement
- Tick quantization is not in these numbers: an entity that comes into view between two ticks waits up to one tick
  (50 ms at 20 Hz) before the server decides. That wait is the same for every mode that withholds, and is not
  observable from the timestamps; it adds up to 50 ms (mean ~25 ms) to the true peek disadvantage.
- The offset-corrected one-way time is only as good as path symmetry: its error is at most half the difference
  between the upload and download delays. `oneway_rtt2_ms` has the same assumption. On one machine both are exact.
- `peek_units` uses the entity's own speed, not its speed relative to the moving player.
- One player and one host per run; jitter from other traffic on a real internet path will show up in p95/max.
