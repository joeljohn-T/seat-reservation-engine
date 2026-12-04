-- A venue and its physical layout. The layout is stored as one row per seat (venue_seat)
-- rather than as a JSON blob, so creating an event can copy it with a single INSERT ... SELECT.
CREATE TABLE venue (
    id         uuid        PRIMARY KEY,
    name       text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE venue_seat (
    venue_id    uuid    NOT NULL REFERENCES venue (id),
    seat_id     text    NOT NULL,             -- e.g. 'A-12' (row label + seat number)
    section     text    NOT NULL,
    row_label   text    NOT NULL,
    seat_number integer NOT NULL CHECK (seat_number > 0),
    PRIMARY KEY (venue_id, seat_id)
);
