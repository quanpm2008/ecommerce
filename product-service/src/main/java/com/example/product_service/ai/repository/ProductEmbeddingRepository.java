package com.example.product_service.ai.repository;

import com.example.product_service.ai.entity.EmbeddingStatus;
import com.example.product_service.ai.entity.ProductEmbedding;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/**
 * JPA repository for managing embedding sync status and backfill discovery.
 */
public interface ProductEmbeddingRepository extends JpaRepository<ProductEmbedding, UUID> {

    @Query("""
            SELECT pe FROM ProductEmbedding pe
            WHERE pe.status = :pending
               OR (pe.status = :failed AND pe.retryCount < :maxRetries)
            ORDER BY pe.updatedAt ASC
            """)
    List<ProductEmbedding> findSyncCandidates(
            @Param("pending") EmbeddingStatus pending,
            @Param("failed") EmbeddingStatus failed,
            @Param("maxRetries") int maxRetries,
            Pageable pageable
    );

    @Query("""
            SELECT p.productId FROM Product p
            WHERE p.status = com.example.product_service.product.enums.ProductStatus.SELLING
              AND NOT EXISTS (SELECT 1 FROM ProductEmbedding pe WHERE pe.productId = p.productId)
            ORDER BY p.updatedAt DESC
            """)
    List<UUID> findSellingProductIdsMissingEmbedding(Pageable pageable);
}
