package aoi.client;

import aoi.common.Protocol;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Real network latency bookkeeping for one player connection (no UI, thread-safe).
 *
 * <p>Clock sync (NTP-style) from PING/PONG: for t0 client send, t1 server receive, t2 server send, t3 client
 * receive, rtt = (t3 - t0) - (t2 - t1) and offset = ((t1 - t0) + (t2 - t3)) / 2 is "server clock minus client
 * clock". The offset estimate is the offset of the lowest-RTT sample among the last {@link #OFFSET_WINDOW} (the
 * least queued exchange is the most symmetric one). Its error is at most half the path asymmetry.
 *
 * <p>For every REVEAL record of kind WITHHELD (the server had withheld the entity and now sends it):
 * <ul>
 *   <li>decision_to_send_ms = server send - server decision (server clock only, exact)</li>
 *   <li>oneway_offset_ms    = client receive - (server send - offset)  (needs the offset estimate)</li>
 *   <li>oneway_rtt2_ms      = median recent RTT / 2  (needs no clock sync, assumes a symmetric path)</li>
 *   <li>total_offset_ms     = client receive - (server decision - offset): withheld -> on client</li>
 *   <li>total_rtt2_ms       = decision_to_send_ms + oneway_rtt2_ms</li>
 *   <li>peek_units          = entity speed * total_offset_ms: how far it moved while the client did not know</li>
 * </ul>
 * Kind PREKNOWN records (became visible while the client already held the entity) are counted with 0 latency.
 * Reveals that arrive before the first PONG are counted as skipped (no clock estimate yet).
 */
public final class NetLatencyMeter implements Connection.NetListener {
    public static final int OFFSET_WINDOW = 64;
    private static final int RTT_WINDOW = 16;

    /** One measured reveal of a withheld entity. Times in ms, distances in world units. */
    public record RevealSample(int tick, int id, double decisionToSendMs, double oneWayOffsetMs, double oneWayRtt2Ms,
                               double totalOffsetMs, double totalRtt2Ms, double speed, double peekUnits,
                               double distance, long receivedMicros) {
    }

    /** Summary statistics over a list of values. */
    public record Stats(int count, double min, double mean, double p50, double p95, double max) {
        public static Stats of(List<Double> values) {
            if (values.isEmpty()) {
                return new Stats(0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
            }
            List<Double> s = new ArrayList<>(values);
            Collections.sort(s);
            double sum = 0;
            for (double v : s) {
                sum += v;
            }
            return new Stats(s.size(), s.get(0), sum / s.size(), pct(s, 0.50), pct(s, 0.95), s.get(s.size() - 1));
        }

        private static double pct(List<Double> sorted, double p) {
            int i = (int) Math.ceil(p * sorted.size()) - 1;
            return sorted.get(Math.max(0, Math.min(sorted.size() - 1, i)));
        }
    }

    private final List<Double> rttAll = new ArrayList<>();
    private final ArrayDeque<double[]> window = new ArrayDeque<>();
    private final ArrayDeque<Double> recentRtt = new ArrayDeque<>();
    private final List<RevealSample> reveals = new ArrayList<>();
    private int preknown;
    private int skipped;
    private boolean recording = true;

    /** Discards everything recorded so far (warm-up) and keeps the clock estimate. */
    public synchronized void resetSamples() {
        reveals.clear();
        rttAll.clear();
        preknown = 0;
        skipped = 0;
    }

    public synchronized void setRecording(boolean on) {
        recording = on;
    }

    @Override
    public synchronized void onPong(long t0, long t1, long t2, long t3) {
        double rtt = ((t3 - t0) - (t2 - t1)) / 1000.0;
        double offset = ((t1 - t0) + (t2 - t3)) / 2000.0;
        window.addLast(new double[] {rtt, offset});
        while (window.size() > OFFSET_WINDOW) {
            window.pollFirst();
        }
        recentRtt.addLast(rtt);
        while (recentRtt.size() > RTT_WINDOW) {
            recentRtt.pollFirst();
        }
        if (recording) {
            rttAll.add(rtt);
        }
    }

    @Override
    public synchronized void onReveal(Protocol.Reveal r, long receivedMicros) {
        if (!recording) {
            return;
        }
        for (Protocol.RevealRecord rec : r.records()) {
            if (rec.kind() == Protocol.REVEAL_PREKNOWN) {
                preknown++;
                continue;
            }
            if (window.isEmpty()) {
                skipped++;
                continue;
            }
            reveals.add(sample(r, rec, receivedMicros, offsetMs(), medianRecentRttMs()));
        }
    }

    /** Pure computation of one sample; offsetMs = server clock minus client clock. */
    public static RevealSample sample(Protocol.Reveal r, Protocol.RevealRecord rec, long receivedMicros,
                                      double offsetMs, double rttMs) {
        double offsetUs = offsetMs * 1000.0;
        double decisionToSend = (r.sendMicros() - r.decisionMicros()) / 1000.0;
        double oneWayOffset = (receivedMicros - (r.sendMicros() - offsetUs)) / 1000.0;
        double total = (receivedMicros - (r.decisionMicros() - offsetUs)) / 1000.0;
        double rtt2 = rttMs / 2.0;
        double speed = Math.hypot(rec.vx(), rec.vy());
        return new RevealSample(r.tick(), rec.id(), decisionToSend, oneWayOffset, rtt2, total, decisionToSend + rtt2,
                speed, speed * total / 1000.0, rec.distance(), receivedMicros);
    }

    /** Current clock offset estimate (server minus client), ms; NaN before the first PONG. */
    public synchronized double offsetMs() {
        double bestRtt = Double.MAX_VALUE;
        double best = Double.NaN;
        for (double[] s : window) {
            if (s[0] < bestRtt) {
                bestRtt = s[0];
                best = s[1];
            }
        }
        return best;
    }

    public synchronized double medianRecentRttMs() {
        if (recentRtt.isEmpty()) {
            return Double.NaN;
        }
        return Stats.of(new ArrayList<>(recentRtt)).p50();
    }

    public synchronized Stats rttStats() {
        return Stats.of(rttAll);
    }

    public synchronized List<RevealSample> reveals() {
        return new ArrayList<>(reveals);
    }

    public synchronized int preknown() {
        return preknown;
    }

    public synchronized int skipped() {
        return skipped;
    }

    public synchronized int pongs() {
        return rttAll.size();
    }

    /** Stats of one reveal field, e.g. stats(RevealSample::totalOffsetMs). */
    public synchronized Stats stats(java.util.function.ToDoubleFunction<RevealSample> f) {
        List<Double> v = new ArrayList<>(reveals.size());
        for (RevealSample s : reveals) {
            v.add(f.applyAsDouble(s));
        }
        return Stats.of(v);
    }

    /** Last n samples of one field (for live charts). */
    public synchronized List<Double> recent(java.util.function.ToDoubleFunction<RevealSample> f, int n) {
        List<Double> v = new ArrayList<>();
        for (int i = Math.max(0, reveals.size() - n); i < reveals.size(); i++) {
            v.add(f.applyAsDouble(reveals.get(i)));
        }
        return v;
    }
}
