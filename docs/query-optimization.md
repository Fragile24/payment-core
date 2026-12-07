# Query Optimization Guide (Beginner-Friendly)

This guide explains **what we changed** to make database queries faster in `payment-core`, **why the old queries were slow**, and **the database concepts behind each fix**.

If you are new to SQL performance tuning, start with the **Core Concepts** section — every optimization later in this document uses one or more of those ideas.

---

## Quick Glossary: Core Database Concepts

Before reading the changes, here are the 9 concepts we used (in plain English):

### 1. Network Round-Trip
Every time Java sends a SQL query to PostgreSQL and waits for the answer, data travels over the network.
Even if a query takes only 1 millisecond inside PostgreSQL, sending **500 separate queries in a `for` loop** means 500 network trips = 500+ ms of pure waiting.
**Rule of thumb:** Sending **1 query that handles 500 rows** is dramatically faster than sending **500 queries of 1 row each**.

### 2. The N+1 Query Problem
This happens when code runs **1 query** to get a list of `N` IDs, and then loops through those IDs running **1 (or 2) more queries per item**.
- Example: 1 query to get 100 failed outbox IDs + 100 lock queries + 100 update queries = **201 queries**.
- Fix: Let PostgreSQL do the work in a **single bulk query**.

### 3. Indexes, Composite Indexes, and Partial Indexes
Think of a database table like a 10,000-page book:
- **Full Table Scan (Seq Scan):** Reading every page from page 1 to 10,000 to find what you want. Very slow as the table grows.
- **Index:** Like the alphabetical index at the back of a book — PostgreSQL jumps straight to the matching rows.
- **Composite Index:** An index on multiple columns in a specific order, e.g., `(status, currency, updated_at DESC)`. If you filter by `status` and `currency` and sort by `updated_at DESC`, PostgreSQL reads the rows **already sorted** with no extra sorting step!
- **Partial Index (`WHERE ...`):** An index that only includes a small subset of rows.
  - Example: In `outbox_events`, 99.9% of rows are old `PUBLISHED` events, and only a handful are `PENDING`.
  - A partial index with `WHERE status = 'PENDING'` stays tiny (kilobytes instead of gigabytes), making lookups and `COUNT(*)` nearly instant.
- **Index-Only Scan:** When all the columns a query needs are already inside the index, PostgreSQL doesn't even need to open the main table!

### 4. Row Locking & `FOR UPDATE SKIP LOCKED`
When multiple servers (or background threads) pick up jobs from the same table:
- **`FOR UPDATE`**: Locks a row so nobody else can edit it until your transaction finishes. If Server B tries to lock the same row, Server B **freezes and waits** for Server A.
- **`FOR UPDATE SKIP LOCKED`**: Tells PostgreSQL, *"If another worker already locked this row, don't wait — just skip it and give me the next free row."* This prevents workers from piling up behind each other.

