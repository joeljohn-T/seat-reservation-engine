-- The invariant checker: returns one row per broken rule, so "no rows" means the data is
-- consistent. It lives in the database as a function so that scripts/check_invariants.sql
-- (run after load tests) and the Java test helper use exactly the same definition.
--
-- Pass an event id to check one event, or NULL to check everything.
CREATE FUNCTION seat_invariant_violations(p_event_id uuid DEFAULT NULL)
RETURNS TABLE (violation text, event_id uuid, seat_id text, detail text)
LANGUAGE sql STABLE
AS $$
    -- 1. A seat claimed by more than one ACTIVE hold.
    SELECT 'DOUBLE_HOLD', hs.event_id, hs.seat_id, count(*) || ' active holds'
    FROM hold_seat hs
    JOIN hold h ON h.id = hs.hold_id
    WHERE h.status = 'ACTIVE' AND (p_event_id IS NULL OR hs.event_id = p_event_id)
    GROUP BY hs.event_id, hs.seat_id
    HAVING count(*) > 1

    UNION ALL
    -- 2. A seat with more than one CONFIRMED booking: a double booking.
    SELECT 'DOUBLE_BOOKING', bs.event_id, bs.seat_id, count(*) || ' confirmed bookings'
    FROM booking_seat bs
    WHERE bs.status = 'CONFIRMED' AND (p_event_id IS NULL OR bs.event_id = p_event_id)
    GROUP BY bs.event_id, bs.seat_id
    HAVING count(*) > 1

    UNION ALL
    -- 3. A HELD seat whose hold_id is not an ACTIVE hold that lists this seat.
    SELECT 'HELD_WITHOUT_ACTIVE_HOLD', es.event_id, es.seat_id, 'hold_id ' || es.hold_id
    FROM event_seat es
    WHERE es.status = 'HELD' AND (p_event_id IS NULL OR es.event_id = p_event_id)
      AND NOT EXISTS (
          SELECT 1 FROM hold_seat hs JOIN hold h ON h.id = hs.hold_id
          WHERE hs.hold_id = es.hold_id AND hs.event_id = es.event_id AND hs.seat_id = es.seat_id
            AND h.status = 'ACTIVE')

    UNION ALL
    -- 4. An ACTIVE hold listing a seat that is not HELD by that hold.
    SELECT 'ACTIVE_HOLD_SEAT_NOT_HELD', hs.event_id, hs.seat_id, 'hold ' || hs.hold_id
    FROM hold_seat hs
    JOIN hold h ON h.id = hs.hold_id
    JOIN event_seat es ON es.event_id = hs.event_id AND es.seat_id = hs.seat_id
    WHERE h.status = 'ACTIVE' AND (p_event_id IS NULL OR hs.event_id = p_event_id)
      AND (es.status <> 'HELD' OR es.hold_id IS DISTINCT FROM hs.hold_id)

    UNION ALL
    -- 5. A BOOKED seat without a matching CONFIRMED booking row.
    SELECT 'BOOKED_WITHOUT_CONFIRMED_BOOKING', es.event_id, es.seat_id, 'booking_id ' || es.booking_id
    FROM event_seat es
    WHERE es.status = 'BOOKED' AND (p_event_id IS NULL OR es.event_id = p_event_id)
      AND NOT EXISTS (
          SELECT 1 FROM booking_seat bs
          WHERE bs.booking_id = es.booking_id AND bs.event_id = es.event_id AND bs.seat_id = es.seat_id
            AND bs.status = 'CONFIRMED')

    UNION ALL
    -- 6. A CONFIRMED booking row whose seat is not BOOKED by that booking.
    SELECT 'CONFIRMED_BOOKING_SEAT_NOT_BOOKED', bs.event_id, bs.seat_id, 'booking ' || bs.booking_id
    FROM booking_seat bs
    JOIN event_seat es ON es.event_id = bs.event_id AND es.seat_id = bs.seat_id
    WHERE bs.status = 'CONFIRMED' AND (p_event_id IS NULL OR bs.event_id = p_event_id)
      AND (es.status <> 'BOOKED' OR es.booking_id IS DISTINCT FROM bs.booking_id)
$$;
