package com.example.order_service.repository;

import com.example.order_service.entity.OrderItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderItemRepository extends JpaRepository<OrderItem, UUID> {
	List<OrderItem> findByOrderIdInOrderByProductId(Collection<UUID> orderIds);

	@Query(value = """
			select i.product_id as "productId", coalesce(sum(i.quantity), 0) as "soldCount"
			from orders.order_item i
			join orders.purchase_order o on o.order_id = i.order_id
			where o.status in ('PAID', 'PACKING', 'DELIVERED', 'CONFIRMED')
			group by i.product_id
			""", nativeQuery = true)
	List<ProductSoldCount> findSoldCounts();

	@Query(value = """
			select i.product_id as "productId", coalesce(sum(i.quantity), 0) as "soldCount"
			from orders.order_item i
			join orders.purchase_order o on o.order_id = i.order_id
			where o.status in ('PAID', 'PACKING', 'DELIVERED', 'CONFIRMED')
			  and i.product_id in (:productIds)
			group by i.product_id
			""", nativeQuery = true)
	List<ProductSoldCount> findSoldCountsByProductIds(@Param("productIds") Collection<UUID> productIds);

	interface ProductSoldCount {
		UUID getProductId();
		long getSoldCount();
	}

	@Query(value = """
			select i.product_id as "productId", o.customer_id as "customerId", o.status as "orderStatus"
			from orders.order_item i join orders.purchase_order o on o.order_id = i.order_id
			where i.order_item_id = :orderItemId
			""", nativeQuery = true)
	Optional<ReviewSource> findReviewSource(UUID orderItemId);

	interface ReviewSource {
		UUID getProductId();
		UUID getCustomerId();
		String getOrderStatus();
	}
}
