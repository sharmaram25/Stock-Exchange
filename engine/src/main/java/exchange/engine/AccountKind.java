package exchange.engine;

public enum AccountKind {
    /** A visitor. Has a fixed command allowance, so none of its idempotency keys is ever forgotten. */
    GUEST,
    /** Unlimited commands; only the most recent idempotency keys are remembered. */
    BOT
}
