package exchange.server;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Runs the whole exchange with nothing installed but Java: starts a throwaway PostgreSQL, then keeps one
 * server or a cluster of three running, starting again whatever is crashed, as Docker does in production.
 *
 * <p>Arguments, all optional: the port, the pause between crashes, and the number of machines.
 */
final class Demo {
    /** Docker is not immediate either, and this way it can be seen that the others carry on. */
    private static final long RESTART_PAUSE_MILLIS = 3_000;

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        String cooldown = args.length > 1 ? args[1] : "60s";
        int machines = args.length > 2 ? Integer.parseInt(args[2]) : 1;
        String[] settings = {
            "--spring.web.resources.static-locations=file:web/dist/", "--exchange.crash.cooldown=" + cooldown};
        Path directory = Files.createTempDirectory("exchange-demo");
        String database = Database.create();
        if (machines == 1) {
            runOne(directory, database, port, settings);
        } else if (machines == ServerCluster.SIZE) {
            runCluster(directory, database, port, settings);
        } else {
            throw new IllegalArgumentException("Either 1 machine or " + ServerCluster.SIZE);
        }
    }

    private static void runOne(Path directory, String database, int port, String... settings) throws Exception {
        while (true) {
            ServerProcess server =
                    new ServerProcess(directory, database, port, ProcessBuilder.Redirect.INHERIT, settings);
            Thread stop = new Thread(server.process::destroyForcibly);
            Runtime.getRuntime().addShutdownHook(stop);
            server.waitUntilReady();
            System.out.println("Exchange ready on http://localhost:" + port);
            server.process.waitFor();
            Runtime.getRuntime().removeShutdownHook(stop);
            System.out.println("The server died. Restarting it.");
        }
    }

    private static void runCluster(Path directory, String database, int port, String... settings) throws Exception {
        try (ServerCluster cluster = new ServerCluster(directory, database, port, settings)) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                for (ServerProcess machine : cluster.machines) {
                    if (machine != null) {
                        machine.process.destroyForcibly();
                    }
                }
            }));
            System.out.println("Machine " + cluster.awaitLeader(0) + " leads on http://localhost:" + port
                    + ". What the machines print is in " + directory);
            while (true) {
                for (int id = 1; id <= ServerCluster.SIZE; id++) {
                    if (!cluster.machines[id].process.isAlive()) {
                        System.out.println("Machine " + id + " died. Machine " + cluster.awaitLeader(id) + " leads.");
                        Thread.sleep(RESTART_PAUSE_MILLIS);
                        cluster.start(id);
                    }
                }
                Thread.sleep(50);
            }
        }
    }
}
