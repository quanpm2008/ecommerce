package com.example.assistant_service.client;

import com.example.assistant_service.config.AssistantProperties;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Read-only, user-scoped (:own) client to cart-service, order-service, payment-service, and finance-service.
 * Always forwards ONLY the authenticated caller's Bearer JWT (Zero-Privilege, ADR 0005), never uses any
 * internal/admin bypass token, and whitelists non-PII fields (explicitly dropping shippingAddress, recipientName,
 * recipientPhone, addressDetail, buyer details, and raw payment URLs).
 */
@Component
public class OwnAccountDataClient {

	private static final Logger log = LoggerFactory.getLogger(OwnAccountDataClient.class);
	private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
	private static final int MAX_SPENDING_PAGES = 5;
	private static final int LOW_STOCK_THRESHOLD = 5;
	private static final Set<String> VALID_ORDER_STATUSES = Set.of(
			"AWAITING_PAYMENT", "PAID", "PACKING", "DELIVERED", "CONFIRMED", "CANCELLED");
	private static final Set<String> VALID_SELLER_ORDER_SORTS = Set.of(
			"sellerActionDueAt,asc", "createdAt,desc", "totalAmountVnd,desc");
	private static final Set<String> VALID_WALLET_TX_TYPES = Set.of(
			"ESCROW_CREDIT", "ESCROW_RELEASE", "ESCROW_REFUND", "WITHDRAWAL");
	private static final Set<String> VALID_SELLER_PRODUCT_STATUSES = Set.of("SELLING", "HIDDEN", "REMOVED");
	private static final Set<String> VALID_SELLER_STOCK_FILTERS = Set.of("IN_STOCK", "OUT_OF_STOCK");
	private static final Set<String> VALID_SETTLEMENT_STATUSES = Set.of("PENDING", "SETTLED", "PENDING_REFUND", "REFUNDED");

	private final RestClient identityClient;
	private final RestClient cartClient;
	private final RestClient orderClient;
	private final RestClient paymentClient;
	private final RestClient financeClient;
	private final RestClient productClient;
	private final RestClient notificationClient;
	private final JsonMapper json;

