package com.example.order_service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"eureka.client.enabled=false",
		"order.internal.tokens.product=product-review-test",
		"order.internal.tokens.cart=cart-review-test"
})
class ReviewEligibilityHttpTests extends OrderPostgresTestSupport {

	private static final String PRODUCT = "product-review-test";

	@LocalServerPort
	private int port;
	@Autowired
	private JsonMapper json;
	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void confirmedItemOfTheCustomerIsEligibleWithItsProduct() throws Exception {
		UUID customer = UUID.randomUUID(), product = UUID.randomUUID();
		UUID item = item(customer, product, "CONFIRMED");

		var response = get(item, customer, PRODUCT);

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(json.readTree(response.body())).isEqualTo(json.readTree("""
				{"data":{"eligible":true,"productId":"%s","orderStatus":"CONFIRMED"}}""".formatted(product)));
	}

	@Test
	void itemOfAnOrderNotYetConfirmedIsNotEligible() throws Exception {
		UUID customer = UUID.randomUUID(), product = UUID.randomUUID();
		for (String status : new String[] {"PAID", "PACKING", "DELIVERED", "CANCELLED"}) {
			var response = get(item(customer, product, status), customer, PRODUCT);
			assertThat(response.statusCode()).isEqualTo(200);
			assertThat(json.readTree(response.body())).isEqualTo(json.readTree("""
					{"data":{"eligible":false,"productId":"%s","orderStatus":"%s"}}""".formatted(product, status)));
		}
	}

	@Test
	void anotherCustomersOrUnknownItemRevealsNothing() throws Exception {
		UUID owner = UUID.randomUUID();
		UUID item = item(owner, UUID.randomUUID(), "CONFIRMED");
		var notMine = json.readTree("{\"data\":{\"eligible\":false,\"productId\":null,\"orderStatus\":null}}");

		assertThat(json.readTree(get(item, UUID.randomUUID(), PRODUCT).body())).isEqualTo(notMine);
		assertThat(json.readTree(get(UUID.randomUUID(), owner, PRODUCT).body())).isEqualTo(notMine);
	}

	@Test
	void onlyProductMayAskAndCustomerIdIsRequired() throws Exception {
		UUID customer = UUID.randomUUID();
		UUID item = item(customer, UUID.randomUUID(), "CONFIRMED");

		assertThat(get(item, customer, null).statusCode()).isEqualTo(401);
		assertThat(get(item, customer, "wrong").statusCode()).isEqualTo(401);
		assertThat(get(item, customer, "cart-review-test").statusCode()).isEqualTo(403);
		assertThat(send("/internal/v1/orders/order-items/" + item + "/review-eligibility", PRODUCT).statusCode())
				.isEqualTo(400);
		assertThat(send("/internal/v1/orders/order-items/" + item + "/review-eligibility?customerId=x", PRODUCT)
				.statusCode()).isEqualTo(400);
	}

	private UUID item(UUID customer, UUID product, String status) {
		UUID checkout = UUID.randomUUID(), order = UUID.randomUUID(), item = UUID.randomUUID();
		jdbc.update("""
				insert into orders.inventory (product_id, seller_id, on_hand_quantity, reserved_quantity)
				values (?, ?, 5, 0) on conflict do nothing
				""", product, UUID.randomUUID());
		jdbc.update("""
				insert into orders.checkout_session (checkout_session_id, checkout_intent_id, customer_id,
					checkout_source, idempotency_key, request_hash, total_amount_vnd, currency, status, payment_id,
					address_id, paid_at, created_at, expires_at)
				values (?, ?, ?, 'BUY_NOW', ?, 'hash', 1000, 'VND', 'PAID', ?, ?, '2026-11-20T00:05:00Z',
					'2026-11-20T00:00:00Z', '2026-11-20T00:15:00Z')
				""", checkout, UUID.randomUUID(), customer, UUID.randomUUID().toString(), UUID.randomUUID(),
				UUID.randomUUID());
		jdbc.update("""
				insert into orders.purchase_order (order_id, checkout_session_id, seller_id, seller_name_snapshot,
					customer_id, total_amount_vnd, currency, commission_bps_snapshot, recipient_name, recipient_phone,
					province_code, province_name, ward_code, ward_name, address_detail, status, created_at, updated_at,
					paid_at)
				values (?, ?, ?, 'Shop', ?, 1000, 'VND', 500, 'Recipient', '0123456789', '01', 'City', '01', 'Ward',
					'Address', ?, now(), now(), '2026-11-20T00:05:00Z')
				""", order, checkout, UUID.randomUUID(), customer, status);
		jdbc.update("""
				insert into orders.order_item (order_item_id, order_id, product_id, product_name_snapshot,
					cover_media_snapshot, unit_price_vnd_snapshot, quantity)
				values (?, ?, ?, 'Item', 'cover', 1000, 1)
				""", item, order, product);
		return item;
	}

	private HttpResponse<String> get(UUID item, UUID customer, String token) throws Exception {
		return send("/internal/v1/orders/order-items/" + item + "/review-eligibility?customerId=" + customer, token);
	}

	private HttpResponse<String> send(String path, String token) throws Exception {
		var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
		if (token != null) {
			request.header("X-Service-Token", token);
		}
		return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
	}
}
