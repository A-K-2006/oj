CREATE TABLE contests (
    id uuid PRIMARY KEY,
    name varchar(200) NOT NULL,
    start_time timestamptz NOT NULL,
    end_time timestamptz NOT NULL,
    freeze_minutes int NOT NULL DEFAULT 0,
    status varchar(16) NOT NULL,
    created_at timestamptz NOT NULL,
    CHECK (end_time > start_time),
    CHECK (freeze_minutes >= 0)
);

CREATE TABLE contest_registrations (
    contest_id uuid NOT NULL REFERENCES contests(id),
    user_id uuid NOT NULL,
    registered_at timestamptz NOT NULL,
    PRIMARY KEY (contest_id, user_id)
);

CREATE TABLE contest_problems (
    contest_id uuid NOT NULL REFERENCES contests(id),
    problem_id uuid NOT NULL,
    label varchar(8) NOT NULL,
    ordinal int NOT NULL,
    PRIMARY KEY (contest_id, problem_id),
    UNIQUE (contest_id, label),
    UNIQUE (contest_id, ordinal)
);