	public OwnAccountDataClient(
			RestClient.Builder directBuilder,
			@Qualifier("loadBalancedRestClientBuilder") RestClient.Builder loadBalancedBuilder,
			AssistantProperties properties,
			JsonMapper json) {
		this.json = json;

		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(properties.clients().connectTimeoutMs());
		factory.setReadTimeout(properties.clients().activityReadTimeoutMs());

		this.identityClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().identityUrl(), "http://identity-service");
		this.cartClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().cartUrl(), "http://cart-service");
		this.orderClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().orderUrl(), "http://order-service");
		this.paymentClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().paymentUrl(), "http://payment-service");
		this.financeClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().financeUrl(), "http://finance-service");
		this.productClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().productUrl(), "http://product-service");
		this.notificationClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().notificationUrl(), "http://notification-service");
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

	// --- CUSTOMER :own read-only endpoints ---

	public Map<String, Object> getCustomerCart(String bearerToken, String requestId) {
		JsonNode root = fetchJson(cartClient, "/api/v1/cart", bearerToken, requestId, "cart");
		if (root == null) {
			return Map.of("error", "cart_unavailable");
		}
		JsonNode data = root.path("data");
		JsonNode groupsNode = data.path("groups");
		List<Map<String, Object>> groups = new ArrayList<>();
		int totalLines = 0;
		int totalQty = 0;
		long estimatedTotal = 0L;

		if (groupsNode.isArray()) {
			for (JsonNode group : groupsNode) {
				List<Map<String, Object>> items = new ArrayList<>();
				JsonNode itemsNode = group.path("items");
				if (itemsNode.isArray()) {
					for (JsonNode item : itemsNode) {
						int qty = item.path("quantity").asInt(0);
						long unitPrice = item.path("unitPriceVnd").asLong(0L);
						long lineTotal = item.hasNonNull("lineTotalVnd")
								? item.path("lineTotalVnd").asLong(unitPrice * qty)
								: unitPrice * qty;
						totalLines++;
						totalQty += qty;
						estimatedTotal += lineTotal;

						Map<String, Object> sanitizedItem = new LinkedHashMap<>();
						putIfText(sanitizedItem, "productId", item.path("productId"));
						putIfText(sanitizedItem, "productName", item.path("productName"));
						sanitizedItem.put("unitPriceVnd", unitPrice);
						sanitizedItem.put("quantity", qty);
						sanitizedItem.put("lineTotalVnd", lineTotal);
						if (item.hasNonNull("stockStatus")) {
							sanitizedItem.put("stockStatus", item.path("stockStatus").asString(""));
						}
						else if (item.hasNonNull("available")) {
							sanitizedItem.put("available", item.path("available").asBoolean());
						}
						items.add(sanitizedItem);
					}
				}
				Map<String, Object> sanitizedGroup = new LinkedHashMap<>();
				putIfText(sanitizedGroup, "sellerName", group.path("sellerName"));
				sanitizedGroup.put("items", items);
				groups.add(sanitizedGroup);
			}
		}

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("totalLineCount", totalLines);
		out.put("totalItemQuantity", totalQty);
		out.put("estimatedTotalVnd", estimatedTotal);
		out.put("groups", groups);
		return out;
	}

	public Map<String, Object> getCustomerOrders(
			String status, String query, int limit, String bearerToken, String requestId) {
		int size = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 5));
		UriComponentsBuilder ub = UriComponentsBuilder.fromPath("/api/v1/orders/me")
				.queryParam("page", 1)
				.queryParam("size", size);
		String cleanStatus = sanitizeOrderStatus(status);
		if (cleanStatus != null) {
			ub.queryParam("status", cleanStatus);
		}
		if (query != null && !query.isBlank()) {
			ub.queryParam("q", query.strip());
		}
		JsonNode root = fetchJson(orderClient, ub.build().toUriString(), bearerToken, requestId, "customer_orders");
		if (root == null) {
			return Map.of("error", "order_service_unavailable");
		}
		return sanitizeOrderList(root, false);
	}

	public Map<String, Object> getCustomerOrderDetail(UUID orderId, String bearerToken, String requestId) {
		if (orderId == null) {
			return Map.of("error", "invalid_order_id");
		}
		JsonNode root = fetchJson(orderClient, "/api/v1/orders/me/" + orderId, bearerToken, requestId, "customer_order_detail");
		if (root == null) {
			return Map.of("error", "order_not_found_or_unavailable");
		}
		JsonNode d = root.path("data");
		if (!d.isObject()) {
			return Map.of("error", "order_not_found_or_unavailable");
		}
		// Strictly whitelist non-PII fields (NEVER include shippingAddress / recipientName / recipientPhone / addressDetail)
		Map<String, Object> out = new LinkedHashMap<>();
		putIfText(out, "orderId", d.path("orderId"));
		putIfText(out, "checkoutSessionId", d.path("checkoutSessionId"));
		putIfText(out, "status", d.path("status"));
		putIfLong(out, "totalAmountVnd", d.path("totalAmountVnd"));
		if (d.has("seller") && d.path("seller").isObject()) {
			putIfText(out, "sellerName", d.path("seller").path("sellerName"));
		}
		else {
			putIfText(out, "sellerName", d.path("sellerName"));
		}
		putIfText(out, "createdAt", d.path("createdAt"));
		putIfText(out, "paidAt", d.path("paidAt"));
		putIfText(out, "packedAt", d.path("packedAt"));
		putIfText(out, "deliveredAt", d.path("deliveredAt"));
		putIfText(out, "confirmedAt", d.path("confirmedAt"));
		putIfText(out, "cancelledAt", d.path("cancelledAt"));
		putIfText(out, "cancelReasonCode", d.path("cancelReasonCode"));
		putIfText(out, "sellerActionDueAt", d.path("sellerActionDueAt"));
		putIfText(out, "customerConfirmDueAt", d.path("customerConfirmDueAt"));

		List<Map<String, Object>> items = new ArrayList<>();
		if (d.path("items").isArray()) {
			for (JsonNode item : d.path("items")) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "productId", item.path("productId"));
				putIfText(m, "productName", item.path("productName"));
				putIfLong(m, "unitPriceVnd", item.path("unitPriceVnd"));
				if (item.hasNonNull("quantity")) {
					m.put("quantity", item.path("quantity").asInt());
				}
				putIfLong(m, "lineTotalVnd", item.path("lineTotalVnd"));
				items.add(m);
			}
		}
		out.put("items", items);

		if (d.has("refund") && d.path("refund").isObject()) {
			JsonNode ref = d.path("refund");
			Map<String, Object> r = new LinkedHashMap<>();
			putIfText(r, "refundId", ref.path("refundId"));
			putIfText(r, "status", ref.path("status"));
			putIfLong(r, "amountVnd", ref.path("amountVnd"));
			putIfText(r, "updatedAt", ref.path("updatedAt"));
			out.put("refund", r);
		}
		if (d.path("allowedActions").isArray()) {
			List<String> actions = new ArrayList<>();
			for (JsonNode a : d.path("allowedActions")) {
				String s = a.asString("").strip();
				if (!s.isEmpty()) {
					actions.add(s);
				}
			}
			out.put("allowedActions", actions);
		}
		if (d.path("reviewSummary").isArray() && !d.path("reviewSummary").isEmpty()) {
			List<Map<String, Object>> rev = new ArrayList<>();
			for (JsonNode rv : d.path("reviewSummary")) {
				Map<String, Object> rm = new LinkedHashMap<>();
				putIfText(rm, "productId", rv.path("productId"));
				if (rv.hasNonNull("canReview")) {
					rm.put("canReview", rv.path("canReview").asBoolean());
				}
				if (rv.hasNonNull("hasReview")) {
					rm.put("hasReview", rv.path("hasReview").asBoolean());
				}
				rev.add(rm);
			}
			out.put("reviewSummary", rev);
		}
		return out;
	}

	public Map<String, Object> getCustomerPaymentByCheckout(UUID checkoutSessionId, String bearerToken, String requestId) {
		if (checkoutSessionId == null) {
			return Map.of("error", "invalid_checkout_session_id");
		}
		JsonNode root = fetchJson(paymentClient, "/api/v1/payments/by-checkout/" + checkoutSessionId,
				bearerToken, requestId, "customer_payment");
		if (root == null) {
			return Map.of("error", "payment_not_found_or_unavailable");
		}
		JsonNode d = root.path("data");
		if (d.isNull() || d.isMissingNode() || !d.isObject()) {
			return Map.of("paymentFound", false);
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("paymentFound", true);
		putIfText(out, "paymentId", d.path("paymentId"));
		putIfText(out, "checkoutSessionId", d.path("checkoutSessionId"));
		putIfLong(out, "amountVnd", d.path("amountVnd"));
		putIfText(out, "currency", d.path("currency"));
		putIfText(out, "status", d.path("status"));
		putIfLong(out, "refundedAmountVnd", d.path("refundedAmountVnd"));
		putIfText(out, "refundState", d.path("refundState"));
		putIfText(out, "errorCode", d.path("errorCode"));
		putIfText(out, "createdAt", d.path("createdAt"));
		putIfText(out, "completedAt", d.path("completedAt"));
		out.put("isSimulated", d.path("isSimulated").asBoolean(true));
		return out;
	}

	public Map<String, Object> getCustomerSpendingSummary(
			String fromDateRaw, String toDateRaw, String bearerToken, String requestId) {
		LocalDate from = parseLocalDate(fromDateRaw);
		LocalDate to = parseLocalDate(toDateRaw);
		if (from != null && to != null && from.isAfter(to)) {
			return Map.of("error", "invalid_date_range");
		}

		long confirmedSpentVnd = 0L;
		long inProgressSpentVnd = 0L;
		int confirmedOrderCount = 0;
		int inProgressOrderCount = 0;
		int cancelledOrderCount = 0;
		int awaitingPaymentOrderCount = 0;
		int matchedOrderCount = 0;
		int scannedOrderCount = 0;
		long totalOrderCount = 0L;
		int totalPages = 1;

		for (int page = 1; page <= MAX_SPENDING_PAGES; page++) {
			String uri = "/api/v1/orders/me?page=" + page + "&size=50";
			JsonNode root = fetchJson(orderClient, uri, bearerToken, requestId, "customer_spending_p" + page);
			if (root == null) {
				if (page == 1) {
					return Map.of("error", "order_service_unavailable");
				}
				break;
			}
			if (page == 1) {
				totalOrderCount = root.path("meta").path("totalItems").asLong(0L);
				totalPages = Math.max(1, root.path("meta").path("totalPages").asInt(1));
			}
			JsonNode data = root.path("data");
			if (!data.isArray() || data.isEmpty()) {
				break;
			}
			for (JsonNode o : data) {
				scannedOrderCount++;
				LocalDate orderDate = extractOrderLocalDate(o);
				if (from != null && (orderDate == null || orderDate.isBefore(from))) {
					continue;
				}
				if (to != null && (orderDate == null || orderDate.isAfter(to))) {
					continue;
				}
				matchedOrderCount++;
				String status = o.path("status").asString("").toUpperCase();
				long amount = o.path("totalAmountVnd").asLong(0L);
				switch (status) {
					case "CONFIRMED" -> {
						confirmedSpentVnd += amount;
						confirmedOrderCount++;
					}
					case "PAID", "PACKING", "DELIVERED" -> {
						inProgressSpentVnd += amount;
						inProgressOrderCount++;
					}
					case "CANCELLED" -> cancelledOrderCount++;
					case "AWAITING_PAYMENT" -> awaitingPaymentOrderCount++;
					default -> {
					}
				}
			}
			if (page >= totalPages) {
				break;
			}
		}

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("currency", "VND");
		if (from != null) {
			out.put("fromDate", from.toString());
		}
		if (to != null) {
			out.put("toDate", to.toString());
		}
		out.put("totalSpentVnd", confirmedSpentVnd + inProgressSpentVnd);
		out.put("confirmedSpentVnd", confirmedSpentVnd);
		out.put("inProgressSpentVnd", inProgressSpentVnd);
		out.put("paidOrderCount", confirmedOrderCount + inProgressOrderCount);
		out.put("confirmedOrderCount", confirmedOrderCount);
		out.put("inProgressOrderCount", inProgressOrderCount);
		out.put("cancelledOrderCount", cancelledOrderCount);
		out.put("awaitingPaymentOrderCount", awaitingPaymentOrderCount);
		out.put("matchedOrderCount", matchedOrderCount);
		out.put("scannedOrderCount", scannedOrderCount);
		out.put("totalOrderCount", totalOrderCount);
		out.put("truncated", totalPages > MAX_SPENDING_PAGES);
		return out;
	}

	public Map<String, Object> getCustomerPendingCheckout(String bearerToken, String requestId) {
		if (bearerToken == null || bearerToken.isBlank()) {
			return Map.of("error", "unauthorized");
		}
		try {
			byte[] raw = orderClient.get()
					.uri("/api/v1/orders/checkout-sessions/current")
					.headers(h -> {
						h.setBearerAuth(bearerToken);
						if (requestId != null && !requestId.isBlank()) {
							h.set("X-Request-Id", requestId);
						}
					})
					.retrieve()
					.body(byte[].class);
			if (raw == null || raw.length == 0) {
				return Map.of("hasPendingCheckout", false);
			}
			JsonNode d = json.readTree(raw).path("data");
			if (d.isNull() || d.isMissingNode() || !d.isObject()) {
				return Map.of("hasPendingCheckout", false);
			}
			// Strictly whitelist non-PII fields (NEVER include shippingAddress or raw paymentUrl)
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("hasPendingCheckout", true);
			putIfText(out, "checkoutSessionId", d.path("checkoutSessionId"));
			putIfText(out, "source", d.path("source"));
			putIfText(out, "status", d.path("status"));
			putIfText(out, "paymentStatus", d.path("paymentStatus"));
			putIfLong(out, "totalAmountVnd", d.path("totalAmountVnd"));
			putIfLong(out, "shippingFeeVnd", d.path("shippingFeeVnd"));
			putIfText(out, "expiresAt", d.path("expiresAt"));
			String expiresStr = d.path("expiresAt").asString("");
			if (!expiresStr.isBlank()) {
				try {
					long mins = Duration.between(Instant.now(), Instant.parse(expiresStr)).toMinutes();
					out.put("remainingMinutes", Math.max(0L, mins));
				}
				catch (RuntimeException ignored) {
				}
			}
			List<Map<String, Object>> orders = new ArrayList<>();
			if (d.path("orders").isArray()) {
				for (JsonNode o : d.path("orders")) {
					Map<String, Object> m = new LinkedHashMap<>();
					putIfText(m, "orderId", o.path("orderId"));
					if (o.has("seller") && o.path("seller").isObject()) {
						putIfText(m, "sellerName", o.path("seller").path("sellerName"));
					}
					putIfText(m, "status", o.path("status"));
					putIfLong(m, "totalAmountVnd", o.path("totalAmountVnd"));
					if (o.hasNonNull("itemCount")) {
						m.put("itemCount", o.path("itemCount").asInt());
					}
					if (o.has("firstItem") && o.path("firstItem").isObject()) {
						putIfText(m, "firstItemName", o.path("firstItem").path("productName"));
					}
					orders.add(m);
				}
			}
			out.put("orderCount", orders.size());
			out.put("orders", orders);
			out.put("isSimulated", d.path("isSimulated").asBoolean(true));
			return out;
		}
		catch (RestClientResponseException ex) {
			if (ex.getStatusCode().value() == 404) {
				return Map.of("hasPendingCheckout", false);
			}
			log.debug("assistant.own.pending_checkout http={} msg={}", ex.getStatusCode().value(), ex.getMessage());
			return Map.of("error", "order_service_unavailable");
		}
		catch (RuntimeException ex) {
			log.debug("assistant.own.pending_checkout failed msg={}", ex.getMessage());
			return Map.of("error", "order_service_unavailable");
		}
	}

	public Map<String, Object> getCustomerCheckoutDetail(
			UUID checkoutSessionId, String bearerToken, String requestId) {
		if (checkoutSessionId == null) {
			return Map.of("error", "invalid_checkout_session_id");
		}
		JsonNode root = fetchJson(orderClient, "/api/v1/orders/checkout-sessions/" + checkoutSessionId,
				bearerToken, requestId, "customer_checkout_detail");
		if (root == null) {
			return Map.of("error", "checkout_not_found_or_unavailable");
		}
		JsonNode d = root.path("data");
		if (!d.isObject()) {
			return Map.of("error", "checkout_not_found_or_unavailable");
		}
		// Strictly strip shippingAddress and paymentUrl
		Map<String, Object> out = new LinkedHashMap<>();
		putIfText(out, "checkoutSessionId", d.path("checkoutSessionId"));
		putIfText(out, "source", d.path("source"));
		putIfText(out, "status", d.path("status"));
		putIfText(out, "closeReason", d.path("closeReason"));
		putIfText(out, "paymentStatus", d.path("paymentStatus"));
		putIfLong(out, "totalAmountVnd", d.path("totalAmountVnd"));
		putIfLong(out, "shippingFeeVnd", d.path("shippingFeeVnd"));
		putIfText(out, "expiresAt", d.path("expiresAt"));
		putIfText(out, "paidAt", d.path("paidAt"));
		List<Map<String, Object>> orders = new ArrayList<>();
		if (d.path("orders").isArray()) {
			for (JsonNode o : d.path("orders")) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "orderId", o.path("orderId"));
				if (o.has("seller") && o.path("seller").isObject()) {
					putIfText(m, "sellerName", o.path("seller").path("sellerName"));
				}
				putIfText(m, "status", o.path("status"));
				putIfLong(m, "totalAmountVnd", o.path("totalAmountVnd"));
				if (o.hasNonNull("itemCount")) {
					m.put("itemCount", o.path("itemCount").asInt());
				}
				if (o.has("firstItem") && o.path("firstItem").isObject()) {
					putIfText(m, "firstItemName", o.path("firstItem").path("productName"));
				}
				orders.add(m);
			}
		}
		out.put("orderCount", orders.size());
		out.put("orders", orders);
		out.put("isSimulated", d.path("isSimulated").asBoolean(true));
		return out;
	}

	// --- SELLER :own read-only endpoints ---

	public Map<String, Object> getSellerOrders(
			String status, String query, int limit, String bearerToken, String requestId) {
		return getSellerOrders(status, query, null, limit, bearerToken, requestId);
	}

	public Map<String, Object> getSellerOrders(
			String status, String query, String sort, int limit, String bearerToken, String requestId) {
		int size = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 5));
		UriComponentsBuilder ub = UriComponentsBuilder.fromPath("/api/v1/orders/seller/orders")
				.queryParam("page", 1)
				.queryParam("size", size);
		String cleanStatus = sanitizeOrderStatus(status);
		if (cleanStatus != null) {
			ub.queryParam("status", cleanStatus);
		}
		if (query != null && !query.isBlank()) {
			ub.queryParam("q", query.strip());
		}
		if (sort != null && VALID_SELLER_ORDER_SORTS.contains(sort.strip())) {
			ub.queryParam("sort", sort.strip());
		}
		JsonNode root = fetchJson(orderClient, ub.build().toUriString(), bearerToken, requestId, "seller_orders");
		if (root == null) {
			return Map.of("error", "order_service_unavailable");
		}
		return sanitizeOrderList(root, true);
	}

	public Map<String, Object> getSellerOrderDetail(UUID orderId, String bearerToken, String requestId) {
		if (orderId == null) {
			return Map.of("error", "invalid_order_id");
		}
		JsonNode root = fetchJson(orderClient, "/api/v1/orders/seller/orders/" + orderId,
				bearerToken, requestId, "seller_order_detail");
		if (root == null) {
			return Map.of("error", "order_not_found_or_unavailable");
		}
		JsonNode d = root.path("data");
		if (!d.isObject()) {
			return Map.of("error", "order_not_found_or_unavailable");
		}
		// Strictly whitelist non-PII fields (NEVER include shippingAddress / recipientName / recipientPhone / addressDetail)
		Map<String, Object> out = new LinkedHashMap<>();
		putIfText(out, "orderId", d.path("orderId"));
		putIfText(out, "status", d.path("status"));
		putIfLong(out, "totalAmountVnd", d.path("totalAmountVnd"));
		if (d.hasNonNull("commissionBps")) {
			out.put("commissionBps", d.path("commissionBps").asInt());
		}
		putIfLong(out, "commissionAmountVnd", d.path("commissionAmountVnd"));
		putIfLong(out, "sellerAmountVnd", d.path("sellerAmountVnd"));
		putIfText(out, "paidAt", d.path("paidAt"));
		putIfText(out, "sellerActionDueAt", d.path("sellerActionDueAt"));
		putIfText(out, "deliveredAt", d.path("deliveredAt"));
		putIfText(out, "customerConfirmDueAt", d.path("customerConfirmDueAt"));
		putIfText(out, "confirmedAt", d.path("confirmedAt"));

		List<Map<String, Object>> items = new ArrayList<>();
		if (d.path("items").isArray()) {
			for (JsonNode item : d.path("items")) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "productId", item.path("productId"));
				putIfText(m, "productName", item.path("productName"));
				putIfLong(m, "unitPriceVnd", item.path("unitPriceVnd"));
				if (item.hasNonNull("quantity")) {
					m.put("quantity", item.path("quantity").asInt());
				}
				putIfLong(m, "lineTotalVnd", item.path("lineTotalVnd"));
				items.add(m);
			}
		}
		out.put("items", items);

		if (d.has("cancellation") && d.path("cancellation").isObject()) {
			JsonNode c = d.path("cancellation");
			Map<String, Object> cm = new LinkedHashMap<>();
			putIfText(cm, "cancelledByType", c.path("cancelledByType"));
			putIfText(cm, "reasonCode", c.path("reasonCode"));
			putIfText(cm, "cancelledAt", c.path("cancelledAt"));
			out.put("cancellation", cm);
		}
		if (d.path("allowedActions").isArray()) {
			List<String> actions = new ArrayList<>();
			for (JsonNode a : d.path("allowedActions")) {
				String s = a.asString("").strip();
				if (!s.isEmpty()) {
					actions.add(s);
				}
			}
			out.put("allowedActions", actions);
		}
		out.put("isSimulated", d.path("isSimulated").asBoolean(true));
		return out;
	}

	public Map<String, Object> getSellerRevenueSummary(
			String fromDateRaw, String toDateRaw, String bearerToken, String requestId) {
		LocalDate from = parseLocalDate(fromDateRaw);
		LocalDate to = parseLocalDate(toDateRaw);
		if (from != null && to != null && from.isAfter(to)) {
			return Map.of("error", "invalid_date_range");
		}
		UriComponentsBuilder ub = UriComponentsBuilder.fromPath("/api/v1/finance/seller/settlements")
				.queryParam("page", 1)
				.queryParam("size", 10);
		if (from != null) {
			ub.queryParam("from", from.toString());
		}
		if (to != null) {
			ub.queryParam("to", to.toString());
		}
		JsonNode root = fetchJson(financeClient, ub.build().toUriString(), bearerToken, requestId, "seller_revenue");
		if (root == null) {
			return Map.of("error", "finance_service_unavailable");
		}
		JsonNode summary = root.path("summary");
		long settledSellerAmountVnd = summary.path("settledSellerAmountVnd").asLong(0L);
		long settledCommissionVnd = summary.path("settledCommissionVnd").asLong(0L);
		long pendingSellerAmountVnd = summary.path("pendingSellerAmountVnd").asLong(0L);
		long refundedGrossVnd = summary.path("refundedGrossVnd").asLong(0L);
		long settledGrossRevenueVnd = settledSellerAmountVnd + settledCommissionVnd;

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("currency", "VND");
		if (from != null) {
			out.put("fromDate", from.toString());
		}
		if (to != null) {
			out.put("toDate", to.toString());
		}
		out.put("settledGrossRevenueVnd", settledGrossRevenueVnd);
		out.put("settledCommissionVnd", settledCommissionVnd);
		out.put("settledNetRevenueVnd", settledSellerAmountVnd);
		out.put("pendingEscrowNetVnd", pendingSellerAmountVnd);
		out.put("refundedGrossVnd", refundedGrossVnd);
		out.put("totalSettlementCount", root.path("meta").path("totalItems").asLong(0L));
		out.put("isSimulated", true);
		return out;
	}

	public Map<String, Object> getSellerProducts(
			String status, String stock, String query, int limit, String bearerToken, String requestId) {
		int size = Math.max(1, Math.min(limit <= 0 ? 10 : limit, 15));
		UriComponentsBuilder ub = UriComponentsBuilder.fromPath("/api/v1/seller/products")
				.queryParam("page", 1)
				.queryParam("size", size);
		if (status != null && !status.isBlank()) {
			String upper = status.strip().toUpperCase();
			if (VALID_SELLER_PRODUCT_STATUSES.contains(upper)) {
				ub.queryParam("status", upper);
			}
		}
		if (stock != null && !stock.isBlank()) {
			String upper = stock.strip().toUpperCase();
			if (VALID_SELLER_STOCK_FILTERS.contains(upper)) {
				ub.queryParam("stock", upper);
			}
		}
		if (query != null && !query.isBlank()) {
			ub.queryParam("q", query.strip());
		}
		JsonNode root = fetchJson(productClient, ub.build().toUriString(), bearerToken, requestId, "seller_products");
		if (root == null) {
			return Map.of("error", "product_service_unavailable");
		}
		List<Map<String, Object>> products = new ArrayList<>();
		JsonNode data = root.path("data");
		if (data.isArray()) {
			for (JsonNode p : data) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "productId", p.path("productId"));
				putIfText(m, "productName", p.path("productName"));
				if (p.has("category") && p.path("category").isObject()) {
					putIfText(m, "categoryName", p.path("category").path("categoryName"));
				}
				putIfLong(m, "priceVnd", p.path("priceVnd"));
				putIfText(m, "status", p.path("status"));
				if (p.hasNonNull("onHandQuantity")) {
					m.put("onHandQuantity", p.path("onHandQuantity").asInt());
				}
				if (p.hasNonNull("reservedQuantity")) {
					m.put("reservedQuantity", p.path("reservedQuantity").asInt());
				}
				if (p.hasNonNull("availableQuantity")) {
					m.put("availableQuantity", p.path("availableQuantity").asInt());
				}
				putIfText(m, "removalReason", p.path("removalReason"));
				products.add(m);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("totalItems", root.path("meta").path("totalItems").asLong(products.size()));
		out.put("products", products);
		return out;
	}

	public Map<String, Object> getSellerInventoryAlerts(
			boolean lowStockOnly, int limit, String bearerToken, String requestId) {
		int maxItems = Math.max(1, Math.min(limit <= 0 ? 10 : limit, 15));
		JsonNode root = fetchJson(orderClient, "/api/v1/orders/seller/inventory?page=1&size=100",
				bearerToken, requestId, "seller_inventory");
		if (root == null) {
			return Map.of("error", "order_service_unavailable");
		}
		List<Map<String, Object>> all = new ArrayList<>();
		int outOfStockCount = 0;
		int lowStockCount = 0;
		JsonNode data = root.path("data");
		if (data.isArray()) {
			for (JsonNode item : data) {
				int available = item.path("availableQuantity").asInt(0);
				if (available <= 0) {
					outOfStockCount++;
				}
				else if (available <= LOW_STOCK_THRESHOLD) {
					lowStockCount++;
				}
				if (lowStockOnly && available > LOW_STOCK_THRESHOLD) {
					continue;
				}
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "productId", item.path("productId"));
				putIfText(m, "productName", item.path("productName"));
				m.put("onHandQuantity", item.path("onHandQuantity").asInt(0));
				m.put("reservedQuantity", item.path("reservedQuantity").asInt(0));
				m.put("availableQuantity", available);
				putIfText(m, "updatedAt", item.path("updatedAt"));
				all.add(m);
			}
		}
		all.sort(Comparator.comparingInt(m -> (Integer) m.getOrDefault("availableQuantity", 0)));
		List<Map<String, Object>> sliced = all.size() > maxItems ? all.subList(0, maxItems) : all;

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("lowStockThreshold", LOW_STOCK_THRESHOLD);
		out.put("totalScanned", data.isArray() ? data.size() : 0);
		out.put("outOfStockCount", outOfStockCount);
		out.put("lowStockCount", lowStockCount);
		out.put("items", sliced);
		return out;
	}

	// --- SHARED :own read-only endpoints (CUSTOMER & SELLER) ---

	public Map<String, Object> getMyNotifications(
			boolean unreadOnly, int limit, String bearerToken, String requestId) {
		int size = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 10));
		String listUri = "/api/v1/notifications/me?unreadOnly=" + unreadOnly + "&page=1&size=" + size;
		JsonNode listRoot = fetchJson(notificationClient, listUri, bearerToken, requestId, "notifications_list");
		if (listRoot == null) {
			return Map.of("error", "notification_service_unavailable");
		}
		JsonNode countRoot = fetchJson(notificationClient, "/api/v1/notifications/me/unread-count",
				bearerToken, requestId, "notifications_unread");

		List<Map<String, Object>> items = new ArrayList<>();
		JsonNode data = listRoot.path("data");
		if (data.isArray()) {
			for (JsonNode n : data) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "notificationId", n.path("notificationId"));
				putIfText(m, "type", n.path("type"));
				putIfText(m, "title", n.path("title"));
				putIfText(m, "content", n.path("content"));
				m.put("isRead", n.path("isRead").asBoolean(false));
				putIfText(m, "createdAt", n.path("createdAt"));
				if (n.has("reference") && n.path("reference").isObject()) {
					putIfText(m, "referenceType", n.path("reference").path("type"));
					putIfText(m, "referenceId", n.path("reference").path("id"));
				}
				items.add(m);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		if (countRoot != null && countRoot.path("data").hasNonNull("unreadCount")) {
			out.put("unreadCount", countRoot.path("data").path("unreadCount").asLong(0L));
		}
		out.put("totalItems", listRoot.path("meta").path("totalItems").asLong(items.size()));
		out.put("notifications", items);
		return out;
	}

	public Map<String, Object> searchPublicShops(String query, int limit, String bearerToken, String requestId) {
		int size = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 10));
		UriComponentsBuilder ub = UriComponentsBuilder.fromPath("/api/v1/identity/sellers")
				.queryParam("page", 1)
				.queryParam("size", size);
		if (query != null && !query.isBlank()) {
			ub.queryParam("q", query.strip());
		}
		JsonNode root = fetchJson(identityClient, ub.build().toUriString(), bearerToken, requestId, "public_shops");
		if (root == null) {
			return Map.of("error", "identity_service_unavailable");
		}
		List<Map<String, Object>> shops = new ArrayList<>();
		JsonNode data = root.path("data");
		if (data.isArray()) {
			for (JsonNode s : data) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "sellerId", s.path("sellerId"));
				putIfText(m, "sellerName", s.path("sellerName"));
				putIfText(m, "description", s.path("description"));
				shops.add(m);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("totalItems", root.path("meta").path("totalItems").asLong(shops.size()));
		out.put("shops", shops);
		return out;
	}

	public Map<String, Object> getMyAccountStatus(boolean isSeller, String bearerToken, String requestId) {
		JsonNode root = fetchJson(identityClient, "/api/v1/identity/users/me",
				bearerToken, requestId, "account_status");
		if (root == null) {
			return Map.of("error", "identity_service_unavailable");
		}
		JsonNode d = root.path("data");
		if (!d.isObject()) {
			return Map.of("error", "identity_service_unavailable");
		}
		// Strictly strip PII: NEVER expose email, phoneNumber, or customer fullName to LLM
		Map<String, Object> out = new LinkedHashMap<>();
		putIfText(out, "accountType", d.path("accountType"));
		putIfText(out, "authMethod", d.path("authMethod"));
		putIfText(out, "accountStatus", d.path("accountStatus"));
		putIfText(out, "userStatus", d.path("userStatus"));
		putIfText(out, "accessMode", d.path("accessMode"));
		boolean hasPhone = d.hasNonNull("phoneNumber") && !d.path("phoneNumber").asString("").isBlank();
		out.put("hasPhoneNumber", hasPhone);
		putIfText(out, "bannedAt", d.path("bannedAt"));
		putIfText(out, "restoreUntil", d.path("restoreUntil"));
		putIfText(out, "createdAt", d.path("createdAt"));

		if (!isSeller && d.has("customerProfile") && d.path("customerProfile").isObject()) {
			JsonNode cp = d.path("customerProfile");
			Map<String, Object> cMap = new LinkedHashMap<>();
			putIfText(cMap, "customerStatus", cp.path("status"));
			if (cp.hasNonNull("paymentBlocked")) {
				cMap.put("paymentBlocked", cp.path("paymentBlocked").asBoolean());
			}
			out.put("customerProfile", cMap);
		}
		if (isSeller && d.has("sellerProfile") && d.path("sellerProfile").isObject()) {
			JsonNode sp = d.path("sellerProfile");
			Map<String, Object> sMap = new LinkedHashMap<>();
			putIfText(sMap, "shopName", d.path("fullName"));
			putIfText(sMap, "approvalStatus", sp.path("approvalStatus"));
			putIfText(sMap, "sellerStatus", sp.path("sellerStatus"));
			putIfText(sMap, "description", sp.path("description"));
			putIfText(sMap, "rejectionReason", sp.path("rejectionReason"));
			out.put("sellerProfile", sMap);
		}
		return out;
	}

	public Map<String, Object> getCustomerAddressSummary(String bearerToken, String requestId) {
		JsonNode root = fetchJson(identityClient, "/api/v1/identity/customers/me/addresses",
				bearerToken, requestId, "customer_addresses");
		if (root == null) {
			return Map.of("error", "identity_service_unavailable");
		}
		// Strictly strip PII: NEVER include recipientName, recipientPhone, or addressDetail
		List<Map<String, Object>> areas = new ArrayList<>();
		JsonNode data = root.path("data");
		if (data.isArray()) {
			for (int i = 0; i < data.size(); i++) {
				JsonNode a = data.get(i);
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("isDefault", i == 0);
				putIfText(m, "provinceName", a.path("provinceName"));
				putIfText(m, "wardName", a.path("wardName"));
				areas.add(m);
			}
		}
		int maxAddresses = root.path("meta").path("maxAddresses").asInt(3);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("savedCount", areas.size());
		out.put("maxAddresses", maxAddresses);
		out.put("remainingSlots", Math.max(0, maxAddresses - areas.size()));
		out.put("hasAddress", !areas.isEmpty());
		out.put("areas", areas);
		return out;
	}

	public Map<String, Object> getCustomerRefundsByCheckout(
			UUID checkoutSessionId, String bearerToken, String requestId) {
		if (checkoutSessionId == null) {
			return Map.of("error", "invalid_checkout_session_id");
		}
		String uri = "/api/v1/payments/refunds?checkoutSessionId=" + checkoutSessionId;
		JsonNode root = fetchJson(paymentClient, uri, bearerToken, requestId, "customer_refunds");
		if (root == null) {
			return Map.of("error", "payment_service_unavailable");
		}
		List<Map<String, Object>> refunds = new ArrayList<>();
		long totalRefundedVnd = 0L;
		JsonNode data = root.path("data");
		if (data.isArray()) {
			for (JsonNode r : data) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "refundId", r.path("refundId"));
				putIfText(m, "orderId", r.path("orderId"));
				long amount = r.path("amountVnd").asLong(0L);
				putIfLong(m, "amountVnd", r.path("amountVnd"));
				String st = r.path("status").asString("").strip();
				putIfText(m, "status", r.path("status"));
				if ("SUCCESS".equalsIgnoreCase(st)) {
					totalRefundedVnd += amount;
				}
				if (r.hasNonNull("retryCycle")) {
					m.put("retryCycle", r.path("retryCycle").asInt());
				}
				if (r.hasNonNull("canRetry")) {
					m.put("canRetry", r.path("canRetry").asBoolean());
				}
				putIfText(m, "errorCode", r.path("errorCode"));
				putIfText(m, "updatedAt", r.path("updatedAt"));
				m.put("isSimulated", r.path("isSimulated").asBoolean(true));
				refunds.add(m);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("checkoutSessionId", checkoutSessionId.toString());
		out.put("refundCount", refunds.size());
		out.put("totalSucceededRefundVnd", totalRefundedVnd);
		out.put("refunds", refunds);
		return out;
	}

	public Map<String, Object> getSellerSettlements(
			UUID orderId, String status, String fromDateRaw, String toDateRaw, int limit,
			String bearerToken, String requestId) {
		int size = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 10));
		LocalDate from = parseLocalDate(fromDateRaw);
		LocalDate to = parseLocalDate(toDateRaw);
		if (from != null && to != null && from.isAfter(to)) {
			return Map.of("error", "invalid_date_range");
		}
		UriComponentsBuilder ub = UriComponentsBuilder.fromPath("/api/v1/finance/seller/settlements")
				.queryParam("page", 1)
				.queryParam("size", size);
		if (orderId != null) {
			ub.queryParam("orderId", orderId);
		}
		if (status != null && !status.isBlank()) {
			String upper = status.strip().toUpperCase();
			if (VALID_SETTLEMENT_STATUSES.contains(upper)) {
				ub.queryParam("status", upper);
			}
		}
		if (from != null) {
			ub.queryParam("from", from.toString());
		}
		if (to != null) {
			ub.queryParam("to", to.toString());
		}
		JsonNode root = fetchJson(financeClient, ub.build().toUriString(), bearerToken, requestId, "seller_settlements");
		if (root == null) {
			return Map.of("error", "finance_service_unavailable");
		}
		List<Map<String, Object>> settlements = new ArrayList<>();
		JsonNode data = root.path("data");
		if (data.isArray()) {
			for (JsonNode s : data) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "orderId", s.path("orderId"));
				putIfLong(m, "grossAmountVnd", s.path("grossAmountVnd"));
				if (s.hasNonNull("commissionBpsSnapshot")) {
					m.put("commissionBps", s.path("commissionBpsSnapshot").asInt());
				}
				putIfLong(m, "commissionAmountVnd", s.path("commissionAmountVnd"));
				putIfLong(m, "sellerAmountVnd", s.path("sellerAmountVnd"));
				putIfText(m, "status", s.path("status"));
				putIfText(m, "createdAt", s.path("createdAt"));
				putIfText(m, "settledAt", s.path("settledAt"));
				m.put("isSimulated", s.path("isSimulated").asBoolean(true));
				settlements.add(m);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("totalItems", root.path("meta").path("totalItems").asLong(settlements.size()));
		out.put("settlements", settlements);
		return out;
	}

	public Map<String, Object> getSellerInventoryMovements(
			UUID productId, int limit, String bearerToken, String requestId) {
		if (productId == null) {
			return Map.of("error", "invalid_product_id");
		}
		int size = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 10));
		String uri = "/api/v1/orders/seller/inventory/" + productId + "/movements?page=1&size=" + size;
		JsonNode root = fetchJson(orderClient, uri, bearerToken, requestId, "seller_inventory_movements");
		if (root == null) {
			return Map.of("error", "inventory_movements_unavailable");
		}
		List<Map<String, Object>> movements = new ArrayList<>();
		JsonNode data = root.path("data");
		if (data.isArray()) {
			for (JsonNode mv : data) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "movementType", mv.path("movementType"));
				if (mv.hasNonNull("quantityDelta")) {
					m.put("quantityDelta", mv.path("quantityDelta").asInt());
				}
				putIfText(m, "actorType", mv.path("actorType"));
				putIfText(m, "note", mv.path("note"));
				putIfText(m, "createdAt", mv.path("createdAt"));
				movements.add(m);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("productId", productId.toString());
		out.put("totalItems", root.path("meta").path("totalItems").asLong(movements.size()));
		out.put("movements", movements);
		return out;
	}

	public Map<String, Object> getSellerWallet(String bearerToken, String requestId) {
		JsonNode root = fetchJson(financeClient, "/api/v1/finance/seller/wallet", bearerToken, requestId, "seller_wallet");
		if (root == null) {
			return Map.of("error", "finance_service_unavailable");
		}
		JsonNode d = root.path("data");
		if (!d.isObject()) {
			return Map.of("error", "finance_service_unavailable");
		}
		Map<String, Object> out = new LinkedHashMap<>();
		putIfLong(out, "pendingBalanceVnd", d.path("pendingBalanceVnd"));
		putIfLong(out, "availableBalanceVnd", d.path("availableBalanceVnd"));
		putIfLong(out, "totalWithdrawnVnd", d.path("totalWithdrawnVnd"));
		putIfLong(out, "minWithdrawalVnd", d.path("minWithdrawalVnd"));
		if (d.hasNonNull("canWithdraw")) {
			out.put("canWithdraw", d.path("canWithdraw").asBoolean());
		}
		putIfText(out, "withdrawDisabledReason", d.path("withdrawDisabledReason"));
		if (d.hasNonNull("allowBelowMinimumFullWithdrawal")) {
			out.put("allowBelowMinimumFullWithdrawal", d.path("allowBelowMinimumFullWithdrawal").asBoolean());
		}
		if (d.hasNonNull("isFrozen")) {
			out.put("isFrozen", d.path("isFrozen").asBoolean());
		}
		out.put("isSimulated", d.path("isSimulated").asBoolean(true));
		return out;
	}

	public Map<String, Object> getSellerWalletTransactions(
			String type, int limit, String bearerToken, String requestId) {
		int size = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 5));
		UriComponentsBuilder ub = UriComponentsBuilder.fromPath("/api/v1/finance/seller/wallet/transactions")
				.queryParam("page", 1)
				.queryParam("size", size);
		if (type != null && !type.isBlank()) {
			String upper = type.strip().toUpperCase();
			if (VALID_WALLET_TX_TYPES.contains(upper)) {
				ub.queryParam("type", upper);
			}
		}
		JsonNode root = fetchJson(financeClient, ub.build().toUriString(), bearerToken, requestId, "seller_wallet_tx");
		if (root == null) {
			return Map.of("error", "finance_service_unavailable");
		}
		List<Map<String, Object>> txs = new ArrayList<>();
		JsonNode data = root.path("data");
		if (data.isArray()) {
			for (JsonNode tx : data) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "transactionType", tx.path("transactionType"));
				putIfText(m, "orderId", tx.path("orderId"));
				putIfLong(m, "pendingDeltaVnd", tx.path("pendingDeltaVnd"));
				putIfLong(m, "availableDeltaVnd", tx.path("availableDeltaVnd"));
				putIfText(m, "createdAt", tx.path("createdAt"));
				txs.add(m);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("totalItems", root.path("meta").path("totalItems").asLong(txs.size()));
		out.put("transactions", txs);
		return out;
	}

	public Map<String, Object> getSellerWithdrawals(int limit, String bearerToken, String requestId) {
		int size = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 5));
		String uri = "/api/v1/finance/seller/withdrawals?page=1&size=" + size;
		JsonNode root = fetchJson(financeClient, uri, bearerToken, requestId, "seller_withdrawals");
		if (root == null) {
			return Map.of("error", "finance_service_unavailable");
		}
		List<Map<String, Object>> list = new ArrayList<>();
		JsonNode data = root.path("data");
		if (data.isArray()) {
			for (JsonNode w : data) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "withdrawalId", w.path("withdrawalId"));
				putIfText(m, "withdrawalCode", w.path("withdrawalCode"));
				putIfLong(m, "amountVnd", w.path("amountVnd"));
				putIfLong(m, "availableBeforeVnd", w.path("availableBeforeVnd"));
				putIfLong(m, "availableAfterVnd", w.path("availableAfterVnd"));
				putIfText(m, "status", w.path("status"));
				putIfText(m, "withdrawnAt", w.path("withdrawnAt"));
				if (!m.containsKey("withdrawnAt")) {
					putIfText(m, "createdAt", w.path("createdAt"));
				}
				m.put("isSimulated", w.path("isSimulated").asBoolean(true));
				list.add(m);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("totalItems", root.path("meta").path("totalItems").asLong(list.size()));
		out.put("withdrawals", list);
		return out;
	}

	public Map<String, Object> getSellerWithdrawalDetail(
			UUID withdrawalId, String bearerToken, String requestId) {
		if (withdrawalId == null) {
			return Map.of("error", "invalid_withdrawal_id");
		}
		JsonNode root = fetchJson(financeClient, "/api/v1/finance/seller/withdrawals/" + withdrawalId,
				bearerToken, requestId, "seller_withdrawal_detail");
		if (root == null) {
			return Map.of("error", "withdrawal_not_found_or_unavailable");
		}
		JsonNode d = root.path("data");
		if (!d.isObject()) {
			return Map.of("error", "withdrawal_not_found_or_unavailable");
		}
		Map<String, Object> out = new LinkedHashMap<>();
		putIfText(out, "withdrawalId", d.path("withdrawalId"));
		putIfText(out, "withdrawalCode", d.path("withdrawalCode"));
		putIfLong(out, "amountVnd", d.path("amountVnd"));
		putIfLong(out, "availableBeforeVnd", d.path("availableBeforeVnd"));
		putIfLong(out, "availableAfterVnd", d.path("availableAfterVnd"));
		putIfText(out, "withdrawnAt", d.path("withdrawnAt"));
		out.put("isSimulated", d.path("isSimulated").asBoolean(true));
		return out;
	}

	public Map<String, Object> getSellerProductDetail(
			UUID productId, String bearerToken, String requestId) {
		if (productId == null) {
			return Map.of("error", "invalid_product_id");
		}
		JsonNode root = fetchJson(productClient, "/api/v1/seller/products/" + productId,
				bearerToken, requestId, "seller_product_detail");
		if (root == null) {
			return Map.of("error", "product_not_found_or_unavailable");
		}
		JsonNode d = root.path("data");
		if (!d.isObject()) {
			return Map.of("error", "product_not_found_or_unavailable");
		}
		Map<String, Object> out = new LinkedHashMap<>();
		putIfText(out, "productId", d.path("productId"));
		putIfText(out, "productName", d.path("productName"));
		if (d.has("category") && d.path("category").isObject()) {
			putIfText(out, "categoryName", d.path("category").path("categoryName"));
		}
		putIfLong(out, "priceVnd", d.path("priceVnd"));
		putIfText(out, "status", d.path("status"));
		putIfText(out, "description", d.path("description"));
		if (d.hasNonNull("onHandQuantity")) {
			out.put("onHandQuantity", d.path("onHandQuantity").asInt());
		}
		if (d.hasNonNull("reservedQuantity")) {
			out.put("reservedQuantity", d.path("reservedQuantity").asInt());
		}
		if (d.hasNonNull("availableQuantity")) {
			out.put("availableQuantity", d.path("availableQuantity").asInt());
		}
		putIfText(out, "removalReason", d.path("removalReason"));
		putIfText(out, "removedAt", d.path("removedAt"));
		putIfText(out, "updatedAt", d.path("updatedAt"));
		return out;
	}

	public Map<String, Object> getPublicShopDetail(UUID sellerId, String bearerToken, String requestId) {
		if (sellerId == null) {
			return Map.of("error", "invalid_seller_id");
		}
		JsonNode root = fetchJson(identityClient, "/api/v1/identity/sellers/" + sellerId,
				bearerToken, requestId, "public_shop_detail");
		if (root == null) {
			return Map.of("error", "shop_not_found_or_unavailable");
		}
		JsonNode d = root.path("data");
		if (!d.isObject()) {
			return Map.of("error", "shop_not_found_or_unavailable");
		}
		Map<String, Object> out = new LinkedHashMap<>();
		putIfText(out, "sellerId", d.path("sellerId"));
		putIfText(out, "sellerName", d.path("sellerName"));
		putIfText(out, "description", d.path("description"));
		return out;
	}

	private static Map<String, Object> sanitizeOrderList(JsonNode root, boolean sellerView) {
		List<Map<String, Object>> orders = new ArrayList<>();
		JsonNode data = root.path("data");
		if (data.isArray()) {
			for (JsonNode o : data) {
				Map<String, Object> m = new LinkedHashMap<>();
				putIfText(m, "orderId", o.path("orderId"));
				if (!sellerView) {
					putIfText(m, "checkoutSessionId", o.path("checkoutSessionId"));
					if (o.has("seller") && o.path("seller").isObject()) {
						putIfText(m, "sellerName", o.path("seller").path("sellerName"));
					}
					else {
						putIfText(m, "sellerName", o.path("sellerName"));
					}
				}
				putIfText(m, "status", o.path("status"));
				putIfLong(m, "totalAmountVnd", o.path("totalAmountVnd"));
				if (o.hasNonNull("itemCount")) {
					m.put("itemCount", o.path("itemCount").asInt());
				}
				if (o.has("firstItem") && o.path("firstItem").isObject()) {
					putIfText(m, "firstItemName", o.path("firstItem").path("productName"));
				}
				putIfText(m, "createdAt", o.path("createdAt"));
				putIfText(m, "paidAt", o.path("paidAt"));
				putIfText(m, "sellerActionDueAt", o.path("sellerActionDueAt"));
				putIfText(m, "deliveredAt", o.path("deliveredAt"));
				putIfText(m, "confirmedAt", o.path("confirmedAt"));
				putIfText(m, "cancelledAt", o.path("cancelledAt"));
				if (!sellerView && o.has("refund") && o.path("refund").isObject()) {
					putIfText(m, "refundStatus", o.path("refund").path("status"));
				}
				orders.add(m);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("totalItems", root.path("meta").path("totalItems").asLong(orders.size()));
		out.put("orders", orders);
		return out;
	}

	private JsonNode fetchJson(RestClient client, String uri, String bearerToken, String requestId, String tag) {
		if (bearerToken == null || bearerToken.isBlank()) {
			return null;
		}
		try {
			byte[] raw = client.get()
					.uri(uri)
					.headers(h -> {
						h.setBearerAuth(bearerToken);
						if (requestId != null && !requestId.isBlank()) {
							h.set("X-Request-Id", requestId);
						}
					})
					.retrieve()
					.body(byte[].class);
			if (raw == null || raw.length == 0) {
				return null;
			}
			return json.readTree(raw);
		}
		catch (RestClientResponseException ex) {
			log.debug("assistant.own.{} http={} msg={}", tag, ex.getStatusCode().value(), ex.getMessage());
			return null;
		}
		catch (RuntimeException ex) {
			log.debug("assistant.own.{} failed msg={}", tag, ex.getMessage());
			return null;
		}
	}

	private static LocalDate parseLocalDate(String raw) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		try {
			return LocalDate.parse(raw.strip());
		}
		catch (DateTimeParseException ex) {
			return null;
		}
	}

	private static LocalDate extractOrderLocalDate(JsonNode order) {
		String ts = order.path("paidAt").asString("").strip();
		if (ts.isEmpty()) {
			ts = order.path("createdAt").asString("").strip();
		}
		if (ts.isEmpty()) {
			return null;
		}
		try {
			return Instant.parse(ts).atZone(VN_ZONE).toLocalDate();
		}
		catch (RuntimeException ex) {
			return null;
		}
	}

	private static String sanitizeOrderStatus(String raw) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		String upper = raw.strip().toUpperCase();
		return VALID_ORDER_STATUSES.contains(upper) ? upper : null;
	}

	private static void putIfText(Map<String, Object> map, String key, JsonNode node) {
		if (node != null && !node.isNull() && !node.isMissingNode()) {
			String val = node.asString("").strip();
			if (!val.isEmpty()) {
				map.put(key, val);
			}
		}
	}

	private static void putIfLong(Map<String, Object> map, String key, JsonNode node) {
		if (node != null && node.isNumber()) {
			map.put(key, node.asLong());
		}
	}
}
