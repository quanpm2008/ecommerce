-- P-37 / SAD A.6.1: trigram GIN indexes for accent-insensitive LIKE '%...%' search and partial index for SELLING catalog browse.
CREATE EXTENSION IF NOT EXISTS pg_trgm;

DO $$
DECLARE
    trgm_schema text;
BEGIN
    IF to_regclass('products') IS NOT NULL THEN
        SELECT extnamespace::regnamespace::text INTO trgm_schema
        FROM pg_extension
        WHERE extname = 'pg_trgm';

        IF trgm_schema IS NOT NULL THEN
            EXECUTE format(
                'CREATE INDEX IF NOT EXISTS ix_products_normalized_name_trgm ON products USING gin (normalized_name %I.gin_trgm_ops)',
                trgm_schema
            );
            EXECUTE format(
                'CREATE INDEX IF NOT EXISTS ix_products_product_name_lower_trgm ON products USING gin (lower(product_name) %I.gin_trgm_ops)',
                trgm_schema
            );
        END IF;

        CREATE INDEX IF NOT EXISTS ix_products_selling_created_at
            ON products (created_at DESC)
            WHERE status = 'SELLING';
    END IF;
END
$$;
