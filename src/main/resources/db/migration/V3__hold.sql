CREATE TABLE hold (
    id         uuid        PRIMARY KEY,
    event_id   uuid        NOT NULL REFERENCES event (id),
    user_id    text        NOT NULL,
    status     text        NOT NULL CHECK (status IN ('ACTIVE', 'CONFIRMED', 'EXPIRED', 'RELEASED')),
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

-- Which seats a hold covers. Kept even after the hold ends, as history.
CREATE TABLE hold_seat (
    hold_id  uuid NOT NULL REFERENCES hold (id),
    event_id uuid NOT NULL,
    seat_id  text NOT NULL,
    PRIMARY KEY (hold_id, seat_id),
    FOREIGN KEY (event_id, seat_id) REFERENCES event_seat (event_id, seat_id)
);

-- Rule "at most 1 active hold per user per event", enforced by the database so two
-- concurrent requests from the same user cannot both slip past a check in Java.
CREATE UNIQUE INDEX hold_one_active_per_user ON hold (event_id, user_id) WHERE status = 'ACTIVE';

-- The expiry sweeper scans active holds by expires_at; a partial index keeps that scan small.
CREATE INDEX hold_active_by_expiry ON hold (expires_at) WHERE status = 'ACTIVE';
