// Warm-up, run by run-benchmarks.sh before every measured scenario (its numbers are not reported).
//
// A freshly started JVM interprets bytecode and compiles hot methods as it goes, and the
// connection pools have never been used. Without a warm-up the first scenario would measure
// that start-up cost (a cold herd showed hold p50 of ~500 ms) instead of the strategy.
//
// It runs every endpoint the scenarios use, at a moderate rate, on its own event. Each
// iteration takes a different seat, so no two requests ever compete: even the naive strategy
// can't break anything here, and the invariant checker stays clean.
import exec from 'k6/execution';
import { body, confirm, holdSeats, release, seatMap } from './lib/api.js';
import { createEvent, createVenue, runId } from './lib/seed.js';

const RATE = 100;
const SECONDS = 20;
const SEATS_PER_ROW = 100;

export const options = {
  scenarios: {
    warmup: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: `${SECONDS}s`,
      preAllocatedVUs: 50,
      maxVUs: 300,
    },
  },
};

export function setup() {
  // One seat per iteration: RATE * SECONDS seats.
  const venue = createVenue('warm-up venue', Math.ceil((RATE * SECONDS) / SEATS_PER_ROW), SEATS_PER_ROW);
  return Object.assign(createEvent(venue, 'warm-up event'), { run: runId() });
}

export default function (data) {
  const i = exec.scenario.iterationInTest;
  const user = `warmup-${data.run}-${i}`;
  const seat = `R${Math.floor(i / SEATS_PER_ROW) + 1}-${(i % SEATS_PER_ROW) + 1}`;
  seatMap(data.eventId);
  const res = holdSeats(data.eventId, user, [seat]);
  if (res.status === 201) {
    if (i % 2 === 0) {
      confirm(body(res).id, user);
    } else {
      release(body(res).id, user);
    }
  }
}

// No report files: warm-up numbers are not results.
export function handleSummary() {
  return {};
}
