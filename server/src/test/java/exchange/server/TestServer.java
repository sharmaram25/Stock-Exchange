package exchange.server;

import exchange.core.ExchangeCore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/** The real application on a random port, inside the test process. */
final class TestServer implements AutoCloseable {
    final ConfigurableApplicationContext context;
    final int port;

    private TestServer(ConfigurableApplicationContext context) {
        this.context = context;
        this.port = context.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    }

    static TestServer start(Path directory, String databaseUrl, String... settings) {
        List<String> args = new ArrayList<>(arguments(directory, databaseUrl, 0));
        args.add("--exchange.bots-enabled=false");
        for (String setting : settings) {
            String name = setting.substring(0, setting.indexOf('=') + 1);
            args.removeIf(arg -> arg.startsWith(name)); // given twice, Spring would join the values
            args.add(setting);
        }
        return new TestServer(SpringApplication.run(ExchangeApplication.class, args.toArray(String[]::new)));
    }

    static List<String> arguments(Path directory, String databaseUrl, int port) {
        return List.of(
                "--exchange.data-directory=" + directory,
                "--exchange.guest.joins-per-minute=1000",
                "--spring.datasource.url=" + databaseUrl,
                "--spring.datasource.username=postgres",
                "--spring.datasource.password=postgres",
                "--spring.main.banner-mode=off",
                "--server.port=" + port);
    }

    ExchangeCore core() {
        return context.getBean(ExchangeCore.class);
    }

    <T> T bean(Class<T> type) {
        return context.getBean(type);
    }

    @Override
    public void close() {
        context.close();
    }
}
