-- Incident 015: every reservation is a row with an id, so "give it back" can be repeated safely and a reservation
-- nobody confirms can expire. The id is (order_id, product_id): an order has one line per product, and order-service
-- generates the order id before it reserves, so it can name a reservation whose answer it never got.
--
-- RESERVED  -> CONFIRMED (order.created arrived) | RELEASED (order not saved, or failed) | EXPIRED (expires_at passed)
-- CONFIRMED -> RELEASED (order failed, e.g. payment declined)
-- EXPIRED   -> CONFIRMED (order.created arrived late and the units could be taken again)
--
-- A RELEASED row can also exist without a reservation before it: the release overtook a slow reserve. That row makes
-- the late reserve fail instead of taking stock for an order nobody will save.
-- No foreign key to products: such a release must never fail, and products are never deleted.
CREATE TABLE reservations (
    order_id   uuid        NOT NULL,
    product_id bigint      NOT NULL,
    quantity   int         NOT NULL,
    status     varchar(16) NOT NULL,
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT pk_reservations PRIMARY KEY (order_id, product_id),
    CONSTRAINT ck_reservations_quantity CHECK (quantity > 0),
    CONSTRAINT ck_reservations_status CHECK (status IN ('RESERVED', 'CONFIRMED', 'RELEASED', 'EXPIRED'))
);

-- For the expiry job: only the few rows still waiting for their order, oldest first.
CREATE INDEX idx_reservations_open_expires_at ON reservations (expires_at) WHERE status = 'RESERVED';
