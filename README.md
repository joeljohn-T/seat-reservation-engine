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

## Run the tests

Requires JDK 21 and a running Docker engine (Testcontainers starts real Postgres and Redis).

```bash
./mvnw verify
```
