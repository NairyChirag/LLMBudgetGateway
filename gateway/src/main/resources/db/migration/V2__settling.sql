-- What a hold was based on, so settling uses the prices in force when it was placed.
ALTER TABLE attempts
    ADD COLUMN max_input_tokens BIGINT NOT NULL,
    ADD COLUMN input_price      BIGINT NOT NULL,
    ADD COLUMN output_price     BIGINT NOT NULL;

-- created_at stays the same when an idempotent request runs again. This does not.
ALTER TABLE requests ADD COLUMN started_at TIMESTAMPTZ NOT NULL DEFAULT now();
CREATE INDEX requests_running ON requests (started_at) WHERE state = 'RUNNING';
