// Scenario 4: expiry churn.
//
// Window shoppers: a steady stream of new users each hold 1-4 seats on the 10,000-seat event
// and then walk away without confirming or releasing. Only expiry gives those seats back. The
// app runs with a short hold TTL (run-benchmarks.sh starts it with RESERVATION_HOLD_TTL=10s), so
// thousands of holds expire during the run and the sweeper has real work to do.
//
// What it shows:
//   - whether the sweeper keeps up: run-benchmarks.sh polls Postgres every second for the
//     oldest ACTIVE hold that is already past its expiry (the "sweeper lag");
//   - after the load stops, teardown waits TTL + two sweep intervals and checks that no seat
//     is still HELD (held_after_wait must be 0);
//   - hold latency and conflict rate while seats keep cycling between HELD and AVAILABLE.
//     For the redis strategy this also covers Redis keys expiring on their own (same TTL).
import { check, sleep } from 'k6';
import exec from 'k6/execution';
import { Gauge } from 'k6/metrics';
import { adjacentSeats, eventCounts, holdSeats, randomInt } from './lib/api.js';
import { createEvent, createVenue, runId } from './lib/seed.js';
import { errorBreakdownThresholds, trendStats, writeSummary } from './lib/summary.js';

const RATE = parseInt(__ENV.RATE || '200', 10);
const SECONDS = parseInt(__ENV.SECONDS || '120', 10);
// Must match the app's RESERVATION_HOLD_TTL and the sweeper interval (5s by default).
const HOLD_TTL_SECONDS = parseInt(__ENV.HOLD_TTL_SECONDS || '10', 10);
const SWEEP_INTERVAL_SECONDS = 5;

const heldAfterWait = new Gauge('held_after_wait');
const availableAfterWait = new Gauge('available_after_wait');

export const options = {
  scenarios: {
    churn: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: `${SECONDS}s`,
      preAllocatedVUs: 100,
      maxVUs: 1000,
    },
  },
  teardownTimeout: '2m',
  thresholds: Object.assign({ held_after_wait: ['value==0'] }, errorBreakdownThresholds),
  summaryTrendStats: trendStats,
};

export function setup() {
  // 20 rows x 500 seats = the 10,000-seat venue.
  const venue = createVenue('churn venue (10,000 seats)', 20, 500);
  return Object.assign(createEvent(venue, 'churn event'), { run: runId() });
}

export default function (data) {
  // A new user every iteration: each one holds once and never comes back.
  const user = `churn-${data.run}-${exec.scenario.iterationInTest}`;
  holdSeats(data.eventId, user, adjacentSeats(data.layout, randomInt(1, 4)));
}

export function teardown(data) {
  // The last holds expire HOLD_TTL after they were made; the sweeper then needs up to one
  // interval to notice and one more as margin.
  sleep(HOLD_TTL_SECONDS + 2 * SWEEP_INTERVAL_SECONDS);
  const seats = eventCounts(data.eventId);
  heldAfterWait.add(seats.held);
  availableAfterWait.add(seats.available);
  check(seats, { 'every expired seat is AVAILABLE again': (s) => s.held === 0 && s.available === s.total });
}

export const handleSummary = writeSummary('expiry_churn', (data) => {
  const gauge = (name) => (data.metrics[name] ? data.metrics[name].values.value : null);
  return {
    targetHoldsPerSecond: RATE,
    seconds: SECONDS,
    holdTtlSeconds: HOLD_TTL_SECONDS,
    eventSeats: data.setup_data ? data.setup_data.seats : null,
    heldAfterWait: gauge('held_after_wait'),
    availableAfterWait: gauge('available_after_wait'),
    droppedIterations: data.metrics.dropped_iterations ? data.metrics.dropped_iterations.values.count : 0,
  };
});
