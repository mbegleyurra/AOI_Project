package aoi.server;

import aoi.common.Protocol;
import aoi.server.algo.AllInterest;
import aoi.server.algo.RayVisibilityInterest;

import java.util.ArrayList;
import java.util.List;

/**
 * Usage: ServerMain [bots=300] [radius=150] [port=7777] [seed=42] [spectatorPort=port+1] [--algo=distance|ray|all]
 *                   [--obstacles=24] [--port N] [--sport N] [--bind 0.0.0.0]
 *
 * <p>--algo=distance (default) is plain radius interest. --algo=ray is ray visibility interest: within radius AND
 * line of sight. Both run on the same authoritative obstacle layout (Obstacles.generateRects, seeded with the
 * same seed) with collision; --obstacles=N sets the obstacle count, 0 means open terrain (and then ray
 * visibility sees everything in radius).
 * The flag may appear anywhere; the remaining arguments stay positional.
 * --port / --sport override the positional port / spectator port. --bind sets the listen address; the default
 * 0.0.0.0 accepts players from other machines (LAN, or the internet through a forwarded port).
 */
public final class ServerMain {
    public static void main(String[] args) throws Exception {
        String algo = "distance";
        int obstacleCount = 24;
        Integer portFlag = null;
        Integer sportFlag = null;
        String bind = "0.0.0.0";
        List<String> pos = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.startsWith("--algo=")) {
                algo = a.substring("--algo=".length()).trim().toLowerCase();
            } else if (a.startsWith("--obstacles=")) {
                obstacleCount = Integer.parseInt(a.substring("--obstacles=".length()).trim());
            } else if (a.equals("--algo") && i + 1 < args.length) {
                algo = args[++i].trim().toLowerCase();
            } else if (a.equals("--port") && i + 1 < args.length) {
                portFlag = Integer.parseInt(args[++i]);
            } else if (a.startsWith("--port=")) {
                portFlag = Integer.parseInt(a.substring("--port=".length()));
            } else if (a.equals("--sport") && i + 1 < args.length) {
                sportFlag = Integer.parseInt(args[++i]);
            } else if (a.startsWith("--sport=")) {
                sportFlag = Integer.parseInt(a.substring("--sport=".length()));
            } else if (a.equals("--bind") && i + 1 < args.length) {
                bind = args[++i];
            } else if (a.startsWith("--bind=")) {
                bind = a.substring("--bind=".length());
            } else {
                pos.add(a);
            }
        }
        int bots = pos.size() > 0 ? Integer.parseInt(pos.get(0)) : 300;
        double radius = pos.size() > 1 ? Double.parseDouble(pos.get(1)) : 150;
        int port = portFlag != null ? portFlag : pos.size() > 2 ? Integer.parseInt(pos.get(2)) : Protocol.DEFAULT_PORT;
        long seed = pos.size() > 3 ? Long.parseLong(pos.get(3)) : 42;
        int spectatorPort = sportFlag != null ? sportFlag : pos.size() > 4 ? Integer.parseInt(pos.get(4)) : port + 1;

        World world = new World(bots, seed);
        Obstacles obstacles = Obstacles.generateRects(seed, obstacleCount, 10.0, 4, 12, 3);
        if (obstacleCount > 0) {
            world.setObstacles(obstacles);
        }
        InterestManager interest;
        switch (algo) {
            case "distance" -> interest = new DistanceInterest(radius);
            case "ray" -> interest = new RayVisibilityInterest(obstacles, radius);
            case "all" -> interest = new AllInterest(radius);
            default -> throw new IllegalArgumentException("unknown --algo=" + algo + " (use distance, ray or all)");
        }
        new GameServer(world, interest, port, spectatorPort, bind).start();
    }
}
