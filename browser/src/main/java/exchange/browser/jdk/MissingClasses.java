package exchange.browser.jdk;

import java.util.Set;
import org.teavm.extension.spi.substitution.SubstitutionPolicy;
import org.teavm.extension.spi.substitution.SubstitutionSink;

/** Tells TeaVM to use the classes in this package where its own class library has gaps. */
public final class MissingClasses implements SubstitutionPolicy {
    @Override
    public void contribute(SubstitutionSink sink) {
        sink.selectClasses(Set.of("java.util.UUID", "java.util.HexFormat")::contains)
                .replacePackage("java.util", "exchange.browser.jdk");
        sink.selectClasses("java.util.zip.CRC32C"::equals).replacePackage("java.util.zip", "exchange.browser.jdk");
        sink.selectClasses("java.security.MessageDigest"::equals).replacePackage("java.security", "exchange.browser.jdk");
    }
}
