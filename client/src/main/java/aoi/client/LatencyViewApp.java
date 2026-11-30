package aoi.client;

import aoi.common.Protocol;
import javafx.animation.AnimationTimer;
import javafx.application.Application;
import javafx.scene.Scene;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.stage.Stage;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.List;
import java.util.Random;

/**
 * Live REAL-latency view. This window is itself a player: it connects to the server's player port like any game
 * client (works across the internet), opts in to PING/PONG and REVEAL, and shows what it has actually received.
 * LEFT  = the server's current decision for this player (spectator port feed): what the server has decided to send.
 * RIGHT = what this client has actually received over the network. Hollow yellow rings = entities the server already
 *         decided to send but that have not arrived yet.
 * Bottom = measured numbers from {@link NetLatencyMeter}: RTT, clock offset, and per reveal withheld -> on-client.
 * No delay is simulated unless simDelayMs > 0 is given (then it is labeled SIMULATED on screen).
 * Controls: SPACE toggles auto-wander, arrow keys steer (and stop the wander).
 * Args: [host=localhost] [port=7777] [simDelayMs=0] [spectatorPort=port+1]
 * The left panel needs the spectator port reachable; without it the right panel and the numbers still work.
 */
public final class LatencyViewApp extends Application {
    private static final double W = 1180;
    private static final double H = 780;
    private static final double PANEL = 540;
    private static final double LX = 30;
    private static final double RX = 610;
    private static final double PY = 70;
    private static final Color BG = Color.web("#10131a");
    private static final Color WALL = Color.web("#323c52");
    private static final Color KNOWN = Color.web("#ff5a5f");
    private static final Color MISSING = Color.web("#ffd24a");
    private static final Color GREEN = Color.web("#3ddc84");
    private static final int CHART_N = 120;

    private record Timed(long t, Connection.Snapshot s) { }

    private final Object lock = new Object();
    private final ArrayDeque<Timed> playerBuf = new ArrayDeque<>();
    private volatile SpectatorConnection.FullSnapshot latestTruth;
    private final NetLatencyMeter meter = new NetLatencyMeter();
    private long simDelayMs;
    private volatile boolean wander = true;
    private volatile float steerX;
    private volatile float steerY;

    @Override
    public void start(Stage stage) throws IOException {
        var params = getParameters().getRaw();
        String host = params.size() > 0 ? params.get(0) : "localhost";
        int port = params.size() > 1 ? Integer.parseInt(params.get(1)) : Protocol.DEFAULT_PORT;
        simDelayMs = params.size() > 2 ? Long.parseLong(params.get(2)) : 0;
        int sport = params.size() > 3 ? Integer.parseInt(params.get(3)) : port + 1;

        Connection conn = new Connection(host, port);
        conn.setSimulatedDelayMs(simDelayMs);
        conn.setNetListener(meter);
        Thread reader = new Thread(() -> conn.readLoop(s -> {
            long t = System.nanoTime();
            synchronized (lock) {
                playerBuf.addLast(new Timed(t, s));
                while (playerBuf.size() > 1 && t - playerBuf.peekFirst().t() > 3_000_000_000L) {
                    playerBuf.pollFirst();
                }
            }
        }), "player-reader");
        reader.setDaemon(true);
        reader.start();
        conn.requestReveals();
        conn.startPinging(100);

        SpectatorConnection spec = null;
        try {
            spec = new SpectatorConnection(host, sport);
            SpectatorConnection sc = spec;
            Thread sr = new Thread(() -> sc.readLoop(f -> latestTruth = f), "spectator-reader");
            sr.setDaemon(true);
            sr.start();
        } catch (IOException e) {
            System.out.println("spectator port " + sport + " not reachable (" + e.getMessage()
                    + "); left panel disabled, measurements unaffected");
        }

        Thread input = new Thread(() -> {
            Random rnd = new Random(1);
            float dx = 0;
            float dy = 0;
            int step = 0;
            try {
                while (true) {
                    if (wander) {
                        if (step++ % 10 == 0) {
                            dx = rnd.nextFloat() * 2 - 1;
                            dy = rnd.nextFloat() * 2 - 1;
                        }
                        conn.sendInput(dx, dy);
                    } else {
                        conn.sendInput(steerX, steerY);
                    }
                    Thread.sleep(100);
                }
            } catch (IOException | InterruptedException ignored) {
                // closed
            }
        }, "input");
        input.setDaemon(true);
        input.start();

        Canvas canvas = new Canvas(W, H);
        GraphicsContext g = canvas.getGraphicsContext2D();
        Scene scene = new Scene(new StackPane(canvas));
        scene.setOnKeyPressed(e -> {
            KeyCode k = e.getCode();
            if (k == KeyCode.SPACE) {
                wander = !wander;
                steerX = 0;
                steerY = 0;
            } else if (k == KeyCode.LEFT || k == KeyCode.RIGHT || k == KeyCode.UP || k == KeyCode.DOWN) {
                wander = false;
                steerX = k == KeyCode.LEFT ? -1 : k == KeyCode.RIGHT ? 1 : 0;
                steerY = k == KeyCode.UP ? -1 : k == KeyCode.DOWN ? 1 : 0;
            }
        });
        scene.setOnKeyReleased(e -> {
            if (!wander) {
                steerX = 0;
                steerY = 0;
            }
        });

        SpectatorConnection specFinal = spec;
        new AnimationTimer() {
            @Override
            public void handle(long now) {
                frame(g, conn, specFinal, now);
            }
        }.start();

        stage.setTitle("AOI REAL latency view: player " + conn.clientId + " connected to " + host + ":" + port
                + (simDelayMs > 0 ? "  (SIMULATED +" + simDelayMs + " ms each way)" : ""));
        stage.setScene(scene);
        stage.setOnCloseRequest(e -> {
            try {
                conn.close();
                if (specFinal != null) {
                    specFinal.close();
                }
            } catch (IOException ignored) {
                // closing
            }
        });
        stage.show();
    }

