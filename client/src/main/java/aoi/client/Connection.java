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

// Network side of the client, free of any UI so it can also be used by the headless probe.
// Autocloseable so it can close the two background schedulers as well
public final class Connection implements AutoCloseable {
    public record Snapshot(int tick, int[] ids, float[] xs, float[] ys) {
    }

    /**
     * Callbacks for the real-latency extension. All times are Protocol.monoEpochMicros on the respective clock;
     * client receive times include the SIMULATED delay when one is set. Called on the reader thread.
     */
    public interface NetListener {
        // NTP type of synchronization so that if the two computers' clocks don't align, then the times the client sends information back and forth 
        // used to measure the round-trip time 
        default void onPong(long t0, long t1, long t2, long t3) {
        }

        // Called when the server sends the client information about the other entities within its radius and ray 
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

    // Initiating the connection
    public Connection(String host, int port) throws IOException {
        // socket for connection
        socket = new Socket(host, port);
        // reduces latency by not waiting for large packages
        socket.setTcpNoDelay(true);
        // Input and output for data 
        in = new DataInputStream(socket.getInputStream());
        out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        // reads in what type of message is being sent
        byte type = in.readByte();
        //This ensures that the message was the handshake. 
        if (type != Protocol.WELCOME) {
            throw new IOException("expected WELCOME, got " + type);
        }
        // Reads in information about the simulation and the client from the server
        clientId = in.readInt();
        worldW = in.readFloat();
        worldH = in.readFloat();
        radius = in.readFloat();
    }

    // Obstacle rectangles (x,y,w,h per obstacle, world units) from OBSTACLE_RECTS, or null if none was sent
    public float[] rects() {
        return rects;
    }

    // Latest {tick, serverEpochMicros} from a TIMESTAMP message, or null if timestamps were not requested/sent.
    public long[] lastTimestamp() {
        return lastTimestamp;
    }


    public void setNetListener(NetListener l) {
        this.netListener = l;
    }

    // Simulated delays for when testing 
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

    // Opts in to REVEAL messages. Old servers ignore the byte
    public synchronized void requestReveals() throws IOException {
        out.writeByte(Protocol.REQUEST_REVEALS);
        out.flush();
    }

    // This ping is used for RTT values. 
    public void sendPing() throws IOException {
        long t0 = Protocol.monoEpochMicros();
        sendLater(() -> {
            synchronized (this) {
                Protocol.writePing(out, t0);
                out.flush();
            }
        });
    }

    // Sends a PING every intervalMs on a daemon thread until the connection closes.
    public synchronized void startPinging(long intervalMs) {
        // Stops other pinging so there is only one pinger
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

    // Allows send later to throw an IO exception
    private interface IoAction {
        void run() throws IOException;
    }

    // Sends the information later for simulated delays. Used for testing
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

    // Returns the value of the simulated delay
    private long receivedNow() {
        return Protocol.monoEpochMicros() + simDelayMicros;
    }

    // Has the server write the timestamps with the snapshots it sends
    public synchronized void requestTimestamps() throws IOException {
        out.writeByte(Protocol.REQUEST_TIMESTAMPS);
        out.flush();
    }

    // Reading messages from the server loop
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

    // Sends out movement information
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

    // closes conneciton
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
