package exchange.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.Engine;
import exchange.engine.StateCodec;
import exchange.log.DataDirectory;
import exchange.log.LogReader;
import exchange.log.TimeMachine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The engine compiled to JavaScript against the engine on the JVM: each replays a log the other wrote and
 * must arrive at the same state, byte for byte.
 */
class SameEngineTest {
    @TempDir
    Path directory;

    @Test
    void theJvmRecoversALogWrittenInJavaScript() throws Exception {
        JsonNode javaScript = node(1_500, 1);
        try (DataDirectory data = DataDirectory.open(directory)) {
            DataDirectory.Recovered recovered = data.recover();
            recovered.log().close();
            assertTrue(recovered.report().lastSequence() > 20_000);
            assertEquals(javaScript.get("sequence").asLong(), recovered.report().lastSequence());
            assertEquals(javaScript.get("hash").asString(), recovered.report().hash());
            try (TimeMachine machine = new TimeMachine(data::openLog)) {
                assertEquals(javaScript.get("past").asString(),
                        StateCodec.hash(machine.at(5_000, recovered.report().logBytes()).engine()));
            }
        }
    }

    /** Three machines in JavaScript, of which the leader is killed on the way. */
    @Test
    void theJvmRecoversEveryLogOfAClusterInJavaScript() throws Exception {
        JsonNode javaScript = node(200, 3);
        for (String machine : List.of(".", "2", "3")) {
            Engine engine = new Engine();
            try (LogReader reader = LogReader.open(directory.resolve(machine).resolve("commands.log"))) {
                while (reader.next()) {
                    engine.apply(reader.sequence(), reader.timestamp(), reader.command(), event -> {});
                }
            }
            assertEquals(javaScript.get("sequence").asLong(), engine.lastSequence());
            assertEquals(javaScript.get("hash").asString(), StateCodec.hash(engine));
        }
    }

    @Test
    void javaScriptRecoversALogWrittenOnTheJvm() throws Exception {
        LocalCluster cluster = new LocalCluster(1);
        cluster.leader().connect();
        cluster.join();
        cluster.leader().announceCrash();
        Files.write(directory.resolve("commands.log"), cluster.logs[1].toByteArray());

        JsonNode jvm = cluster.page.getLast();
        JsonNode recovery = node(1, 1).get("recovery");
        assertEquals(jvm.get("sequence").asLong(), recovery.get("lastSequence").asLong());
        assertEquals(jvm.get("hash").asString(), recovery.get("hash").asString());
    }

    private JsonNode node(int rounds, int machines) throws Exception {
        Process process = new ProcessBuilder(List.of("node", "src/test/js/run.mjs", System.getProperty("engine.js"),
                directory.toString(), Integer.toString(rounds), Integer.toString(machines)))
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
        return JsonMapper.shared().readTree(output);
    }
}