    /** Player snapshot to draw: the newest one, or with a simulated delay the newest at least that old. */
    private Connection.Snapshot shownSnapshot(long now) {
        synchronized (lock) {
            long target = now - simDelayMs * 1_000_000L;
            var it = playerBuf.descendingIterator();
            while (it.hasNext()) {
                Timed t = it.next();
                if (t.t() <= target) {
                    return t.s();
                }
            }
            return null;
        }
    }

    private void frame(GraphicsContext g, Connection conn, SpectatorConnection spec, long now) {
        g.setFill(BG);
        g.fillRect(0, 0, W, H);
        Connection.Snapshot mine = shownSnapshot(now);
        if (mine == null) {
            g.setFill(Color.WHITE);
            g.fillText("connected as player " + conn.clientId + ", waiting for snapshots...", 20, 30);
            return;
        }
        int self = conn.clientId;
        double px = Double.NaN;
        double py = Double.NaN;
        BitSet received = new BitSet();
        for (int i = 0; i < mine.ids().length; i++) {
            received.set(mine.ids()[i]);
            if (mine.ids()[i] == self) {
                px = mine.xs()[i];
                py = mine.ys()[i];
            }
        }

        // Server's current decision for this player, from the spectator feed.
        SpectatorConnection.FullSnapshot truth = latestTruth;
        BitSet decided = null;
        double tx = px;
        double ty = py;
        if (truth != null) {
            for (int k = 0; k < truth.playerIds().length; k++) {
                if (truth.playerIds()[k] == self) {
                    decided = new BitSet();
                    for (int id : truth.visible()[k]) {
                        decided.set(id);
                    }
                }
            }
            for (int i = 0; i < truth.ids().length; i++) {
                if (truth.ids()[i] == self) {
                    tx = truth.xs()[i];
                    ty = truth.ys()[i];
                }
            }
        }
        if (Double.isNaN(px)) {
            px = tx;
            py = ty;
        }
        if (Double.isNaN(px)) {
            px = conn.worldW / 2;
            py = conn.worldH / 2;
        }

        g.setFill(Color.WHITE);
        g.fillText("AOI real latency: server decision (left) vs what this client has received (right)      player "
                + self + "   tick " + mine.tick() + (truth != null ? "   server tick " + truth.tick() : ""), 30, 24);
        g.setFill(Color.web("#9aa3b5"));
        g.fillText("SPACE auto-wander " + (wander ? "ON" : "OFF") + "   arrows steer"
                + (simDelayMs > 0 ? "      SIMULATED extra delay: " + simDelayMs + " ms each way" : "      no simulated delay"),
                30, 44);

        float[] rects = conn.rects();
        double radius = conn.radius;
        if (truth != null && decided != null) {
            drawPanel(g, LX, tx, ty, radius, rects, truth.ids(), truth.xs(), truth.ys(), decided, null, null, self,
                    "SERVER DECIDED TO SEND (spectator feed, now)");
        } else {
            g.setFill(Color.web("#9aa3b5"));
            g.fillText(spec == null ? "spectator port not reachable: left panel disabled"
                    : "waiting for the spectator feed...", LX, PY + 20);
        }
        BitSet missing = null;
        int missingCount = 0;
        if (decided != null) {
            missing = (BitSet) decided.clone();
            missing.andNot(received);
            missingCount = missing.cardinality();
        }
        drawPanel(g, RX, px, py, radius, rects, mine.ids(), mine.xs(), mine.ys(), received, missing, truth, self,
                "THIS CLIENT HAS RECEIVED (real network" + (simDelayMs > 0 ? " + SIMULATED " + simDelayMs + " ms" : "")
                        + ")");
        drawStats(g, received.cardinality() - 1, missingCount);
    }

