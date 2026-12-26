package exchange.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.StateCodec;
import exchange.log.DataDirectory;
import exchange.log.TimeMachine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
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
        JsonNode javaScript = node(1_500);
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

    @Test
    void javaScriptRecoversALogWrittenOnTheJvm() throws Exception {
        MemoryStorage storage = new MemoryStorage();
        String[] last = new String[1];
        LocalExchange exchange = new LocalExchange(
                storage, "jvm", System::currentTimeMillis, text -> last[0] = text, new Random(1));
        exchange.connect();
        exchange.join();
        exchange.announceCrash();
        Files.write(directory.resolve("commands.log"), storage.toByteArray());

        JsonNode jvm = JsonMapper.shared().readTree(last[0]);
        JsonNode recovery = node(1).get("recovery");
        assertEquals(jvm.get("sequence").asLong(), recovery.get("lastSequence").asLong());
        assertEquals(jvm.get("hash").asString(), recovery.get("hash").asString());
    }

    private JsonNode node(int rounds) throws Exception {
        Process process = new ProcessBuilder(List.of("node", "src/test/js/run.mjs", System.getProperty("engine.js"),
                directory.resolve("commands.log").toString(), Integer.toString(rounds)))
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
        return JsonMapper.shared().readTree(output);
    }
}
