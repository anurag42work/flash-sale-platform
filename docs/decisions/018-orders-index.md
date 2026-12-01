# Decision 018: index for the order list (incident 007)

**Status:** accepted (step 4.4, 2026-12-01) · **Scope:** `order-service` Flyway `V7__orders_user_id_created_at_index.sql`,
`OrderListQueryPlanIT`, `scripts/vm/explain-queries.sh`

## Problem
`GET /api/orders` runs `... where user_id = ? order by created_at desc fetch first 20 rows only` and
`select count(id) ... where user_id = ?`. Without an index on `user_id` both read the whole `orders` table. On the VM
(20 986 rows, all in memory) each takes ~1.6 ms and reads 278 pages; at 200 RPS that is 400 full scans per second
(incident 007).

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| Composite index `(user_id, created_at)` | Equality column first, sort column second: the page query walks this user's entries in date order (backwards for DESC), needs no Sort and stops after 20; the count reads only this user's entries | Index on `user_id` alone → filter fixed, but the page still sorts all of the user's orders; fine for 20 orders per user, worse for users with many |
| No `DESC` in the index | A btree can be read in both directions; `Index Scan Backward` gives newest first (confirmed in the test's plan) | `(user_id, created_at DESC)` → same plan here; only matters for mixed directions like `ORDER BY a ASC, b DESC` |
| Plain `CREATE INDEX` in a normal Flyway migration | ~21 000 rows: the build takes milliseconds, and Flyway's transaction keeps it all-or-nothing | `CREATE INDEX CONCURRENTLY` → inserts keep working while it builds (needed for big, busy tables), but it can't run in a transaction (Flyway `executeInTransaction=false` for that script) and a failed build leaves an INVALID index to drop by hand |
| Keep the count query | The API returns `totalElements`/`totalPages`; with the index the count only reads this user's rows | `Slice` (no count, "has next page") → one statement less, but an API change for the client |
| Assert on the query plan in the test | Same plan on every machine for the same data + `ANALYZE`; no flaky time limits | Time limit → measures what users feel, but depends on the machine; the VM's `EXPLAIN ANALYZE` and the load test cover the real times |

## Not changed (checked, no missing index)
- Catalog product list: `Index Scan Backward using products_pkey`. A deep page (offset 5000) reads the 5 100 rows
  it skips (~1.2 ms), and `count(*)` reads all 10 005 products (~1.7 ms). That is the cost of `OFFSET` and of
  counting a whole table, which no index removes: keyset pagination or a cached count would. Left for incident 009
  (product cache) if the load test shows it.
- The third statement of the order list (items of the page, incident 006) looks up by primary key.

## Consequences
- Every insert into `orders` also updates one more index (small cost per order; orders are written far less often
  than listed).
- The index size is visible in `explain-queries.sh` (`indexes_size`).
