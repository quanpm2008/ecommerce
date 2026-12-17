package com.example.order_service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OrderReadPostgresTests extends PayHttpTestSupport {
    @Test
    void filtersOwnerBeforePagingAndKeepsAdminIdentitySeparate() throws Exception {
        var own = sample(5, 1);
        var other = sample(5, 1);
        var first = pay(own.customer(), UUID.randomUUID(), quote(own), own.address());
        var second = pay(other.customer(), UUID.randomUUID(), quote(other), other.address());
        assertThat(first.statusCode()).isEqualTo(202);
        assertThat(second.statusCode()).isEqualTo(202);
        var row = body(first).path("data").path("orders").get(0);
        String id = row.path("orderId").asString();
        var list = read(own.customer(), "/api/v1/orders/me?page=1&size=1");
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(body(list).path("meta").path("totalItems").asInt()).isOne();
        assertThat(body(list).path("data").get(0).path("orderId").asString()).isEqualTo(id);
        assertThat(read(other.customer(), "/api/v1/orders/me/" + id).statusCode()).isEqualTo(404);
        assertThat(body(read(SELLER, "/api/v1/orders/seller/orders?q=" + id)).path("data").size()).isZero();
        jdbc.update("update orders.purchase_order set status='PAID', paid_at=statement_timestamp() where order_id=?",
                UUID.fromString(id));
        assertThat(body(read(SELLER, "/api/v1/orders/seller/orders?q=" + id)).path("data").size()).isOne();
        assertThat(read(SELLER, "/api/v1/orders/admin/orders?orderId=" + id).statusCode()).isEqualTo(403);
        var admin = read(ADMIN, "/api/v1/orders/admin/orders?orderId=" + id);
        assertThat(admin.statusCode()).isEqualTo(200);
        assertThat(body(admin).path("data").get(0).path("customerName").asString()).isEqualTo("Buyer Profile");
        int callsBefore = ADMIN_CUSTOMER_LOOKUPS.get();
        var page = read(ADMIN, "/api/v1/orders/admin/orders?size=100");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(body(page).path("data").size()).isGreaterThanOrEqualTo(2);
        assertThat(ADMIN_CUSTOMER_LOOKUPS.get() - callsBefore).isEqualTo(1);
        var detail = body(read(ADMIN, "/api/v1/orders/admin/orders/" + id)).path("data");
        assertThat(detail.path("customer").path("customerId").asString()).isEqualTo(own.customer().toString());
        assertThat(detail.path("customer").path("email").asString()).isEqualTo("buyer@example.test");
    }

    @Test
    void adminStatsCountOrdersInGmt7WindowAndTheCurrentOverdueQueue() throws Exception {
        String insideEnd = "2026-12-01T16:59:59Z";   // 23:59:59 on 1 Dec in GMT+7: last second of the window
        String insideStart = "2026-11-30T17:00:00Z"; // 00:00 on 1 Dec in GMT+7: first second of the window
        String before = "2026-11-30T16:59:59Z";      // still 30 Nov in GMT+7
        String after = "2026-12-02T17:00:00Z";       // 00:00 on 3 Dec in GMT+7
        String window = "/api/v1/orders/admin/stats?from=2026-12-01&to=2026-12-01";
        var base = body(read(ADMIN, window)).path("data");
        var ids = new java.util.ArrayList<String>();
        for (int i = 0; i < 6; i++) {
            var sample = sample(5, 1);
            var response = pay(sample.customer(), UUID.randomUUID(), quote(sample), sample.address());
            assertThat(response.statusCode()).isEqualTo(202);
            ids.add(body(response).path("data").path("orders").get(0).path("orderId").asString());
        }
        stage(ids.get(0), "PAID", insideEnd, "now() - interval '1 day'", null);
        stage(ids.get(1), "PAID", insideStart, "now() + interval '1 day'", null);
        stage(ids.get(2), "DELIVERED", insideStart, null, "now() - interval '1 day'");
        stage(ids.get(3), "CANCELLED", insideEnd, null, null);
        stage(ids.get(4), "PAID", before, "now() - interval '1 day'", null);
        stage(ids.get(5), "CONFIRMED", after, null, null);

        // The database is shared with other tests, so assert what this test adds on top of the baseline.
        var stats = body(read(ADMIN, window)).path("data");
        var counts = stats.path("countByStatus");
        var was = base.path("countByStatus");
        assertThat(counts.path("PAID").asInt() - was.path("PAID").asInt()).isEqualTo(2);
        assertThat(counts.path("DELIVERED").asInt() - was.path("DELIVERED").asInt()).isOne();
        assertThat(counts.path("CANCELLED").asInt() - was.path("CANCELLED").asInt()).isOne();
        assertThat(counts.path("CONFIRMED").asInt() - was.path("CONFIRMED").asInt()).isZero(); // created after the window
        assertThat(counts.path("PACKING").asInt() - was.path("PACKING").asInt()).isZero();
        // Overdue is the live queue, not bound to the window: ids 0 and 4 (paid, past due) count, id 1 (due tomorrow) not.
        assertThat(stats.path("overdueSellerCount").asInt() - base.path("overdueSellerCount").asInt()).isEqualTo(2);
        assertThat(stats.path("overdueCustomerCount").asInt() - base.path("overdueCustomerCount").asInt()).isOne();
        assertThat(stats.path("expiredCheckoutCount").asInt()).isEqualTo(base.path("expiredCheckoutCount").asInt());

        var overdueIds = body(read(ADMIN, "/api/v1/orders/admin/orders?overdue=SELLER&size=100")).path("data");
        assertThat(overdueIds.size()).isEqualTo(stats.path("overdueSellerCount").asInt());

        jdbc.update("update orders.checkout_session set status='CLOSED', close_reason='EXPIRED', "
                + "created_at = timestamptz '2026-12-01T10:00:00Z' - interval '15 minutes', expires_at = timestamptz '2026-12-01T10:00:00Z' where checkout_session_id = "
                + "(select checkout_session_id from orders.purchase_order where order_id = ?::uuid)", ids.get(3));
        jdbc.update("update orders.checkout_session set status='CLOSED', close_reason='EXPIRED', "
                + "created_at = timestamptz '2026-12-05T10:00:00Z' - interval '15 minutes', expires_at = timestamptz '2026-12-05T10:00:00Z' where checkout_session_id = "
                + "(select checkout_session_id from orders.purchase_order where order_id = ?::uuid)", ids.get(5));
        var expired = body(read(ADMIN, window)).path("data");
        assertThat(expired.path("expiredCheckoutCount").asInt() - base.path("expiredCheckoutCount").asInt()).isOne();
    }

    @Test
    void adminStatsRejectsBadWindowAndNonAdmin() throws Exception {
        assertThat(read(SELLER, "/api/v1/orders/admin/stats?from=2026-12-01&to=2026-12-02").statusCode()).isEqualTo(403);
        for (String query : new String[] {"", "?from=2026-12-01", "?to=2026-12-01", "?from=nope&to=2026-12-01",
                "?from=2026-12-02&to=2026-12-01"}) {
            var response = read(ADMIN, "/api/v1/orders/admin/stats" + query);
            assertThat(response.statusCode()).as(query).isEqualTo(400);
            assertThat(body(response).path("error").path("code").asString()).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(read(ADMIN, "/api/v1/orders/admin/stats?from=2026-12-01&to=2026-12-01").statusCode()).isEqualTo(200);
    }

    private void stage(String orderId, String status, String createdAt, String sellerDue, String customerDue) {
        jdbc.update("update orders.purchase_order set status=?, created_at=?::timestamptz, "
                + "paid_at = statement_timestamp(), seller_action_due_at = " + (sellerDue == null ? "null" : sellerDue)
                + ", customer_confirm_due_at = " + (customerDue == null ? "null" : customerDue)
                + " where order_id = ?::uuid", status, createdAt, orderId);
    }

    private HttpResponse<String> read(UUID user, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token(user)).GET().build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
