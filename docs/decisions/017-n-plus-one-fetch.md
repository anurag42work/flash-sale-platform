# Decision 017: loading a page of orders with their items (incident 006)

**Status:** accepted (step 4.4, 2026-12-01) · **Scope:** `OrderRepository.fetchItems`, `OrderService.list`,
`OrderListQueryCountIT`

## Problem
`GET /api/orders` returns a page of orders, each with its items. `Order.items` is a lazy `@OneToMany`, so mapping a
page of 20 orders ran 20 extra `SELECT ... FROM order_items WHERE order_id = ?` statements: 22 statements per page
instead of a fixed number (incident 006).

## Choice
Two queries instead of one:
1. The paged query stays as it was (`findByUserIdOrderByCreatedAtDesc`): only `orders` rows, so `LIMIT/OFFSET` and
   the count query work in SQL.
2. `fetchItems(ids)`: `select distinct o from Order o left join fetch o.items where o.id in :ids`, in the same
   read-only transaction. The 20 orders are already in the persistence context, so Hibernate fills their `items`
   collections; the mapping no longer triggers lazy loads, and the page keeps its order (the page's own list is
   mapped, not the result of the second query).

Result: 3 statements for any page size (page, count, items of the page).

## Alternatives
| Alternative | Trade-off |
|---|---|
| `JOIN FETCH o.items` (or `@EntityGraph`) on the paged query | One query, but `LIMIT` can't be applied to the rows of a collection join: Hibernate loads **all** of the user's orders and pages in memory (warning HHH90003004). Fixes N+1 by making memory grow with the user's order count. |
| `@BatchSize(size = 50)` on `Order.items` (or `hibernate.default_batch_fetch_size`) | One annotation, same 3 statements. Hidden: nothing in the service shows a batch load happens, and it silently goes back to several queries when a page is larger than the batch size. |
| DTO projection (select order columns + items into records with two `JdbcClient`/JPQL queries) | No entities at all, cheapest at runtime; more code (two queries + grouping by order id) for a read the entity already models well. Worth it if the list ever needs other columns than the entity has. |

The explicit second query is chosen because the extra query is visible in the code and easy to explain, and its cost
doesn't depend on a tuning value.

## How it is checked
`OrderListQueryCountIT` counts the statements Hibernate prepares during `GET /api/orders?size=20` (Hibernate
statistics, test only): before 22, after the fix at most 3. The second test checks the page is still complete, newest
first, with the right items and totals.
