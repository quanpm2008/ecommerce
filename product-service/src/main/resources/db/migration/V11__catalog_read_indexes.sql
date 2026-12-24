-- NFR-PERF-02/03: indexes for catalog filters and seller pages; no behaviour change.
DO $$
BEGIN
    IF to_regclass('products') IS NOT NULL THEN
        -- Category filter and per-category product counts (admin category list).
        CREATE INDEX IF NOT EXISTS ix_products_category ON products (category_id);
        -- Public shop page / catalog filtered by seller (status = 'SELLING' AND seller_id = ?).
        CREATE INDEX IF NOT EXISTS ix_products_status_seller ON products (status, seller_id);
        -- Seller's own product list.
        CREATE INDEX IF NOT EXISTS ix_products_seller_created_at ON products (seller_id, created_at DESC);
    END IF;
END
$$;
