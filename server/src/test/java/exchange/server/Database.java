package exchange.server;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

/** One real PostgreSQL per test process, with a fresh database for whoever asks. */
public final class Database {
    private static final AtomicInteger COUNT = new AtomicInteger();
    private static EmbeddedPostgres postgres;

    private Database() {}

    /** Returns the JDBC URL of a new, empty database. */
    public static synchronized String create() {
        try {
            if (postgres == null) {
                postgres = EmbeddedPostgres.builder().setLocaleConfig("locale", "C").start();
            }
            String name = "test" + COUNT.incrementAndGet();
            try (var connection = postgres.getPostgresDatabase().getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE " + name);
            }
            return postgres.getJdbcUrl("postgres", name);
        } catch (IOException | SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
