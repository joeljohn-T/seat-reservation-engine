# Seat Reservation Engine

A backend for booking seats at events that guarantees **no seat is ever sold twice**, even when thousands of users fight over the same seats at once. It compares a deliberately broken naive approach with three correct concurrency strategies (pessimistic locking, optimistic locking and Redis atomic holds) and benchmarks them under load.

> Work in progress. Built phase by phase; this README is a stub until Phase 8.

## Stack

Java 21 · Spring Boot 4.2 · PostgreSQL 16 · Redis 7 · Flyway · Testcontainers · Docker Compose · k6

## Run locally

Requires Docker.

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

Logs are JSON, one object per line, and every line of a request carries the same `requestId` (also returned in the `X-Request-Id` response header).

## Run the tests

Requires JDK 21 and a running Docker engine (Testcontainers starts real Postgres and Redis).

```bash
./mvnw verify
```

## Load tests

k6 scripts live in [`load-tests/`](load-tests/) and run in Docker (no local k6 needed). One scenario against the running stack:

```bash
docker compose up -d --build
docker compose --profile loadtest run --rm --no-deps -e STRATEGY=optimistic k6 run /scripts/thundering_herd.js
```

`load-tests/run-benchmarks.sh` runs every scenario against every strategy on a clean database and checks the invariants after each run. Results and analysis are in [BENCHMARKS.md](BENCHMARKS.md).
