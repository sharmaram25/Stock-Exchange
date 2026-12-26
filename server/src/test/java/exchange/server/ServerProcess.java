package exchange.server;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** The server as a separate operating system process, so that it can really be killed. */
final class ServerProcess {
    final Process process;
    private final int port;

    /** Keeps the server's output next to its data, where it is only looked at if something fails. */
    ServerProcess(Path directory, String databaseUrl, int port) throws IOException {
        this(directory, databaseUrl, port,
                ProcessBuilder.Redirect.appendTo(directory.resolve("server-output.txt").toFile()));
    }

    ServerProcess(Path directory, String databaseUrl, int port, ProcessBuilder.Redirect output, String... settings)
            throws IOException {
        this.port = port;
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-Xmx512m",
                "-cp", System.getProperty("java.class.path"), ExchangeApplication.class.getName()));
        command.addAll(TestServer.arguments(directory, databaseUrl, port));
        command.addAll(List.of(settings));
        process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(output)
                .start();
    }

    void waitUntilReady() throws InterruptedException {
        long deadline = System.nanoTime() + 40_000_000_000L;
        while (System.nanoTime() < deadline && process.isAlive()) {
            try {
                var connection = (HttpURLConnection) URI.create("http://localhost:" + port + "/api/system")
                        .toURL().openConnection();
                connection.setConnectTimeout(500);
                connection.setReadTimeout(2_000);
                if (connection.getResponseCode() == 200) {
                    return;
                }
            } catch (IOException notYet) {
                Thread.sleep(50);
            }
        }
        throw new AssertionError("The server did not start");
    }

    /** Ends the process immediately; it gets no chance to clean up. */
    void kill() throws InterruptedException {
        process.destroyForcibly().waitFor();
    }
}
