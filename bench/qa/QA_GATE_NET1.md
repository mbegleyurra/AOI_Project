# QA GATE NET1 — real-latency work (MASTER CHIEF)

**Verdict: PASS** (with 2 repo-hygiene defects, none blocking the latency work)

Date: 2026-11-29 · Gate: RAT (engineer-4) · Host IP: 10.0.2.15 (eth0) · Nothing committed.

## Checks

| # | Requirement | Result | Evidence |
|---|---|---|---|
| 1 | Host/player connect by IP:port via scripts | PASS | `BUILD=0 ./run-host.sh <algo> 7777` printed `Server listening on 0.0.0.0:7777` and `players connect with: --host 10.0.2.15 --port 7777`; `./run-player.sh 10.0.2.15 7777 12` connected in all 5 runs (exit 0). `.cmd` versions reviewed: same args, classpath and defaults; uses `mvnw-local.cmd`; not executed (no Windows host). |
| 2 | RTT from real ping, not a constant | PASS | `Connection.startPinging` sends PING t0; the server replies with PONG(t0, t1, t2) (`GameServer.java:407-411`); `NetLatencyMeter.onPong` computes rtt = (t3-t0)-(t2-t1). Measured 120 pongs per run, p50 0.43–0.50 ms. No RTT constant remains in `client/src/main` (grep for `100.0`/`RTT_MS` finds nothing). |
| 3 | withheld -> on client is server-stamped | PASS (distance, ray) / N/A (all) | `GameServer.java:432` stamps `decisionMicros` per tick; `:444` writes REVEAL(tick, decision, send). Client: total = recv - (decision - offset). **all mode never withholds**, so it produced 0 WITHHELD reveals (120 PREKNOWN): there is no reveal latency to measure there, by design. |
| 4 | Fake delay opt-in, off by default; no hard-coded 100 ms | PASS | `--sim-delay-ms` defaults to "0" (`NetLatencyClient.java:69`); `SIM_DELAY_MS` defaults to 0 in both scripts; the view's `simDelayMs` defaults to 0 (`LatencyViewApp.java:62`). Output is labelled `real network only` / `SIMULATED`, and every CSV row carries `sim_delay_ms`. The only remaining `100` values are the ping interval (`LatencyViewApp.java:80`, `--ping-ms 100`) and UI sleeps, not latency. |
| 5 | +50 ms opt-in raises RTT by ~100 ms and reveal by ~50 ms | PASS | See the table below. |
| 6 | `mvn test` | PASS | server 142/142 and client 22/22 = **164 tests, 0 failures, 0 errors**. |

## Live LAN results (12 s per run, 300 bots, r=150, via the scripts, host 10.0.2.15)

| run | RTT p50 / p95 | decision->send p50 | one-way p50 / p95 | withheld->on client p50 / p95 | reveals |
|---|---|---|---|---|---|
| all, sim 0 | 0.50 / 1.49 | – | – | – (nothing withheld) | 0 |
| distance, sim 0 | 0.43 / 0.96 | 0.026 | 0.29 / 0.73 | **0.33 / 0.89** | 134 |
| ray, sim 0 | 0.46 / 1.03 | 0.026 | 0.39 / 0.83 | **0.45 / 1.03** | 119 |
| distance, sim 50 | 102.35 / 106.79 | 0.027 | 50.51 / 51.01 | **50.55 / 51.11** | 123 |
| ray, sim 50 | 102.40 / 106.74 | 0.025 | 50.51 / 52.44 | **50.56 / 52.60** | 124 |

Deltas (sim50 minus sim0): RTT +101.9 ms; reveal +50.2 ms (distance) and +50.1 ms (ray). This matches 50 ms each way.

These match the lead's reported numbers to within run-to-run noise.

## Why "+50 ms on top of the ray" appears

The 50 ms is **not** caused by ray visibility. It is the opt-in `SIM_DELAY_MS=50` (or `--sim-delay-ms 50`) experiment that stands in for a distant player, because `tc netem` is unavailable. It adds 50 ms in each direction:
- outbound PING/INPUT are queued 50 ms (`Connection.sendLater`);
- inbound receive times are stamped +50 ms (`Connection.java:155-156`, `receivedNow()`).

So RTT rises by about 100 ms and the one-way reveal by about 50 ms. The ray cost itself is about 0.1 ms over distance, and the server decision->send time is about 0.03 ms.

Note: the inbound half is bookkeeping only. Messages are not actually held, they are just time-stamped as if they arrived 50 ms later. That is fine for latency numbers. It does not reproduce real queuing or ordering effects such as head-of-line blocking or snapshot pacing. Use real WAN or netem for those.

## Defects

1. **D1 (hygiene, low): vim swap file staged in git.** `client/src/main/java/aoi/client/.LatencyViewApp.java.swp` (index entry 25 of `git ls-files`).
   Repro: `git ls-files | grep .swp`. Fix: `git rm --cached` it and add `*.swp` to `.gitignore`.
2. **D2 (hygiene, low): build output staged.** 42 `*/target/classes/*.class` files are in the index (e.g. `client/target/classes/aoi/client/ClientApp.class`).
   Repro: `git ls-files | grep -c target/classes` gives 42. Fix: `git rm -r --cached '*/target'` and ignore `target/`.
3. **N1 (note, not a defect): `all` mode reports no withheld->on-client metric**, because it never withholds. If a number is wanted for `all`, measure spawn->on-client instead.

## Not verified
- The `.cmd` scripts were reviewed, not run (no Windows machine).
- Internet/WAN path: only LAN (same host over eth0) was tested, so real-network RTT here is loopback-like (<1 ms).

## Hygiene of this gate
Ran from `/tmp/qanet/run.sh`. `bench/net-latency-summary.csv` and `bench/net-reveals.csv` were backed up before the runs and restored after (0 qa rows remain). All host processes were stopped (`pgrep` gives none). Temporary files were removed.
