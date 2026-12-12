CREATE TABLE problems (
    id              UUID PRIMARY KEY,
    slug            VARCHAR(80)  NOT NULL UNIQUE,
    title           VARCHAR(200) NOT NULL,
    statement_md    TEXT         NOT NULL,
    difficulty      VARCHAR(16)  NOT NULL,
    time_limit_ms   INT          NOT NULL,
    memory_limit_kb INT          NOT NULL,
    comparison_mode VARCHAR(16)  NOT NULL,
    published       BOOLEAN      NOT NULL DEFAULT FALSE,
    created_by      UUID         NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL
);

CREATE TABLE tags (
    id   UUID PRIMARY KEY,
    name VARCHAR(32) NOT NULL UNIQUE
);

CREATE TABLE problem_tags (
    problem_id UUID NOT NULL REFERENCES problems (id) ON DELETE CASCADE,
    tag_id     UUID NOT NULL REFERENCES tags (id) ON DELETE CASCADE,
    PRIMARY KEY (problem_id, tag_id)
);

CREATE TABLE test_sets (
    id             UUID PRIMARY KEY,
    problem_id     UUID         NOT NULL REFERENCES problems (id) ON DELETE CASCADE,
    version        INT          NOT NULL,
    storage_prefix VARCHAR(255) NOT NULL,
    num_tests      INT          NOT NULL,
    checksum       VARCHAR(64)  NOT NULL,
    active         BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at     TIMESTAMPTZ  NOT NULL,
    UNIQUE (problem_id, version)
);

CREATE TABLE test_cases (
    id            UUID PRIMARY KEY,
    test_set_id   UUID         NOT NULL REFERENCES test_sets (id) ON DELETE CASCADE,
    ordinal       INT          NOT NULL,
    input_key     VARCHAR(255) NOT NULL,
    output_key    VARCHAR(255) NOT NULL,
    input_sha256  VARCHAR(64)  NOT NULL,
    output_sha256 VARCHAR(64)  NOT NULL,
    is_sample     BOOLEAN      NOT NULL DEFAULT FALSE,
    UNIQUE (test_set_id, ordinal)
);

CREATE INDEX idx_test_sets_problem ON test_sets (problem_id);
CREATE INDEX idx_test_cases_set ON test_cases (test_set_id);
