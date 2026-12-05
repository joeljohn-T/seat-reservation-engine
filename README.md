# Seat Reservation Engine

A backend for booking seats at events (concerts, movies, trains) that guarantees **no seat is ever sold twice**,
even when thousands of users fight over the same seats at the same moment. I first built a deliberately naive
version and used k6 to show that it oversells under load. Then I built three correct concurrency strategies
(pessimistic row locking, optimistic conditional updates, and Redis atomic holds backed by Postgres) that can be
switched by config. All of them pass the same concurrency test suite and had zero double bookings in every load test.
Holds expire on their own, retries are idempotent, and overload is answered with fast 503s instead of timeouts.

Java 21 · Spring Boot 4.2 · PostgreSQL 16 · Redis 7 · Flyway · Testcontainers · k6 · Prometheus · Grafana · Docker Compose

## Results

From [BENCHMARKS.md](BENCHMARKS.md): 48 load-test runs (3 rounds × 4 strategies × 4 scenarios), each on a clean
database, followed by an invariant check. All on one laptop (Ryzen 7 5825U, 15.4 GB RAM, Windows 11, Docker Desktop).

| Scenario | naive (broken on purpose) | pessimistic, optimistic, redis |
|---|---|---|
| **Thundering herd:** 2,000 users released at once onto a 100-seat event | **Oversold 11, 5 and 17 seats** in the 3 rounds (the same seat in two holds) | **0 oversold seats, 0 double bookings, 0 invariant violations** in every round |
| **Idempotency storm:** 1,200 keys, each sent 10–11 times concurrently and late | 0 duplicate executions | 0 duplicate executions, 10,800 replays with matching bodies |
| **Expiry churn:** 200 abandoned holds per second for 2 minutes | sweeper kept up | worst sweeper lag about one 5 s interval (4.9–5.2 s, 7.1 s once); 0 seats left HELD |
| **Steady mixed traffic:** 80% seat-map reads, 15% holds, 5% confirms | 1,500 visits/s | **every correct strategy stayed within p95 ≤ 200 ms at ≥ 1,300 visits/s** (≈1,350 req/s) in its median round |

Across all 36 runs of the correct strategies, the checker found **0 violations**, and no request got a 500. The only
errors were 503 CONTENTION (pool timeouts with `Retry-After`) under deliberate overload.

**The strategies are not ranked by throughput.** On this machine the difference between rounds was larger than the
difference between strategies: in one round all four, naive included, met the SLO at the highest step tested
(1,700 visits/s), so the real ceiling is above that. The bottleneck is the 16-connection Postgres pool, not the
seat-locking strategy. The full numbers, the method and the analysis are in [BENCHMARKS.md](BENCHMARKS.md).

## Architecture

```mermaid
flowchart TD
    client["Client / k6"] --> filters

    subgraph app["Spring Boot app, one virtual thread per request"]
        filters["Filters: request id → rate limit → idempotency"]
        controllers["Controllers: venues, events, holds, bookings"]
        holdSvc["HoldService"]
        bookingSvc["BookingService<br/>confirm = check, pay, book"]
        eventSvc["EventService<br/>+ SeatMapCache"]
        expiry["HoldExpiryService<br/>5 s sweeper"]
        strategy{{"SeatHoldStrategy<br/>naive | pessimistic | optimistic | redis"}}
        payment["FakePaymentGateway"]
        filters --> controllers
        controllers --> holdSvc & bookingSvc & eventSvc
        holdSvc --> strategy
        bookingSvc --> payment
    end

    strategy & bookingSvc & eventSvc & expiry & filters --> pg[("PostgreSQL 16<br/>source of truth + unique-index guard")]
    strategy & eventSvc & filters -.-> redis[("Redis 7<br/>seat keys, token buckets, seat-map cache")]
    prom["Prometheus"] -. "scrapes /actuator/prometheus" .-> app
    prom --> grafana["Grafana dashboard"]
```

Solid arrows to Postgres, dashed arrows to Redis. Postgres decides who gets a seat (the idempotency keys live there
too). Redis only speeds things up, and every Redis feature has a Postgres fallback.
How each strategy works, why it is safe, and the other design decisions are in [DESIGN.md](DESIGN.md).

## Quick start

Requires Docker. From a clean clone:

```bash
docker compose up --build
curl http://localhost:8080/actuator/health
```

