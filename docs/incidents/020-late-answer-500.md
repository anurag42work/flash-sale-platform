# Incident 020: an answer that breaks off half-way gives 500 instead of 503

| | |
|---|---|
| Status | **Fixed, proven in tests** (2026-12-20). Not provoked again on the VM: it needs a timeout in the middle of an answer |
| Service | order-service (`CatalogClient`, `PaymentClient`) |
| Found by | Flash sale, 200 users, 2026-12-20 09:05Z (10 warm-up rounds, [performance.md](../performance.md)) |
| Related | [incident 015](015-reservation-timeout-leak.md) (timeout = unknown outcome), [incident 017](017-unavailable-dependency-500.md) (503, not 500) |

## Symptom
37 of the 200 orders got an unexpected answer. The order-service log of that window has 33 "Catalog call failed" lines
(503, "try again later") and **4 "Unexpected error" lines (500)**. All 4 have the same cause:
`java.io.IOException: closed` while reading the response body.

No stock was lost: `OrderService.create` releases the reservation after any exception, and all 8 invariants passed.

## Root cause
The client has a 2 s read timeout. It can end at two moments:

| The timeout ends | Spring throws | Caught? |
|---|---|---|
| before the status line and headers arrive | `ResourceAccessException` | yes → 503 |
| while the body is being read | `RestClientException` "Error while extracting response" | **no → 500** |

`CatalogClient` catches `ResourceAccessException` and `RestClientResponseException`. Both are subclasses of
`RestClientException`, but the second case throws the parent class itself.

`PaymentClient` has the same `catch`. There is no user waiting there, but the reconciliation job skips an order only on
`PaymentServiceUnavailableException`. Any other exception ends the whole run, so the stuck orders after this one have to
wait for a later run.

## How it was reproduced
`CatalogClientTest` and `PaymentClientTest` (no Docker): a real HTTP server sends the headers and the first bytes at
once, and holds the rest back until after the read timeout (500 ms in the test).

| Test | Before the fix | After |
|---|---|---|
| complete answer | passes | passes |
| no answer at all | passes (`CatalogUnavailableException`) | passes |
| catalog: body too late | **fails**: `RestClientException` | passes (`CatalogUnavailableException`) |
| payment: body too late | **fails**: `RestClientException` | passes (`PaymentServiceUnavailableException`) |

`OrderControllerTest.catalogDownReturns503` covers the rest of the way: `CatalogUnavailableException` → 503.

## Fix
Both clients catch `RestClientException`, the parent class of everything `RestClient` throws. The outcome of the call is
unknown, exactly as for a timeout without an answer, so it takes the same path: release the reservation, answer 503.

An answer that arrives completely but can't be read as JSON is now a 503 too. That could hide a real bug behind "try
again later", but the log line "Catalog call failed" still names the exception.

**Alternatives**
- A longer read timeout: the error gets rarer, not impossible, and every slow call holds its thread longer.
- Catch `RestClientException` in `ApiExceptionHandler`: fixes the 500, but not the reconciliation job.
