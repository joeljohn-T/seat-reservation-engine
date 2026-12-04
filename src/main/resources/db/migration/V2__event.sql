CREATE TABLE event (
    id         uuid        PRIMARY KEY,
    venue_id   uuid        NOT NULL REFERENCES venue (id),
    name       text        NOT NULL,
    starts_at  timestamptz NOT NULL,
    status     text        NOT NULL CHECK (status IN ('SCHEDULED', 'ON_SALE', 'CLOSED')),
    created_at timestamptz NOT NULL DEFAULT now()
);

-- One row per seat per event: this is the row every concurrency strategy fights over.
CREATE TABLE event_seat (
    event_id    uuid        NOT NULL REFERENCES event (id),
    seat_id     text        NOT NULL,
    section     text        NOT NULL,
    row_label   text        NOT NULL,
    seat_number integer     NOT NULL,
    price_cents integer     NOT NULL CHECK (price_cents >= 0),
    status      text        NOT NULL DEFAULT 'AVAILABLE' CHECK (status IN ('AVAILABLE', 'HELD', 'BOOKED')),
    hold_id     uuid,
    booking_id  uuid,
    version     bigint      NOT NULL DEFAULT 0,       -- bumped on every change (optimistic locking)
    updated_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (event_id, seat_id),
    -- The status must agree with the pointer columns, so a bug can't leave e.g. a HELD seat without a hold.
    CONSTRAINT event_seat_status_consistent CHECK (
        (status = 'AVAILABLE' AND hold_id IS NULL AND booking_id IS NULL)
     OR (status = 'HELD'      AND hold_id IS NOT NULL AND booking_id IS NULL)
     OR (status = 'BOOKED'    AND booking_id IS NOT NULL)
    )
);