| What | URL |
|---|---|
| API and Swagger UI | http://localhost:8080/swagger-ui.html |
| Metrics (Prometheus format) | http://localhost:8080/actuator/prometheus |
| Prometheus | http://localhost:9090 |
| Grafana dashboard | http://localhost:3000 (opens on the "Seat Reservation Engine" dashboard; `admin`/`admin` to edit) |

**Switch the strategy** with environment variables (or put them in a `.env` file; see [.env.example](.env.example)):

```bash
RESERVATION_STRATEGY=pessimistic docker compose up --build -d     # pessimistic | optimistic (default) | redis
RESERVATION_STRATEGY=naive SPRING_PROFILES_ACTIVE=naive docker compose up --build -d   # the broken one, own schema
RESERVATION_HOLD_TTL=30s docker compose up --build -d             # short holds, to watch expiry
docker compose down -v                                           # stop and wipe the database
```

Logs are JSON, one object per line, and every line of a request carries the same `requestId` (also returned in the
`X-Request-Id` response header).

## API walkthrough

All endpoints are under `/api/v1`. Authentication is out of scope: the caller is the `X-User-Id` header. Both POSTs
that change seats need an `Idempotency-Key` header (any unique string, for example a UUID). The responses below are
from a real run against `docker compose up` (ids shortened).

**1. Create a venue** (20 seats: rows A and B, 10 seats each)

```bash
curl -X POST localhost:8080/api/v1/venues -H 'Content-Type: application/json' \
  -d '{"name":"Demo Hall","layout":{"sections":[{"name":"Stalls","rows":[{"label":"A","seats":10},{"label":"B","seats":10}]}]}}'
# 201 {"id":"a1a2a0fa-…","name":"Demo Hall","seatCount":20}
VENUE=a1a2a0fa-…      # the id from the response
```

**2. Create an event** for that venue, with a price per section (it starts ON_SALE)

```bash
curl -X POST localhost:8080/api/v1/events -H 'Content-Type: application/json' \
  -d "{\"venueId\":\"$VENUE\",\"name\":\"Opening Night\",\"startsAt\":\"2027-03-01T19:00:00Z\",\"sectionPrices\":{\"Stalls\":2500}}"
# 201 {"id":"ca259ab1-…","status":"ON_SALE","seats":{"available":20,"held":0,"booked":0,"total":20},…}
EVENT=ca259ab1-…
```

**3. Event details and seat counts**

```bash
curl localhost:8080/api/v1/events/$EVENT
# 200 {"id":"ca259ab1-…","name":"Opening Night","status":"ON_SALE","seats":{"available":20,"held":0,"booked":0,"total":20},…}
```

**4. Seat map** (cached in Redis for 1 s)

```bash
curl localhost:8080/api/v1/events/$EVENT/seats
# 200 {"eventId":"ca259ab1-…","seats":[{"seatId":"A-1","section":"Stalls","rowLabel":"A","seatNumber":1,"priceCents":2500,"status":"AVAILABLE"},…]}
```

**5. Hold seats** (all or nothing; the hold lasts 10 minutes)

```bash
curl -i -X POST localhost:8080/api/v1/events/$EVENT/holds -H 'Content-Type: application/json' \
  -H 'X-User-Id: alice' -H 'Idempotency-Key: 7f1c1a52-0b6e-4c55-9a51-3d2f1e0c9b11' \
  -d '{"seatIds":["A-1","A-2"]}'
# 201  Location: /api/v1/holds/7ca61720-…
# {"id":"7ca61720-…","status":"ACTIVE","seatIds":["A-1","A-2"],"expiresAt":"…","secondsRemaining":600}
HOLD=7ca61720-…
```

Sending the same request again with the same key returns the stored 201 with `Idempotent-Replayed: true`, and no second
hold is created. Another user asking for an overlapping seat gets a Problem Details error
(`application/problem+json`):

```bash
curl -X POST localhost:8080/api/v1/events/$EVENT/holds -H 'Content-Type: application/json' \
  -H 'X-User-Id: bob' -H 'Idempotency-Key: 2b9d4c6e-5f1a-4e7b-8c3d-9a0b1c2d3e4f' \
  -d '{"seatIds":["A-2","A-3"]}'
# 409 {"title":"Conflict","status":409,"code":"SEAT_UNAVAILABLE","detail":"seats [A-2] are not available","unavailableSeats":["A-2"]}
```

**6. Get a hold**

