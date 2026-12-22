package com.example.assistant_service.client;

import com.example.assistant_service.config.AssistantProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Read-only, user-scoped (:own) client to cart-service and order-service for CUSTOMER personalization.
 * Always forwards the caller's Bearer JWT (Zero-Privilege, ADR 0005) and strips all PII (addresses/phones).
 * Strictly fail-open: returns empty lists on timeout/error so chat never degrades when downstream is unavailable.
 */
@Component
public class CustomerActivityClient {

	private static final Logger log = LoggerFactory.getLogger(CustomerActivityClient.class);
	private static final Set<String> PURCHASED_STATUSES = Set.of("PAID", "PACKING", "DELIVERED", "CONFIRMED");

	private final RestClient cartClient;
	private final RestClient orderClient;
	private final JsonMapper json;
	private final ExecutorService virtualExecutor;

	public CustomerActivityClient(
			RestClient.Builder directBuilder,
			@Qualifier("loadBalancedRestClientBuilder") RestClient.Builder loadBalancedBuilder,
			AssistantProperties properties,
			JsonMapper json,
			ExecutorService virtualExecutor) {
		this.json = json;
		this.virtualExecutor = virtualExecutor;

		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(properties.clients().connectTimeoutMs());
		factory.setReadTimeout(properties.clients().activityReadTimeoutMs());

		this.cartClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().cartUrl(), "http://cart-service");
		this.orderClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().orderUrl(), "http://order-service");
	}

	private static RestClient buildClient(
			RestClient.Builder directBuilder,
			RestClient.Builder loadBalancedBuilder,
			SimpleClientHttpRequestFactory factory,
			String configuredUrl,
			String discoveryBaseUrl) {
		boolean hasDirect = configuredUrl != null && !configuredUrl.isBlank();
		RestClient.Builder builder = hasDirect ? directBuilder : loadBalancedBuilder;
		String baseUrl = hasDirect ? configuredUrl.strip() : discoveryBaseUrl;
		return builder.baseUrl(baseUrl).requestFactory(factory).build();
	}

	/**
	 * Reads the authenticated customer's own cart items via GET /api/v1/cart.
	 * Extracts only productId, productName, unitPriceVnd (no PII).
	 */
	public List<ActivityItem> getCartItems(String bearerToken, String requestId) {
		if (bearerToken == null || bearerToken.isBlank()) {
			return List.of();
		}
		try {
			byte[] raw = cartClient.get()
					.uri("/api/v1/cart")
					.headers(h -> applyHeaders(h, bearerToken, requestId))
					.retrieve()
					.body(byte[].class);
			if (raw == null || raw.length == 0) {
				return List.of();
			}
			JsonNode groups = json.readTree(raw).path("data").path("groups");
			if (!groups.isArray()) {
				return List.of();
			}
			Map<UUID, ActivityItem> deduped = new LinkedHashMap<>();
			for (JsonNode group : groups) {
				JsonNode items = group.path("items");
				if (!items.isArray()) {
					continue;
				}
				for (JsonNode item : items) {
					UUID pid = parseUuid(item.path("productId").asString(""));
					String name = item.path("productName").asString("").strip();
					Long price = item.hasNonNull("unitPriceVnd") ? item.path("unitPriceVnd").asLong() : null;
					if (pid != null && !name.isEmpty()) {
						deduped.putIfAbsent(pid, new ActivityItem(pid, name, price, "CART"));
					}
					if (deduped.size() >= 6) {
						break;
					}
				}
				if (deduped.size() >= 6) {
					break;
				}
			}
			return List.copyOf(deduped.values());
		}
		catch (RuntimeException ex) {
			log.debug("assistant.activity.cart skipped reason={}", ex.getMessage());
			return List.of();
		}
	}

	/**
	 * Reads the authenticated customer's recent purchased products via GET /api/v1/orders/me and /api/v1/orders/me/{id}.
	 * Strictly extracts only productId, productName, unitPriceVnd; ignores shippingAddress/recipient PII.
	 */
	public List<ActivityItem> getPurchasedItems(String bearerToken, String requestId) {
		if (bearerToken == null || bearerToken.isBlank()) {
			return List.of();
		}
		try {
			byte[] listRaw = orderClient.get()
					.uri("/api/v1/orders/me?page=1&size=5")
					.headers(h -> applyHeaders(h, bearerToken, requestId))
					.retrieve()
					.body(byte[].class);
			if (listRaw == null || listRaw.length == 0) {
				return List.of();
			}
			JsonNode orders = json.readTree(listRaw).path("data");
			if (!orders.isArray() || orders.isEmpty()) {
				return List.of();
			}
			List<UUID> recentOrderIds = new ArrayList<>();
			for (JsonNode order : orders) {
				String status = order.path("status").asString("");
				if (!PURCHASED_STATUSES.contains(status)) {
					continue;
				}
				UUID oid = parseUuid(order.path("orderId").asString(""));
				if (oid != null) {
					recentOrderIds.add(oid);
				}
				if (recentOrderIds.size() >= 2) {
					break;
				}
			}
			if (recentOrderIds.isEmpty()) {
				return List.of();
			}

			List<CompletableFuture<List<ActivityItem>>> detailFutures = recentOrderIds.stream()
					.map(oid -> CompletableFuture.supplyAsync(
							() -> fetchOrderItemsOnly(oid, bearerToken, requestId), virtualExecutor))
					.toList();

			Map<UUID, ActivityItem> deduped = new LinkedHashMap<>();
			for (CompletableFuture<List<ActivityItem>> f : detailFutures) {
				for (ActivityItem item : f.join()) {
					deduped.putIfAbsent(item.productId(), item);
					if (deduped.size() >= 6) {
						break;
					}
				}
				if (deduped.size() >= 6) {
					break;
				}
			}
			return List.copyOf(deduped.values());
		}
		catch (RuntimeException ex) {
			log.debug("assistant.activity.orders skipped reason={}", ex.getMessage());
			return List.of();
		}
	}

	private List<ActivityItem> fetchOrderItemsOnly(UUID orderId, String bearerToken, String requestId) {
		try {
			byte[] detailRaw = orderClient.get()
					.uri("/api/v1/orders/me/{orderId}", orderId)
					.headers(h -> applyHeaders(h, bearerToken, requestId))
					.retrieve()
					.body(byte[].class);
			if (detailRaw == null || detailRaw.length == 0) {
				return List.of();
			}
			JsonNode items = json.readTree(detailRaw).path("data").path("items");
			if (!items.isArray()) {
				return List.of();
			}
			List<ActivityItem> out = new ArrayList<>();
			for (JsonNode item : items) {
				UUID pid = parseUuid(item.path("productId").asString(""));
				String name = item.path("productName").asString("").strip();
				Long price = item.hasNonNull("unitPriceVnd") ? item.path("unitPriceVnd").asLong() : null;
				if (pid != null && !name.isEmpty()) {
					out.add(new ActivityItem(pid, name, price, "PURCHASED"));
				}
			}
			return out;
		}
		catch (RuntimeException ex) {
			log.debug("assistant.activity.orderDetail orderId={} skipped reason={}", orderId, ex.getMessage());
			return List.of();
		}
	}

	private static void applyHeaders(HttpHeaders headers, String bearerToken, String requestId) {
		headers.setBearerAuth(bearerToken);
		if (requestId != null && !requestId.isBlank()) {
			headers.set("X-Request-Id", requestId);
		}
	}

	private static UUID parseUuid(String raw) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		try {
			return UUID.fromString(raw.strip());
		}
		catch (IllegalArgumentException ignored) {
			return null;
		}
	}

	public record ActivityItem(UUID productId, String productName, Long unitPriceVnd, String source) {}
}
