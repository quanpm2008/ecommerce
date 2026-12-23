package com.example.assistant_service.client;

import com.example.assistant_service.common.error.ApiException;
import com.example.assistant_service.common.error.ErrorCode;
import com.example.assistant_service.config.AssistantProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriBuilder;

/**
 * Read-only HTTP client to product-service public catalog APIs (G-06 + P-37 enforced at source).
 * Always forwards the authenticated caller's Bearer token (ADR 0005).
 */
@Component
public class ProductCatalogClient {

	private static final Duration CATEGORY_CACHE_TTL = Duration.ofSeconds(60);

	private final RestClient client;
	private final Clock clock;
	private final AtomicReference<CachedCategories> categoryCache = new AtomicReference<>();

	public ProductCatalogClient(
			RestClient.Builder directBuilder,
			@Qualifier("loadBalancedRestClientBuilder") RestClient.Builder loadBalancedBuilder,
			AssistantProperties properties,
			Clock clock) {
		this.clock = clock;
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(properties.clients().connectTimeoutMs());
		factory.setReadTimeout(properties.clients().productReadTimeoutMs());
		String configuredUrl = properties.clients().productUrl();
		boolean hasDirectUrl = configuredUrl != null && !configuredUrl.isBlank();
		RestClient.Builder builder = hasDirectUrl ? directBuilder : loadBalancedBuilder;
		String baseUrl = hasDirectUrl ? configuredUrl.strip() : "http://product-service";
		this.client = builder.baseUrl(baseUrl).requestFactory(factory).build();
	}

