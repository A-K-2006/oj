CREATE TABLE submissions (
    id                UUID PRIMARY KEY,
    user_id           UUID         NOT NULL,
    problem_id        UUID         NOT NULL,
    contest_id        UUID,
    language          VARCHAR(16)  NOT NULL,
    code              TEXT         NOT NULL,
    status            VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    execution_time_ms INT,
    memory_used_kb    INT,
    error_message     TEXT,
    idempotency_key   VARCHAR(128) NOT NULL,
    test_set_id       UUID         NOT NULL,
    created_at        TIMESTAMPTZ  NOT NULL,
    updated_at        TIMESTAMPTZ  NOT NULL,
    UNIQUE (user_id, idempotency_key)
);

CREATE TABLE submission_events (
    id            UUID PRIMARY KEY,
    submission_id UUID        NOT NULL REFERENCES submissions (id) ON DELETE CASCADE,
    seq           INT         NOT NULL,
    status        VARCHAR(16) NOT NULL,
    detail        JSONB,
    created_at    TIMESTAMPTZ NOT NULL,
    UNIQUE (submission_id, seq)
);

CREATE TABLE outbox (
    id             UUID PRIMARY KEY,
    aggregate_type VARCHAR(32)  NOT NULL,
    routing_key    VARCHAR(64)  NOT NULL,
    payload        JSONB        NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL,
    published_at   TIMESTAMPTZ
);

CREATE INDEX idx_submissions_user ON submissions (user_id, created_at DESC);
CREATE INDEX idx_submissions_problem ON submissions (problem_id);
CREATE INDEX idx_submission_events_sub ON submission_events (submission_id, seq);
CREATE INDEX idx_outbox_pending ON outbox (created_at) WHERE published_at IS NULL;
