package exchange.log;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

final class Directories {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    private Directories() {}

    /** Makes a file creation or rename durable. Windows has no equivalent and does not allow it. */
    static void sync(Path directory) throws IOException {
        if (!WINDOWS) {
            try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                channel.force(true);
            }
        }
    }
}
