-- Database-side results of one load-test run, as a single JSON object (run-benchmarks.sh saves
-- it as results/<strategy>/<scenario>.db.json). Counts cover every event in the schema; each
-- run starts from an empty database, so that is the warm-up event plus the scenario's events.
--
-- seats_claimed_by_more_than_one_hold counts seats that two or more holds ever claimed. It is
-- an exact oversell count in thundering_herd and idempotency_storm, where no hold is released
-- or expires during the run (TTL 10 minutes), so a seat may legitimately appear in only one
-- hold. In expiry_churn and steady_mixed seats are reused after expiry, so it is not
-- meaningful there; the invariant checker covers those runs.
SELECT json_build_object(
    'double_bookings',  (SELECT count(*) FROM seat_invariant_violations() WHERE violation = 'DOUBLE_BOOKING'),
    'double_holds',     (SELECT count(*) FROM seat_invariant_violations() WHERE violation = 'DOUBLE_HOLD'),
    'total_violations', (SELECT count(*) FROM seat_invariant_violations()),
    'violations_by_type', (SELECT coalesce(json_object_agg(violation, n), '{}'::json)
                           FROM (SELECT violation, count(*) AS n FROM seat_invariant_violations() GROUP BY violation) v),
    'holds_by_status', (SELECT coalesce(json_object_agg(status, n), '{}'::json)
                        FROM (SELECT status, count(*) AS n FROM hold GROUP BY status) h),
    'confirmed_bookings', (SELECT count(*) FROM booking WHERE status = 'CONFIRMED'),
    'booked_seats',       (SELECT count(*) FROM booking_seat WHERE status = 'CONFIRMED'),
    'seats_claimed_by_more_than_one_hold',
        (SELECT count(*) FROM (SELECT event_id, seat_id FROM hold_seat GROUP BY event_id, seat_id HAVING count(*) > 1) s),
    'users_with_more_than_one_hold_per_event',
        (SELECT count(*) FROM (SELECT user_id, event_id FROM hold GROUP BY user_id, event_id HAVING count(*) > 1) u)
);
