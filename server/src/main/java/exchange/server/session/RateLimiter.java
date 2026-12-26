package exchange.server.session;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** Token buckets by key. Full buckets carry no information, so they are dropped to bound memory. */
public final class RateLimiter {
    private record Bucket(double tokens, long at) {}

    private static final int CLEAN_UP_ABOVE = 10_000;

    private final double capacity;
    private final double perNano;
    private final LongSupplier nanos;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimiter(int capacity, double perSecond, LongSupplier nanos) {
        this.capacity = capacity;
        this.perNano = perSecond / 1e9;
        this.nanos = nanos;
    }

    public boolean allow(String key) {
        long now = nanos.getAsLong();
        if (buckets.size() > CLEAN_UP_ABOVE) {
            buckets.values().removeIf(bucket -> refill(bucket, now) >= capacity);
        }
        boolean[] allowed = new boolean[1];
        buckets.compute(key, (k, bucket) -> {
            double tokens = bucket == null ? capacity : refill(bucket, now);
            allowed[0] = tokens >= 1;
            return new Bucket(allowed[0] ? tokens - 1 : tokens, now);
        });
        return allowed[0];
    }

    private double refill(Bucket bucket, long now) {
        return Math.min(capacity, bucket.tokens + (now - bucket.at) * perNano);
    }
}
