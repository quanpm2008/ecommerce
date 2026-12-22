package com.example.assistant_service.client;

import com.example.assistant_service.config.AssistantProperties;
import java.util.ArrayList;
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
	private static final Set<String> VALID_ORDER_STATUSES = Set.of(
			"AWAITING_PAYMENT", "PAID", "PACKING", "DELIVERED", "CONFIRMED", "CANCELLED");
	private static final Set<String> VALID_WALLET_TX_TYPES = Set.of(
			"ESCROW_CREDIT", "ESCROW_RELEASE", "ESCROW_REFUND", "WITHDRAWAL");

	private final RestClient cartClient;
	private final RestClient orderClient;
	private final RestClient paymentClient;
	private final RestClient financeClient;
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

		this.cartClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().cartUrl(), "http://cart-service");
		this.orderClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().orderUrl(), "http://order-service");
		this.paymentClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().paymentUrl(), "http://payment-service");
		this.financeClient = buildClient(directBuilder, loadBalancedBuilder, factory,
				properties.clients().financeUrl(), "http://finance-service");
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

	// --- SELLER :own read-only endpoints ---

	public Map<String, Object> getSellerOrders(
			String status, String query, int limit, String bearerToken, String requestId) {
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
		JsonNode root = fetchJson(orderClient, ub.build().toUriString(), bearerToken, requestId, "seller_orders");
		if (root == null) {
			return Map.of("error", "order_service_unavailable");
		}
		return sanitizeOrderList(root, true);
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
				putIfText(m, "withdrawalCode", w.path("withdrawalCode"));
				putIfLong(m, "amountVnd", w.path("amountVnd"));
				putIfText(m, "status", w.path("status"));
				putIfText(m, "createdAt", w.path("createdAt"));
				m.put("isSimulated", w.path("isSimulated").asBoolean(true));
				list.add(m);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("totalItems", root.path("meta").path("totalItems").asLong(list.size()));
		out.put("withdrawals", list);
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
