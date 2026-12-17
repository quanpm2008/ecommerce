package com.example.identity_service.controller.internal;

import com.example.identity_service.service.AuthorizationContextService;
import com.example.identity_service.service.InternalQueries;
import com.example.identity_service.exception.ApiException;
import com.example.identity_service.exception.ErrorCode;
import com.example.identity_service.config.ErrorCodes;
import com.example.identity_service.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

import static com.example.identity_service.exception.ErrorCode.ACCOUNT_BANNED;
import static com.example.identity_service.exception.ErrorCode.INVALID_REGION;
import static com.example.identity_service.exception.ErrorCode.NOT_FOUND;
import static com.example.identity_service.exception.ErrorCode.REGION_SOURCE_UNAVAILABLE;

/**
 * Identity's internal API (API §7.1). Callers authenticate with {@code X-Service-Token}
 * ({@link InternalSecurityConfig}); each endpoint allows only the consumers the spec lists, as
 * {@code service:<spring.application.name>} authorities. Catalog is {@code product-service}.
 */
@Tag(name = "Internal", description = "Service-to-service API (API §7.1). Never routed by the gateway; each endpoint "
		+ "accepts only the services listed under Callers.")
@RestController
@RequestMapping("/internal/v1/identity")
@RequiredArgsConstructor
public class InternalController {

	private static final int MAX_SELLER_IDS = 100;

	private final AuthorizationContextService authorizationContexts;

	private final InternalQueries queries;

	/** The user's access token comes as {@code Authorization: Bearer ...}, next to the service's own token. */
	@Operation(summary = "Authorization context of a user token", description = "Send the user's access token as "
			+ "`Authorization: Bearer` plus your `X-Service-Token`. 401 (`TOKEN_EXPIRED`, `TOKEN_STALE`, "
			+ "`UNAUTHENTICATED`) is about the user's token: pass it on. A revoked session or disabled user is a 200 "
			+ "with `sessionActive: false` / `userStatus` and no roles or permissions.")
	@PostMapping("/auth/authorization-context")
	@PreAuthorize("hasAnyAuthority('service:gateway-service', 'service:cart-service', 'service:order-service', "
			+ "'service:payment-service', 'service:finance-service', 'service:notification-service', "
			+ "'service:product-service', 'service:assistant-service')")
	ApiResponse<AuthorizationContextService.AuthorizationContext> authorizationContext(
			@Parameter(hidden = true) @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false)
			String authorization) {
		String token = authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
				? authorization.substring(7).strip() : null;
		return ApiResponse.of(authorizationContexts.of(token));
	}

	@Operation(summary = "Seller statuses", description = "1–100 ids, comma-separated. One entry per known id in "
			+ "request order; `sellable` is G-06. Includes the public shop name only for sellable shops.")
	@GetMapping("/sellers/status")
	@PreAuthorize("hasAnyAuthority('service:product-service', 'service:cart-service', 'service:order-service', "
			+ "'service:finance-service')")
	ApiResponse<List<InternalQueries.SellerStatusView>> sellerStatuses(@RequestParam List<UUID> ids) {
		validateSellerIds(ids);
		return ApiResponse.of(queries.sellerStatuses(ids));
	}

	@Operation(summary = "Public seller names", description = "1–100 ids, comma-separated. One entry per known id in "
			+ "request order with shop name only; unknown ids are left out.")
	@GetMapping("/sellers/public")
	@PreAuthorize("hasAuthority('service:product-service')")
	ApiResponse<List<InternalQueries.SellerPublicSummary>> sellerPublicSummaries(@RequestParam List<UUID> ids) {
		validateSellerIds(ids);
		return ApiResponse.of(queries.sellerPublicSummaries(ids));
	}

	private static void validateSellerIds(List<UUID> ids) {
		if (ids.isEmpty() || ids.size() > MAX_SELLER_IDS) {
			throw ApiException.forField(ErrorCode.VALIDATION_ERROR, "ids", "SIZE");
		}
	}

	@Operation(summary = "Can this customer check out?", description = "`canCheckout` = ACTIVE account with the "
			+ "CUSTOMER role, Customer not banned, a phone number and at least one address.")
	@ErrorCodes(NOT_FOUND)
	@GetMapping("/customers/{customerId}/checkout-eligibility")
	@PreAuthorize("hasAnyAuthority('service:order-service', 'service:payment-service')")
	ApiResponse<InternalQueries.CheckoutEligibility> checkoutEligibility(@PathVariable UUID customerId) {
		return ApiResponse.of(queries.checkoutEligibility(customerId));
	}

	@Operation(summary = "Checkout preview customer context",
			description = "Current eligibility and the default delivery address (null for an empty address book).")
	@ErrorCodes({ NOT_FOUND, ACCOUNT_BANNED })
	@GetMapping("/customers/{customerId}/checkout-preview-context")
	@PreAuthorize("hasAuthority('service:order-service')")
	ApiResponse<InternalQueries.CheckoutPreviewContext> checkoutPreviewContext(@PathVariable UUID customerId) {
		return ApiResponse.of(queries.checkoutPreviewContext(customerId));
	}

	@Operation(summary = "Address snapshot for an order", description = "Complete, with region names. Another "
			+ "customer's or a deleted address is 404.")
	@ErrorCodes({ NOT_FOUND, INVALID_REGION, REGION_SOURCE_UNAVAILABLE })
	@GetMapping("/customers/{customerId}/addresses/{addressId}")
	@PreAuthorize("hasAuthority('service:order-service')")
	ApiResponse<InternalQueries.AddressSnapshot> address(@PathVariable UUID customerId, @PathVariable UUID addressId) {
		return ApiResponse.of(queries.address(customerId, addressId));
	}

	@Operation(summary = "Mark an address used by a checkout", description = "Call after the checkout commits. Once "
			+ "per `checkoutSessionId`: retries return `applied: false` and change nothing. An address the customer "
			+ "has deleted meanwhile (or not theirs) is skipped the same way, without an error (API §7.1).")
	@PostMapping("/customers/{customerId}/addresses/{addressId}/touch")
	@PreAuthorize("hasAuthority('service:order-service')")
	ApiResponse<InternalQueries.AddressTouch> touch(@PathVariable UUID customerId, @PathVariable UUID addressId,
			@Valid @RequestBody TouchRequest body) {
		return ApiResponse.of(queries.touch(customerId, addressId, body.checkoutSessionId().strip()));
	}

	@Operation(summary = "Recipient identity", description = "User id and account type only; no email or credentials.")
	@ErrorCodes(NOT_FOUND)
	@GetMapping("/users/{userId}")
	@PreAuthorize("hasAuthority('service:notification-service')")
	ApiResponse<InternalQueries.UserReference> user(@PathVariable UUID userId) {
		return ApiResponse.of(queries.userReference(userId));
	}

	@Operation(summary = "Where to email a user", description = "`{ userId, email, fullName }` only.")
	@ErrorCodes(NOT_FOUND)
	@GetMapping("/users/{userId}/contact")
	@PreAuthorize("hasAuthority('service:notification-service')")
	ApiResponse<InternalQueries.Contact> contact(@PathVariable UUID userId) {
		return ApiResponse.of(queries.contact(userId));
	}

	record TouchRequest(@NotBlank @Size(max = 100) String checkoutSessionId) {
	}

}
