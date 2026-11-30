package aoi.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import aoi.common.Protocol;
import java.util.List;
import org.junit.jupiter.api.Test;

class NetLatencyMeterTest {

    /** Server clock = client clock + 5000 ms, 20 ms each way, 1 ms server processing. */
    private static void pong(NetLatencyMeter m, long clientSend, long oneWayUs, long serverAheadUs) {
        long t1 = clientSend + oneWayUs + serverAheadUs;
        long t2 = t1 + 1_000;
        long t3 = t2 - serverAheadUs + oneWayUs;
        m.onPong(clientSend, t1, t2, t3);
    }

    @Test
    void offsetAndRttFromSymmetricPath() {
        NetLatencyMeter m = new NetLatencyMeter();
        pong(m, 1_000_000, 20_000, 5_000_000_000L);
        assertEquals(40.0, m.rttStats().mean(), 1e-9);
        assertEquals(5_000_000.0, m.offsetMs(), 1e-9);
    }

    @Test
    void offsetComesFromLowestRttSample() {
        NetLatencyMeter m = new NetLatencyMeter();
        // A queued exchange: reply delayed 30 ms on the way back only (asymmetric), RTT 70.
        m.onPong(0, 20_000, 21_000, 71_000);
        pong(m, 100_000, 20_000, 0);
        assertEquals(0.0, m.offsetMs(), 1e-9, "the 40 ms sample must win over the 70 ms one");
        assertEquals(NetLatencyMeter.Stats.of(List.of(40.0, 70.0)), m.rttStats());
    }

    @Test
    void revealSampleMath() {
        // Server is 1000 ms ahead. Decision at server 10_000_000, send 2 ms later, client receives 25 ms after send.
        Protocol.Reveal r = new Protocol.Reveal(3, 10_000_000L, 10_002_000L, new Protocol.RevealRecord[0]);
        Protocol.RevealRecord rec = new Protocol.RevealRecord(8, Protocol.REVEAL_WITHHELD, 0, 0, 30f, 40f, 90f);
        long recvClient = 10_002_000L - 1_000_000L + 25_000L;
        NetLatencyMeter.RevealSample s = NetLatencyMeter.sample(r, rec, recvClient, 1000.0, 48.0);
        assertEquals(2.0, s.decisionToSendMs(), 1e-9);
        assertEquals(25.0, s.oneWayOffsetMs(), 1e-9);
        assertEquals(27.0, s.totalOffsetMs(), 1e-9);
        assertEquals(24.0, s.oneWayRtt2Ms(), 1e-9);
        assertEquals(26.0, s.totalRtt2Ms(), 1e-9);
        assertEquals(50.0, s.speed(), 1e-9);
        assertEquals(1.35, s.peekUnits(), 1e-9, "50 units/s for 27 ms");
    }

    @Test
    void preknownCountedAndEarlyRevealsSkipped() {
        NetLatencyMeter m = new NetLatencyMeter();
        Protocol.Reveal r = new Protocol.Reveal(1, 0, 0, new Protocol.RevealRecord[] {
            new Protocol.RevealRecord(1, Protocol.REVEAL_WITHHELD, 0, 0, 0, 0, 0),
            new Protocol.RevealRecord(2, Protocol.REVEAL_PREKNOWN, 0, 0, 0, 0, 0)});
        m.onReveal(r, 100);
        assertEquals(1, m.skipped());
        assertEquals(1, m.preknown());
        pong(m, 0, 10_000, 0);
        m.onReveal(r, 10_000);
        assertEquals(1, m.reveals().size());
        assertTrue(m.reveals().get(0).totalOffsetMs() > 0);
    }

    @Test
    void statsPercentiles() {
        NetLatencyMeter.Stats s = NetLatencyMeter.Stats.of(List.of(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0));
        assertEquals(1.0, s.min());
        assertEquals(5.5, s.mean(), 1e-9);
        assertEquals(5.0, s.p50());
        assertEquals(10.0, s.p95());
        assertEquals(10.0, s.max());
    }
}
