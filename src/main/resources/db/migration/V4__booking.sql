CREATE TABLE booking (
    id          uuid        PRIMARY KEY,
    hold_id     uuid        NOT NULL UNIQUE REFERENCES hold (id),   -- a hold becomes at most one booking
    event_id    uuid        NOT NULL REFERENCES event (id),
    user_id     text        NOT NULL,
    total_cents bigint      NOT NULL CHECK (total_cents >= 0),
    status      text        NOT NULL CHECK (status IN ('CONFIRMED', 'CANCELLED')),
    created_at  timestamptz NOT NULL DEFAULT now()
);

-- status is copied from booking on purpose: a partial unique index can only filter on
-- columns of its own table, and the "one confirmed booking per seat" index needs it
-- (see db/guard). Cancelling a booking updates both rows in one transaction.
CREATE TABLE booking_seat (
    booking_id uuid NOT NULL REFERENCES booking (id),
    event_id   uuid NOT NULL,
    seat_id    text NOT NULL,
    status     text NOT NULL CHECK (status IN ('CONFIRMED', 'CANCELLED')),
    PRIMARY KEY (booking_id, seat_id),
    FOREIGN KEY (event_id, seat_id) REFERENCES event_seat (event_id, seat_id)
);
