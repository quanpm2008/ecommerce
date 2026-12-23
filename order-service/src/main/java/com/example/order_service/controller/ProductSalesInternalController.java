package com.example.order_service.controller;

import com.example.order_service.repository.OrderItemRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/internal/v1/orders")
public class ProductSalesInternalController {

	private final OrderItemRepository orderItems;

	public ProductSalesInternalController(OrderItemRepository orderItems) {
		this.orderItems = orderItems;
	}

	@GetMapping("/sold-counts")
	Data<List<OrderItemRepository.ProductSoldCount>> soldCounts(
			@RequestParam(required = false) List<UUID> productIds) {
		if (productIds == null || productIds.isEmpty()) {
			return new Data<>(orderItems.findSoldCounts());
		}
		return new Data<>(orderItems.findSoldCountsByProductIds(productIds));
	}

	public record Data<T>(T data) {
	}
}
