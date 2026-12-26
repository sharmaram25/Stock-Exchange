package exchange.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Three real server processes and, on one address, a load balancer that connects everyone to the leader:
 * what {@code compose.cluster.yaml} runs, without Docker.
 */
final class ServerCluster implements AutoCloseable {
    static final int SIZE = 3;
    private static final int CHECK_MILLIS = 100;

    /** The machines are numbered from 1; index 0 is not used. */
    final ServerProcess[] machines = new ServerProcess[SIZE + 1];
    final int[] ports = new int[SIZE + 1];
    private final Path directory;
    private final String database;
    private final String[] settings;
    private final ServerSocket balancer;
    private final Set<Socket> connections = ConcurrentHashMap.newKeySet();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build();
    private final StringBuilder addresses = new StringBuilder();
    /** 0 while there is none. */
    private volatile int leader;
    private volatile boolean closed;

    ServerCluster(Path directory, String database, int port, String... settings) throws IOException {
        this.directory = directory;
        this.database = database;
        this.settings = settings;
        List<ServerSocket> reserved = new ArrayList<>();
        for (int id = 1; id <= SIZE; id++) {
            reserved.add(new ServerSocket(0));
            ports[id] = reserved.getLast().getLocalPort();
            reserved.add(new ServerSocket(0));
            addresses.append(id == 1 ? "" : ",").append(id).append("=localhost:")
                    .append(reserved.getLast().getLocalPort());
        }
        for (ServerSocket socket : reserved) {
            socket.close();
        }
        for (int id = 1; id <= SIZE; id++) {
            start(id);
        }
        balancer = new ServerSocket(port);
        Thread.ofPlatform().daemon().start(this::watch);
        Thread.ofPlatform().daemon().start(this::accept);
    }

    void start(int id) throws IOException {
        Path own = Files.createDirectories(directory.resolve(Integer.toString(id)));
        List<String> arguments = new ArrayList<>(List.of(settings));
        arguments.add("--exchange.cluster.self=" + id);
        arguments.add("--exchange.cluster.machines=" + addresses);
        arguments.add("--exchange.session-key=only-for-a-cluster-on-this-computer");
        machines[id] = new ServerProcess(own, database, ports[id],
                ProcessBuilder.Redirect.appendTo(own.resolve("server-output.txt").toFile()),
                arguments.toArray(String[]::new));
    }

    /** The port that always leads to the leader. */
    int port() {
        return balancer.getLocalPort();
    }

    /** Waits until there is a leader, other than this machine. */
    int awaitLeader(int otherThan) throws InterruptedException {
        for (long giveUp = System.nanoTime() + 60_000_000_000L; System.nanoTime() < giveUp; Thread.sleep(10)) {
            int current = leader;
            if (current != 0 && current != otherThan) {
                return current;
            }
        }
        throw new AssertionError("The cluster found no leader");
    }

    private void watch() {
        while (!closed) {
            int found = 0;
            for (int id = 1; id <= SIZE; id++) {
                ServerProcess machine = machines[id];
                if (machine != null && machine.process.isAlive() && leads(id)) {
                    found = id;
                }
            }
            leader = found;
            try {
                Thread.sleep(CHECK_MILLIS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private boolean leads(int id) {
        try {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + ports[id] + "/api/leader"))
                    .timeout(Duration.ofMillis(500)).build();
            return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void accept() {
        while (!closed) {
            try {
                Socket client = balancer.accept();
                Thread.ofVirtual().start(() -> connect(client));
            } catch (IOException e) {
                // Closed, or one connection failed before it began.
            }
        }
    }

    private void connect(Socket client) {
        connections.add(client);
        try (client; Socket server = new Socket()) {
            connections.add(server);
            if (leader == 0) {
                return; // the browser tries again
            }
            server.connect(new InetSocketAddress("localhost", ports[leader]), 500);
            Thread answers = Thread.ofVirtual().start(() -> copy(server, client));
            copy(client, server);
            answers.join();
        } catch (IOException e) {
            // As above.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            connections.removeIf(Socket::isClosed);
        }
    }

    private static void copy(Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
            to.shutdownOutput();
        } catch (IOException e) {
            try {
                from.close();
                to.close();
            } catch (IOException ignored) {
                // Nothing left to do.
            }
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        balancer.close();
        for (Socket connection : connections) {
            connection.close();
        }
        for (ServerProcess machine : machines) {
            if (machine != null) {
                machine.process.destroyForcibly().onExit().join();
            }
        }
    }
}
