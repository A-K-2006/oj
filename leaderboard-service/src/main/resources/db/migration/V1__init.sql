CREATE TABLE processed_events (
    event_id uuid PRIMARY KEY,
    processed_at timestamptz NOT NULL
);

CREATE TABLE standings (
    contest_id uuid NOT NULL,
    user_id uuid NOT NULL,
    solved int NOT NULL DEFAULT 0,
    penalty_minutes bigint NOT NULL DEFAULT 0,
    per_problem jsonb NOT NULL DEFAULT '{}',
    updated_at timestamptz NOT NULL,
    PRIMARY KEY (contest_id, user_id)
);
