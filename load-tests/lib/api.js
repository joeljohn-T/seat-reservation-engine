// Thin wrappers around the seat-engine API, shared by every k6 scenario.
//
// Every call records its latency in its own Trend (hold_duration, confirm_duration, ...), so
// the summary reports p50/p95/p99 per endpoint, not one number mixing fast reads with slow
// confirms. Outcomes are counted with the metrics below:
//   - a 409 SEAT_UNAVAILABLE on a hold is a *conflict*: the system correctly said "no";
//   - an *error* is anything the scenario didn't expect: a 5xx (500 bug, 503 pool/lock
//     contention), a network failure (status 0), or an unexpected 4xx such as 429.
import http from 'k6/http';
import { Counter, Rate, Trend } from 'k6/metrics';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
export const API = `${BASE_URL}/api/v1`;

export const holdDuration = new Trend('hold_duration', true);
export const confirmDuration = new Trend('confirm_duration', true);
export const releaseDuration = new Trend('release_duration', true);
export const seatMapDuration = new Trend('seatmap_duration', true);

export const holdsOk = new Counter('holds_ok');
export const holdsConflict = new Counter('holds_conflict');
// Seats handed out by successful holds. If this is larger than the event's seat count, some
// seat was given to more than one user: an oversell.
export const seatsGranted = new Counter('seats_granted');
export const confirmsOk = new Counter('confirms_ok');
export const errors = new Counter('errors');
// Share of hold attempts that got 409 SEAT_UNAVAILABLE.
export const conflictRate = new Rate('conflict_rate');
// Share of all requests that were errors (see above).
export const errorRate = new Rate('error_rate');

// Wall-clock start and end of every request (ms since epoch). min(start) and max(end) give the
// real load window, so requests/second is not diluted by setup() or teardown() time.
const reqStart = new Trend('req_start_ms');
const reqEnd = new Trend('req_end_ms');

export function newKey() {
  return crypto.randomUUID();
}

export function jsonHeaders(userId, idempotencyKey) {
  const headers = { 'Content-Type': 'application/json', 'X-User-Id': userId };
  if (idempotencyKey) {
    headers['Idempotency-Key'] = idempotencyKey;
  }
  return headers;
}

/** Parsed JSON body, or null for an empty or non-JSON body (e.g. a network error). */
export function body(res) {
  try {
    return res.json();
  } catch (e) {
    return null;
  }
}

function problemCode(res) {
  const b = body(res);
  return b && b.code ? b.code : '';
}

// Records the timing window and, if the status is not one of `expected`, an error tagged with
// what went wrong so the summary shows e.g. errors{endpoint:hold,status:503,code:CONTENTION}.
export function track(res, endpoint, expected, started) {
  reqStart.add(started);
  reqEnd.add(Date.now());
  const ok = expected.includes(res.status);
  errorRate.add(!ok);
  if (!ok) {
    errors.add(1, { endpoint, status: String(res.status), code: problemCode(res) });
  }
  return ok;
}

/**
 * POST /events/{id}/holds. Returns the response; counts success, conflict, seats granted.
 * `key` defaults to a fresh Idempotency-Key (one attempt = one key).
 */
export function holdSeats(eventId, userId, seatIds, key = newKey()) {
  const started = Date.now();
  const res = http.post(`${API}/events/${eventId}/holds`, JSON.stringify({ seatIds }), {
    headers: jsonHeaders(userId, key),
    tags: { name: 'POST /events/{id}/holds', endpoint: 'hold' },
  });
  holdDuration.add(res.timings.duration);
  track(res, 'hold', [201, 409], started);
  recordHoldOutcome(res, seatIds.length);
  return res;
}

/** Counts a hold response that was sent some other way (e.g. inside http.batch). */
export function recordHoldOutcome(res, seatCount) {
  if (res.status === 201) {
    holdsOk.add(1);
    seatsGranted.add(seatCount);
    conflictRate.add(false);
  } else if (res.status === 409 && problemCode(res) === 'SEAT_UNAVAILABLE') {
    holdsConflict.add(1);
    conflictRate.add(true);
  }
}

/** POST /holds/{id}/confirm: mock payment, then the booking. 201 is the only success. */
export function confirm(holdId, userId, key = newKey()) {
  const started = Date.now();
  const res = http.post(`${API}/holds/${holdId}/confirm`, null, {
    headers: jsonHeaders(userId, key),
    tags: { name: 'POST /holds/{id}/confirm', endpoint: 'confirm' },
  });
  confirmDuration.add(res.timings.duration);
  if (track(res, 'confirm', [201], started)) {
    confirmsOk.add(1);
  }
  return res;
}

/** DELETE /holds/{id}: release early. */
export function release(holdId, userId) {
  const started = Date.now();
  const res = http.del(`${API}/holds/${holdId}`, null, {
    headers: jsonHeaders(userId),
    tags: { name: 'DELETE /holds/{id}', endpoint: 'release' },
  });
  releaseDuration.add(res.timings.duration);
  track(res, 'release', [204], started);
  return res;
}

/** GET /events/{id}/seats: the (cached) seat map. */
export function seatMap(eventId) {
  const started = Date.now();
  const res = http.get(`${API}/events/${eventId}/seats`, {
    tags: { name: 'GET /events/{id}/seats', endpoint: 'seatmap' },
  });
  seatMapDuration.add(res.timings.duration);
  track(res, 'seatmap', [200], started);
  return res;
}

/** GET /events/{id}: available/held/booked counts straight from Postgres. Not timed. */
export function eventCounts(eventId) {
  const res = http.get(`${API}/events/${eventId}`, { tags: { name: 'GET /events/{id}', endpoint: 'event' } });
  if (res.status !== 200) {
    throw new Error(`GET event ${eventId} returned ${res.status}: ${res.body}`);
  }
  return res.json().seats;
}

/** A random integer in [min, max]. */
export function randomInt(min, max) {
  return min + Math.floor(Math.random() * (max - min + 1));
}

/**
 * `count` adjacent seats in one random row, the way real users pick seats together.
 * Seat ids follow the server's `<rowLabel>-<seatNumber>` format; rows are labelled by
 * seed.js as R1..Rn.
 */
export function adjacentSeats(layout, count) {
  const row = randomInt(1, layout.rows);
  const first = randomInt(1, layout.seatsPerRow - count + 1);
  const seats = [];
  for (let n = first; n < first + count; n++) {
    seats.push(`R${row}-${n}`);
  }
  return seats;
}