### 5. Projections (Only Selecting Columns You Actually Need)
When Spring Data JPA loads a full `@Entity` (like `OutboxEvent`):
1. PostgreSQL has to read **every column**, including huge `TEXT` columns like `payload` (which may even be compressed and stored separately on disk in PostgreSQL's "TOAST" storage).
2. Hibernate copies every field into memory to track changes ("dirty checking").

A **Projection** (an interface or `select new MyDto(...)`) asks PostgreSQL for **only the columns needed** and skips Hibernate's change-tracking overhead.

### 6. Hibernate Flush & Dirty Checking
When you call `repository.save(entity)` inside a transaction, Hibernate queues the `INSERT` in memory and sends everything together at transaction commit (1 flush).
When you call `repository.saveAndFlush(entity)`, you force Hibernate to stop immediately, scan every tracked entity in memory for changes ("dirty checking"), and send SQL right now. Doing that unnecessarily multiple times in one method creates extra work.

### 7. PostgreSQL CTE (`WITH ...`)
A **Common Table Expression (`WITH name AS (...)`)** lets you chain multiple SQL steps together inside **one single statement**.
In PostgreSQL, a single statement is **automatically atomic** — either all parts succeed together, or all parts roll back together. That means we don't even need separate `BEGIN`, Query 1, Query 2, and `COMMIT` round-trips!

### 8. `UNNEST` and `ANY(?)` (Fixed-Plan Bulk Operations)
- If you write `WHERE id IN (?, ?, ?)` with a list of IDs, a list of 3 IDs generates a different SQL string than a list of 50 IDs. PostgreSQL has to re-parse and re-plan each variation.
- Using `WHERE id = ANY(?)` with a SQL array (`uuid[]`) keeps the **exact same SQL query** whether you pass 1 ID or 500 IDs.
- Using `FROM unnest(?::uuid[], ?::varchar[], ...)` lets you pass Java arrays and turn them into rows inside PostgreSQL so you can **insert or upsert 500 rows in 1 SQL statement**.

### 9. PostgreSQL `ctid` (Physical Row Address)
Every row in PostgreSQL has a hidden system column called `ctid` that stores its exact physical location on disk `(page_number, slot_number)` — and every index already stores `ctid`!
- Normally, `DELETE FROM t WHERE id IN (SELECT id FROM t WHERE created_at < ? LIMIT 500)` has to:
  1. Look up the `created_at` index → jump to the table to read `id`.
  2. Look up the Primary Key index for each `id` → jump to the table **again** to delete it.
- Deleting by `ctid` skips step 2 completely and jumps straight to the physical row (`Tid Scan`).

---

## At a Glance: Before vs. After

| Feature | Before | After |
| --- | --- | --- |
| Acquire distributed job lock | 2 queries (`INSERT` + `UPDATE`) | **1 query** (atomic upsert) |
| Batch replay 100 failed outbox events | Up to **201 queries** (N+1 loop) | **1 query** (`UPDATE ... SKIP LOCKED RETURNING`) |
| Outbox health check | 2 `COUNT(*)` queries | **1 query** (2 partial index-only scans) |
| Outbox ops list / get | Full entity + large `payload` + full scan | Lean projection (no `payload`) + new indexes |
| Payment audit trail (`GET /audit`) | 2 queries (`existsById` + entity fetch) | **1 query** (DTO projection) for valid payments |
| Create payment (`POST /payments`) | 3 Hibernate flush cycles + full idempotency entity | **1 flush** + 2-column idempotency projection |
| Projection RabbitMQ consumer | 4 DB round-trips (`BEGIN`, 2 SQLs, `COMMIT`) | **1 round-trip** (single atomic CTE) |
| Repair 500 drifted projections | Up to **501 queries** (loop of upserts) | **2 fixed-plan queries** (`ANY` + `UNNEST`) |
| Save 1,000 reconciliation findings | Up to **1,002 `INSERT`s** + extra `SELECT` | **2 queries** (`UPDATE ... RETURNING` + `UNNEST`) |
| Paginated listing (projections / runs) | Always ran `COUNT(*)` + `SELECT` | **1 query** on partial/last pages (skips `COUNT`) |
| Retention dry-run | 3 `COUNT(*)` queries | **1 query** (3 indexed scalar subqueries) |
| Retention batched delete | PK subqueries (`WHERE id IN (...)`) | Direct `ctid` + `FOR UPDATE SKIP LOCKED` |

---

## Detailed Walkthrough by Module

### 1. New & Improved Indexes
**File:** `src/main/resources/db/migration/V11__optimize_query_indexes.sql`

1. **Outbox table (`outbox_events`)**
   - **Problem:** The old index `idx_outbox_events_due (status, next_attempt_at)` stored *every* row forever (including millions of `PUBLISHED` rows), and there were no `created_at` indexes for the ops UI listing or stuck-event checks.
   - **Fix:** Dropped `idx_outbox_events_due` and added:
     - `idx_outbox_events_pending_due (next_attempt_at, created_at) WHERE status = 'PENDING'` — tiny partial index strictly for retrying pending rows in order.
     - `idx_outbox_events_pending_created_at (created_at) WHERE status = 'PENDING'` — makes `PENDING` counts, stuck-outbox checks (`created_at < ?`), and pending ops listings instant.
     - `idx_outbox_events_published_created_at (created_at DESC) WHERE status = 'PUBLISHED'` and `idx_outbox_events_created_at (created_at DESC, id DESC)` — speeds up `/api/v1/ops/outbox` without full table scans.

2. **Reconciliation findings (`reconciliation_findings`)**
   - **Problem:** `getRun(runId)` filters by `run_id` and sorts by `created_at ASC, id ASC`, but the old index only had `(run_id)`, forcing PostgreSQL to sort results every time.
   - **Fix:** Replaced `idx_reconciliation_findings_run` with `idx_reconciliation_findings_run_created (run_id, created_at ASC, id ASC)` so results come out of the index pre-sorted.

3. **Payment projection (`payment_projection`)**
   - **Problem:** Filtering by **both** `status` and `currency` (e.g., all `CAPTURED` `USD` payments) could only use an index on one column and had to manually filter the other column from the table.
   - **Fix:** Added `idx_payment_projection_status_currency_updated_at (status, currency, updated_at DESC, payment_id DESC)`.

---

### 2. Outbox Delivery & Operations
**Files:**
- `src/main/java/com/paymentcore/payment/outbox/OutboxEventRepository.java`
- `src/main/java/com/paymentcore/payment/outbox/OutboxScheduler.java`
- `src/main/java/com/paymentcore/payment/outbox/OutboxHealthIndicator.java`
- `src/main/java/com/paymentcore/payment/outbox/OutboxOpsService.java`

#### A. Polling due events without lock pileups (`OutboxEventRepository.findDueIds`)
- **Before:** Queried `status = :status AND next_attempt_at <= :now ORDER BY created_at`. If an event was already being published by another thread, the scheduler picked it up anyway and blocked waiting for its lock.
- **After:**
  ```sql
  SELECT id FROM outbox_events
  WHERE status = 'PENDING' AND next_attempt_at <= :now
  ORDER BY next_attempt_at ASC, created_at ASC
  LIMIT :limit
  FOR UPDATE SKIP LOCKED
  ```
- **Why it's faster:** Reads straight from the tiny `idx_outbox_events_pending_due` partial index with zero sort, and skips rows that are already mid-publish.

#### B. Batch replay: 201 queries → 1 query (`OutboxOpsService.replayFailed`)
- **Before:** Selected up to 100 failed IDs, then looped over each ID calling `findByIdForUpdate(id)` (which also downloaded the large `payload` column) and updating each row one by one.
- **After:** One atomic SQL statement:
  ```sql
  UPDATE outbox_events
  SET status = 'PENDING', attempts = 0, last_error = NULL,
      next_attempt_at = now(), version = version + 1
  WHERE id IN (
      SELECT id FROM outbox_events
      WHERE status = 'FAILED'
      ORDER BY created_at ASC
      LIMIT ?
      FOR UPDATE SKIP LOCKED
  )
  RETURNING id
  ```
- **Why it's faster:** Locks, updates, increments `version`, and returns all replayed IDs in **1 round-trip**, without ever reading `payload`.

#### C. Stop fetching unused `payload` (`OutboxOpsService.list` & `get`)
- **Before:** Loaded full `OutboxEvent` entities even though `EventResponse` intentionally leaves out the `payload` JSON column.
- **After:** Added the `OutboxEventRepository.EventSummary` interface projection so SQL only selects the 13 metadata columns actually returned by the API.

#### D. Health check: 2 queries → 1 query (`OutboxHealthIndicator.health`)
- **Before:** Ran two separate `countByStatus(...)` calls for `PENDING` and `FAILED`.
- **After:** One `countBacklog()` query with two scalar subqueries:
  ```sql
  SELECT
      (SELECT count(*) FROM outbox_events WHERE status = 'PENDING') AS pending,
      (SELECT count(*) FROM outbox_events WHERE status = 'FAILED') AS failed
  ```
  Each subquery uses its own tiny partial index in a single DB round-trip.

---

### 3. Payments Service
**Files:**
- `src/main/java/com/paymentcore/payment/service/PaymentService.java`
- `src/main/java/com/paymentcore/payment/repository/PaymentAuditLogRepository.java`
- `src/main/java/com/paymentcore/payment/repository/IdempotencyRecordRepository.java`

#### A. Audit trail: 2 queries → 1 query (`PaymentService.getAuditTrail`)
- **Before:** Always called `payments.existsById(paymentId)` first, then loaded full `PaymentAuditLog` entities and mapped them to `PaymentResponse.Audit`.
- **After:**
  1. Queries `PaymentResponse.Audit` directly via JPQL constructor projection (`findAuditEntriesByPaymentId`) — no entity hydration, doesn't even fetch `payment_id`.
  2. Only calls `payments.existsById(paymentId)` if the returned list is empty.
- **Why this is safe:** Every created payment inserts a `PAYMENT_CREATED` audit row in the same transaction, and `payment_audit_logs` has a foreign key to `payments`. So if audit rows exist, the payment is guaranteed to exist! If no rows come back (e.g., an unknown UUID), the fallback check still returns `404 Not Found`.

#### B. Payment creation: fewer columns & fewer flushes (`PaymentService.createOrReplay`)
- **Before:**
  1. Loaded the entire `IdempotencyRecord` entity (6 columns) when only `request_hash` and `response_body` were needed.
  2. Called `payments.saveAndFlush(...)` AND `idempotencyRecords.saveAndFlush(...)`, forcing 3 separate Hibernate flush/dirty-check cycles per request.
- **After:**
  1. Uses a 2-column `ReplaySnapshot` projection (`findProjectedByIdempotencyKey`).
  2. Uses `save(...)` instead of `saveAndFlush(...)` so all 4 inserts (`payments`, `idempotency_keys`, `payment_audit_logs`, `outbox_events`) flush once together at commit in exact persist order.
  - **Important note:** We deliberately **kept** `payments.saveAndFlush(payment)` inside `applyTransition(...)`, because Hibernate increments `@Version` only when flushing the `UPDATE`, and the outbox event needs that new version number right away.

---

### 4. Ledger Projection Store & Consumer
**Files:**
- `src/main/java/com/paymentcore/ledger/PaymentProjectionStore.java`
- `src/main/java/com/paymentcore/ledger/PaymentProjectionQueryService.java`

#### A. RabbitMQ consumer: 4 round-trips → 1 round-trip (`claimAndApply`)
- **Before:** Opened a transaction (`BEGIN`), inserted into `processed_events`, deserialized JSON, upserted `payment_projection`, and committed (`COMMIT`). Even a malformed poison message opened a DB transaction and rolled back on every retry!
- **After:**
  1. Deserializes the JSON message first (bad JSON fails immediately before touching PostgreSQL).
  2. Runs **one atomic PostgreSQL CTE**:
     ```sql
     WITH claimed AS (
         INSERT INTO processed_events (event_id, consumer, processed_at)
         VALUES (?, ?, now())
         ON CONFLICT DO NOTHING
         RETURNING 1
     ),
     upserted AS (
         INSERT INTO payment_projection (payment_id, status, amount, currency, version, updated_at)
         SELECT ?::uuid, ?::varchar, ?::numeric, ?::varchar, ?::bigint, now()
         FROM claimed
         ON CONFLICT (payment_id) DO UPDATE SET
             status = excluded.status, amount = excluded.amount,
             currency = excluded.currency, version = excluded.version, updated_at = now()
         WHERE payment_projection.version < excluded.version
     )
     SELECT EXISTS (SELECT 1 FROM claimed)
     ```
  - If the event is a duplicate, `claimed` returns 0 rows, so `upserted` touches nothing and the query returns `false`.
  - If the event is new, both tables update atomically in **1 round-trip** — no explicit `BEGIN`/`COMMIT` needed.

#### B. Bulk repair upsert (`overwriteAll`)
- Added a single-statement `UNNEST` upsert for reconciliation repairs.
- Added `WHERE ... IS DISTINCT FROM ...` so if the RabbitMQ consumer already fixed a row before reconciliation ran, PostgreSQL skips writing an identical row (avoiding unnecessary disk writes and dead tuples).

#### C. Smart pagination (`search`)
- **Before:** Always ran `SELECT count(*)` AND `SELECT ... LIMIT ? OFFSET ?`, each in separate auto-commit calls.
- **After:**
  - Wrapped `PaymentProjectionQueryService.get` and `search` in `@Transactional(readOnly = true)` so multi-query reads share one connection and consistent snapshot.
  - Runs the `LIMIT ? OFFSET ?` query **first**.
  - If you asked for `size = 20` on page 0 and got back 7 rows, you already know `totalElements = 7` — no need to run `SELECT count(*)`! Same for a partial last page (`offset + rows.size()`). `COUNT(*)` only runs when a page is completely full (or empty on page > 0).

---

### 5. Reconciliation Service
**File:** `src/main/java/com/paymentcore/reconciliation/ReconciliationService.java`

1. **4 counts → 1 query (`fetchSweepCounts`):** Combined `payments`, `outbox_pending`, `outbox_stuck`, and `outbox_failed` counts into a single SQL statement with 4 scalar subqueries.
2. **Projection repair: up to 501 queries → 2 queries (`repairProjections`):**
   - Replaced `WHERE id IN (:paymentIds)` with fixed-plan `WHERE id = ANY(?)` using a typed `uuid[]` array.
   - Replaced the `forEach(projection::overwrite)` loop with one `projection.overwriteAll(rows)` call.
3. **Run completion & findings: up to 1,004 queries → 2 queries (`completeRun`, `insertFindingsBatch`):**
   - Added `RETURNING ...` to `UPDATE reconciliation_runs` so `triggerManual()` gets the finished `RunView` directly without an extra `SELECT`.
   - Replaced the `for` loop of individual `INSERT INTO reconciliation_findings` calls with a single `UNNEST` batch insert.
4. **Read-only pagination (`listRuns`, `getRun`):** Added `@Transactional(readOnly = true)` and applied the same count-skipping optimization to `listRuns`.

---

### 6. Data Retention & Distributed Job Lock
**Files:**
- `src/main/java/com/paymentcore/retention/RetentionService.java`
- `src/main/java/com/paymentcore/common/scheduling/DatabaseJobLock.java`

1. **Dry-run counts: 3 queries → 1 query (`RetentionService.evaluateDryRun`):**
   - Combined the 3 expiration counts (`idempotency_keys`, `processed_events`, `outbox_events`) into one query with 3 indexed scalar subqueries.
2. **Batched deletes using `ctid` + `SKIP LOCKED` (`RetentionService.deleteExpiredBatch`):**
   - **Before:** `DELETE FROM idempotency_keys WHERE id IN (SELECT id ... ORDER BY created_at ASC LIMIT ?)` (had to look up the primary key index all over again to delete rows).
   - **After:**
     ```sql
     WITH batch AS (
         SELECT ctid FROM idempotency_keys
         WHERE created_at < ?
         ORDER BY created_at ASC
         LIMIT ?
         FOR UPDATE SKIP LOCKED
     )
     DELETE FROM idempotency_keys target
     USING batch
     WHERE target.ctid = batch.ctid
     ```
   - Deletes rows directly by their physical address (`ctid`) with zero PK re-lookup and zero lock waits.
3. **Distributed job lock: 2 queries → 1 query (`DatabaseJobLock.tryAcquire`):**
   - **Before:** Ran `INSERT ... ON CONFLICT DO NOTHING` to ensure the row existed, then ran `UPDATE ... WHERE locked_until < now()`.
   - **After:** One atomic upsert:
     ```sql
     INSERT INTO scheduled_job_lock (job_name, locked_until, locked_by)
     VALUES (?, ?, ?)
     ON CONFLICT (job_name) DO UPDATE
     SET locked_until = EXCLUDED.locked_until,
         locked_by = EXCLUDED.locked_by
     WHERE scheduled_job_lock.locked_until < now()
     ```
   - Works for brand-new jobs (inserts and returns `1`), expired leases (updates and returns `1`), and active leases held by another server (does nothing and returns `0`).

---

## How to Verify These Changes

### 1. Run Unit & Architecture Tests (no Docker needed)
```powershell
.\mvnw.cmd test "-Dtest=!*IntegrationTest,!PaymentCoreApplicationTests"
```
This runs 85 fast tests, including:
- `ArchitectureTest` (verifies module boundaries are respected)
- `DatabaseJobLockTest` (verifies single-statement lock upsert)
- `OutboxHealthIndicatorTest` & `OutboxOpsServiceTest` (verifies single-query backlog count and batch replay)
- `PaymentServiceQueryTest` (verifies audit trail skips `existsById` when rows exist)
- `PaymentProjectionStoreTest` & `ReconciliationServiceQueryTest` (verifies count-skipping pagination and single-CTE claim/apply)
- `RetentionServiceQueryTest` (verifies single dry-run query and `ctid` + `SKIP LOCKED` deletes)

### 2. Run Full Integration Suite + Coverage Check (requires Docker)
Start Docker Desktop (for PostgreSQL, RabbitMQ, and Redis Testcontainers), then run:
```powershell
.\mvnw.cmd verify
```
