-- All money is in nano-dollars (1 USD = 1,000,000,000). Periods are the first day of a UTC month.

CREATE TABLE teams (
    id                  UUID PRIMARY KEY,
    name                TEXT        NOT NULL UNIQUE,
    monthly_limit       BIGINT      NOT NULL CHECK (monthly_limit >= 0),
    requests_per_minute INTEGER     NOT NULL CHECK (requests_per_minute > 0),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE api_keys (
    id         UUID PRIMARY KEY,
    team_id    UUID        NOT NULL REFERENCES teams (id),
    key_hash   BYTEA       NOT NULL UNIQUE,
    prefix     TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked_at TIMESTAMPTZ
);

-- No CHECK on spent + held <= limit_amount: a provider billing above our maximum must still be recorded.
CREATE TABLE budgets (
    team_id      UUID   NOT NULL REFERENCES teams (id),
    period       DATE   NOT NULL CHECK (EXTRACT(DAY FROM period) = 1),
    limit_amount BIGINT NOT NULL CHECK (limit_amount >= 0),
    spent        BIGINT NOT NULL DEFAULT 0 CHECK (spent >= 0),
    held         BIGINT NOT NULL DEFAULT 0 CHECK (held >= 0),
    PRIMARY KEY (team_id, period)
);

CREATE TABLE requests (
    id              UUID PRIMARY KEY,
    team_id         UUID        NOT NULL REFERENCES teams (id),
    idempotency_key TEXT,
    body_hash       BYTEA       NOT NULL,
    model           TEXT        NOT NULL,
    streamed        BOOLEAN     NOT NULL,
    state           TEXT        NOT NULL CHECK (state IN ('RUNNING', 'SUCCEEDED', 'FAILED')),
    outcome         TEXT,
    saved_response  TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at     TIMESTAMPTZ,
    UNIQUE (team_id, idempotency_key)
);
CREATE INDEX requests_with_key ON requests (created_at) WHERE idempotency_key IS NOT NULL;

CREATE TABLE attempts (
    id          UUID PRIMARY KEY,
    request_id  UUID        NOT NULL REFERENCES requests (id),
    team_id     UUID        NOT NULL,
    period      DATE        NOT NULL,
    provider    TEXT        NOT NULL,
    model       TEXT        NOT NULL,
    hold_amount BIGINT      NOT NULL CHECK (hold_amount >= 0),
    state       TEXT        NOT NULL CHECK (state IN ('HELD', 'IN_FLIGHT', 'SETTLED', 'RELEASED')),
    outcome     TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at  TIMESTAMPTZ NOT NULL,
    sent_at     TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    FOREIGN KEY (team_id, period) REFERENCES budgets (team_id, period)
);
CREATE INDEX attempts_by_request ON attempts (request_id);
CREATE INDEX attempts_open ON attempts (expires_at) WHERE state IN ('HELD', 'IN_FLIGHT');

CREATE TABLE ledger (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    attempt_id    UUID        NOT NULL UNIQUE REFERENCES attempts (id),
    team_id       UUID        NOT NULL,
    period        DATE        NOT NULL,
    provider      TEXT        NOT NULL,
    model         TEXT        NOT NULL,
    input_tokens  BIGINT,
    output_tokens BIGINT,
    amount        BIGINT      NOT NULL CHECK (amount >= 0),
    label         TEXT        NOT NULL CHECK (label IN ('ACTUAL', 'ESTIMATED', 'UNKNOWN')),
    latency_ms    BIGINT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (team_id, period) REFERENCES budgets (team_id, period)
);
CREATE INDEX ledger_by_time ON ledger (created_at);
CREATE INDEX ledger_by_budget ON ledger (team_id, period);

CREATE FUNCTION ledger_is_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ledger rows are never edited or deleted';
END $$;
CREATE TRIGGER ledger_append_only BEFORE UPDATE OR DELETE ON ledger
    FOR EACH ROW EXECUTE FUNCTION ledger_is_append_only();

CREATE TABLE rate_windows (
    team_id UUID        NOT NULL REFERENCES teams (id),
    minute  TIMESTAMPTZ NOT NULL,
    count   INTEGER     NOT NULL,
    PRIMARY KEY (team_id, minute)
);
