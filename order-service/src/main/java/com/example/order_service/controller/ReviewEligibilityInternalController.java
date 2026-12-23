package com.example.order_service.controller;

import com.example.order_service.entity.Order;
import com.example.order_service.repository.OrderItemRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Product asks before accepting a review (API: POST /products/{productId}/reviews, internal table "Order GET
 * /orders/order-items/{id}/review-eligibility"): the item must belong to {@code customerId} and its Order be CONFIRMED.
 * Product compares the returned {@code productId} with the reviewed product. An unknown item or another customer's item
 * answers {@code eligible=false} without its product or status.
 */
@RestController
class ReviewEligibilityInternalController {
	private final OrderItemRepository items;

	ReviewEligibilityInternalController(OrderItemRepository items) {
		this.items = items;
	}

	@GetMapping("/internal/v1/orders/order-items/{orderItemId}/review-eligibility")
	Envelope eligibility(@PathVariable UUID orderItemId, @RequestParam UUID customerId) {
		return new Envelope(items.findReviewSource(orderItemId)
				.filter(source -> customerId.equals(source.getCustomerId()))
				.map(source -> new Eligibility(Order.Status.CONFIRMED.name().equals(source.getOrderStatus()),
						source.getProductId(), source.getOrderStatus()))
				.orElse(new Eligibility(false, null, null)));
	}

	record Eligibility(boolean eligible, UUID productId, String orderStatus) {}

	record Envelope(Eligibility data) {}
}
