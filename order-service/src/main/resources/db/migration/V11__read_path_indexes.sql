-- NFR-PERF-03: index the foreign keys and filter columns the read paths use; no behaviour change.
-- Order lists: customer view (customer_id, created_at desc, order_id); seller view (seller_id, paid_at desc, order_id).
CREATE INDEX IF NOT EXISTS purchase_order_customer_created
    ON orders.purchase_order (customer_id, created_at DESC, order_id);
CREATE INDEX IF NOT EXISTS purchase_order_seller_paid
    ON orders.purchase_order (seller_id, paid_at DESC, order_id) WHERE paid_at IS NOT NULL;

-- Order lines by order (detail, list, checkout replay) and sold counts by product (catalog, product detail).
CREATE INDEX IF NOT EXISTS order_item_order ON orders.order_item (order_id);
CREATE INDEX IF NOT EXISTS order_item_product ON orders.order_item (product_id);

-- Seller inventory page and stock movement history.
CREATE INDEX IF NOT EXISTS inventory_seller_updated
    ON orders.inventory (seller_id, updated_at DESC, product_id);
CREATE INDEX IF NOT EXISTS stock_movement_product_created
    ON orders.stock_movement (product_id, created_at DESC, stock_movement_id);
