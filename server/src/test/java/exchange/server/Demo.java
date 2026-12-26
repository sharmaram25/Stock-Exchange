package exchange.server;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Runs the whole exchange with nothing installed but Java: starts a throwaway PostgreSQL, then keeps the
 * server running, restarting it whenever it is crashed, as Docker does in production.
 */
final class Demo {
    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        String cooldown = args.length > 1 ? args[1] : "60s";
        Path directory = Files.createTempDirectory("exchange-demo");
        String database = Database.create();
        while (true) {
            ServerProcess server = new ServerProcess(
                    directory, database, port, ProcessBuilder.Redirect.INHERIT,
                    "--spring.web.resources.static-locations=file:web/dist/", "--exchange.crash.cooldown=" + cooldown);
            Thread stop = new Thread(server.process::destroyForcibly);
            Runtime.getRuntime().addShutdownHook(stop);
            server.waitUntilReady();
            System.out.println("Exchange ready on http://localhost:" + port);
            server.process.waitFor();
            Runtime.getRuntime().removeShutdownHook(stop);
            System.out.println("The server died. Restarting it.");
        }
    }
}
