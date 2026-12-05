// Scenario 2: steady mixed traffic, stepped up until latency breaks.
//
// Realistic browsing. Each iteration is one user visit, and out of every 95 visits
//   80  look at the seat map                 -> GET seats
//   10  hold 1-4 seats, then abandon them    -> POST hold (the seats come back on expiry)
//    5  hold 1-4 seats, then pay             -> POST hold + POST confirm
// which is 100 requests: 80 reads, 15 holds, 5 confirms, the 80/15/5 mix the spec asks for.
//
// The arrival rate goes up in steps (one constant-arrival-rate scenario per step, one after the
// other). Each step gets its own p95 (k6 tags every request with its scenario name). The
// result is the highest step that still has p95 <= 200 ms, errors < 1% and no dropped
// iterations to speak of (k6 couldn't start them, which also means the system fell behind).
//
// It uses a pool of 1,000-seat events, not the 10,000-seat one: a 10k seat map is ~1 MB of
// JSON per read, so 80% reads would mostly measure JSON size, not the strategies. A pool
// keeps the many hold/confirm requests from selling out a single event mid-run. The app runs
// with RESERVATION_HOLD_TTL=15s (set by run-benchmarks.sh) so abandoned holds come back.
import exec from 'k6/execution';
import { adjacentSeats, body, confirm, holdSeats, randomInt, seatMap } from './lib/api.js';
import { createEvent, createVenue, runId } from './lib/seed.js';
import { errorBreakdownThresholds, trendStats, writeSummary } from './lib/summary.js';

const STEPS = (__ENV.STEPS || '300,600,900,1100,1300,1500,1700').split(',').map((s) => parseInt(s, 10));
const STEP_SECONDS = parseInt(__ENV.STEP_SECONDS || '30', 10);
const PAUSE_SECONDS = 5;
const EVENTS = parseInt(__ENV.EVENTS || '100', 10);
const P95_LIMIT_MS = 200;

function stepName(rate) {
  return `step_${String(rate).padStart(4, '0')}`;
}

const scenarios = {};
const thresholds = Object.assign({}, errorBreakdownThresholds);
STEPS.forEach((rate, i) => {
  const name = stepName(rate);
  scenarios[name] = {
    executor: 'constant-arrival-rate',
    rate,
    timeUnit: '1s',
    duration: `${STEP_SECONDS}s`,
    startTime: `${i * (STEP_SECONDS + PAUSE_SECONDS)}s`,
    preAllocatedVUs: Math.max(20, Math.ceil(rate / 4)),
    // Enough VUs for ~1s responses. If the app is slower than that, k6 runs out of VUs and drops
    // iterations, which is reported per step: it means the system fell behind the arrival rate.
    maxVUs: Math.max(200, rate),
    gracefulStop: '5s',
  };
  // The p95 thresholds are the real pass/fail line. The others can't fail; they only make k6
  // put the per-step numbers in the summary.
  thresholds[`http_req_duration{scenario:${name}}`] = [`p(95)<${P95_LIMIT_MS}`];
  thresholds[`error_rate{scenario:${name}}`] = ['rate<0.01'];
  thresholds[`http_reqs{scenario:${name}}`] = ['count>=0'];
  thresholds[`iterations{scenario:${name}}`] = ['count>=0'];
  thresholds[`dropped_iterations{scenario:${name}}`] = ['count>=0'];
  thresholds[`conflict_rate{scenario:${name}}`] = ['rate>=0'];
  ['hold_duration', 'confirm_duration', 'seatmap_duration'].forEach((trend) => {
    thresholds[`${trend}{scenario:${name}}`] = ['max>=0'];
  });
});

export const options = {
  scenarios,
  thresholds,
  setupTimeout: '2m',
  summaryTrendStats: trendStats,
};

export function setup() {
  // 20 rows x 50 seats = 1,000 seats per event, all events on one venue.
  const venue = createVenue('mixed venue (1,000 seats)', 20, 50);
  const events = [];
  for (let i = 0; i < EVENTS; i++) {
    events.push(createEvent(venue, `mixed event ${i + 1}`).eventId);
  }
  return { events, layout: venue.layout, run: runId() };
}

export default function (data) {
  const eventId = data.events[randomInt(0, data.events.length - 1)];
  const roll = Math.random() * 95;
  if (roll < 80) {
    seatMap(eventId);
    return;
  }
  const user = `mixed-${data.run}-${exec.scenario.name}-${exec.scenario.iterationInTest}`;
  const res = holdSeats(eventId, user, adjacentSeats(data.layout, randomInt(1, 4)));
  if (res.status === 201 && roll >= 90) {
    confirm(body(res).id, user);
  }
}

function sub(data, metric, name) {
  const m = data.metrics[`${metric}{scenario:${name}}`];
  return m ? m.values : null;
}

const r2 = (x) => (x === null || x === undefined ? null : Math.round(x * 100) / 100);
// Rates (0..1) keep 4 decimals, so a 0.4% error rate doesn't show up as 0% or 1%.
const r4 = (x) => (x === null || x === undefined ? null : Math.round(x * 10000) / 10000);

export const handleSummary = writeSummary('steady_mixed', (data) => {
  const steps = STEPS.map((rate) => {
    const name = stepName(rate);
    const latency = sub(data, 'http_req_duration', name) || {};
    const pick = (metric, stat) => (sub(data, metric, name) ? r2(sub(data, metric, name)[stat]) : null);
    const iterations = pick('iterations', 'count') || 0;
    const dropped = pick('dropped_iterations', 'count') || 0;
    return {
      // Visits per second asked for; each visit is ~1.05 requests (100 requests per 95 visits).
      targetPerSecond: rate,
      achievedPerSecond: r2(iterations / STEP_SECONDS),
      requestsPerSecond: r2((pick('http_reqs', 'count') || 0) / STEP_SECONDS),
      droppedIterations: dropped,
      p50: r2(latency.med),
      p95: r2(latency['p(95)']),
      p99: r2(latency['p(99)']),
      errorRate: sub(data, 'error_rate', name) ? r4(sub(data, 'error_rate', name).rate) : null,
      conflictRate: sub(data, 'conflict_rate', name) ? r4(sub(data, 'conflict_rate', name).rate) : null,
      holdP95: pick('hold_duration', 'p(95)'),
      confirmP95: pick('confirm_duration', 'p(95)'),
      seatMapP95: pick('seatmap_duration', 'p(95)'),
    };
  });
  // "Holds up" = p95 within the limit, under 1% errors, and k6 managed to start (almost)
  // every iteration it was asked to.
  const passing = steps.filter((s) => s.p95 !== null && s.p95 <= P95_LIMIT_MS && (s.errorRate || 0) < 0.01
    && s.droppedIterations <= 0.01 * s.targetPerSecond * STEP_SECONDS);
  const best = passing.length ? passing[passing.length - 1] : null;
  return {
    stepSeconds: STEP_SECONDS,
    events: EVENTS,
    p95LimitMs: P95_LIMIT_MS,
    steps,
    maxRateWithinSlo: best ? best.targetPerSecond : null,
    maxRequestsPerSecondWithinSlo: best ? best.requestsPerSecond : null,
  };
});
