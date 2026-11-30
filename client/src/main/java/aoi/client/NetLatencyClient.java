package aoi.client;

import aoi.common.Protocol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.ToDoubleFunction;

/**
 * Headless PLAYER that measures REAL latency to a server, on the same LAN or across the internet.
 * Only the player port is needed (no spectator port), so it works through a single forwarded TCP port.
 *
 * <p>It opts in to PING/PONG (RTT + NTP-style clock offset) and REVEAL (server stamps the moment it decided to stop
 * withholding an entity and the moment it sent it), wanders so its visible set keeps changing, and reports per
 * reveal: server decision -> send, network one-way (offset-corrected and RTT/2), total withheld -> on-client, and how
 * far the entity moved in that time (peek disadvantage). See {@link NetLatencyMeter} for the formulas.
 *
 * <p>Usage: NetLatencyClient --host IP [--port 7777] [--seconds 30] [--label run] [--out-dir bench]
 *                            [--ping-ms 100] [--warmup-s 2] [--still] [--sim-delay-ms 0]
 * --sim-delay-ms N is SIMULATED latency for experiments (N ms added in each direction on this client). It is off
 * by default and every output line carries sim_delay_ms so simulated runs cannot be mistaken for real ones.
 *
 * <p>Output (appended, header written once):
 *   OUT/net-latency-summary.csv  label,host,sim_delay_ms,metric,count,min,mean,p50,p95,max
 *   OUT/net-reveals.csv          one row per withheld->sent reveal
 */
