-- Incident 019: the id of the order this request is creating. It names the owner of the claim: a retry that takes over
-- an abandoned key writes its own order id here, and the first request, if it is still alive, can't save its order any more.
-- No foreign key: the claim is written before the order exists.
-- NULL = a key from before this migration. Such a key may already have an order, so it is never taken over; the 24 h
-- cleanup removes it.
ALTER TABLE idempotency_keys ADD COLUMN order_id uuid NULL;
