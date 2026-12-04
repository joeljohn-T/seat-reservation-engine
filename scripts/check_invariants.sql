-- Checks that no seat is double-held or double-booked and that every seat's status agrees
-- with the hold and booking tables. Run it after every load test:
--
--   docker compose exec -T postgres psql -U seats -d seats < scripts/check_invariants.sql
--
-- For the naive demo schema, point the session at it first:
--
--   docker compose exec -T -e PGOPTIONS='-c search_path=naive' postgres psql -U seats -d seats < scripts/check_invariants.sql
--
-- The rules themselves live in the seat_invariant_violations() function (Flyway migration V6).

\echo '--- violations by type (no rows = consistent) ---'
SELECT violation, count(*) AS seats
FROM seat_invariant_violations()
GROUP BY violation
ORDER BY violation;

\echo '--- headline numbers ---'
SELECT
    count(*) FILTER (WHERE violation = 'DOUBLE_BOOKING') AS double_bookings,
    count(*) FILTER (WHERE violation = 'DOUBLE_HOLD')    AS double_holds,
    count(*)                                             AS total_violations
FROM seat_invariant_violations();

\echo '--- first 20 violations ---'
SELECT * FROM seat_invariant_violations() ORDER BY violation, event_id, seat_id LIMIT 20;
