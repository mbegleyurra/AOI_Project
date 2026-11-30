package aoi.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import aoi.common.Protocol;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import org.junit.jupiter.api.Test;

class RevealPingTest {

    @Test
    void revealRoundTrip() throws Exception {
        Protocol.Reveal r = new Protocol.Reveal(9, 1_000L, 1_250L, new Protocol.RevealRecord[] {
            new Protocol.RevealRecord(4, Protocol.REVEAL_WITHHELD, 1f, 2f, 3f, 4f, 5f),
            new Protocol.RevealRecord(7, Protocol.REVEAL_PREKNOWN, 6f, 7f, 8f, 9f, 10f)});
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Protocol.writeReveal(new DataOutputStream(bytes), r);
        byte[] b = bytes.toByteArray();
        assertEquals(1 + 4 + 8 + 8 + 4 + 2 * Protocol.REVEAL_RECORD_BYTES, b.length);
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(b));
        assertEquals(Protocol.REVEAL, in.readByte());
        Protocol.Reveal back = Protocol.readReveal(in);
        assertEquals(9, back.tick());
        assertEquals(1_000L, back.decisionMicros());
        assertEquals(1_250L, back.sendMicros());
        assertEquals(r.records()[1], back.records()[1]);
    }

    @Test
    void monoClockIsMonotonicAndNearWallClock() {
        long a = Protocol.monoEpochMicros();
        long b = Protocol.monoEpochMicros();
        assertTrue(b >= a);
        assertTrue(Math.abs(a - Protocol.nowEpochMicros()) < 1_000_000);
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static Socket connect(int port) throws Exception {
        IOException last = null;
        for (int i = 0; i < 50; i++) {
            try {
                Socket s = new Socket(InetAddress.getLoopbackAddress(), port);
                s.setSoTimeout(5000);
                return s;
            } catch (IOException e) {
                last = e;
                Thread.sleep(100);
            }
        }
        throw last;
    }

    @Test
    void pongEchoesAndRevealsPrecedeSnapshots() throws Exception {
        int port = freePort();
        new GameServer(new World(400, 5L), new DistanceInterest(80), port).start();
        try (Socket sock = connect(port)) {
            DataInputStream in = new DataInputStream(sock.getInputStream());
            DataOutputStream out = new DataOutputStream(sock.getOutputStream());
            assertEquals(Protocol.WELCOME, in.readByte());
            int self = in.readInt();
            in.readFloat();
            in.readFloat();
            in.readFloat();

            out.writeByte(Protocol.REQUEST_REVEALS);
            long t0 = Protocol.monoEpochMicros();
            Protocol.writePing(out, t0);
            out.flush();

            long[] pong = null;
            Protocol.Reveal reveal = null;
            for (int i = 0; i < 400 && (pong == null || reveal == null); i++) {
                byte type = in.readByte();
                if (type == Protocol.PONG) {
                    pong = Protocol.readPong(in);
                } else if (type == Protocol.REVEAL) {
                    Protocol.Reveal r = Protocol.readReveal(in);
                    assertEquals(Protocol.SNAPSHOT, in.readByte(), "SNAPSHOT must directly follow REVEAL");
                    assertEquals(r.tick(), in.readInt(), "REVEAL tick must match the following SNAPSHOT");
                    in.skipNBytes((long) in.readInt() * Protocol.ENTITY_BYTES);
                    reveal = r;
                } else {
                    assertEquals(Protocol.SNAPSHOT, type);
                    in.readInt();
                    in.skipNBytes((long) in.readInt() * Protocol.ENTITY_BYTES);
                }
            }
            assertNotNull(pong, "no PONG");
            assertEquals(t0, pong[0], "PONG must echo the client send time");
            assertTrue(pong[2] >= pong[1], "server send before receive");
            assertNotNull(reveal, "no REVEAL within 400 frames");
            assertTrue(reveal.sendMicros() >= reveal.decisionMicros());
            assertTrue(reveal.records().length > 0);
            for (Protocol.RevealRecord rec : reveal.records()) {
                assertNotEquals(self, rec.id(), "a player is never revealed to itself");
                if (rec.kind() == Protocol.REVEAL_WITHHELD) {
                    assertTrue(rec.distance() <= 80.5f, "withheld reveal outside radius: " + rec.distance());
                }
            }
        }
    }
}
