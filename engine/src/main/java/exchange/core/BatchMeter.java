package exchange.core;

/** Told how each batch went. Runs on the writer thread, so it must not block. */
@FunctionalInterface
public interface BatchMeter {
    /**
     * @param commands     how many commands shared one fsync
     * @param syncNanos    writing and fsyncing them here
     * @param confirmNanos waiting for the standby, about 0 without one
     */
    void batch(int commands, long syncNanos, long confirmNanos);
}
