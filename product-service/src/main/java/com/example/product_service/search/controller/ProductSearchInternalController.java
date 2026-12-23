package com.example.product_service.search.controller;

import com.example.product_service.common.response.ApiResponse;
import com.example.product_service.search.service.ProductSearchReindexService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * Internal operational endpoint for keyset backfill and zero-downtime OpenSearch index rebuilds.
 */
@Tag(name = "9. Products - Internal", description = "API nội bộ vận hành tìm kiếm")
@RestController
@RequestMapping("/internal/v1/products/search")
public class ProductSearchInternalController {

    private final ObjectProvider<ProductSearchReindexService> reindexServiceProvider;

    @Value("${product.internal.tokens.search-admin:}")
    private String searchAdminToken;

    public ProductSearchInternalController(ObjectProvider<ProductSearchReindexService> reindexServiceProvider) {
        this.reindexServiceProvider = reindexServiceProvider;
    }

    @Operation(summary = "Backfill / reindex toàn bộ sản phẩm từ PostgreSQL sang OpenSearch")
    @PostMapping("/reindex")
    public ApiResponse<ProductSearchReindexService.ReindexResult> reindex(
            @RequestHeader(value = "X-Service-Token", required = false) List<String> credentials,
            @RequestParam(defaultValue = "true") boolean zeroDowntime) {

        if (credentials == null || credentials.size() != 1 || !matches(searchAdminToken, credentials.getFirst())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }

        ProductSearchReindexService service = reindexServiceProvider.getIfAvailable();
        if (service == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "OPENSEARCH_DISABLED");
        }
        return ApiResponse.of(service.reindexAll(zeroDowntime));
    }

    private static boolean matches(String expected, String supplied) {
        return expected != null && !expected.isBlank() && supplied != null
                && MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8),
                        supplied.getBytes(StandardCharsets.UTF_8));
    }
}
