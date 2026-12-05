# Design

How the seat reservation engine keeps its one promise, **no seat is ever sold twice**, and why each piece is built
the way it is. Measured numbers come from [BENCHMARKS.md](BENCHMARKS.md). Section 10 describes ideas that were
**not built**.

1. [The double-booking problem](#1-the-double-booking-problem)
2. [Data model and the last line of defence](#2-data-model-and-the-last-line-of-defence)
3. [The four hold strategies](#3-the-four-hold-strategies)
4. [Postgres is the source of truth, Redis is an accelerator](#4-postgres-is-the-source-of-truth-redis-is-an-accelerator)
5. [Confirm: pay outside the transaction](#5-confirm-pay-outside-the-transaction)
6. [Idempotency](#6-idempotency)
7. [Hold expiry](#7-hold-expiry)
8. [Rate limiting, the seat-map cache and observability](#8-rate-limiting-the-seat-map-cache-and-observability)
9. [Virtual threads and a 16-connection pool](#9-virtual-threads-and-a-16-connection-pool)
10. [At 100× scale (future work, not built)](#10-at-100-scale-future-work-not-built)

## 1. The double-booking problem

The obvious way to hold a seat is **check-then-act**: read the seat, see that it is free, then mark it as yours.
With one user at a time that works. With two users at the same moment, it breaks:

```mermaid
sequenceDiagram
    participant A as User A
    participant DB as Postgres
    participant B as User B
    A->>DB: SELECT status of A-12
    DB-->>A: AVAILABLE
    B->>DB: SELECT status of A-12
    DB-->>B: AVAILABLE
    A->>DB: UPDATE A-12 to HELD by hold A
    B->>DB: UPDATE A-12 to HELD by hold B
    Note over A,B: Both were told "you have seat A-12"
```

Wrapping the two steps in a transaction does not help. Under Postgres' default isolation (READ COMMITTED), a plain
`SELECT` takes no lock, so both transactions read AVAILABLE. The fix has to make **the check and the write one
indivisible step**. Sections 3.2–3.4 show three ways to do that.

**Why not `synchronized` in Java?** It only works inside one JVM. Run two app instances and they don't share the
lock. It would also serialise every hold for every event behind one lock, even holds on unrelated seats. And on
JDK 21, blocking inside a `synchronized` block pins a virtual thread to its carrier thread, which removes the benefit
of virtual threads (section 9). The database already has row locks that are per seat and work across instances, so
the project uses those. There is no `synchronized` in the code.

## 2. Data model and the last line of defence

| Table | One row per | Notes |
|---|---|---|
| `venue`, `venue_seat` | venue / seat in its layout | Seat id is `<rowLabel>-<seatNumber>`, e.g. `A-12` |
| `event` | event | `SCHEDULED`, `ON_SALE` or `CLOSED` |
| `event_seat` | seat of an event | `status` (`AVAILABLE`/`HELD`/`BOOKED`), `hold_id`, `booking_id`, `version`. Primary key `(event_id, seat_id)`. **This is the row every strategy fights over.** |
| `hold`, `hold_seat` | hold / seat in a hold | `ACTIVE`, `CONFIRMED`, `EXPIRED` or `RELEASED`; `expires_at` |
| `booking`, `booking_seat` | booking / seat in a booking | `booking.hold_id` is unique, so a hold becomes at most one booking |
| `idempotency_key` | (user, key) | the stored response of a POST (section 6) |

Several rules are enforced by Postgres itself, so a bug in Java cannot break them:

- **`booking_seat_one_confirmed_per_seat`**, a partial unique index on `booking_seat (event_id, seat_id) WHERE
  status = 'CONFIRMED'` ([db/guard/V4_1](src/main/resources/db/guard/V4_1__booking_seat_one_confirmed_per_seat.sql)).
  Whatever strategy runs, and whatever bugs it has, Postgres refuses to store a second confirmed booking for a seat.
  Cancelled rows are excluded, so a seat can be booked again after a cancellation. `booking_seat.status` is a copy of
  `booking.status` for this reason: a partial index can only filter on its own table's columns.
- **`hold_one_active_per_user`**, a partial unique index on `hold (event_id, user_id) WHERE status = 'ACTIVE'`. Two
  concurrent requests from the same user cannot both get past a check in Java.
- **`event_seat_status_consistent`**, a CHECK constraint tying `status` to `hold_id`/`booking_id`. For example,
  AVAILABLE requires both to be null, and HELD requires a `hold_id`.

The **invariant checker** (`seat_invariant_violations()` in
[V6](src/main/resources/db/migration/V6__seat_invariant_violations.sql), run by
[scripts/check_invariants.sql](scripts/check_invariants.sql) and by the Java helper `InvariantChecker` in the tests)
cross-checks `event_seat` against `hold` and `booking`. It looks for seats held by more than one hold, active holds
that don't own their seats, double bookings, and statuses that disagree with the hold and booking tables. It runs after
every concurrency test and after every load-test run.

**The naive schema.** The deliberately broken naive strategy runs in its own Postgres schema, `naive` (profile
`naive`, [application-naive.yml](src/main/resources/application-naive.yml)). Flyway migrates it without the
`db/guard` location, so the guard index doesn't exist there. The normal `public` schema always has it.

## 3. The four hold strategies

All four implement one interface, [`SeatHoldStrategy`](src/main/java/io/seatengine/strategy/SeatHoldStrategy.java):
`tryHold(eventId, userId, seatIds, ttl)` returns `Held` or `Conflict(unavailableSeatIds)`. The property
`reservation.strategy` picks one. Every strategy owns its transaction (through `TransactionTemplate`), because
where the transaction starts and what it locks is exactly what makes them different.

Every hold is **all-or-nothing**: either every requested seat becomes HELD by one new ACTIVE hold, or nothing changes
and the API returns 409 `SEAT_UNAVAILABLE` with the seats that were taken. Seat ids are de-duplicated and sorted
before they reach the strategy.

### 3.1 naive (deliberately broken)

[NaiveSeatHoldStrategy](src/main/java/io/seatengine/strategy/NaiveSeatHoldStrategy.java): `SELECT` the statuses
with no lock, check in Java, then `UPDATE` without re-checking the status. This is the race from section 1. The race
window is the gap between the `SELECT` and the `UPDATE`. When two requests race, the second `UPDATE` waits for the
first one's row lock, then overwrites the `hold_id` anyway, so both requests "succeed".

It exists only so that the benchmark can show the failure. Under a herd of 2,000 users on 100 seats it oversold
**11, 5 and 17 seats** in three runs. See [BENCHMARKS.md](BENCHMARKS.md#analysis).

### 3.2 pessimistic: lock first, then check

[PessimisticSeatHoldStrategy](src/main/java/io/seatengine/strategy/PessimisticSeatHoldStrategy.java):

```sql
SELECT ... FROM event_seat WHERE event_id = ? AND seat_id = ANY(?) ORDER BY seat_id FOR UPDATE
```

```mermaid
sequenceDiagram
    participant A as Request A
    participant DB as Postgres
    participant B as Request B
    A->>DB: BEGIN, set lock_timeout to 2s for this transaction
    A->>DB: SELECT seats A-1, A-2 ORDER BY seat_id FOR UPDATE
    DB-->>A: locked, both AVAILABLE
    B->>DB: SELECT seats A-2, A-3 ORDER BY seat_id FOR UPDATE
    Note over B,DB: B blocks on the row lock of A-2
    A->>DB: UPDATE seats to HELD, INSERT hold and hold_seat
    A->>DB: COMMIT (locks released)
    DB-->>B: locked, A-2 is now HELD
    B->>DB: ROLLBACK
    Note over B: 409 SEAT_UNAVAILABLE [A-2]
```

- **Why it is safe.** `FOR UPDATE` takes the row locks *before* the statuses are read. A competing request blocks
  on the same rows until the first one commits, and then reads the new status. Nobody can change the rows between
  the check and the write.
- **Why sorted order.** If request 1 locks A and then wants B, while request 2 locks B and then wants A, each waits
  for the other: a deadlock. Postgres detects it after about a second and kills one of them. If every request locks
  rows in the same global order, the request holding the lowest contested seat can always go on, so no cycle can
  form. Every other seat write uses the same order (`event_id, seat_id`): release, the expiry sweeper, confirm and
  cancel. So holds don't deadlock with them either.
- **Why a lock timeout.** Under a herd, hundreds of requests queue for the same row. `lock_timeout` (2 s,
  `reservation.lock-timeout`) makes each one give up and answer **503 CONTENTION** with `Retry-After`, instead of
  holding a pooled connection without limit.
- **Trade-off.** Losers wait in the lock queue before they find out the seat is gone, and each of them keeps a DB
  connection while waiting. Under the herd, pessimistic had the highest median hold p95 (4,036 ms), but its range
  overlapped the others.

### 3.3 optimistic: one conditional UPDATE

[OptimisticSeatHoldStrategy](src/main/java/io/seatengine/strategy/OptimisticSeatHoldStrategy.java):

```sql
UPDATE event_seat SET status = 'HELD', hold_id = ?, version = version + 1, updated_at = now()
WHERE event_id = ? AND seat_id = ANY(?) AND status = 'AVAILABLE'
```

```mermaid
sequenceDiagram
    participant A as Request A
    participant DB as Postgres
    participant B as Request B
    A->>DB: UPDATE seats A-1, A-2 WHERE status = AVAILABLE
    B->>DB: UPDATE seats A-2, A-3 WHERE status = AVAILABLE
    Note over B,DB: B waits for the row lock of A-2
    DB-->>A: 2 rows updated (2 asked)
    A->>DB: INSERT hold and hold_seat, COMMIT
    Note over DB: Postgres re-checks the WHERE clause on the new A-2, which is HELD, and skips it
    DB-->>B: 1 row updated (2 asked)
    B->>DB: ROLLBACK
    Note over B: 409 SEAT_UNAVAILABLE [A-2]
```

- **Why it is atomic without `FOR UPDATE`.** An `UPDATE` always takes a row lock on every row it changes. If two
  transactions target the same AVAILABLE seat, the second blocks on the row lock. When the first commits, Postgres
  (in READ COMMITTED) re-reads the newest version of the row and **evaluates the WHERE clause again**. The seat is now
  HELD, so `status = 'AVAILABLE'` is false and the row is skipped. The check and the write are one statement, so
  nothing can come between them.
- **All-or-nothing.** If fewer rows were updated than seats asked for, the transaction is rolled back, including the
  seats this request did get. The hold row is inserted *after* the seat update, so losers never write one.
- **"Optimistic"** here means nothing is locked up front. The request assumes the seats are free, and a conflict is
  detected from the affected-row count. (The `version` column is kept as a change counter, but the status condition is
  what makes it safe.)
- **Trade-off.** It is the cheapest correct strategy: one statement, and no lock wait unless two requests touch the
  same row at the same instant. Its median server time per conflicting hold in steady_mixed was the lowest
  (7.1 ms). If many requests want the same rows they still queue on the row lock, but only for the length of one
  statement plus commit, not a whole read-check-write.

### 3.4 redis: an atomic gate in front of Postgres

[RedisSeatHoldStrategy](src/main/java/io/seatengine/strategy/RedisSeatHoldStrategy.java) with
[hold_seats.lua](src/main/resources/redis/hold_seats.lua) and
[release_seats.lua](src/main/resources/redis/release_seats.lua):

```mermaid
sequenceDiagram
    participant C as Request
    participant R as Redis
    participant DB as Postgres
    C->>R: EVAL hold_seats.lua (keys seat:{event}:A-1, A-2, hold id, TTL)
    alt any key exists
        R-->>C: positions of the taken seats
        Note over C: 409, Postgres seat rows untouched
    else all keys free
        R-->>C: ok, all keys SET with value = hold id and TTL
        C->>DB: optimistic conditional UPDATE, INSERT hold
        alt Postgres agrees
            DB-->>C: committed
            Note over C: 201 hold created
        else Postgres disagrees
            DB-->>C: fewer rows updated, rolled back
            C->>R: EVAL release_seats.lua (delete only keys whose value is still this hold id)
            Note over C: 409 SEAT_UNAVAILABLE
        end
    end
```

- **Why the gate is atomic.** Redis runs a Lua script from start to finish without running any other command in
  between. Checking `EXISTS` on every key and then `SET`ting all of them is therefore one step. All-or-nothing happens
  inside one script run.
- **Postgres decides.** Requests that pass the gate run the same conditional UPDATE as optimistic. If Postgres
  disagrees (Redis was flushed or restarted, or a key went stale), the transaction rolls back and the Redis claim is
  undone.
- **Compare-and-delete rollback.** `release_seats.lua` deletes a key only if its value is still *this* hold's id.
  If the key expired and another hold claimed it in the meantime, a late rollback leaves it alone, so it can never
  free a seat someone else now holds.
- **Hash tags.** Keys look like `seat:{eventId}:A-12`. On Redis Cluster only the part inside `{}` is hashed, so all
  seat keys of one event land in the same slot. A Lua script may only touch keys in a single slot on a cluster, so
  the multi-seat script would still work there.
- **Key lifecycle, after commit only.** The strategy has two hooks that run *after* the Postgres transaction
  commits. `seatsReleased` (release, expiry, cancel) deletes the keys with compare-and-delete. `seatsBooked`
  (confirm) runs [book_seats.lua](src/main/resources/redis/book_seats.lua), which removes the TTL so that booked seats
  keep being rejected cheaply. Deleting a key *before* commit would let a new hold pass the gate for a seat that
  Postgres still shows as HELD.
- **Redis down.** If the gate script can't reach Redis (1 s command timeout), the request goes straight to the
  Postgres conditional update. It is slower, but still correct. If a hook fails, it is only logged: a leftover key
  can only cause false conflicts until its TTL ends, never a double booking.

### 3.5 Which one when

| | naive | pessimistic | optimistic | redis |
|---|---|---|---|---|
| Correct | **No** | Yes | Yes | Yes (Postgres decides) |
| How conflicts are found | not reliably | after waiting for the row lock | affected-row count | Redis key exists (most losers), then row count |
| Cost per losing request | n/a | lock wait + a DB connection | one UPDATE | one Redis call (but see section 4) |
| Moving parts | 1 | 1 | 1 | 2 (Redis + Postgres, keys to clean up) |
| Fits best | demos only | when the check is more than a status flag (the logic needs to read rows and then decide) | short, single-statement claims like this one | when most requests lose and Postgres is the bottleneck, *if* the rest of the request also avoids Postgres |

**What the benchmark says.** All three correct strategies had **0 invariant violations in 36 load-test runs**. On
the test laptop, the throughput differences between them were smaller than the run-to-run noise (in one round all
four reached the top step of 1,700 visits/s), so the data does not rank them. Optimistic had the best median, and
that fits its design, but it is a tendency, not a result. See [BENCHMARKS.md](BENCHMARKS.md#analysis).

## 4. Postgres is the source of truth, Redis is an accelerator

Redis can lose data: a restart without persistence, eviction, a failover to a replica that missed the last writes.
So the design never lets Redis be the *only* thing that says "this seat is yours":

- Every hold that succeeds is written to Postgres by a conditional UPDATE, and the booking is protected by the unique
  index.
- A seat that is free in Redis but HELD in Postgres is rejected by Postgres.
- A seat that is taken in Redis but free in Postgres (a stale key) only causes false conflicts until the key's TTL
  runs out.
- Every Redis feature has a Postgres fallback: the hold gate, the seat-map cache (a miss) and the rate limiter (it
  fails open).

**Measured: why redis wasn't faster.** The benchmarks showed redis performing about the same as the other
strategies. That is because one hold request uses Postgres about four times *besides* the strategy:

1. claiming the idempotency key;
2. loading the event (status check);
3. validating the seat ids (the conflict path asks Postgres which ids exist, even when Redis rejected the request);
4. storing the idempotent response.

Redis removes about one of those connection checkouts, and the 16-connection pool is the bottleneck. To make redis
clearly faster, the next steps would be: cache event status and seat ids, and keep idempotency keys in Redis. They are
**not built**, because they would be a design change made only to win a benchmark.

## 5. Confirm: pay outside the transaction

[BookingService.confirm](src/main/java/io/seatengine/service/BookingService.java) runs in three steps:

```mermaid
sequenceDiagram
    participant C as Client
    participant S as BookingService
    participant DB as Postgres
    participant P as PaymentGateway
    C->>S: POST /holds/{id}/confirm
    S->>DB: tx 1: lock hold row, check owner, ACTIVE, not expired, compute price
    DB-->>S: ok (commit, lock released)
    S->>P: charge(holdId, user, amount), no transaction open
    P-->>S: approved (paymentRef)
    S->>DB: tx 2: lock hold row again, re-check, lock seats in order, seats to BOOKED, INSERT booking, hold CONFIRMED
    alt hold still valid
        DB-->>S: committed
        S-->>C: 201 booking
    else expired, released or already confirmed meanwhile
        DB-->>S: rolled back
        S->>P: refund(paymentRef)
        S-->>C: 410 HOLD_EXPIRED or 409
    end
```

- **Why payment runs outside a transaction.** A payment call is slow, and its speed is not under our control.
  Inside a transaction it would keep a pooled connection and the hold's row lock for the whole call. With a
  16-connection pool and slow payments, a few confirms would block every other request, and release and the sweeper
  would queue behind the lock.
- **Expiry wins, and the payment is refunded.** A booking is made only if the hold is still valid by the database
  clock when step 3 runs. If it isn't (it expired, the user released it, or a parallel confirm won), the charge is
  refunded and the client gets 410 `HOLD_EXPIRED` or 409 `HOLD_RELEASED` / `HOLD_ALREADY_CONFIRMED`. Seats are never
  booked by a hold whose time is up. A grace period would be friendlier to the user, but it would mean that "expired"
  seats can still be sold. This race is tested in `ConfirmDuringPaymentRaceTest`.
- **A declined payment** returns 402 `PAYMENT_FAILED`, and the hold stays active so the user can retry.
- **The re-check also stops naive.** Step 3 requires the hold to still own every one of its seats. With the
  correct strategies that is always true. With naive, it is what stops a seat that two holds both "won" from
  being booked twice. The loser's confirm fails with a 500 and a refund. That is why naive shows 0 double bookings
  but 5–17 oversold seats.
- Both steps lock the same hold row that release and the sweeper lock, so the four operations can never interleave
  on one hold.

## 6. Idempotency

A client that times out and retries, or a user who double-clicks, must not create two holds or pay twice.
`POST /events/{id}/holds` and `POST /holds/{id}/confirm` require an `Idempotency-Key` header
([IdempotencyFilter](src/main/java/io/seatengine/api/filter/IdempotencyFilter.java),
[IdempotencyService](src/main/java/io/seatengine/service/IdempotencyService.java)).

1. **Claim.** `INSERT INTO idempotency_key ... ON CONFLICT DO NOTHING`, with primary key `(user_id, key)`. Only one
   insert can win, even when 100 requests with the same key arrive at once. The winner runs the request.
2. **Everyone else** reads the row:
   - a different request hash (SHA-256 of method + path + body) means the key was reused for another request: 422
     `IDEMPOTENCY_KEY_REUSED`;
   - a stored response is replayed with `Idempotent-Replayed: true`;
   - no response yet means the winner is still running, so the request polls (20 ms backoff up to 200 ms) for up to
     10 s, then gives up with 409 `IDEMPOTENCY_KEY_IN_PROGRESS` and `Retry-After`.
3. **Complete.** 2xx and 4xx responses are final answers, so they are stored and replayed. A 5xx means the request
   didn't finish, so the claim is deleted and a retry runs again. Keys expire after 24 h. A claim with no response
   after 60 s (its instance crashed) may be taken over. Both deletes re-check their condition in SQL, so they cannot
   remove a claim another request has just made.

No transaction or connection is held while the request runs or while a duplicate waits. The only "lock" is the row,
and it is taken by one atomic INSERT. Measured: 12,000 requests on 1,200 keys gave **0 duplicate executions** and
10,800 replays with matching bodies.

**Known edges.**
- If the pool is exhausted when the response is stored, the key stays claimed until the 60 s abandon timeout, and a
  retry within that window gets 409 IN_PROGRESS. That is safe, but slow for that client. It was seen in the
  benchmarks (logged, never hit by a retry).
- If an instance crashes after charging but before storing the response, a takeover re-runs confirm and could charge
  again. A real payment provider would de-duplicate on the hold id. The fake gateway doesn't.

## 7. Hold expiry

Holds last 10 minutes by default. Two mechanisms end them
([HoldExpiryService](src/main/java/io/seatengine/service/HoldExpiryService.java)):

- **A sweeper** every 5 s (`@Scheduled(fixedDelay)`, so runs never overlap within one instance):

  ```sql
  SELECT id FROM hold WHERE status = 'ACTIVE' AND expires_at < now()
  ORDER BY expires_at LIMIT 500 FOR UPDATE SKIP LOCKED
  ```

  It marks those holds EXPIRED and frees their seats in one short transaction per batch, and repeats until a batch
  comes back short. **`SKIP LOCKED`** makes it safe to run on several instances: a hold that another sweeper (or a
  confirm or release) has locked is skipped, not waited on, so sweepers never block each other or process the same
  hold twice. A failed run rolls back, and the next run picks the holds up again.
- **Lazy expiry.** Every read and confirm compares `expires_at` with the **database clock** (`now()`), so an expired
  hold is treated as expired even if the sweeper hasn't reached it yet. Confirm and release also write the expiry on
  the spot (commit, then return the error). A user whose old hold is expired but unswept can start a new one right
  away.

Measured at 200 abandoned holds/s: about 13,200 holds expired per run, the oldest overdue hold waited **4.9–5.2 s
(7.1 s once)**, and no seats were still HELD after the wait.

## 8. Rate limiting, the seat-map cache and observability

**Rate limiting.** [token_bucket.lua](src/main/resources/redis/token_bucket.lua) keeps one bucket per user for
`POST holds`: 5 tokens/s, bursts of 10. The bucket refills lazily (each call adds elapsed time × rate) and uses
Redis' own `TIME`, so every instance shares one clock. The script is atomic, so two requests can't both take the last
token. Over the limit, the API returns 429 `RATE_LIMITED` with `Retry-After`. The filter runs *before* idempotency,
so a 429 never claims a key. If Redis is down, it fails open: availability matters more than an exact limit, and
holds are still correct without it.

**Seat-map cache.** [SeatMapCache](src/main/java/io/seatengine/service/SeatMapCache.java) caches `GET
/events/{id}/seats` in Redis for 1 s, with no invalidation on writes. The map can be up to about 1 s stale. That is
acceptable because **nothing that decides who gets a seat reads it**. The worst case is showing a seat as free that was
just taken, and the hold then fails with 409. In exchange, a busy event costs Postgres about one seat-map query per
second instead of one per viewer. **Stampede protection** is an in-process single flight: the first request to miss
registers a `CompletableFuture` in a `ConcurrentHashMap` (`putIfAbsent` is atomic) and rebuilds the map; other misses
wait on that future. With N instances there are at most N rebuilds per second per event.

**Observability.** Micrometer metrics `holds_attempted/succeeded/conflicted_total{strategy}`,
`hold_latency_seconds`, `bookings_confirmed_total` and `holds_expired_total` (counted only after commit), plus
Hikari pool and HTTP metrics, scraped by Prometheus and shown on a provisioned Grafana dashboard. Logs are JSON
(ECS), and every line of a request carries the same `requestId`, which is also returned as `X-Request-Id`.

## 9. Virtual threads and a 16-connection pool

`spring.threads.virtual.enabled=true` runs every request on a virtual thread. A request blocked on JDBC, Redis or the
payment call parks a cheap virtual thread instead of holding one of about 200 platform threads. So the app can
*accept* thousands of concurrent requests.

But Postgres can't usefully run thousands of queries at once. The pool is fixed at **16 connections** (about 2 × the
8 physical cores, the common "cores × 2" rule). More connections than Postgres can run at once only add context
switches and lock waits. So with virtual threads, **the queue moves from the thread pool to the connection pool**.
That makes two settings important:

- **`connection-timeout: 3000` ms.** A request that can't get a connection in 3 s fails with **503 CONTENTION** and
  `Retry-After: 1`, instead of waiting forever. This is deliberate back-pressure. An overloaded service answers
  quickly and tells the client when to come back, instead of piling up waiting requests until everything times out.
- **Short transactions.** No transaction is held during payment (section 5), during an idempotency wait (section 6),
  or for a seat-map cache hit (`getSeatMap` is not `@Transactional`), so a connection is returned as soon as possible.

The herd shows this directly: 2,000 requests at once, 16 connections. Hold p95 was about 3–4 s for *every* strategy,
the longest connection wait (median) was 2.5–3.0 s (the timeout), and the only errors from the correct strategies were
503s from pool timeouts. No 500s, and no invariant violations.

## 10. At 100× scale (future work, not built)

None of this is implemented. It is what I would change if one Postgres and one Redis were no longer enough.

- **Shard by event.** Holds never span events, so events are a natural shard key. Each shard is a Postgres (and Redis)
  holding a subset of events, and a router maps `eventId` to its shard. The `{eventId}` hash tag already puts each
  event's Redis keys in one cluster slot.
- **A queue-based waiting room.** For a huge on-sale moment, let users into the hold path at a fixed rate from a queue
  (with a position and an estimated wait), instead of letting the whole crowd hit a few hundred seats at once and
  returning 409 to almost all of them.
- **Read replicas or a CDN for the seat map.** The seat map is already allowed to be about 1 s stale, so it can be
  served from replicas or an edge cache, keeping reads off the primary.
- **Keep the whole losing path off Postgres.** Cache event status and seat ids, and keep idempotency keys in Redis
  (section 4), so that a rejected hold doesn't touch Postgres at all.
- **The outbox pattern for notifications.** Write "booking confirmed" events to an outbox table in the same
  transaction as the booking, and publish them from there. Emails or tickets are then never sent for a booking that
  rolled back, and never lost for one that committed.
- **A real payment provider**, with idempotency keys on the provider side (the hold id), so that a re-run confirm can
  never charge twice (section 6).
