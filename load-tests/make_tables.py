"""Builds the BENCHMARKS.md tables from load-tests/results/ (written by run-benchmarks.sh).

    python load-tests/make_tables.py > load-tests/results/tables.md

Every number is read from a result file; nothing is typed in by hand. Each (strategy, scenario)
was run several times (rounds). Speed numbers are the median across rounds, with the min-max
range where it matters. Correctness numbers (double bookings, oversold seats, invariant
violations, duplicate executions) are never averaged: they are listed per round or summed, so a
single bad round always shows. Python 3 standard library only.
"""
import json
import re
import statistics
import sys
from pathlib import Path

RESULTS = Path(__file__).resolve().parent / "results"
STRATEGIES = ["naive", "pessimistic", "optimistic", "redis"]


def load_json(path):
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else None


def runs(strategy, scenario):
    """Every round of one (strategy, scenario): report, db checks, metrics, sweeper lag."""
    out = []
    for report_file in sorted((RESULTS / strategy).glob(f"{scenario}.r*.report.json")):
        base = str(report_file)[: -len(".report.json")]
        metrics = {}
        metrics_file = Path(base + ".metrics.txt")
        if metrics_file.exists():
            for line in metrics_file.read_text(encoding="utf-8").splitlines():
                name, _, value = line.rpartition(" ")
                metrics[name] = float(value)
        lag_file = Path(base + ".lag.txt")
        lags = [float(x) for x in lag_file.read_text().split()] if lag_file.exists() else []
        out.append({
            "report": load_json(report_file),
            "db": load_json(Path(base + ".db.json")) or {},
            "metrics": metrics,
            "max_lag": max(lags) if lags else None,
        })
    return out


def metric_sum(metrics, prefix):
    return sum(v for k, v in metrics.items() if k.startswith(prefix))


def median(values):
    values = [v for v in values if v is not None]
    return statistics.median(values) if values else None


def ms(x):
    return "–" if x is None else (f"{x:,.0f}" if x >= 100 else f"{x:.1f}")


def pct(x):
    return "–" if x is None else f"{x * 100:.1f}%"


def num(x):
    return "–" if x is None else f"{x:,.0f}"


def med_range(values, fmt=ms):
    """'4,447 (4,158–4,873)': median, then min–max over the rounds."""
    values = [v for v in values if v is not None]
    if not values:
        return "–"
    if len(values) == 1:
        return fmt(values[0])
    return f"{fmt(statistics.median(values))} ({fmt(min(values))}–{fmt(max(values))})"


def per_run(values, fmt=num):
    """'15 / 2 / 7': one value per round, in round order."""
    return " / ".join(fmt(v) for v in values) if values else "–"


def latency(run, endpoint, stat):
    return run["report"]["latencyMs"].get(endpoint, {}).get(stat)


def status_totals(rs):
    """Error statuses summed over the rounds, e.g. '503×285, 500×12'."""
    totals = {}
    for r in rs:
        for status, n in (r["report"].get("errorsByStatus") or {}).items():
            totals[status] = totals.get(status, 0) + n
    return ", ".join(f"{s}×{n:,}" for s, n in sorted(totals.items(), key=lambda kv: -kv[1])) or "none"


def violations(rs):
    """Violations per round, plus their types over all rounds."""
    types = {}
    for r in rs:
        for k, v in (r["db"].get("violations_by_type") or {}).items():
            types[k] = types.get(k, 0) + v
    detail = ", ".join(f"{k} {v}" for k, v in sorted(types.items()))
    return per_run([r["db"].get("total_violations") for r in rs]) + (f" ({detail})" if detail else "")


def table(header, rows):
    out = ["| " + " | ".join(header) + " |", "|" + "|".join("---" for _ in header) + "|"]
    out += ["| " + " | ".join(str(c) for c in row) + " |" for row in rows]
    return "\n".join(out)


def todo(strategy, n):
    return [f"**{strategy}**"] + ["TODO: run"] * (n - 1)


# ---- steady_mixed helpers -------------------------------------------------------------------

def step_rates(rs):
    return [s["targetPerSecond"] for s in rs[0]["report"]["steps"]] if rs else []


def step_values(rs, rate, field):
    values = []
    for r in rs:
        for s in r["report"]["steps"]:
            if s["targetPerSecond"] == rate:
                values.append(s.get(field))
    return values


def best_rates(rs):
    """Per round: the highest step that met the SLO (0 if none did)."""
    return [r["report"].get("maxRateWithinSlo") or 0 for r in rs]


def median_best_rate(rs):
    """The median round's best step, rounded down to a real step."""
    m = median(best_rates(rs))
    return max([rate for rate in step_rates(rs) if rate <= m], default=None) if m else None


# ---- tables ---------------------------------------------------------------------------------

