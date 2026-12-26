package exchange.server.session;

import exchange.server.ExchangeSettings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.OptionalLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Signs and checks session cookies: {@code account.expiry.signature}. Nothing is stored on the server, so
 * sessions survive a crash. The key lives next to the log, because account IDs only mean something there,
 * unless it is given as a setting so that all machines of a cluster recognise the same guests.
 */
@Component
public final class SessionToken {
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();

    private final SecretKeySpec key;

    SessionToken(ExchangeSettings settings) throws IOException {
        this.key = new SecretKeySpec(
                settings.sessionKey() == null || settings.sessionKey().isBlank()
                        ? loadOrCreateKey(settings.dataDirectory())
                        : settings.sessionKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    String issue(long account, long expiresAt) {
        String content = account + "." + expiresAt;
        return content + "." + sign(content);
    }

    /** The account ID, or empty if the token is forged, malformed or expired. */
    public OptionalLong verify(String token, long now) {
        int end = token == null ? -1 : token.lastIndexOf('.');
        if (end < 0) {
            return OptionalLong.empty();
        }
        String content = token.substring(0, end);
        byte[] actual = token.substring(end + 1).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(sign(content).getBytes(StandardCharsets.UTF_8), actual)) {
            return OptionalLong.empty();
        }
        String[] parts = content.split("\\.");
        return Long.parseLong(parts[1]) > now ? OptionalLong.of(Long.parseLong(parts[0])) : OptionalLong.empty();
    }

    private String sign(String content) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return BASE64.encodeToString(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] loadOrCreateKey(Path directory) throws IOException {
        Path file = directory.resolve("session.key");
        if (!Files.exists(file)) {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            Files.createDirectories(directory);
            Path temporary = directory.resolve("session.key.tmp");
            Files.write(temporary, key);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
        }
        return Files.readAllBytes(file);
    }
}
