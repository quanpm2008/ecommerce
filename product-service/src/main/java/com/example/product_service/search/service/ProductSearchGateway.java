package com.example.product_service.search.service;

import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.search.dto.ProductSearchCriteria;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.UUID;

/**
 * Search and recommendation boundary decoupling catalog reads from PostgreSQL or OpenSearch implementations.
 */
public interface ProductSearchGateway {

    Page<ProductCardResponse> searchPublicProducts(ProductSearchCriteria criteria, Pageable pageable);

    List<ProductCardResponse> getRelatedProducts(UUID productId, Integer limit);

    List<ProductCardResponse> getAlternativeProducts(UUID productId, Integer limit);
}