def headline():
    header = ["Strategy", "Scenario", "Req/s", "p50 ms", "p95 ms", "p99 ms", "Latency of", "Error rate",
              "Conflict rate", "Double bookings", "Oversold seats (SQL)"]
    rows = []
    for strategy in STRATEGIES:
        for scenario in ["thundering_herd", "steady_mixed", "idempotency_storm", "expiry_churn"]:
            rs = runs(strategy, scenario)
            if not rs:
                rows.append([f"**{strategy}**", scenario] + ["TODO: run"] * (len(header) - 2))
                continue
            double_bookings = per_run([r["db"].get("double_bookings") for r in rs])
            if scenario == "steady_mixed":
                rate = median_best_rate(rs)
                if rate is None:
                    rows.append([f"**{strategy}**", scenario, "–", "–", "–", "–", "no step met p95 ≤ 200 ms",
                                 "–", "–", double_bookings, "n/a"])
                    continue
                rows.append([f"**{strategy}**", scenario,
                             num(median(step_values(rs, rate, "requestsPerSecond"))),
                             ms(median(step_values(rs, rate, "p50"))), ms(median(step_values(rs, rate, "p95"))),
                             ms(median(step_values(rs, rate, "p99"))),
                             f"all requests at {rate:,} visits/s (highest step within SLO, median round)",
                             pct(median(step_values(rs, rate, "errorRate"))),
                             pct(median(step_values(rs, rate, "conflictRate"))), double_bookings, "n/a"])
                continue
            oversold = per_run([r["db"].get("seats_claimed_by_more_than_one_hold") for r in rs]) \
                if scenario in ("thundering_herd", "idempotency_storm") else "n/a"
            rows.append([f"**{strategy}**", scenario, num(median([r["report"]["requestsPerSecond"] for r in rs])),
                         ms(median([latency(r, "hold", "p50") for r in rs])),
                         ms(median([latency(r, "hold", "p95") for r in rs])),
                         ms(median([latency(r, "hold", "p99") for r in rs])), "hold",
                         pct(median([r["report"]["errorRate"] for r in rs])),
                         pct(median([r["report"]["conflictRate"] for r in rs])), double_bookings, oversold])
    return table(header, rows)


def thundering_herd():
    header = ["Strategy", "Req/s", "Hold p50", "Hold p95", "Hold p99", "Confirm p95", "Holds won", "Error rate",
              "Errors (all rounds)", "Pool timeouts", "Oversold seats (SQL)", "Double bookings",
              "Invariant violations"]
    rows = []
    for strategy in STRATEGIES:
        rs = runs(strategy, "thundering_herd")
        if not rs:
            rows.append(todo(strategy, len(header)))
            continue
        rows.append([f"**{strategy}**",
                     med_range([r["report"]["requestsPerSecond"] for r in rs], num),
                     med_range([latency(r, "hold", "p50") for r in rs]),
                     med_range([latency(r, "hold", "p95") for r in rs]),
                     med_range([latency(r, "hold", "p99") for r in rs]),
                     med_range([latency(r, "confirm", "p95") for r in rs]),
                     per_run([r["report"]["counts"]["holds_ok"] for r in rs]),
                     med_range([r["report"]["errorRate"] for r in rs], pct),
                     status_totals(rs),
                     per_run([metric_sum(r["metrics"], "hikaricp_connections_timeout_total") for r in rs]),
                     per_run([r["db"].get("seats_claimed_by_more_than_one_hold") for r in rs]),
                     per_run([r["db"].get("double_bookings") for r in rs]),
                     violations(rs)])
    return table(header, rows)


def steady_mixed():
    summary_rows, parts = [], []
    for strategy in STRATEGIES:
        rs = runs(strategy, "steady_mixed")
        if not rs:
            summary_rows.append(todo(strategy, 6))
            continue
        rate = median_best_rate(rs)
        summary_rows.append([f"**{strategy}**", per_run(best_rates(rs)),
                             num(rate) if rate else "none",
                             num(median(step_values(rs, rate, "requestsPerSecond"))) if rate else "–",
                             per_run([r["db"].get("double_bookings") for r in rs]), violations(rs)])
        limit = rs[0]["report"]["p95LimitMs"]
        rows = []
        for step in step_rates(rs):
            v = lambda field: step_values(rs, step, field)  # noqa: E731
            passed = sum(1 for r in rs if (r["report"].get("maxRateWithinSlo") or 0) >= step)
            rows.append([num(step), num(median(v("achievedPerSecond"))), num(median(v("requestsPerSecond"))),
                         ms(median(v("p50"))), med_range(v("p95")), ms(median(v("p99"))),
                         pct(median(v("errorRate"))), num(median(v("droppedIterations"))),
                         pct(median(v("conflictRate"))), ms(median(v("seatMapP95"))), ms(median(v("holdP95"))),
                         ms(median(v("confirmP95"))), f"{passed}/{len(rs)}"])
        parts.append(f"#### {strategy}\n\n" + table(
            ["Visits/s asked", "Visits/s done", "Req/s", "p50", f"p95 (range)", "p99", "Errors", "Dropped",
             "Conflict rate", "Seat map p95", "Hold p95", "Confirm p95", f"Rounds with p95 ≤ {limit} ms"], rows))
    summary = table(["Strategy", "Highest step within SLO, per round", "Median round",
                     "Req/s at that step", "Double bookings", "Invariant violations"], summary_rows)
    return summary + "\n\n" + "\n\n".join(parts)


