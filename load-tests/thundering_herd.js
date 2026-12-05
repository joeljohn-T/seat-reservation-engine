// Scenario 1: thundering herd.
//
// A ticket drop: 2,000 users (one VU each) are released at the same moment, all after the
// same 100 seats. Each tries to hold 1-4 adjacent seats; the ones who get a hold confirm it
// (mock payment, then booking). This is the worst case for contention: almost every request
// collides with another one on the same rows.
//
// What it shows:
//   - how each strategy handles the losers (409 conflicts) and how fast it says "no";
//   - p95/p99 latency for hold and confirm under a burst;
//   - errors: 503 CONTENTION (lock or pool timeouts), 500s (naive's oversold holds failing
//     at confirm);
//   - seats_granted vs the 100 seats that exist: more than 100 means seats were oversold.
//     run-benchmarks.sh also counts oversold seats exactly, in SQL, after the run.
//
//   docker compose --profile loadtest run --rm --no-deps -e STRATEGY=optimistic k6 run /scripts/thundering_herd.js
import { adjacentSeats, body, confirm, holdSeats, randomInt } from './lib/api.js';
import { createEvent, createVenue, runId } from './lib/seed.js';
import { errorBreakdownThresholds, trendStats, writeSummary } from './lib/summary.js';

const VUS = parseInt(__ENV.VUS || '2000', 10);

export const options = {
  scenarios: {
    // Every VU runs exactly one iteration, and all VUs start together: a burst, not a ramp.
    herd: { executor: 'per-vu-iterations', vus: VUS, iterations: 1, maxDuration: '3m' },
  },
  thresholds: errorBreakdownThresholds,
  summaryTrendStats: trendStats,
};

export function setup() {
  const venue = createVenue('herd venue', 10, 10);
  const event = createEvent(venue, 'hot event (100 seats)');
  return Object.assign(event, { run: runId() });
}

export default function (data) {
  // One user per VU: the per-user rate limit and "one active hold per user" never interfere.
  const user = `herd-${data.run}-${__VU}`;
  const res = holdSeats(data.eventId, user, adjacentSeats(data.layout, randomInt(1, 4)));
  if (res.status === 201) {
    confirm(body(res).id, user);
  }
}

export const handleSummary = writeSummary('thundering_herd', (data) => {
  const seats = data.setup_data ? data.setup_data.seats : null;
  const granted = data.metrics.seats_granted ? data.metrics.seats_granted.values.count : 0;
  return {
    vus: VUS,
    eventId: data.setup_data ? data.setup_data.eventId : null,
    eventSeats: seats,
    // A lower bound on oversold seats (the exact number comes from SQL after the run).
    seatsGrantedOverCapacity: seats === null ? null : Math.max(0, granted - seats),
  };
});
