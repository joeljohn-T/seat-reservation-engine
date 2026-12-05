// Seeding: creates the load-test venues and events and prints their ids.
//
//   docker compose --profile loadtest run --rm --no-deps k6 run --quiet /scripts/seed.js
//
//   - a big venue of 10,000 seats (20 rows x 500) with one event  (used by expiry_churn);
//   - a small hot event of 100 seats (10 rows x 10)              (used by thundering_herd);
//   - a 1,000-seat event (20 rows x 50)                          (used by steady_mixed and
//     idempotency_storm).
//
// The scenarios don't need this: each one creates the same kind of events in its own setup(),
// so every run starts on fresh seats. Use this to get events for manual testing, the Swagger
// UI or Grafana.
import { createEvent, createVenue } from './lib/seed.js';

export const options = { vus: 1, iterations: 1 };

export default function () {
  const created = [
    ['big', createVenue('Big arena (10,000 seats)', 20, 500)],
    ['hot', createVenue('Small club (100 seats)', 10, 10)],
    ['medium', createVenue('Theatre (1,000 seats)', 20, 50)],
  ].map(([label, venue]) => {
    const event = createEvent(venue, `${label} event`);
    return { label, venueId: venue.venueId, eventId: event.eventId, seats: event.seats };
  });
  created.forEach((e) => console.log(`${e.label}: event ${e.eventId} (${e.seats} seats, venue ${e.venueId})`));
}

export function handleSummary() {
  return {};
}