def idempotency_storm():
    header = ["Strategy", "Req/s", "Hold p95", "Confirm p95", "Keys", "Requests", "Duplicate executions",
              "Users with >1 hold (SQL)", "Mismatched bodies", "Replays", "409 in progress", "Error rate",
              "Invariant violations"]
    rows = []
    for strategy in STRATEGIES:
        rs = runs(strategy, "idempotency_storm")
        if not rs:
            rows.append(todo(strategy, len(header)))
            continue
        total = lambda f: sum(f(r) or 0 for r in rs)  # noqa: E731
        rows.append([f"**{strategy}**", med_range([r["report"]["requestsPerSecond"] for r in rs], num),
                     med_range([latency(r, "hold", "p95") for r in rs]),
                     med_range([latency(r, "confirm", "p95") for r in rs]),
                     num(total(lambda r: r["report"]["keysTested"])), num(total(lambda r: r["report"]["requests"])),
                     num(total(lambda r: r["report"]["duplicateExecutions"])),
                     num(total(lambda r: r["db"].get("users_with_more_than_one_hold_per_event"))),
                     num(total(lambda r: r["report"]["mismatchedBodies"])),
                     num(total(lambda r: r["report"]["replayedResponses"])),
                     num(total(lambda r: r["report"]["inProgress409"])),
                     med_range([r["report"]["errorRate"] for r in rs], pct), violations(rs)])
    return table(header, rows)


def expiry_churn():
    header = ["Strategy", "Holds/s", "Hold p50", "Hold p95", "Hold p99", "Conflict rate", "Error rate",
              "Holds expired", "Max sweeper lag (s)", "Seats still HELD after wait", "Invariant violations"]
    rows = []
    for strategy in STRATEGIES:
        rs = runs(strategy, "expiry_churn")
        if not rs:
            rows.append(todo(strategy, len(header)))
            continue
        rows.append([f"**{strategy}**", num(median([r["report"]["requestsPerSecond"] for r in rs])),
                     med_range([latency(r, "hold", "p50") for r in rs]),
                     med_range([latency(r, "hold", "p95") for r in rs]),
                     med_range([latency(r, "hold", "p99") for r in rs]),
                     pct(median([r["report"]["conflictRate"] for r in rs])),
                     med_range([r["report"]["errorRate"] for r in rs], pct),
                     per_run([metric_sum(r["metrics"], "holds_expired_total") for r in rs]),
                     per_run([r["max_lag"] for r in rs], lambda x: "–" if x is None else f"{x:.1f}"),
                     per_run([r["report"].get("heldAfterWait") for r in rs]), violations(rs)])
    return table(header, rows)


def server_side():
    """Where the time goes, from the app's own metrics (median over rounds).

    Only numbers the warm-up can't distort: the warm-up makes no conflicting holds, and the
    pool's max/timeout counters are dominated by the burst, not by the gentle warm-up.
    """
    header = ["Strategy", "Scenario", "Server time per conflicting hold (ms)",
              "Longest wait for a DB connection (ms)", "Pool timeouts → 503 (per round)"]
    rows = []
    for scenario in ["thundering_herd", "steady_mixed"]:
        for strategy in STRATEGIES:
            rs = runs(strategy, scenario)
            if not rs:
                continue

            def conflict_ms(r):
                series = {k: v for k, v in r["metrics"].items() if 'outcome="conflict"' in k}
                count = metric_sum(series, "hold_latency_seconds_count")
                total = metric_sum(series, "hold_latency_seconds_sum")
                return 1000 * total / count if count else None

            rows.append([f"**{strategy}**", scenario, med_range([conflict_ms(r) for r in rs]),
                         med_range([1000 * metric_sum(r["metrics"], "hikaricp_connections_acquire_seconds_max")
                                    for r in rs]),
                         per_run([metric_sum(r["metrics"], "hikaricp_connections_timeout_total") for r in rs])])
    return table(header, rows)


def main():
    sections = [
        ("Headline", headline()),
        ("thundering_herd", thundering_herd()),
        ("steady_mixed", steady_mixed()),
        ("idempotency_storm", idempotency_storm()),
        ("expiry_churn", expiry_churn()),
        ("server_side", server_side()),
    ]
    sys.stdout.reconfigure(encoding="utf-8")
    for title, body in sections:
        print(f"<!-- generated: {title} -->\n{body}\n")


if __name__ == "__main__":
    main()
