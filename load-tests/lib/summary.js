// Turns k6's end-of-test data into a small report: the numbers BENCHMARKS.md is built from.
//
// k6 calls handleSummary(data) once at the end. We write:
//   results/<strategy>/<scenario>.r<run>.report.json   compact numbers (read by make_tables.py)
//   results/<strategy>/<scenario>.r<run>.summary.json  k6's full raw summary, for anyone who wants to check
// and print the compact report to stdout. STRATEGY is passed in by run-benchmarks.sh; k6 can't
// see which strategy the app runs, so the runner sets both from the same variable.

// k6 only puts tagged sub-metrics (e.g. errors with status 503) in the summary if a threshold
// names them. These thresholds can never fail; they exist so the error breakdown is reported.
export const errorBreakdownThresholds = {
  'errors{status:0}': ['count>=0'],
  'errors{status:400}': ['count>=0'],
  'errors{status:409}': ['count>=0'],
  'errors{status:410}': ['count>=0'],
  'errors{status:429}': ['count>=0'],
  'errors{status:500}': ['count>=0'],
  'errors{status:503}': ['count>=0'],
};

export const trendStats = ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'];

const ENDPOINT_TRENDS = ['hold_duration', 'confirm_duration', 'release_duration', 'seatmap_duration'];
const COUNTERS = ['holds_ok', 'holds_conflict', 'seats_granted', 'confirms_ok', 'errors', 'http_reqs'];

function metric(data, name) {
  return data.metrics[name] ? data.metrics[name].values : null;
}

function round(x, digits = 2) {
  return x === null || x === undefined ? null : Math.round(x * 10 ** digits) / 10 ** digits;
}

function latency(values) {
  if (!values || !values.count) {
    return null;
  }
  return {
    count: values.count,
    p50: round(values.med),
    p95: round(values['p(95)']),
    p99: round(values['p(99)']),
    max: round(values.max),
  };
}

/** The compact report. `extra(data)` lets a scenario add its own fields. */
export function buildReport(scenario, data, extra) {
  const start = metric(data, 'req_start_ms');
  const end = metric(data, 'req_end_ms');
  // The load window: first request sent to last response received. setup()/teardown() time
  // is outside it, so requests/second reflects only the load phase.
  const windowSeconds = start && end ? (end.max - start.min) / 1000 : null;
  const timedRequests = start ? start.count : 0;

  const report = {
    scenario,
    strategy: __ENV.STRATEGY || 'unknown',
    finishedAt: new Date().toISOString(),
    windowSeconds: round(windowSeconds),
    requests: timedRequests,
    requestsPerSecond: windowSeconds ? round(timedRequests / windowSeconds, 1) : null,
    errorRate: round(metric(data, 'error_rate') ? metric(data, 'error_rate').rate : 0, 4),
    conflictRate: metric(data, 'conflict_rate') ? round(metric(data, 'conflict_rate').rate, 4) : null,
    latencyMs: {},
    counts: {},
    errorsByStatus: {},
  };
  ENDPOINT_TRENDS.forEach((name) => {
    const l = latency(metric(data, name));
    if (l) {
      report.latencyMs[name.replace('_duration', '')] = l;
    }
  });
  COUNTERS.forEach((name) => {
    const v = metric(data, name);
    report.counts[name] = v ? v.count : 0;
  });
  Object.keys(data.metrics)
    .filter((name) => name.startsWith('errors{status:'))
    .forEach((name) => {
      const count = data.metrics[name].values.count;
      if (count > 0) {
        report.errorsByStatus[name.slice('errors{status:'.length, -1)] = count;
      }
    });
  if (extra) {
    Object.assign(report, extra(data));
  }
  return report;
}

/** A handleSummary that writes the report files and prints the report. */
export function writeSummary(scenario, extra) {
  return function handleSummary(data) {
    const report = buildReport(scenario, data, extra);
    const dir = `${__ENV.RESULTS_DIR || '/scripts/results'}/${report.strategy}`;
    // RUN (1, 2, 3...) is set by run-benchmarks.sh, which repeats every scenario.
    const name = __ENV.RUN ? `${scenario}.r${__ENV.RUN}` : scenario;
    report.run = __ENV.RUN ? parseInt(__ENV.RUN, 10) : null;
    const text = JSON.stringify(report, null, 2);
    return {
      stdout: `\n=== ${name} (${report.strategy}) ===\n${text}\n`,
      [`${dir}/${name}.report.json`]: text + '\n',
      [`${dir}/${name}.summary.json`]: JSON.stringify(data, null, 2) + '\n',
    };
  };
}
