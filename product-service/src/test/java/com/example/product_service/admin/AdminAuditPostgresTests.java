package com.example.product_service.admin;

import com.example.product_service.category.dto.CreateCategoryRequest;
import com.example.product_service.category.dto.UpdateCategoryRequest;
import com.example.product_service.category.entity.Category;
import com.example.product_service.category.enums.CategoryStatus;
import com.example.product_service.category.repository.CategoryRepository;
import com.example.product_service.category.service.CategoryService;
import com.example.product_service.client.notification.NotificationClient;
import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.product.dto.request.RemoveProductRequest;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.product.service.ProductService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * G-12 / API §6.2: Admin remove, restore and category changes write an {@code admin_audit_log} row in the same
 * transaction. Runs against the PostgreSQL the datasource points at (like the context test).
 */
@SpringBootTest
class AdminAuditPostgresTests {

    @Autowired ProductService products;
    @Autowired CategoryService categories;
    @Autowired ProductRepository productRepository;
    @Autowired CategoryRepository categoryRepository;
    @Autowired JdbcClient jdbc;
    @MockitoBean NotificationClient notifications;
    @MockitoBean OrderInventoryClientAdapter inventory;

    private final UUID admin = UUID.randomUUID();
    private final UUID seller = UUID.randomUUID();

    @AfterEach
    void clean() {
        MDC.clear();
    }

    private Product product(ProductStatus status) {
        Category category = categoryRepository.save(Category.builder()
                .categoryName("audit-" + UUID.randomUUID()).status(CategoryStatus.VISIBLE).build());
        return productRepository.save(Product.builder().sellerId(seller).categoryId(category.getCategoryId())
                .productName("Audit " + UUID.randomUUID()).priceVnd(1000L).status(status).build());
    }

    private List<Map<String, Object>> auditRows(UUID target) {
        return jdbc.sql("select actor_user_id, action, target_type, reason, request_id, "
                + "before_after->'before'->>'status' as before_status, before_after->'after'->>'status' as after_status, "
                + "before_after->'before'->>'removalReason' as before_reason "
                + "from admin_audit_log where target_id = :id order by happened_at, audit_id")
                .param("id", target).query().listOfRows();
    }

    @Test
    void removeAndRestoreAreAuditedWithActorReasonAndStates() {
        Product p = product(ProductStatus.SELLING);
        MDC.put("requestId", "req-audit-1");

        products.removeProductByAdmin(admin, p.getProductId(), new RemoveProductRequest("Hàng giả"));
        products.removeProductByAdmin(admin, p.getProductId(), new RemoveProductRequest("Hàng giả")); // repeat: no effect
        products.restoreProductByAdmin(admin, p.getProductId());

        List<Map<String, Object>> rows = auditRows(p.getProductId());
        assertEquals(2, rows.size(), "the repeated remove must not add an audit row");
        assertEquals("REMOVE", rows.get(0).get("action"));
        assertEquals(admin, rows.get(0).get("actor_user_id"));
        assertEquals("PRODUCT", rows.get(0).get("target_type"));
        assertEquals("Hàng giả", rows.get(0).get("reason"));
        assertEquals("req-audit-1", rows.get(0).get("request_id"));
        assertEquals("SELLING", rows.get(0).get("before_status"));
        assertEquals("REMOVED", rows.get(0).get("after_status"));
        assertEquals("RESTORE", rows.get(1).get("action"));
        assertEquals("REMOVED", rows.get(1).get("before_status"));
        assertEquals("Hàng giả", rows.get(1).get("before_reason"), "restore keeps the removal reason in history");
        assertEquals("HIDDEN", rows.get(1).get("after_status"));
    }

    @Test
    void rejectedRestoreWritesNoAuditRow() {
        Product p = product(ProductStatus.REMOVED);
        p.setRemovedAt(OffsetDateTime.now().minusDays(31));
        productRepository.save(p);

        assertThrows(RuntimeException.class, () -> products.restoreProductByAdmin(admin, p.getProductId()));

        assertTrue(auditRows(p.getProductId()).isEmpty());
    }

    @Test
    void categoryCreateUpdateDeleteAreAudited() {
        var created = categories.createCategory(admin,
                CreateCategoryRequest.builder().categoryName("cat-" + UUID.randomUUID()).build()).getData();
        UUID id = created.getCategoryId();
        categories.updateCategory(admin, id.toString(),
                UpdateCategoryRequest.builder().status(CategoryStatus.HIDDEN).build());
        categories.deleteCategory(admin, id.toString());

        List<Map<String, Object>> rows = auditRows(id);
        assertEquals(List.of("CREATE", "UPDATE", "DELETE"), rows.stream().map(r -> r.get("action")).toList());
        assertTrue(rows.stream().allMatch(r -> "CATEGORY".equals(r.get("target_type")) && admin.equals(r.get("actor_user_id"))));
        assertEquals("VISIBLE", rows.get(1).get("before_status"));
        assertEquals("HIDDEN", rows.get(1).get("after_status"));
    }
}
