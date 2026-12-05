# Benchmarks

Every number below comes from one run of `load-tests/run-benchmarks.sh`, with 3 rounds × 4 strategies × 4 scenarios = 48
runs, on 2026-12-05. The raw evidence for each run is in [load-tests/results/](load-tests/results/): k6 output,
k6's full summary JSON, invariant checker output, SQL counts, a metrics snapshot and grouped error logs. The tables are
generated from those files by [load-tests/make_tables.py](load-tests/make_tables.py); none are typed in by hand.

## TL;DR

- **Correctness under a thundering herd.** 2,000 users hit 100 seats at once. Pessimistic, optimistic and redis had
  **0 oversold seats, 0 double bookings and 0 invariant violations in all 3 rounds**. Naive oversold **11, 5 and 17
  seats** (it handed out the same seat in two holds). Even so, it ended with 0 double bookings, because the shared
  confirm path re-checks seat ownership and rejects the losing confirm.
- **Idempotency.** 1,200 keys were each sent 10 or 11 times, concurrently and late. That gave **0 duplicate
  executions, 0 mismatched bodies and 10,800 replays**, the same for every strategy.
- **Hold expiry.** At 200 abandoned holds/s for 2 minutes, the sweeper's worst lag was about one sweep interval:
  **4.9–5.2 s, with 7.1 s in a single round**. Every seat was AVAILABLE again after the wait, in every run.
