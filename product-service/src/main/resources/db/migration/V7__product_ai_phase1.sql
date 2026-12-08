-- Phase 1 AI Smart Search: pgvector extension and product_embeddings table.
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS product_embeddings (
    product_id     UUID PRIMARY KEY REFERENCES products(product_id) ON DELETE CASCADE,
    content_hash   VARCHAR(64) NOT NULL,
    embedding      vector(768),
    model_name     VARCHAR(100) NOT NULL,
    status         VARCHAR(20) NOT NULL,
    retry_count    INT NOT NULL DEFAULT 0,
    last_error     TEXT,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_product_embeddings_status CHECK (status IN ('PENDING', 'READY', 'FAILED'))
);

CREATE INDEX IF NOT EXISTS ix_product_embeddings_status
    ON product_embeddings (status, updated_at);

CREATE INDEX IF NOT EXISTS ix_product_embeddings_hnsw
    ON product_embeddings
    USING hnsw (embedding vector_cosine_ops)
    WHERE status = 'READY' AND embedding IS NOT NULL;