	public List<CategorySummary> categories(String bearerToken, String requestId) {
		Instant now = clock.instant();
		CachedCategories cached = categoryCache.get();
		if (cached != null && cached.expiresAt().isAfter(now)) {
			return cached.categories();
		}
		try {
			ApiData<List<CategorySummary>> response = client.get()
					.uri("/categories")
					.headers(h -> applyHeaders(h, bearerToken, requestId))
					.retrieve()
					.body(new ParameterizedTypeReference<>() {});
			List<CategorySummary> items = response == null || response.data() == null ? List.of() : response.data();
			List<CategorySummary> visible = items.stream()
					.filter(c -> c.status() == null || "VISIBLE".equalsIgnoreCase(c.status()))
					.toList();
			categoryCache.set(new CachedCategories(visible, now.plus(CATEGORY_CACHE_TTL)));
			return visible;
		}
		catch (RestClientException ex) {
			if (cached != null) {
				return cached.categories();
			}
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "Catalog categories unavailable");
		}
	}

	public List<ProductCard> searchProducts(
			String query,
			UUID categoryId,
			UUID sellerId,
			Long minPriceVnd,
			Long maxPriceVnd,
			int size,
			String sort,
			String bearerToken,
			String requestId) {
		return searchProducts(query, categoryId, sellerId, minPriceVnd, maxPriceVnd, null, null, size, sort, bearerToken, requestId);
	}

	public List<ProductCard> searchProducts(
			String query,
			UUID categoryId,
			UUID sellerId,
			Long minPriceVnd,
			Long maxPriceVnd,
			Long minSoldCount,
			int size,
			String sort,
			String bearerToken,
			String requestId) {
		return searchProducts(query, categoryId, sellerId, minPriceVnd, maxPriceVnd, minSoldCount, null, size, sort, bearerToken, requestId);
	}

	public List<ProductCard> searchProducts(
			String query,
			UUID categoryId,
			UUID sellerId,
			Long minPriceVnd,
			Long maxPriceVnd,
			Long minSoldCount,
			Double minRating,
			int size,
			String sort,
			String bearerToken,
			String requestId) {
		if (minPriceVnd != null && maxPriceVnd != null && minPriceVnd > maxPriceVnd) {
			return List.of();
		}
		try {
			ApiPageData<ProductCard> response = client.get()
					.uri(uriBuilder -> buildSearchUri(
							uriBuilder, query, categoryId, sellerId, minPriceVnd, maxPriceVnd, minSoldCount, minRating, size, sort))
					.headers(h -> applyHeaders(h, bearerToken, requestId))
					.retrieve()
					.body(new ParameterizedTypeReference<>() {});
			return response == null || response.data() == null ? List.of() : response.data();
		}
		catch (RestClientException ex) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "Catalog search unavailable");
		}
	}

	private static java.net.URI buildSearchUri(
			UriBuilder uri,
			String query,
			UUID categoryId,
			UUID sellerId,
			Long minPriceVnd,
			Long maxPriceVnd,
			Long minSoldCount,
			Double minRating,
			int size,
			String sort) {
		uri.path("/products")
				.queryParam("page", 1)
				.queryParam("size", Math.max(1, Math.min(size, 50)))
				.queryParam("sort", (sort == null || sort.isBlank()) ? "createdAt,desc" : sort);
		if (query != null && !query.isBlank()) {
			uri.queryParam("q", query.strip());
		}
		if (categoryId != null) {
			uri.queryParam("categoryId", categoryId);
		}
		if (sellerId != null) {
			uri.queryParam("sellerId", sellerId);
		}
		if (minPriceVnd != null && minPriceVnd > 0) {
			uri.queryParam("minPriceVnd", minPriceVnd);
		}
		if (maxPriceVnd != null && maxPriceVnd > 0) {
			uri.queryParam("maxPriceVnd", maxPriceVnd);
		}
		if (minSoldCount != null && minSoldCount > 0) {
			uri.queryParam("minSoldCount", minSoldCount);
		}
		if (minRating != null && minRating > 0) {
			uri.queryParam("minRating", minRating);
		}
		return uri.build();
	}

	public ProductDetail getProductDetail(UUID productId, String bearerToken, String requestId) {
		try {
			ApiData<ProductDetail> response = client.get()
					.uri("/products/{productId}", productId)
					.headers(h -> applyHeaders(h, bearerToken, requestId))
					.retrieve()
					.body(new ParameterizedTypeReference<>() {});
			return response == null ? null : response.data();
		}
		catch (RestClientException ex) {
			return null;
		}
	}

	public List<ProductCard> getRelatedProducts(UUID productId, int limit, String bearerToken, String requestId) {
		try {
			ApiData<List<ProductCard>> response = client.get()
					.uri("/products/{productId}/related?limit={limit}", productId, Math.max(1, Math.min(limit, 8)))
					.headers(h -> applyHeaders(h, bearerToken, requestId))
					.retrieve()
					.body(new ParameterizedTypeReference<>() {});
			return response == null || response.data() == null ? List.of() : response.data();
		}
		catch (RestClientException ex) {
			return List.of();
		}
	}

	public List<ProductCard> getAlternatives(UUID productId, int limit, String bearerToken, String requestId) {
		try {
			ApiData<List<ProductCard>> response = client.get()
					.uri("/products/{productId}/alternatives?limit={limit}", productId, Math.max(1, Math.min(limit, 6)))
					.headers(h -> applyHeaders(h, bearerToken, requestId))
					.retrieve()
					.body(new ParameterizedTypeReference<>() {});
			return response == null || response.data() == null ? List.of() : response.data();
		}
		catch (RestClientException ex) {
			return List.of();
		}
	}

	public Map<String, Object> getProductReviews(
			UUID productId, Integer rating, int limit, String bearerToken, String requestId) {
		if (productId == null) {
			return Map.of("error", "invalid_product_id");
		}
		int size = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 10));
		try {
			ApiPageWithSummaryData<ProductReviewItem, ReviewSummary> response = client.get()
					.uri(uriBuilder -> {
						uriBuilder.path("/products/{productId}/reviews")
								.queryParam("page", 1)
								.queryParam("size", size);
						if (rating != null && rating >= 1 && rating <= 5) {
							uriBuilder.queryParam("rating", rating);
						}
						return uriBuilder.build(productId);
					})
					.headers(h -> applyHeaders(h, bearerToken, requestId))
					.retrieve()
					.body(new ParameterizedTypeReference<>() {});
			if (response == null) {
				return Map.of("error", "reviews_unavailable");
			}
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("productId", productId.toString());
			if (response.summary() != null) {
				Map<String, Object> sum = new LinkedHashMap<>();
				sum.put("ratingAverage", response.summary().ratingAverage());
				sum.put("ratingCount", response.summary().ratingCount());
				if (response.summary().countByStar() != null) {
					sum.put("countByStar", response.summary().countByStar());
				}
				out.put("summary", sum);
			}
			List<Map<String, Object>> reviews = response.data() == null ? List.of() : response.data().stream()
					.map(r -> {
						Map<String, Object> m = new LinkedHashMap<>();
						if (r.rating() != null) {
							m.put("rating", r.rating());
						}
						if (r.content() != null && !r.content().isBlank()) {
							m.put("content", r.content().length() > 300 ? r.content().substring(0, 300) + "..." : r.content());
						}
						if (r.reviewerDisplayName() != null && !r.reviewerDisplayName().isBlank()) {
							m.put("reviewerDisplayName", r.reviewerDisplayName());
						}
						if (r.createdAt() != null && !r.createdAt().isBlank()) {
							m.put("createdAt", r.createdAt());
						}
						return m;
					})
					.toList();
			out.put("reviews", reviews);
			return out;
		}
		catch (RestClientException ex) {
			return Map.of("error", "reviews_unavailable");
		}
	}

	private static void applyHeaders(HttpHeaders headers, String bearerToken, String requestId) {
		if (bearerToken != null && !bearerToken.isBlank()) {
			headers.setBearerAuth(bearerToken);
		}
		if (requestId != null && !requestId.isBlank()) {
			headers.set("X-Request-Id", requestId);
		}
	}

	public record CategorySummary(UUID categoryId, String categoryName, String status) {}

	public record ProductCard(
			UUID productId,
			String productName,
			Long priceVnd,
			String coverImageUrl,
			Double ratingAverage,
			Long ratingCount,
			Long soldCount,
			String stockStatus,
			UUID sellerId,
			String sellerName) {

		public boolean isInStock() {
			return stockStatus == null || !"OUT_OF_STOCK".equalsIgnoreCase(stockStatus);
		}
	}

	public record ProductDetail(
			UUID productId,
			String productName,
			Long priceVnd,
			String coverImageUrl,
			Double ratingAverage,
			Long ratingCount,
			String stockStatus,
			String description,
			CategoryRef category,
			Integer availableQuantity,
			Integer maxPerOrder,
			SellerRef seller) {

		public boolean isInStock() {
			boolean available = availableQuantity == null || availableQuantity > 0;
			return available && (stockStatus == null || !"OUT_OF_STOCK".equalsIgnoreCase(stockStatus));
		}

		public ProductCard toCard() {
			return new ProductCard(
					productId,
					productName,
					priceVnd,
					coverImageUrl,
					ratingAverage,
					ratingCount,
					null,
					stockStatus,
					seller == null ? null : seller.sellerId(),
					seller == null ? null : seller.sellerName());
		}
	}

	public record CategoryRef(UUID categoryId, String categoryName) {}

	public record SellerRef(UUID sellerId, String sellerName) {}

	public record ProductReviewItem(
			UUID reviewId,
			Integer rating,
			String content,
			String reviewerDisplayName,
			String createdAt) {}

	public record ReviewSummary(
			Double ratingAverage,
			Long ratingCount,
			Map<String, Long> countByStar) {}

	record ApiData<T>(T data) {}

	record ApiPageData<T>(List<T> data, Object meta) {}

	record ApiPageWithSummaryData<T, S>(List<T> data, Object meta, S summary) {}

	record CachedCategories(List<CategorySummary> categories, Instant expiresAt) {}
}
