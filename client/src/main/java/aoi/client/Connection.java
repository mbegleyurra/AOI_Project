package aoi.client;

import aoi.common.Protocol;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Network side of the client, free of any UI so it can also be used by the headless probe. */
public final class Connection implements AutoCloseable {
    public record Snapshot(int tick, int[] ids, float[] xs, float[] ys) {
    }

    /**
     * Callbacks for the real-latency extension. All times are Protocol.monoEpochMicros on the respective clock;
     * client receive times include the SIMULATED delay when one is set. Called on the reader thread.
     */
    public interface NetListener {
        /** One PING/PONG exchange: t0 client send, t1 server receive, t2 server send, t3 client receive. */
        default void onPong(long t0, long t1, long t2, long t3) {
        }

        /** A REVEAL, delivered once the SNAPSHOT it precedes has been fully read (the client can draw it then). */
        default void onReveal(Protocol.Reveal reveal, long receivedMicros) {
        }
    }

    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;

    private volatile float[] rects;
    /** {tick, serverEpochMicros} of the latest TIMESTAMP message, or null if none has arrived. */
    private volatile long[] lastTimestamp;
    private volatile NetListener netListener;
    /** SIMULATED one-way delay (both directions), micros. 0 = off (default): only the real network is measured. */
    private volatile long simDelayMicros;
    private ScheduledExecutorService simQueue;
    private ScheduledExecutorService pinger;

    public final int clientId;
    public final float worldW;
    public final float worldH;
    public final float radius;

    public Connection(String host, int port) throws IOException {
        socket = new Socket(host, port);
        socket.setTcpNoDelay(true);
        in = new DataInputStream(socket.getInputStream());
        out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        byte type = in.readByte();
        if (type != Protocol.WELCOME) {
            throw new IOException("expected WELCOME, got " + type);
        }
        clientId = in.readInt();
        worldW = in.readFloat();
        worldH = in.readFloat();
        radius = in.readFloat();
    }

    /** Obstacle rectangles (x,y,w,h per obstacle, world units) from OBSTACLE_RECTS, or null if none was sent. */
    public float[] rects() {
        return rects;
    }

    /** Latest {tick, serverEpochMicros} from a TIMESTAMP message, or null if timestamps were not requested/sent. */
    public long[] lastTimestamp() {
        return lastTimestamp;
    }

    public void setNetListener(NetListener l) {
        this.netListener = l;
    }

    /**
     * SIMULATED extra latency, for experiments only: outgoing PING/INPUT are held ms before sending and every
     * receive time is reported ms later, i.e. ms added in EACH direction. Off by default.
     */
    public synchronized void setSimulatedDelayMs(long ms) {
        simDelayMicros = Math.max(0, ms) * 1000;
        if (ms > 0 && simQueue == null) {
            simQueue = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sim-delay");
                t.setDaemon(true);
                return t;
            });
        }
    }

    public long simulatedDelayMs() {
        return simDelayMicros / 1000;
    }

    /** Opts in to REVEAL messages. Old servers ignore the byte. */
    public synchronized void requestReveals() throws IOException {
        out.writeByte(Protocol.REQUEST_REVEALS);
        out.flush();
    }

    /** Sends one PING stamped now (with a simulated delay the stamp is taken now, the bytes leave later). */
    public void sendPing() throws IOException {
        long t0 = Protocol.monoEpochMicros();
        sendLater(() -> {
            synchronized (this) {
                Protocol.writePing(out, t0);
                out.flush();
            }
        });
    }

    /** Sends a PING every intervalMs on a daemon thread until the connection closes. */
    public synchronized void startPinging(long intervalMs) {
        if (pinger != null) {
            return;
        }
        pinger = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "pinger");
            t.setDaemon(true);
            return t;
        });
        pinger.scheduleAtFixedRate(() -> {
            try {
                sendPing();
            } catch (IOException e) {
                pinger.shutdown();
            }
        }, 0, intervalMs, TimeUnit.MILLISECONDS);
    }

    private interface IoAction {
        void run() throws IOException;
    }

    private void sendLater(IoAction a) throws IOException {
        long d = simDelayMicros;
        if (d <= 0 || simQueue == null) {
            a.run();
            return;
        }
        simQueue.schedule(() -> {
            try {
                a.run();
            } catch (IOException ignored) {
                // closed while queued
            }
        }, d, TimeUnit.MICROSECONDS);
    }

    private long receivedNow() {
        return Protocol.monoEpochMicros() + simDelayMicros;
    }

    /** Opts in to server timestamps (one TIMESTAMP message before each SNAPSHOT). Old servers ignore it. */
    public synchronized void requestTimestamps() throws IOException {
        out.writeByte(Protocol.REQUEST_TIMESTAMPS);
        out.flush();
    }

    /** Blocks reading snapshots until the connection closes. */
    public void readLoop(Consumer<Snapshot> onSnapshot) {
        Protocol.Reveal pendingReveal = null;
        try {
            while (true) {
                byte type = in.readByte();
                if (type == Protocol.OBSTACLE_RECTS) {
                    rects = Protocol.readObstacleRects(in);
                    continue;
                }
                if (type == Protocol.TIMESTAMP) {
                    lastTimestamp = Protocol.readTimestamp(in);
                    continue;
                }
                if (type == Protocol.PONG) {
                    long[] p = Protocol.readPong(in);
                    long t3 = receivedNow();
                    NetListener l = netListener;
                    if (l != null) {
                        l.onPong(p[0], p[1], p[2], t3);
                    }
                    continue;
                }
                if (type == Protocol.REVEAL) {
                    pendingReveal = Protocol.readReveal(in);
                    continue;
                }
                if (type != Protocol.SNAPSHOT) {
                    throw new IOException("unexpected message type " + type);
                }
                int tick = in.readInt();
                int n = in.readInt();
                int[] ids = new int[n];
                float[] xs = new float[n];
                float[] ys = new float[n];
                for (int i = 0; i < n; i++) {
                    ids[i] = in.readInt();
                    xs[i] = in.readFloat();
                    ys[i] = in.readFloat();
                }
                if (pendingReveal != null) {
                    long recv = receivedNow();
                    NetListener l = netListener;
                    if (l != null && pendingReveal.tick() == tick) {
                        l.onReveal(pendingReveal, recv);
                    }
                    pendingReveal = null;
                }
                onSnapshot.accept(new Snapshot(tick, ids, xs, ys));
            }
        } catch (IOException e) {
            // closed
        }
    }

    public void sendInput(float dx, float dy) throws IOException {
        sendLater(() -> {
            synchronized (this) {
                out.writeByte(Protocol.INPUT);
                out.writeFloat(dx);
                out.writeFloat(dy);
                out.flush();
            }
        });
    }

    @Override
    public void close() throws IOException {
        if (pinger != null) {
            pinger.shutdownNow();
        }
        if (simQueue != null) {
            simQueue.shutdownNow();
        }
        socket.close();
    }
}
