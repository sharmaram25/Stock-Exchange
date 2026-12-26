package exchange.core;

/** Told how the writer thread is doing. Runs on that thread, so it must not block. */
public interface BatchMeter {
    BatchMeter NONE = new BatchMeter() {
        @Override
        public void synced(int commands, long nanos) {}

        @Override
        public void answered(long nanos) {}
    };

    /** One fsync, which made this many commands from clients durable on this machine. */
    void synced(int commands, long nanos);

    /** The time from logging a batch to its first answer: the fsync, and in a cluster also the others'. */
    void answered(long nanos);
}
