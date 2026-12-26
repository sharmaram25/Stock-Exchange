-- A read model. Everything here is derived from the command log and can be rebuilt from it.

CREATE TABLE projection (
    only_row      boolean PRIMARY KEY DEFAULT true CHECK (only_row),
    log_id        bigint  NOT NULL,  -- timestamp of the log's first command; tells two logs apart
    last_sequence bigint  NOT NULL
);

CREATE TABLE guest_order (
    order_id     bigint   PRIMARY KEY,
    account_id   bigint   NOT NULL,
    instrument   int      NOT NULL,
    side         text     NOT NULL,
    type         text     NOT NULL,
    price        bigint   NOT NULL,
    quantity     bigint   NOT NULL,
    filled       bigint   NOT NULL DEFAULT 0,
    filled_value bigint   NOT NULL DEFAULT 0,
    status       text     NOT NULL,
    reason       text     NOT NULL DEFAULT 'NONE',
    created_at   bigint   NOT NULL
);
CREATE INDEX guest_order_by_account ON guest_order (account_id, order_id DESC);

CREATE TABLE trade (
    sequence    bigint NOT NULL,
    trade_index int    NOT NULL,
    instrument  int    NOT NULL,
    price       bigint NOT NULL,
    quantity    bigint NOT NULL,
    taker_side  text   NOT NULL,
    traded_at   bigint NOT NULL,
    PRIMARY KEY (sequence, trade_index)
);
CREATE INDEX trade_by_instrument ON trade (instrument, sequence DESC, trade_index DESC);

-- The shortest interval; longer ones are added up from it.
CREATE TABLE candle (
    instrument int    NOT NULL,
    starts_at  bigint NOT NULL,
    open       bigint NOT NULL,
    high       bigint NOT NULL,
    low        bigint NOT NULL,
    close      bigint NOT NULL,
    volume     bigint NOT NULL,
    PRIMARY KEY (instrument, starts_at)
);
