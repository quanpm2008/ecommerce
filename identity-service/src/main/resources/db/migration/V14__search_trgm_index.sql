-- OQ-006 / P-37: trigram GIN index on identity.search_key(full_name) for accent-insensitive shop search.
DO $$
DECLARE
    trgm_schema text;
BEGIN
    SELECT extnamespace::regnamespace::text INTO trgm_schema
    FROM pg_extension
    WHERE extname = 'pg_trgm';

    IF trgm_schema IS NULL THEN
        CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;
        SELECT extnamespace::regnamespace::text INTO trgm_schema
        FROM pg_extension
        WHERE extname = 'pg_trgm';
    END IF;

    IF trgm_schema IS NOT NULL THEN
        EXECUTE format(
            'CREATE INDEX IF NOT EXISTS ix_users_full_name_search_key_trgm ON identity.users USING gin (identity.search_key(full_name) %I.gin_trgm_ops)',
            trgm_schema
        );
    END IF;
END
$$;