    private void drawPanel(GraphicsContext g, double ox, double cxw, double cyw, double radius, float[] rects,
                           int[] ids, float[] xs, float[] ys, BitSet show, BitSet missing,
                           SpectatorConnection.FullSnapshot truth, int self, String title) {
        double span = radius * 2.5;
        double scale = PANEL / span;
        double cx = ox + PANEL / 2;
        double cy = PY + PANEL / 2;
        double wx0 = cxw - span / 2;
        double wy0 = cyw - span / 2;

        g.setFill(Color.WHITE);
        g.fillText(title, ox, PY - 8);
        g.save();
        g.beginPath();
        g.rect(ox, PY, PANEL, PANEL);
        g.clip();
        g.setFill(Color.web("#0b0e14"));
        g.fillRect(ox, PY, PANEL, PANEL);
        if (rects != null) {
            g.setFill(WALL);
            for (int i = 0; i + 3 < rects.length; i += 4) {
                g.fillRect(ox + (rects[i] - wx0) * scale, PY + (rects[i + 1] - wy0) * scale,
                        rects[i + 2] * scale, rects[i + 3] * scale);
            }
        }
        double rr = radius * scale;
        g.setStroke(Color.web("#3ddc84", 0.5));
        g.setLineWidth(1.5);
        g.strokeOval(cx - rr, cy - rr, rr * 2, rr * 2);

        g.setFill(KNOWN);
        for (int i = 0; i < ids.length; i++) {
            if (ids[i] == self || !show.get(ids[i])) {
                continue;
            }
            g.fillOval(ox + (xs[i] - wx0) * scale - 3.5, PY + (ys[i] - wy0) * scale - 3.5, 7, 7);
        }
        if (missing != null && truth != null) {
            g.setStroke(MISSING);
            g.setLineWidth(1.8);
            for (int i = 0; i < truth.ids().length; i++) {
                if (missing.get(truth.ids()[i])) {
                    double x = ox + (truth.xs()[i] - wx0) * scale;
                    double y = PY + (truth.ys()[i] - wy0) * scale;
                    g.strokeOval(x - 6, y - 6, 12, 12);
                }
            }
        }
        g.setFill(GREEN);
        g.fillOval(cx - 6, cy - 6, 12, 12);
        g.restore();
        g.setStroke(Color.web("#3a4256"));
        g.setLineWidth(1);
        g.strokeRect(ox, PY, PANEL, PANEL);
    }

    private void drawStats(GraphicsContext g, int receivedCount, int missingCount) {
        double y0 = PY + PANEL + 26;
        NetLatencyMeter.Stats rtt = meter.rttStats();
        NetLatencyMeter.Stats total = meter.stats(NetLatencyMeter.RevealSample::totalOffsetMs);
        NetLatencyMeter.Stats d2s = meter.stats(NetLatencyMeter.RevealSample::decisionToSendMs);
        NetLatencyMeter.Stats ow = meter.stats(NetLatencyMeter.RevealSample::oneWayOffsetMs);
        NetLatencyMeter.Stats peek = meter.stats(NetLatencyMeter.RevealSample::peekUnits);
        g.setFill(Color.WHITE);
        g.fillText(String.format("entities received: %d   decided but not yet received (yellow rings): %d   "
                        + "reveals: %d   preknown: %d", receivedCount, missingCount, total.count(), meter.preknown()),
                LX, y0);
        g.fillText(String.format("MEASURED  RTT min/avg/p95/max %.2f / %.2f / %.2f / %.2f ms   clock offset %.2f ms",
                rtt.min(), rtt.mean(), rtt.p95(), rtt.max(), meter.offsetMs()), LX, y0 + 18);
        g.fillText(String.format("withheld -> on client: mean %.2f  p95 %.2f  max %.2f ms   (server decision->send %.2f,"
                        + " network one-way %.2f)   entity moved meanwhile: mean %.2f  p95 %.2f units",
                total.mean(), total.p95(), total.max(), d2s.mean(), ow.mean(), peek.mean(), peek.p95()), LX, y0 + 36);

        List<Double> recent = meter.recent(NetLatencyMeter.RevealSample::totalOffsetMs, CHART_N);
        double cx = LX;
        double cw = W - 2 * LX;
        double cy = y0 + 48;
        double ch = H - cy - 10;
        g.setFill(Color.web("#0b0e14"));
        g.fillRect(cx, cy, cw, ch);
        double max = 10;
        for (double d : recent) {
            max = Math.max(max, d * 1.1);
        }
        double bw = cw / CHART_N;
        int n = recent.size();
        g.setFill(KNOWN);
        for (int k = 0; k < n; k++) {
            double bh = Math.min(ch, Math.max(0, recent.get(k)) / max * ch);
            g.fillRect(cx + (CHART_N - n + k) * bw, cy + ch - bh, Math.max(1, bw - 1), bh);
        }
        g.setFill(Color.web("#9aa3b5"));
        g.fillText(String.format("each bar = one withheld entity: measured ms from server decision to arrival here "
                + "(scale top = %.1f ms)", max), cx + 6, cy + 14);
    }
}
