-- Demo products. Order Service requests use these IDs.
INSERT INTO inventory (product_id, available_qty, reserved_qty) VALUES
    ('11111111-1111-1111-1111-111111111111', 10, 0),   -- in stock
    ('22222222-2222-2222-2222-222222222222', 0, 0),    -- out of stock: reservations fail
    ('33333333-3333-3333-3333-333333333333', 100, 0);