- **Throughput.** All three correct strategies sustain at least 1,300–1,700 visits/s (≈1,350–1,750 req/s) on a
  1,000-seat event mix with p95 ≤ 200 ms in their median round. On this laptop the ranking between strategies is
  **within run-to-run noise**: in round 3 all four reached the top step (1,700). The bottleneck is the 16-connection
  Postgres pool, not the seat-locking strategy (see [Analysis](#analysis)).

## Machine

From [load-tests/results/machine.txt](load-tests/results/machine.txt):

| | |
|---|---|
| CPU | AMD Ryzen 7 5825U, 8 cores / 16 threads (laptop) |
| RAM | 15.4 GB |
| OS | Windows 11 Pro 10.0.26300 |
| Docker | Docker Desktop 29.10.1, WSL2 kernel 6.18.58.1, 16 CPUs and 7.98 GB memory available to Docker |
| k6 | v2.4.0 (`grafana/k6:2.4.0`), in Docker on the same machine |
| Code | commit `e608058` plus the idempotency filter fix committed with these results |

**Caveats.**
- k6, the app, Postgres and Redis all share one laptop. k6 driving 2,000 VUs competes with the app for CPU.
- Another Docker project (4 small containers, mostly idle) was running during the matrix.
- Laptop CPUs boost and throttle. All of this is why every cell was run 3 times, with rounds interleaved.

## Method

- **Clean stack per run.** Each of the 48 runs starts with `docker compose down -v`. Then postgres, redis and the
  app start with the strategy under test (`RESERVATION_STRATEGY`, plus `SPRING_PROFILES_ACTIVE=naive` for naive) and
  the hold TTL the scenario needs. Every run starts from an empty database.
- **Warm-up.** [warmup.js](load-tests/warmup.js) runs for 20 s at 100 visits/s on its own event before each measured
  run, so the JIT and connection pools are warm. It is not reported.
- **Rounds.** All 16 (strategy, scenario) cells are run once, then again, then a third time. Slow drift, such as
  thermal throttling or background load, then hits every strategy alike, not whichever ran last.
- **Aggregation.** Speed numbers are the **median of the 3 rounds**, with the (min–max) range where it matters.
  Correctness numbers are **never averaged**: they are shown per round (`r1 / r2 / r3`) or summed, so one bad round
  always shows.
- **Correctness checks after every run.**
  - [scripts/check_invariants.sql](scripts/check_invariants.sql): the database invariant checker
    (`seat_invariant_violations()`).
  - [load-tests/sql/after_run.sql](load-tests/sql/after_run.sql): double bookings, seats claimed by more than one
    hold, and users with more than one hold per event.
- **App settings** (defaults from `application.yml`): Hikari pool of 16 connections with a 3 s connection timeout
  (a timeout returns 503 CONTENTION with `Retry-After`). Rate limit 5 req/s per user with a burst of 10. One active
  hold per user per event. Mock payment latency 100 ms. Expiry sweep every 5 s in batches of 500.
  Prometheus and Grafana are **not** started during benchmarks.
- **Users.** Every virtual user has its own user id, so the per-user rate limit and the one-hold-per-event rule never
  throttle the load generator itself.

### Scenarios

| Scenario | What it does | Why |
|---|---|---|
| [thundering_herd](load-tests/thundering_herd.js) | 2,000 VUs, one iteration each, all released at once against a **100-seat** event (10×10). Each user holds 1–4 adjacent seats; winners confirm. Hold TTL 10 min. | The on-sale moment: maximum contention on few rows. Shows whether a strategy oversells, and what contention costs in latency. |
| [steady_mixed](load-tests/steady_mixed.js) | Stepped arrival rate: 300, 600, 900, 1,100, 1,300, 1,500, 1,700 visits/s, 30 s each, over 100 events of **1,000 seats**. Per 95 visits: 80 seat-map reads, 10 hold-and-abandon, 5 hold-and-confirm. Hold TTL 15 s. | Normal traffic. Finds the highest rate that stays within the SLO: **p95 ≤ 200 ms, errors < 1%, dropped iterations ≤ 1%**. 1,000-seat events keep the seat map at about 100 KB, so the test measures the engine, not JSON size. |
| [idempotency_storm](load-tests/idempotency_storm.js) | 200 users. Each sends 8 identical holds concurrently plus 1 late retry with the same key, then 10 identical confirms concurrently plus 1 late retry. | Client retries and double clicks. Every key must execute exactly once and return the same body to every caller. |
| [expiry_churn](load-tests/expiry_churn.js) | 200 new users/s for 120 s, each holding 1–4 seats on a **10,000-seat** event (20×500) and walking away. Hold TTL 10 s. Teardown waits TTL + 2 sweeps, then requires 0 seats HELD. The runner polls the age of the oldest overdue ACTIVE hold every second. | Abandoned carts. The sweeper must keep up, and seats must come back. |

## Results

### Headline

Medians across 3 rounds. "Double bookings" and "Oversold seats" are per round. For steady_mixed the row is the highest
step within the SLO in the median round. Oversold seats are only measured where no hold expires during the run (see
[after_run.sql](load-tests/sql/after_run.sql)).

| Strategy | Scenario | Req/s | p50 ms | p95 ms | p99 ms | Latency of | Error rate | Conflict rate | Double bookings | Oversold seats (SQL) |
|---|---|---|---|---|---|---|---|---|---|---|
| **naive** | thundering_herd | 504 | 2,611 | 3,441 | 3,654 | hold | 0.5% | 96.9% | 0 / 0 / 0 | 11 / 5 / 17 |
| **naive** | steady_mixed | 1,553 | 18.6 | 178 | 379 | all requests at 1,500 visits/s (highest step within SLO, median round) | 0.0% | 29.9% | 0 / 0 / 0 | n/a |
| **naive** | idempotency_storm | 1,175 | 487 | 1,205 | 1,615 | hold | 0.0% | 0.0% | 0 / 0 / 0 | 0 / 0 / 0 |
| **naive** | expiry_churn | 200 | 24.8 | 41.5 | 63.1 | hold | 0.0% | 45.0% | 0 / 0 / 0 | n/a |
| **pessimistic** | thundering_herd | 454 | 2,798 | 4,036 | 4,225 | hold | 0.9% | 97.0% | 0 / 0 / 0 | 0 / 0 / 0 |
| **pessimistic** | steady_mixed | 1,352 | 7.9 | 130 | 254 | all requests at 1,300 visits/s (highest step within SLO, median round) | 0.0% | 24.1% | 0 / 0 / 0 | n/a |
| **pessimistic** | idempotency_storm | 1,373 | 486 | 1,021 | 1,447 | hold | 0.0% | 0.0% | 0 / 0 / 0 | 0 / 0 / 0 |
| **pessimistic** | expiry_churn | 200 | 22.2 | 33.2 | 42.0 | hold | 0.0% | 45.2% | 0 / 0 / 0 | n/a |
| **optimistic** | thundering_herd | 570 | 2,348 | 3,220 | 3,299 | hold | 0.0% | 97.0% | 0 / 0 / 0 | 0 / 0 / 0 |
| **optimistic** | steady_mixed | 1,758 | 16.5 | 143 | 319 | all requests at 1,700 visits/s (highest step within SLO, median round) | 0.0% | 36.4% | 0 / 0 / 0 | n/a |
| **optimistic** | idempotency_storm | 1,325 | 598 | 1,653 | 2,014 | hold | 0.0% | 0.0% | 0 / 0 / 0 | 0 / 0 / 0 |
| **optimistic** | expiry_churn | 200 | 19.8 | 32.0 | 37.8 | hold | 0.0% | 45.1% | 0 / 0 / 0 | n/a |
| **redis** | thundering_herd | 591 | 2,228 | 2,970 | 3,104 | hold | 0.0% | 97.0% | 0 / 0 / 0 | 0 / 0 / 0 |
| **redis** | steady_mixed | 1,554 | 25.0 | 154 | 238 | all requests at 1,500 visits/s (highest step within SLO, median round) | 0.0% | 30.3% | 0 / 0 / 0 | n/a |
| **redis** | idempotency_storm | 1,293 | 528 | 1,138 | 1,455 | hold | 0.0% | 0.0% | 0 / 0 / 0 | 0 / 0 / 0 |
| **redis** | expiry_churn | 200 | 23.0 | 35.7 | 45.4 | hold | 0.0% | 44.9% | 0 / 0 / 0 | n/a |

### thundering_herd: 2,000 users, 100 seats

"Holds won" and "Pool timeouts" are per round. Pool timeouts count Hikari connection timeouts, which become
503 CONTENTION.

| Strategy | Req/s | Hold p50 | Hold p95 | Hold p99 | Confirm p95 | Holds won | Error rate | Errors (all rounds) | Pool timeouts | Oversold seats (SQL) | Double bookings | Invariant violations |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| **naive** | 504 (458–530) | 2,611 (2,081–2,947) | 3,441 (3,355–4,004) | 3,654 (3,519–4,213) | 3,350 (3,328–4,014) | 62 / 60 / 62 | 0.5% (0.3%–2.7%) | 503×54, 500×19 | 2 / 4 / 48 | 11 / 5 / 17 | 0 / 0 / 0 | 14 / 5 / 21 (ACTIVE_HOLD_SEAT_NOT_HELD 35, DOUBLE_HOLD 5) |
| **pessimistic** | 454 (449–550) | 2,798 (2,099–3,094) | 4,036 (3,233–4,072) | 4,225 (3,447–4,285) | 3,349 (2,893–3,479) | 55 / 63 / 59 | 0.9% (0.0%–1.5%) | 503×49 | 32 / 18 / 0 | 0 / 0 / 0 | 0 / 0 / 0 | 0 / 0 / 0 |
| **optimistic** | 570 (381–649) | 2,348 (1,157–3,858) | 3,220 (2,122–4,890) | 3,299 (2,360–5,016) | 2,692 (1,963–3,960) | 61 / 63 / 55 | 0.0% (0.0%–7.2%) | 503×148 | 0 / 155 / 0 | 0 / 0 / 0 | 0 / 0 / 0 | 0 / 0 / 0 |
| **redis** | 591 (356–666) | 2,228 (1,914–3,930) | 2,970 (2,597–5,079) | 3,104 (2,662–5,251) | 2,276 (2,175–4,271) | 61 / 57 / 60 | 0.0% (0.0%–2.5%) | 503×51 | 0 / 53 / 0 | 0 / 0 / 0 | 0 / 0 / 0 | 0 / 0 / 0 |

### steady_mixed: highest sustainable rate

The first table gives the highest step within the SLO, per round. The tables after it are per step. Each one shows
the median across rounds, the p95 range, and how many rounds met p95 ≤ 200 ms at that step.

| Strategy | Highest step within SLO, per round | Median round | Req/s at that step | Double bookings | Invariant violations |
|---|---|---|---|---|---|
| **naive** | 1,500 / 1,300 / 1,700 | 1,500 | 1,553 | 0 / 0 / 0 | 0 / 2 / 0 (ACTIVE_HOLD_SEAT_NOT_HELD 1, DOUBLE_HOLD 1) |
| **pessimistic** | 1,300 / 600 / 1,700 | 1,300 | 1,352 | 0 / 0 / 0 | 0 / 0 / 0 |
| **optimistic** | 1,700 / 900 / 1,700 | 1,700 | 1,758 | 0 / 0 / 0 | 0 / 0 / 0 |
| **redis** | 1,500 / 1,100 / 1,700 | 1,500 | 1,554 | 0 / 0 / 0 | 0 / 0 / 0 |

#### naive

| Visits/s asked | Visits/s done | Req/s | p50 | p95 (range) | p99 | Errors | Dropped | Conflict rate | Seat map p95 | Hold p95 | Confirm p95 | Rounds with p95 ≤ 200 ms |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 300 | 300 | 316 | 6.5 | 126 (48.5–128) | 134 | 0.0% | 0 | 2.0% | 14.5 | 36.9 | 144 | 3/3 |
| 600 | 600 | 629 | 6.0 | 98.1 (88.2–128) | 137 | 0.0% | 0 | 6.2% | 15.7 | 47.5 | 156 | 3/3 |
| 900 | 900 | 941 | 7.3 | 115 (62.7–127) | 147 | 0.0% | 0 | 12.6% | 22.7 | 57.4 | 165 | 3/3 |
| 1,100 | 1,100 | 1,146 | 9.8 | 116 (37.0–185) | 162 | 0.0% | 0 | 18.0% | 35.1 | 86.4 | 184 | 3/3 |
| 1,300 | 1,300 | 1,352 | 11.5 | 111 (46.4–131) | 188 | 0.0% | 0 | 24.4% | 50.1 | 107 | 203 | 3/3 |
| 1,500 | 1,500 | 1,553 | 18.6 | 178 (54.3–380) | 379 | 0.0% | 14 | 29.9% | 111 | 322 | 375 | 2/3 |
| 1,700 | 1,690 | 1,747 | 56.9 | 753 (77.5–769) | 1,238 | 0.0% | 298 | 36.0% | 427 | 1,169 | 1,386 | 1/3 |

#### pessimistic

| Visits/s asked | Visits/s done | Req/s | p50 | p95 (range) | p99 | Errors | Dropped | Conflict rate | Seat map p95 | Hold p95 | Confirm p95 | Rounds with p95 ≤ 200 ms |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 300 | 300 | 316 | 4.4 | 71.5 (35.4–128) | 136 | 0.0% | 0 | 2.5% | 7.7 | 36.2 | 144 | 3/3 |
| 600 | 600 | 630 | 4.1 | 48.5 (35.6–85.3) | 140 | 0.0% | 0 | 6.8% | 9.2 | 40.2 | 151 | 3/3 |
| 900 | 900 | 941 | 5.1 | 60.0 (30.6–412) | 133 | 0.0% | 0 | 12.4% | 14.0 | 44.4 | 153 | 2/3 |
| 1,100 | 1,100 | 1,148 | 5.4 | 44.5 (40.8–383) | 135 | 0.0% | 0 | 17.7% | 15.1 | 44.0 | 151 | 2/3 |
| 1,300 | 1,300 | 1,352 | 7.9 | 130 (53.0–1,192) | 254 | 0.0% | 0 | 24.1% | 56.6 | 213 | 309 | 2/3 |
| 1,500 | 1,500 | 1,555 | 17.6 | 202 (64.9–2,154) | 518 | 0.0% | 1 | 30.2% | 99.4 | 477 | 546 | 1/3 |
| 1,700 | 1,655 | 1,709 | 47.8 | 661 (124–3,276) | 1,197 | 0.0% | 1,359 | 35.3% | 366 | 1,157 | 1,338 | 1/3 |

#### optimistic

| Visits/s asked | Visits/s done | Req/s | p50 | p95 (range) | p99 | Errors | Dropped | Conflict rate | Seat map p95 | Hold p95 | Confirm p95 | Rounds with p95 ≤ 200 ms |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 300 | 300 | 316 | 4.4 | 49.9 (34.6–118) | 129 | 0.0% | 0 | 2.1% | 7.5 | 29.5 | 138 | 3/3 |
| 600 | 600 | 629 | 5.0 | 48.4 (33.2–130) | 139 | 0.0% | 0 | 7.1% | 12.2 | 40.4 | 150 | 3/3 |
| 900 | 900 | 942 | 4.6 | 130 (30.3–139) | 186 | 0.0% | 0 | 12.5% | 14.4 | 97.0 | 213 | 3/3 |
| 1,100 | 1,100 | 1,146 | 5.6 | 41.0 (35.4–261) | 140 | 0.0% | 0 | 18.4% | 15.9 | 41.4 | 150 | 2/3 |
| 1,300 | 1,300 | 1,351 | 6.1 | 40.8 (39.5–528) | 137 | 0.0% | 0 | 24.2% | 17.0 | 43.3 | 152 | 2/3 |
| 1,500 | 1,500 | 1,555 | 8.7 | 55.8 (52.2–1,188) | 145 | 0.0% | 0 | 29.9% | 26.2 | 64.8 | 172 | 2/3 |
| 1,700 | 1,700 | 1,758 | 16.5 | 143 (87.1–2,164) | 319 | 0.0% | 0 | 36.4% | 61.7 | 270 | 406 | 2/3 |

#### redis

| Visits/s asked | Visits/s done | Req/s | p50 | p95 (range) | p99 | Errors | Dropped | Conflict rate | Seat map p95 | Hold p95 | Confirm p95 | Rounds with p95 ≤ 200 ms |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 300 | 300 | 315 | 5.8 | 70.2 (36.1–116) | 131 | 0.0% | 0 | 2.3% | 11.1 | 31.5 | 141 | 3/3 |
| 600 | 600 | 630 | 6.6 | 63.7 (39.0–90.7) | 135 | 0.0% | 0 | 7.3% | 13.4 | 43.4 | 157 | 3/3 |
| 900 | 900 | 940 | 7.7 | 124 (41.0–129) | 156 | 0.0% | 0 | 12.7% | 23.3 | 56.3 | 162 | 3/3 |
| 1,100 | 1,100 | 1,147 | 9.1 | 60.3 (41.1–153) | 149 | 0.0% | 0 | 17.5% | 24.1 | 62.0 | 171 | 3/3 |
| 1,300 | 1,300 | 1,351 | 14.4 | 127 (47.7–580) | 191 | 0.0% | 0 | 24.1% | 49.6 | 138 | 213 | 2/3 |
| 1,500 | 1,500 | 1,554 | 25.0 | 154 (79.6–1,363) | 238 | 0.0% | 0 | 30.3% | 65.6 | 205 | 294 | 2/3 |
| 1,700 | 1,679 | 1,736 | 59.6 | 806 (157–2,402) | 1,251 | 0.0% | 623 | 36.2% | 341 | 1,221 | 1,451 | 1/3 |

### idempotency_storm: 1,200 keys, 12,000 requests

Totals over 3 rounds (each round has 200 users × 2 keys). "Duplicate executions" means a key that produced more than
one distinct hold or booking id. "Mismatched bodies" means a replay whose JSON differed from the original.

| Strategy | Req/s | Hold p95 | Confirm p95 | Keys | Requests | Duplicate executions | Users with >1 hold (SQL) | Mismatched bodies | Replays | 409 in progress | Error rate | Invariant violations |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| **naive** | 1,175 (1,032–1,357) | 1,205 (1,097–2,066) | 1,577 (1,231–1,699) | 1,200 | 12,000 | 0 | 0 | 0 | 10,800 | 0 | 0.0% (0.0%–0.0%) | 0 / 0 / 0 |
| **pessimistic** | 1,373 (1,364–1,616) | 1,021 (897–1,127) | 1,213 (1,021–1,217) | 1,200 | 12,000 | 0 | 0 | 0 | 10,800 | 0 | 0.0% (0.0%–0.0%) | 0 / 0 / 0 |
| **optimistic** | 1,325 (1,069–1,366) | 1,653 (1,138–1,674) | 1,289 (1,278–1,587) | 1,200 | 12,000 | 0 | 0 | 0 | 10,800 | 0 | 0.0% (0.0%–0.0%) | 0 / 0 / 0 |
| **redis** | 1,293 (1,129–1,399) | 1,138 (1,079–1,604) | 1,337 (1,061–1,498) | 1,200 | 12,000 | 0 | 0 | 0 | 10,800 | 0 | 0.0% (0.0%–0.0%) | 0 / 0 / 0 |

### expiry_churn: 200 abandoned holds/s

The holds-expired, sweeper-lag and still-HELD columns are per round.

| Strategy | Holds/s | Hold p50 | Hold p95 | Hold p99 | Conflict rate | Error rate | Holds expired | Max sweeper lag (s) | Seats still HELD after wait | Invariant violations |
|---|---|---|---|---|---|---|---|---|---|---|
| **naive** | 200 | 24.8 (20.6–25.9) | 41.5 (41.0–49.0) | 63.1 (52.9–200) | 45.0% | 0.0% (0.0%–0.0%) | 13,193 / 13,224 / 13,202 | 5.0 / 4.9 / 5.0 | 0 / 0 / 0 | 0 / 0 / 0 |
| **pessimistic** | 200 | 22.2 (20.6–25.6) | 33.2 (29.4–101) | 42.0 (33.9–3,704) | 45.2% | 0.0% (0.0%–0.3%) | 13,150 / 13,135 / 13,123 | 4.9 / 5.0 / 7.1 | 0 / 0 / 0 | 0 / 0 / 0 |
| **optimistic** | 200 | 19.8 (18.9–19.8) | 32.0 (27.8–38.4) | 37.8 (34.0–55.4) | 45.1% | 0.0% (0.0%–0.0%) | 13,098 / 13,183 / 13,215 | 5.0 / 5.0 / 5.0 | 0 / 0 / 0 | 0 / 0 / 0 |
| **redis** | 200 | 23.0 (16.6–24.3) | 35.7 (27.6–38.3) | 45.4 (45.3–82.5) | 44.9% | 0.0% (0.0%–0.0%) | 13,219 / 13,230 / 13,253 | 5.2 / 5.0 / 5.1 | 0 / 0 / 0 | 0 / 0 / 0 |

### Server side (from the app's own metrics)

"Server time per conflicting hold" is from `hold_latency_seconds` for rejected holds. "Longest wait for a DB
connection" is `hikaricp_connections_acquire_seconds_max`. Both are medians of the per-round values, with ranges.

| Strategy | Scenario | Server time per conflicting hold (ms) | Longest wait for a DB connection (ms) | Pool timeouts → 503 (per round) |
|---|---|---|---|---|
| **naive** | thundering_herd | 477 (382–509) | 3,002 (3,001–3,019) | 2 / 4 / 48 |
| **pessimistic** | thundering_herd | 559 (423–583) | 3,001 (2,760–3,002) | 32 / 18 / 0 |
| **optimistic** | thundering_herd | 431 (245–889) | 2,769 (1,831–3,015) | 0 / 155 / 0 |
| **redis** | thundering_herd | 550 (443–915) | 2,520 (2,069–3,022) | 0 / 53 / 0 |
| **naive** | steady_mixed | 31.6 (3.5–35.0) | 2,003 (299–2,670) | 0 / 0 / 0 |
| **pessimistic** | steady_mixed | 32.6 (11.6–204) | 1,968 (266–3,154) | 0 / 656 / 0 |
| **optimistic** | steady_mixed | 7.1 (5.3–145) | 770 (428–3,082) | 0 / 89 / 0 |
| **redis** | steady_mixed | 79.9 (12.1–327) | 1,897 (562–3,077) | 0 / 53 / 0 |

## Analysis

**Naive oversells, and only confirm catches it.** Naive checks that seats are free, then inserts the hold, with
nothing between the check and the insert. Under the herd, 5–17 seats per round ended up in two holds (DOUBLE_HOLD and
ACTIVE_HOLD_SEAT_NOT_HELD in the invariant checker). The shared confirm path re-checks that the hold still owns all
its seats, so the second buyer's confirm fails, and the payment is refunded. That is why naive shows 0 double
bookings. The cost is visible in the logs: 19 status-500 responses over the 3 rounds, every one
`IllegalStateException: hold … owns only N of its M seats` (see `results/naive/thundering_herd.r*.logs.txt`). A user
was told "you have these seats" and then lost them at payment. Naive also produced 1 DOUBLE_HOLD in one steady_mixed
round, so the race does not need a herd to happen.

**The three correct strategies are all correct.** The checker found 0 violations of any kind in 36 runs, including
the herd and steady_mixed at 1,700 visits/s. The only errors from these strategies were 503 CONTENTION from pool
timeouts. Those are deliberate back-pressure with `Retry-After`, and k6 counts them as errors. No 500 was
returned by any of these 36 runs.

**Herd latency is mostly queueing for the pool, not locking.** Hold p95 under the herd is about 3–4 s for every
strategy, including redis. 2,000 requests arrive at once at an app with 16 Postgres connections, so most of each request's time is spent
waiting for a connection. The longest wait (median across rounds) is 2.5–3.0 s for every strategy, which is the
3 s timeout. Pessimistic is the slowest in the median, as expected. Row locks on the same 100 seats
serialize the winners, and losers wait on the lock before they learn the seat is gone. Its range overlaps the
others, though.

**Why redis doesn't win by more.** Redis decides seat conflicts without touching Postgres. But one hold request
still uses Postgres about four times:
1. claiming the idempotency key;
2. loading the event;
3. validating the seat ids (the conflict path still asks Postgres which ids exist);
4. storing the idempotent response.

Redis removes about one of those four connection checkouts, so under a pool-bound load it helps only a little.
Making redis clearly faster would need event status and seat ids cached, and idempotency keys kept in Redis.
That would be a design change, so it was not done for this phase.

**steady_mixed: the strategies are not separable on this machine.** Looking at each round:

- In round 3, every strategy, naive included, met the SLO at the top step, 1,700 visits/s. The real ceiling is
  above what was tested.
- In round 2 (14:21–14:55), every correct strategy did worst, with 143–2,514 responses of 503 CONTENTION. Optimistic and redis
  dropped from 1,700 to 900–1,100, and pessimistic to 600.
- Within a single round the order is different from round to round.

The variance between rounds is larger than the difference between strategies, so this data supports "all ≥ ~1,300
visits/s in a normal round", not a ranking. Optimistic has the best median (1,700) and the lowest server time per
conflicting hold (7.1 ms median). That fits its design: a conditional UPDATE fails fast with no lock wait. Treat it
as a tendency, not a result.

**Expiry keeps up.** At 200 new holds/s, about 13,200 holds expired per run, and the oldest overdue hold never
waited much longer than one sweep interval (5 s). The 7.1 s maximum was a single pessimistic round. After TTL plus
2 sweeps, 0 seats were HELD in all 12 runs. Separately, in the overloaded round-2 steady_mixed runs (pessimistic and redis),
a sweep failed twice because it couldn't get a connection. It was retried on the next run, as designed.

**Idempotency holds under concurrency.** Eight identical concurrent requests produced exactly one execution. The
other 7, plus every late retry, got a replay (`Idempotent-Replayed: true`) whose JSON body matched the original. No request had to be
answered with 409 IN_PROGRESS, because the first execution finished before the batch's other requests were
processed.

### Bug found by these tests

Under pool exhaustion, a `CannotGetJdbcConnectionException` thrown while the idempotency filter was claiming a key
escaped the filter. It became a bare servlet 500 with no problem-details body. The filter now sends any runtime
error to the shared exception handler, which answers 503 CONTENTION with `Retry-After`
([IdempotencyFilter.java](src/main/java/io/seatengine/api/filter/IdempotencyFilter.java), regression test
[IdempotencyFilterTest.java](src/test/java/io/seatengine/api/filter/IdempotencyFilterTest.java)). All results above
were measured with the fix.

**Known edge, not fixed.** If the idempotency response can't be stored because the pool is exhausted, the key stays
claimed until the 60 s abandon timeout. A retry inside that window gets 409 IN_PROGRESS. That is safe (no double
execution), but slow for that client. It did happen during these benchmarks: the correct strategies logged 180
`Could not store the response for Idempotency-Key …` errors (`results/*/*.logs.txt`), all in runs that
exhausted the pool. None of them was retried inside the window, so none showed up as a 409.

## Reproduce

Requirements: Docker, Git Bash on Windows (or any bash), and Python 3 for the tables.

```bash
# The whole matrix: 3 rounds, all strategies and scenarios (about 2 hours on the machine above)
load-tests/run-benchmarks.sh

# A subset
SCENARIOS="thundering_herd" REPEATS=1 load-tests/run-benchmarks.sh naive redis

# Rebuild the tables from load-tests/results/
python load-tests/make_tables.py > load-tests/results/tables.md

# One scenario by hand, against an already running stack
docker compose up -d app
docker compose --profile loadtest run --rm --no-deps -e STRATEGY=pessimistic k6 run /scripts/thundering_herd.js
```

Each scenario takes its knobs from environment variables (`VUS`, `USERS`, `RATE`, `SECONDS`, `STEPS`,
`STEP_SECONDS`, …), documented at the top of each script.