```bash
curl localhost:8080/api/v1/holds/$HOLD -H 'X-User-Id: alice'
# 200 {"id":"7ca61720-…","status":"ACTIVE","seatIds":["A-1","A-2"],"secondsRemaining":599,…}
```

**7. Confirm** (mock payment, then booking)

```bash
curl -X POST localhost:8080/api/v1/holds/$HOLD/confirm \
  -H 'X-User-Id: alice' -H 'Idempotency-Key: c3e5a7b9-1d2f-4a6b-8c0d-e1f2a3b4c5d6'
# 201 {"id":"4e534351-…","holdId":"7ca61720-…","status":"CONFIRMED","seatIds":["A-1","A-2"],"totalCents":5000,…}
BOOKING=4e534351-…
```

**8. Get a booking**

```bash
curl localhost:8080/api/v1/bookings/$BOOKING -H 'X-User-Id: alice'
# 200 {"id":"4e534351-…","status":"CONFIRMED",…}
```

**9. Cancel a booking** (the seats become AVAILABLE again; repeating it is safe)

```bash
curl -X POST localhost:8080/api/v1/bookings/$BOOKING/cancel -H 'X-User-Id: alice'
# 200 {"id":"4e534351-…","status":"CANCELLED",…}
```

**10. Release a hold early** (on a new hold; releasing an already ended hold is also 204)

```bash
curl -X DELETE localhost:8080/api/v1/holds/$OTHER_HOLD -H 'X-User-Id: bob'
# 204
```

Other errors you can trigger: 400 `MISSING_HEADER` (no `Idempotency-Key`), 400 `UNKNOWN_SEATS`, 409
`ACTIVE_HOLD_EXISTS` (one active hold per user per event), 410 `HOLD_EXPIRED`, 429 `RATE_LIMITED` (more than 5
holds/s per user, bursts of 10). The full list is in Swagger UI.

## Run the tests

Requires JDK 21 and a running Docker engine (Testcontainers starts real Postgres and Redis; there is no H2).

```bash
./mvnw verify
```

125 tests: unit tests for the domain rules, integration tests for every endpoint, and the concurrency suite, which runs
against every correct strategy. In it, 500 threads race for one seat (exactly 1 wins), 200 users grab overlapping
seat groups (then the invariant checker must find 0 violations), 100 requests share one idempotency key (exactly 1
hold), and holds expire, including in the middle of a payment. A separate test, clearly labelled as a demonstration,
asserts that the naive strategy **does** break the invariants under the same load.

## Load tests

k6 scripts live in [`load-tests/`](load-tests/) and run in Docker (no local k6 needed). One scenario against the
running stack:

```bash
docker compose up -d --build
docker compose --profile loadtest run --rm --no-deps -e STRATEGY=optimistic k6 run /scripts/thundering_herd.js
```

`load-tests/run-benchmarks.sh` runs every scenario against every strategy, each on a clean database, and checks the
invariants after each run. Results and analysis are in [BENCHMARKS.md](BENCHMARKS.md).

## Project layout

| Path | What is there |
|---|---|
| `src/main/java/io/seatengine/api` | REST controllers, Problem Details error handler, servlet filters (request id, rate limit, idempotency) |
| `…/strategy` | `SeatHoldStrategy` and its four implementations |
| `…/service` | hold, booking (confirm/cancel), expiry, idempotency and seat-map cache logic |
| `…/persistence` | repositories with explicit SQL (`JdbcTemplate`) |
| `…/domain` | records, enums, hold rules, error codes |
| `…/infra` | payment gateway, metrics, rate limiter, logging context |
| `…/config` | properties, JDBC error mapping, scheduling |
| `src/main/resources/db` | Flyway migrations; `db/guard` holds the anti-double-booking unique index |
| `src/main/resources/redis` | Lua scripts: seat hold, release, book, token bucket |
| `load-tests/` | k6 scenarios, benchmark runner, table generator, raw results |
| `scripts/check_invariants.sql` | the invariant checker, run after every load test |
| `ops/` | Prometheus config and the provisioned Grafana dashboard |

## Docs

- [DESIGN.md](DESIGN.md): the double-booking problem, each strategy with a sequence diagram, why Postgres is the
  source of truth, idempotency, expiry, virtual threads and the connection pool, and what I would change at 100× scale.
- [BENCHMARKS.md](BENCHMARKS.md): machine, method, every result table and the analysis.
