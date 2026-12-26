package exchange.server;

import exchange.server.standby.StandbyMode;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class ExchangeApplication {
    public static void main(String[] args) throws Exception {
        // A standby has no market to serve. It only becomes a server once it is promoted.
        StandbyMode.runUntilPromoted(new SimpleCommandLinePropertySource(args));
        SpringApplication.run(ExchangeApplication.class, args);
    }
}
