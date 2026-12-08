package com.example.product_service.ai.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Executes native PostgreSQL pgvector writes and cosine similarity queries.
 */
@Repository
@RequiredArgsConstructor
public class ProductVectorJdbcRepository {

    private final JdbcClient jdbcClient;

    /**
     * Persists a READY embedding vector for {@code productId}, inserting or updating the row.
     */
    public void upsertReadyVector(UUID productId, String contentHash, String modelName, float[] vector) {
        String vectorLiteral = toVectorLiteral(vector);
        jdbcClient.sql("""
                INSERT INTO product_embeddings (product_id, content_hash, embedding, model_name, status, retry_count, last_error, updated_at)
                VALUES (:productId, :contentHash, CAST(:vectorLiteral AS vector), :modelName, 'READY', 0, NULL, NOW())
                ON CONFLICT (product_id) DO UPDATE SET
                    content_hash = EXCLUDED.content_hash,
                    embedding = EXCLUDED.embedding,
                    model_name = EXCLUDED.model_name,
                    status = 'READY',
                    retry_count = 0,
                    last_error = NULL,
                    updated_at = NOW()
                """)
                .param("productId", productId)
                .param("contentHash", contentHash)
                .param("vectorLiteral", vectorLiteral)
                .param("modelName", modelName)
                .update();
    }

    /**
     * Finds top-K SELLING product IDs ordered by cosine distance ascending, respecting G-06 allowed sellers and optional filters.
     */
    public List<UUID> findNearestSellableProductIds(
            float[] queryVector,
            List<UUID> allowedSellers,
            UUID categoryId,
            Long minPriceVnd,
            Long maxPriceVnd,
            double maxDistance,
            int limit) {
        Map<String, Object> extraParams = new HashMap<>();
        extraParams.put("vectorLiteral", toVectorLiteral(queryVector));
        return executeNearestQuery(
                "",
                "CAST(:vectorLiteral AS vector)",
                null,
                allowedSellers,
                categoryId,
                minPriceVnd,
                maxPriceVnd,
                maxDistance,
                limit,
                extraParams
        );
    }

    /**
     * Finds top-K SELLING neighbors closest to {@code sourceProductId}'s stored embedding.
     */
    public List<UUID> findNearestNeighborsForProduct(
            UUID sourceProductId,
            List<UUID> allowedSellers,
            UUID categoryId,
            Long minPriceVnd,
            Long maxPriceVnd,
            Double maxDistance,
            int limit) {
        if (sourceProductId == null) {
            return List.of();
        }
        Map<String, Object> extraParams = new HashMap<>();
        extraParams.put("sourceProductId", sourceProductId);
        return executeNearestQuery(
                " JOIN product_embeddings src ON src.product_id = :sourceProductId AND src.status = 'READY' AND src.embedding IS NOT NULL",
                "src.embedding",
                sourceProductId,
                allowedSellers,
                categoryId,
                minPriceVnd,
                maxPriceVnd,
                maxDistance,
                limit,
                extraParams
        );
    }

    private List<UUID> executeNearestQuery(
            String extraJoin,
            String targetVectorExpr,
            UUID excludedProductId,
            List<UUID> allowedSellers,
            UUID categoryId,
            Long minPriceVnd,
            Long maxPriceVnd,
            Double maxDistance,
            int limit,
            Map<String, Object> params) {
        if (allowedSellers == null || allowedSellers.isEmpty() || limit <= 0) {
            return List.of();
        }

        String distanceExpr = "(pe.embedding <=> " + targetVectorExpr + ")";
        StringBuilder sql = new StringBuilder("""
                SELECT p.product_id
                FROM products p
                JOIN product_embeddings pe ON pe.product_id = p.product_id
                """).append(extraJoin).append("\n").append("""
                WHERE p.status = 'SELLING'
                  AND pe.status = 'READY'
                  AND pe.embedding IS NOT NULL
                  AND p.seller_id IN (:allowedSellers)
                """);

        params.put("allowedSellers", allowedSellers);
        params.put("limit", limit);

        if (excludedProductId != null) {
            sql.append(" AND p.product_id <> :excludedProductId");
            params.put("excludedProductId", excludedProductId);
        }
        if (maxDistance != null) {
            sql.append(" AND ").append(distanceExpr).append(" <= :maxDistance");
            params.put("maxDistance", maxDistance);
        }
        if (categoryId != null) {
            sql.append(" AND p.category_id = :categoryId");
            params.put("categoryId", categoryId);
        }
        if (minPriceVnd != null) {
            sql.append(" AND p.price_vnd >= :minPriceVnd");
            params.put("minPriceVnd", minPriceVnd);
        }
        if (maxPriceVnd != null) {
            sql.append(" AND p.price_vnd <= :maxPriceVnd");
            params.put("maxPriceVnd", maxPriceVnd);
        }

        sql.append(" ORDER BY ").append(distanceExpr).append(" ASC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query(UUID.class).list();
    }

    static String toVectorLiteral(float[] vector) {
        if (vector == null || vector.length == 0) {
            throw new IllegalArgumentException("Embedding vector must not be empty");
        }
        StringBuilder sb = new StringBuilder(vector.length * 10);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}
