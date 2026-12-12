CREATE TABLE notifications (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    seq int NOT NULL,
    type varchar(32) NOT NULL,
    payload jsonb NOT NULL DEFAULT '{}',
    read_at timestamptz,
    created_at timestamptz NOT NULL,
    UNIQUE (user_id, seq)
);

CREATE INDEX idx_notifications_user_seq ON notifications (user_id, seq);
