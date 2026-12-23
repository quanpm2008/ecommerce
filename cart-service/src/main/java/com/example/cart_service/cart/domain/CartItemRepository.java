package com.example.cart_service.cart.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CartItemRepository extends JpaRepository<CartItem, UUID> {

	List<CartItem> findByCartIdOrderByCreatedAtAscCartItemIdAsc(UUID cartId);

	List<CartItem> findByCartIdAndCartItemIdIn(UUID cartId, List<UUID> cartItemIds);

	Optional<CartItem> findByCartItemIdAndCartId(UUID cartItemId, UUID cartId);

	Optional<CartItem> findByCartIdAndProductId(UUID cartId, UUID productId);

	long countByCartId(UUID cartId);

	@Query("""
			select new com.example.cart_service.cart.domain.CartStore$Totals(count(i), coalesce(sum(i.quantity), 0L))
			from CartItem i
			where i.cartId = (select c.cartId from Cart c where c.customerId = :customerId)
			""")
	CartStore.Totals totalsByCustomerId(UUID customerId);

}
