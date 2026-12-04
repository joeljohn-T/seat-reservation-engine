-- LAST LINE OF DEFENCE AGAINST DOUBLE BOOKING.
-- Whatever strategy is active (and whatever bugs it has), Postgres refuses to store two
-- CONFIRMED booking rows for the same seat of the same event. Cancelled rows are excluded
-- by the WHERE clause, so a seat can be re-booked after a cancellation.
--
-- This file lives in its own Flyway location (db/guard) only so that the deliberately broken
-- "naive" demo can run in a throwaway schema without it. Every real schema always gets it.
CREATE UNIQUE INDEX booking_seat_one_confirmed_per_seat
    ON booking_seat (event_id, seat_id)
    WHERE status = 'CONFIRMED';
