package com.example.product_service.client.identity;

import com.example.product_service.client.identity.dto.SellerPublicSummaryDto;
import com.example.product_service.client.identity.dto.SellerStatusDto;
import com.example.product_service.common.response.ApiResponse;
import com.example.product_service.media.common.MediaPurpose;
import com.example.product_service.product.dto.SellerPublicDto;
import com.example.product_service.product.exception.ProductNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import feign.FeignException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class IdentityClientAdapter {

    private static final int MAX_BATCH_IDS = 100;

    private final IdentityClient identityClient;

    public UUID requireSeller() {
        IdentityClient.SellerAuthorization auth = fetchAuthorizationContext();
        if (!"SELLER".equals(auth.accountType()) || !"ACTIVE".equals(auth.accountStatus())
                || auth.permissions() == null || !auth.permissions().contains("product:manage:own")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return auth.userId();
    }

    public UUID requirePermission(String permission) {
        IdentityClient.SellerAuthorization auth = fetchAuthorizationContext();
        if (!"ACTIVE".equals(auth.accountStatus())
                || auth.permissions() == null || !auth.permissions().contains(permission)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return auth.userId();
    }

    public UUID requireCustomerForReview() {
        return requirePermission("review:write:own");
    }

    public void requireMediaUploadPermission(List<MediaPurpose> purposes) {
        if (purposes == null || purposes.isEmpty()) {
            return;
        }
        boolean needsSeller = purposes.stream().anyMatch(p -> p == MediaPurpose.PRODUCT_MEDIA);
        boolean needsReview = purposes.stream().anyMatch(p -> p == MediaPurpose.REVIEW_MEDIA);
        if (needsSeller) {
            requireSeller();
        }
        if (needsReview) {
            requireCustomerForReview();
        }
    }

    private IdentityClient.SellerAuthorization fetchAuthorizationContext() {
        IdentityClient.SellerAuthorization auth;
        try {
            var reply = identityClient.authorizationContext();
            auth = reply == null ? null : reply.getData();
        } catch (FeignException error) {
            HttpStatus status = error.status() == 401 ? HttpStatus.UNAUTHORIZED
                    : HttpStatus.SERVICE_UNAVAILABLE;
            throw new ResponseStatusException(status);
        }
        if (auth == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (!auth.sessionActive() || auth.userId() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        return auth;
    }

    public boolean requireCurrentSellability(UUID sellerId) {
        return Boolean.TRUE.equals(requireSellableMap(List.of(sellerId)).get(sellerId));
    }

    public Map<UUID, Boolean> requireSellableMap(List<UUID> sellerIds) {
        List<List<UUID>> batches = partitionIds(sellerIds);
        if (batches.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<UUID, Boolean> result = new HashMap<>();
        try {
            for (List<UUID> batch : batches) {
                var response = identityClient.getSellerStatuses(batch);
                if (response == null || response.getData() == null) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE");
                }
                result.putAll(toSellableMap(response.getData()));
            }
            return result;
        } catch (FeignException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", unavailable);
        }
    }

    public List<SellerStatusDto> getSellerStatuses(List<UUID> sellerIds) {
        List<List<UUID>> batches = partitionIds(sellerIds);
        if (batches.isEmpty()) {
            return Collections.emptyList();
        }
        List<SellerStatusDto> all = new ArrayList<>();
        try {
            for (List<UUID> batch : batches) {
                ApiResponse<List<SellerStatusDto>> response = identityClient.getSellerStatuses(batch);
                if (response != null && response.getData() != null) {
                    all.addAll(response.getData());
                }
            }
            return all;
        } catch (Exception e) {
            log.error("Failed to fetch seller statuses from Identity Service: {}", e.getMessage(), e);
        }
        return all;
    }

    /**
     * Fetches shop names in batch (chunks of up to 100 unique IDs) for product card rendering.
     */
    public Map<UUID, String> getSellerNames(List<UUID> sellerIds) {
        List<List<UUID>> batches = partitionIds(sellerIds);
        if (batches.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<UUID, String> names = new HashMap<>();
        for (List<UUID> batch : batches) {
            try {
                ApiResponse<List<SellerPublicSummaryDto>> response = identityClient.getSellerPublicSummaries(batch);
                if (response != null && response.getData() != null) {
                    for (SellerPublicSummaryDto dto : response.getData()) {
                        if (dto.getSellerId() != null && dto.getSellerName() != null) {
                            names.putIfAbsent(dto.getSellerId(), dto.getSellerName());
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Không thể lấy batch sellerName từ IdentityClient: {}", e.getMessage());
            }
        }
        return names;
    }

    private static List<List<UUID>> partitionIds(List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyList();
        }
        List<UUID> distinct = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            return Collections.emptyList();
        }
        List<List<UUID>> batches = new ArrayList<>();
        for (int i = 0; i < distinct.size(); i += MAX_BATCH_IDS) {
            batches.add(distinct.subList(i, Math.min(i + MAX_BATCH_IDS, distinct.size())));
        }
        return batches;
    }

    public Map<UUID, Boolean> getSellableMap(List<UUID> sellerIds) {
        return toSellableMap(getSellerStatuses(sellerIds));
    }

    private Map<UUID, Boolean> toSellableMap(List<SellerStatusDto> statuses) {
        return statuses.stream()
                .collect(Collectors.toMap(
                        SellerStatusDto::getSellerId,
                        dto -> Boolean.TRUE.equals(dto.getSellable()),
                        (existing, replacement) -> existing
                ));
    }

    public boolean isSellerSellable(UUID sellerId) {
        if (sellerId == null) {
            return false;
        }
        Map<UUID, Boolean> map = getSellableMap(List.of(sellerId));
        return Boolean.TRUE.equals(map.get(sellerId));
    }

    /** Identity's public seller detail only returns sellers that currently satisfy G-06. */
    public SellerPublicDto requirePublicSeller(UUID sellerId) {
        try {
            var response = identityClient.getSellerPublic(sellerId);
            var seller = response == null ? null : response.getData();
            if (seller == null || !sellerId.equals(seller.getSellerId())
                    || seller.getSellerName() == null || seller.getSellerName().isBlank()) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE");
            }
            return seller;
        } catch (FeignException failure) {
            if (failure.status() == 404) {
                throw new ProductNotFoundException("Sản phẩm không còn bán hoặc không tồn tại");
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", failure);
        }
    }

    public SellerPublicDto getSellerPublic(UUID sellerId) {
        try {
            ApiResponse<SellerPublicDto> response = identityClient.getSellerPublic(sellerId);
            if (response != null && response.getData() != null) {
                return response.getData();
            }
        } catch (Exception e) {
            log.warn("Không thể lấy SellerPublic từ IdentityClient: {}", e.getMessage());
        }
        return SellerPublicDto.builder()
                .sellerId(sellerId)
                .sellerName("Gian hàng")
                .description(null)
                .logoUrl(null)
                .build();
    }
}