public final class NetLatencyClient {
    private static String opt(String[] args, String key, String def) {
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals(key) && i + 1 < args.length) {
                return args[i + 1];
            }
            if (args[i].startsWith(key + "=")) {
                return args[i].substring(key.length() + 1);
            }
        }
        return def;
    }

    private static boolean flag(String[] args, String key) {
        for (String a : args) {
            if (a.equals(key)) {
                return true;
            }
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.US);
        String host = opt(args, "--host", null);
        if (host == null) {
            System.err.println("usage: NetLatencyClient --host <server ip> [--port 7777] [--seconds 30] [--label run]"
                    + " [--out-dir bench] [--ping-ms 100] [--warmup-s 2] [--still] [--sim-delay-ms 0]");
            System.exit(2);
        }
        int port = Integer.parseInt(opt(args, "--port", String.valueOf(Protocol.DEFAULT_PORT)));
        double seconds = Double.parseDouble(opt(args, "--seconds", "30"));
        String label = opt(args, "--label", "run");
        Path outDir = Path.of(opt(args, "--out-dir", "bench"));
        long pingMs = Long.parseLong(opt(args, "--ping-ms", "100"));
        double warmup = Double.parseDouble(opt(args, "--warmup-s", "2"));
        long simDelay = Long.parseLong(opt(args, "--sim-delay-ms", "0"));
        boolean still = flag(args, "--still");

        NetLatencyMeter meter = new NetLatencyMeter();
        int snapshots;
        try (Connection c = new Connection(host, port)) {
            int[] snapCount = {0};
            c.setSimulatedDelayMs(simDelay);
            c.setNetListener(meter);
            System.out.println("connected to " + host + ":" + port + " as player " + c.clientId + "  radius=" + c.radius
                    + (simDelay > 0 ? "  SIMULATED extra delay " + simDelay + " ms each way" : "  real network only"));
            Thread reader = new Thread(() -> c.readLoop(s -> snapCount[0]++), "net-reader");
            reader.setDaemon(true);
            reader.start();
            c.requestReveals();
            c.startPinging(pingMs);

            Random rnd = new Random(1);
            long start = System.nanoTime();
            long warmEnd = start + (long) (warmup * 1e9);
            long end = warmEnd + (long) (seconds * 1e9);
            boolean warm = warmup <= 0;
            float dx = 0;
            float dy = 0;
            int step = 0;
            while (System.nanoTime() < end && reader.isAlive()) {
                if (!warm && System.nanoTime() >= warmEnd) {
                    meter.resetSamples();
                    warm = true;
                }
                if (!still) {
                    if (step++ % 10 == 0) {
                        dx = rnd.nextFloat() * 2 - 1;
                        dy = rnd.nextFloat() * 2 - 1;
                    }
                    try {
                        c.sendInput(dx, dy);
                    } catch (IOException e) {
                        break;
                    }
                }
                Thread.sleep(100);
            }
            meter.setRecording(false);
            snapshots = snapCount[0];
            if (!reader.isAlive()) {
                System.out.println("WARNING: server closed the connection early");
            }
        }

        report(meter, host + ":" + port, label, simDelay, snapshots, outDir);
        System.exit(0);
    }

    private static void report(NetLatencyMeter m, String host, String label, long sim, int snapshots, Path outDir)
            throws IOException {
        List<NetLatencyMeter.RevealSample> rs = m.reveals();
        System.out.printf("snapshots=%d pongs=%d reveals(withheld->sent)=%d preknown(became visible, already held)=%d"
                + " skipped(no clock yet)=%d%n", snapshots, m.pongs(), rs.size(), m.preknown(), m.skipped());
        System.out.printf("clock offset estimate (server - client) = %.3f ms%n", m.offsetMs());

        String[][] metrics = {
            {"rtt_ms"},
            {"decision_to_send_ms"}, {"oneway_offset_ms"}, {"oneway_rtt2_ms"},
            {"total_offset_ms"}, {"total_rtt2_ms"}, {"peek_units"}, {"entity_speed"},
        };
        List<ToDoubleFunction<NetLatencyMeter.RevealSample>> fns = List.of(
                NetLatencyMeter.RevealSample::decisionToSendMs, NetLatencyMeter.RevealSample::oneWayOffsetMs,
                NetLatencyMeter.RevealSample::oneWayRtt2Ms, NetLatencyMeter.RevealSample::totalOffsetMs,
                NetLatencyMeter.RevealSample::totalRtt2Ms, NetLatencyMeter.RevealSample::peekUnits,
                NetLatencyMeter.RevealSample::speed);

        StringBuilder sum = new StringBuilder();
        System.out.printf("%-22s %6s %9s %9s %9s %9s %9s%n", "metric", "count", "min", "mean", "p50", "p95", "max");
        for (int i = 0; i < metrics.length; i++) {
            NetLatencyMeter.Stats s = i == 0 ? m.rttStats() : m.stats(fns.get(i - 1));
            String name = metrics[i][0];
            System.out.printf("%-22s %6d %9.3f %9.3f %9.3f %9.3f %9.3f%n", name, s.count(), s.min(), s.mean(), s.p50(),
                    s.p95(), s.max());
            sum.append(String.format("%s,%s,%d,%s,%d,%.3f,%.3f,%.3f,%.3f,%.3f%n", label, host, sim, name, s.count(),
                    s.min(), s.mean(), s.p50(), s.p95(), s.max()));
        }
        sum.append(String.format("%s,%s,%d,%s,%d,,,,,%n", label, host, sim, "preknown_count", m.preknown()));
        sum.append(String.format("%s,%s,%d,%s,1,%.3f,%.3f,%.3f,%.3f,%.3f%n", label, host, sim, "clock_offset_ms",
                m.offsetMs(), m.offsetMs(), m.offsetMs(), m.offsetMs(), m.offsetMs()));

        StringBuilder raw = new StringBuilder();
        for (NetLatencyMeter.RevealSample s : rs) {
            raw.append(String.format("%s,%d,%d,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f%n", label, sim, s.tick(), s.id(),
                    s.decisionToSendMs(), s.oneWayOffsetMs(), s.oneWayRtt2Ms(), s.totalOffsetMs(), s.totalRtt2Ms(),
                    s.speed(), s.peekUnits(), s.distance()));
        }
        Files.createDirectories(outDir);
        Path sumPath = outDir.resolve("net-latency-summary.csv");
        Path rawPath = outDir.resolve("net-reveals.csv");
        append(sumPath, "label,host,sim_delay_ms,metric,count,min,mean,p50,p95,max", sum.toString());
        append(rawPath, "label,sim_delay_ms,tick,entity,decision_to_send_ms,oneway_offset_ms,oneway_rtt2_ms,"
                + "total_offset_ms,total_rtt2_ms,entity_speed,peek_units,distance", raw.toString());
        System.out.println("wrote " + sumPath.toAbsolutePath() + " and " + rawPath.toAbsolutePath());
    }

    private static void append(Path p, String header, String body) throws IOException {
        boolean fresh = !Files.exists(p) || Files.size(p) == 0;
        Files.writeString(p, (fresh ? header + "\n" : "") + body, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
    }
}
