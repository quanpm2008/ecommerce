package com.example.order_service.client;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
public class CheckoutIdentityClient {
	private final RestClient identity;
	private final String serviceToken;

	public CheckoutIdentityClient(@Value("${order.identity.base-url:http://localhost:8083}") String baseUrl,
			@Value("${order.identity.service-token:}") String serviceToken) {
		var requests = new SimpleClientHttpRequestFactory();
		requests.setConnectTimeout(Duration.ofSeconds(2));
		requests.setReadTimeout(Duration.ofSeconds(2));
		this.identity = RestClient.builder().baseUrl(baseUrl).requestFactory(requests).build();
		this.serviceToken = serviceToken;
	}

	public Eligibility eligibility(UUID customerId) {
		Eligibility data = read(internal("/internal/v1/identity/customers/{id}/checkout-eligibility", customerId),
				new ParameterizedTypeReference<Envelope<Eligibility>>() {});
		validateEligibility(customerId, data);
		return data;
	}

	public PreviewContext previewContext(UUID customerId) {
		PreviewContext data = read(internal("/internal/v1/identity/customers/{id}/checkout-preview-context", customerId),
				new ParameterizedTypeReference<Envelope<PreviewContext>>() {});
		validateEligibility(customerId, data.eligibility());
		Address address = data.defaultAddress();
		if ((address != null) != (data.eligibility().addressCount() > 0)
				|| address != null && (!Boolean.TRUE.equals(address.isDefault()) || !address.complete())) {
			throw new Unavailable();
		}
		return data;
	}

	private static void validateEligibility(UUID customerId, Eligibility data) {
		if (data == null || !customerId.equals(data.userId()) || data.userStatus() == null || data.customerStatus() == null
				|| data.paymentBlocked() == null || data.hasPhone() == null || data.addressCount() == null
				|| data.addressCount() < 0 || data.canCheckout() == null || data.authzVersion() == null) {
			throw new Unavailable();
		}
	}

	public Map<UUID, Seller> sellableSellers(List<UUID> sellerIds) {
		if (sellerIds.isEmpty()) {
			return Map.of();
		}
		String ids = sellerIds.stream().map(UUID::toString).collect(Collectors.joining(","));
		List<SellerStatus> statuses = read(internal("/internal/v1/identity/sellers/status?ids={ids}", ids),
				new ParameterizedTypeReference<Envelope<List<SellerStatus>>>() {});
		var remaining = new HashSet<>(sellerIds);
		var result = new HashMap<UUID, Seller>();
		for (SellerStatus status : statuses) {
			if (status == null || !remaining.remove(status.sellerId()) || status.sellable() == null) {
				throw new Unavailable();
			}
			if (status.sellable()) {
				if (status.sellerName() == null || status.sellerName().isBlank()) {
					throw new Unavailable();
				}
				result.put(status.sellerId(), new Seller(status.sellerId(), status.sellerName()));
			}
		}
		if (!remaining.isEmpty()) {
			throw new Unavailable();
		}
		return result;
	}

	private RestClient.RequestHeadersSpec<?> internal(String uri, Object id) {
		if (serviceToken.isBlank()) {
			throw new Unavailable();
		}
		return identity.get().uri(uri, id).header("X-Service-Token", serviceToken);
	}

	private <T> T read(RestClient.RequestHeadersSpec<?> request, ParameterizedTypeReference<Envelope<T>> type) {
		try {
			Envelope<T> body = request.retrieve().body(type);
			if (body != null && body.data() != null) {
				return body.data();
			}
		} catch (RestClientException error) {
			throw new Unavailable();
		}
		throw new Unavailable();
	}

	private record Envelope<T>(T data) {
	}

	public record Eligibility(UUID userId, String userStatus, String customerStatus, Boolean paymentBlocked,
			Boolean hasPhone, Integer addressCount, Boolean canCheckout, Long authzVersion) {
	}

	public record PreviewContext(Eligibility eligibility, Address defaultAddress) {
	}

	private record SellerStatus(UUID sellerId, Boolean sellable, String sellerName) {
	}

	public record Seller(UUID sellerId, String sellerName) {
	}

	public record Address(UUID addressId, String recipientName, String recipientPhone, String provinceCode,
			String provinceName, String wardCode, String wardName, String addressDetail, Instant lastUsedAt,
			Boolean isDefault, Instant createdAt) {
		boolean complete() {
			return addressId != null && createdAt != null && java.util.stream.Stream.of(recipientName, recipientPhone,
					provinceCode, provinceName, wardCode, wardName, addressDetail).allMatch(Objects::nonNull);
		}
	}

	public static class Unavailable extends RuntimeException {
	}
}
