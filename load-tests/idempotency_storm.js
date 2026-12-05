// Scenario 3: idempotency storm.
//
// A client with a flaky network retries aggressively: every user sends the SAME hold request
// (same Idempotency-Key, same body) 8 times at once, then the same confirm 10 times at once,
// then one late retry of each. The server must run each request exactly once and answer every
// copy with the same response.
//
// What it checks, per user:
//   - all 201 answers to the hold carry the same hold id (otherwise duplicate_executions > 0),
//     and the same for the booking id on confirm;
//   - every 201 body is the same JSON (compared with keys sorted, because replays come back
//     from a jsonb column with a different key order);
//   - how many copies were replays (Idempotent-Replayed: true) and how many waited too long
//     and got 409 IDEMPOTENCY_KEY_IN_PROGRESS.
// run-benchmarks.sh then checks in SQL that there is exactly one hold and one booking per user.
//
// Hold copies are kept at 8 + 1 late retry = 9, inside the per-user rate-limit burst of 10:
// this scenario tests idempotency, not the rate limiter. Each user has its own seats, so
// there are no seat conflicts either.
import http from 'k6/http';
import { Counter } from 'k6/metrics';
import {
  API, body, confirmDuration, confirmsOk, holdDuration, jsonHeaders, newKey, recordHoldOutcome, track,
} from './lib/api.js';
import { createEvent, createVenue, runId } from './lib/seed.js';
import { errorBreakdownThresholds, trendStats, writeSummary } from './lib/summary.js';

const USERS = parseInt(__ENV.USERS || '200', 10);
const HOLD_COPIES = 8;
const CONFIRM_COPIES = 10;
const ROWS = 20;
const SEATS_PER_ROW = 50;
const SEATS_PER_USER = 4;
const USERS_PER_ROW = Math.floor(SEATS_PER_ROW / SEATS_PER_USER);

const duplicateExecutions = new Counter('duplicate_executions');
const mismatchedBodies = new Counter('mismatched_bodies');
const replayed = new Counter('replayed_responses');
const inProgress = new Counter('in_progress_409');
const keysTested = new Counter('keys_tested');

export const options = {
  scenarios: {
    storm: { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '3m' },
  },
  // Let one http.batch send all its copies at the same time (k6's default is 6 per host).
  batch: CONFIRM_COPIES,
  batchPerHost: CONFIRM_COPIES,
  thresholds: Object.assign({
    duplicate_executions: ['count==0'],
    mismatched_bodies: ['count==0'],
    in_progress_409: ['count>=0'],
  }, errorBreakdownThresholds),
  summaryTrendStats: trendStats,
};

export function setup() {
  if (USERS > ROWS * USERS_PER_ROW) {
    throw new Error(`at most ${ROWS * USERS_PER_ROW} users fit on the event`);
  }
  const venue = createVenue('storm venue', ROWS, SEATS_PER_ROW);
  return Object.assign(createEvent(venue, 'storm event (1,000 seats)'), { run: runId() });
}

/** JSON with object keys sorted, so two bodies compare equal whatever their key order. */
function canonical(value) {
  if (Array.isArray(value)) {
    return `[${value.map(canonical).join(',')}]`;
  }
  if (value && typeof value === 'object') {
    return `{${Object.keys(value).sort().map((k) => `${JSON.stringify(k)}:${canonical(value[k])}`).join(',')}}`;
  }
  return JSON.stringify(value);
}

// Checks one key's answers. Returns the id the server created, or null if none succeeded.
function inspect(responses) {
  keysTested.add(1);
  const ok = responses.filter((r) => r.status === 201);
  const ids = new Set(ok.map((r) => body(r).id));
  if (ids.size > 1) {
    duplicateExecutions.add(ids.size - 1);
  }
  if (new Set(ok.map((r) => canonical(body(r)))).size > 1) {
    mismatchedBodies.add(1);
  }
  responses.forEach((r) => {
    if (r.headers['Idempotent-Replayed'] === 'true') {
      replayed.add(1);
    }
    if (r.status === 409 && body(r) && body(r).code === 'IDEMPOTENCY_KEY_IN_PROGRESS') {
      inProgress.add(1);
    }
  });
  return ids.size === 1 ? [...ids][0] : null;
}

// Sends `copies` identical requests at once and records each like api.js does.
function storm(copies, url, payload, headers, endpoint, trend) {
  const request = ['POST', url, payload, { headers, tags: { name: `POST ${endpoint} (storm)`, endpoint } }];
  const started = Date.now();
  const responses = http.batch(Array(copies).fill(request));
  responses.forEach((r) => {
    trend.add(r.timings.duration);
    // 409 IN_PROGRESS is a legitimate answer to a duplicate, so it is not an error.
    track(r, endpoint, [201, 409], started);
  });
  return responses;
}

export default function (data) {
  const i = __VU - 1;
  const row = Math.floor(i / USERS_PER_ROW) + 1;
  const first = (i % USERS_PER_ROW) * SEATS_PER_USER + 1;
  const seats = [];
  for (let n = first; n < first + SEATS_PER_USER; n++) {
    seats.push(`R${row}-${n}`);
  }
  const user = `storm-${data.run}-${__VU}`;

  // Hold: 8 simultaneous copies, then one late retry after they have all finished.
  const holdKey = newKey();
  const holdUrl = `${API}/events/${data.eventId}/holds`;
  const holdBody = JSON.stringify({ seatIds: seats });
  const holds = storm(HOLD_COPIES, holdUrl, holdBody, jsonHeaders(user, holdKey), 'hold', holdDuration);
  const lateHold = storm(1, holdUrl, holdBody, jsonHeaders(user, holdKey), 'hold', holdDuration);
  const holdId = inspect(holds.concat(lateHold));
  if (holdId) {
    // Count the seats once per key, not once per copy.
    recordHoldOutcome(holds.find((r) => r.status === 201), seats.length);
  } else {
    return;
  }

  // Confirm: 10 simultaneous copies (the mock payment takes 100 ms, so most copies arrive
  // while the first is still running and must wait for its answer), then one late retry.
  const confirmKey = newKey();
  const confirmUrl = `${API}/holds/${holdId}/confirm`;
  const confirms = storm(CONFIRM_COPIES, confirmUrl, null, jsonHeaders(user, confirmKey), 'confirm', confirmDuration);
  const lateConfirm = storm(1, confirmUrl, null, jsonHeaders(user, confirmKey), 'confirm', confirmDuration);
  if (inspect(confirms.concat(lateConfirm))) {
    confirmsOk.add(1);
  }
}

export const handleSummary = writeSummary('idempotency_storm', (data) => {
  const count = (name) => (data.metrics[name] ? data.metrics[name].values.count : 0);
  return {
    users: USERS,
    copiesPerKey: { hold: HOLD_COPIES + 1, confirm: CONFIRM_COPIES + 1 },
    keysTested: count('keys_tested'),
    duplicateExecutions: count('duplicate_executions'),
    mismatchedBodies: count('mismatched_bodies'),
    replayedResponses: count('replayed_responses'),
    inProgress409: count('in_progress_409'),
  };
});
