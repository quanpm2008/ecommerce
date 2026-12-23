package com.example.identity_service.service;

import com.example.identity_service.dto.Address;
import com.example.identity_service.exception.ApiException;
import com.example.identity_service.exception.ErrorCode;
import com.example.identity_service.entity.Customer;
import com.example.identity_service.entity.CustomerAddress;
import com.example.identity_service.repository.CustomerAddressRepository;
import com.example.identity_service.repository.CustomerRepository;
import com.example.identity_service.entity.CustomerStatus;
import com.example.identity_service.entity.RoleCode;
import com.example.identity_service.repository.UserRoleRepository;
import com.example.identity_service.entity.Seller;
import com.example.identity_service.entity.SellerApprovalStatus;
import com.example.identity_service.repository.SellerRepository;
import com.example.identity_service.entity.SellerStatus;
import com.example.identity_service.entity.User;
import com.example.identity_service.repository.UserRepository;
import com.example.identity_service.entity.UserStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What other services read from Identity (API §7.1), always the current state with no caching. Ids come from the
 * calling service, which took them from a verified token or a trusted event.
 */
@Service
@RequiredArgsConstructor
public class InternalQueries {

	private final UserRepository users;

	private final CustomerRepository customers;

	private final CustomerAddressRepository addresses;

	private final SellerRepository sellers;

	private final UserRoleRepository userRoles;

	private final PermissionResolver permissions;

	private final RegionCatalog regions;

	private final Clock clock;

	/**
	 * Shop names for known seller IDs (1–100), in request order; unknown ids are left out.
	 */
	@Transactional(readOnly = true)
	public List<SellerPublicSummary> sellerPublicSummaries(List<UUID> sellerIds) {
		Map<UUID, Seller> found = sellers.findWithUserByIdIn(sellerIds).stream()
				.collect(Collectors.toMap(Seller::getSellerId, Function.identity()));
		return sellerIds.stream().distinct().filter(found::containsKey)
				.map(id -> new SellerPublicSummary(id, found.get(id).getUser().getFullName()))
				.toList();
	}

	/**
	 * One entry per known id, in request order; unknown ids are left out. {@code sellable} is G-06: User ACTIVE,
	 * Seller APPROVED + ACTIVE and the SELLER role held. No PII.
	 */
	@Transactional(readOnly = true)
	public List<SellerStatusView> sellerStatuses(List<UUID> sellerIds) {
		Map<UUID, Seller> found = sellers.findWithUserByIdIn(sellerIds).stream()
				.collect(Collectors.toMap(Seller::getSellerId, Function.identity()));
		Set<UUID> roleHolders = found.isEmpty() ? Set.of()
				: userRoles.findHoldersOfActiveRole(found.keySet(), RoleCode.SELLER);
		return sellerIds.stream().distinct().filter(found::containsKey).map(id -> {
			Seller seller = found.get(id);
			User user = seller.getUser();
			boolean roleActive = roleHolders.contains(id);
			boolean sellable = user.isActive() && seller.canOperate() && roleActive;
			return new SellerStatusView(id, user.getUserId(), user.getStatus(), seller.getApprovalStatus(),
					seller.getStatus(), roleActive, sellable, sellable ? user.getFullName() : null);
		}).toList();
	}

	/**
	 * Whether the customer may check out now: User ACTIVE with the CUSTOMER role, Customer ACTIVE (any ban blocks new
	 * payments, G-14), a phone number and at least one address.
	 */
	@Transactional(readOnly = true)
	public CheckoutEligibility checkoutEligibility(UUID customerId) {
		return eligibility(checkoutCustomer(customerId), addresses.countByCustomerId(customerId));
	}

	@Transactional(readOnly = true)
	public CheckoutPreviewContext checkoutPreviewContext(UUID customerId) {
		Customer customer = checkoutCustomer(customerId);
		if (customer.getStatus() != CustomerStatus.ACTIVE) {
			throw new ApiException(ErrorCode.ACCOUNT_BANNED);
		}
		List<CustomerAddress> book = addresses.findBook(customerId);
		CustomerAddress selected = book.isEmpty() ? null : book.getFirst();
		Address defaultAddress = selected == null ? null : AddressService.view(selected, selected.getAddressId(), regions);
		return new CheckoutPreviewContext(eligibility(customer, book.size()), defaultAddress);
	}

	private Customer checkoutCustomer(UUID customerId) {
		return customers.findWithUserById(customerId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Customer not found"));
	}

	private CheckoutEligibility eligibility(Customer customer, long addressCount) {
		User user = customer.getUser();
		boolean customerRole = permissions.activeRolesOf(user).contains(RoleCode.CUSTOMER);
		boolean paymentBlocked = customer.getStatus() == CustomerStatus.BANNED;
		boolean hasPhone = user.getPhoneNumber() != null;
		boolean canCheckout = user.isActive() && customerRole && !paymentBlocked && hasPhone && addressCount > 0;
		return new CheckoutEligibility(user.getUserId(), user.getStatus(), customer.getStatus(), paymentBlocked,
				hasPhone, addressCount, canCheckout, user.getAuthzVersion());
	}

	/** A complete snapshot for an order: another customer's or a deleted address is 404; names are required. */
	@Transactional(readOnly = true)
	public AddressSnapshot address(UUID customerId, UUID addressId) {
		CustomerAddress address = ownedAddress(customerId, addressId);
		RegionCatalog.Names names = regions.requireNames(address.getProvinceCode(), address.getWardCode());
		return new AddressSnapshot(address.getAddressId(), address.getCustomerId(), address.getRecipientName(),
				address.getRecipientPhone(), address.getProvinceCode(), names.provinceName(), address.getWardCode(),
				names.wardName(), address.getAddressDetail());
	}

	/**
	 * After a checkout commits: {@code lastUsedAt} = now, once per checkout session; retries change nothing. An address
	 * the customer has deleted meanwhile is skipped without an error (API §7.1): the order keeps its own snapshot.
	 */
	@Transactional
	public AddressTouch touch(UUID customerId, UUID addressId, String checkoutSessionId) {
		Optional<CustomerAddress> found = addresses.findByAddressIdAndCustomerId(addressId, customerId);
		if (found.isEmpty()) {
			return new AddressTouch(addressId, null, false);
		}
		CustomerAddress address = found.get();
		boolean first = addresses.recordTouch(addressId, checkoutSessionId) == 1;
		if (first) {
			address.markUsed(clock.instant());
		}
		return new AddressTouch(address.getAddressId(), address.getLastUsedAt(), first);
	}

	@Transactional(readOnly = true)
	public Contact contact(UUID userId) {
		User user = users.findById(userId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "User not found"));
		return new Contact(user.getUserId(), user.getEmail(), user.getFullName());
	}

	/** Notification validates recipients without retrieving their email/contact details. */
	@Transactional(readOnly = true)
	public UserReference userReference(UUID userId) {
		User user = users.findById(userId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "User not found"));
		return new UserReference(user.getUserId(), user.getAccountType().name());
	}

	public record UserReference(UUID userId, String accountType) {
	}

	private CustomerAddress ownedAddress(UUID customerId, UUID addressId) {
		return addresses.findByAddressIdAndCustomerId(addressId, customerId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Address not found"));
	}

	public record SellerStatusView(UUID sellerId, UUID userId, UserStatus userStatus,
			SellerApprovalStatus approvalStatus, SellerStatus status, boolean sellerRoleActive, boolean sellable,
			String sellerName) {
	}

	public record SellerPublicSummary(UUID sellerId, String sellerName) {
	}

	public record CheckoutEligibility(UUID userId, UserStatus userStatus, CustomerStatus customerStatus,
			boolean paymentBlocked, boolean hasPhone, long addressCount, boolean canCheckout, long authzVersion) {
	}

	public record CheckoutPreviewContext(CheckoutEligibility eligibility, Address defaultAddress) {
	}

	public record AddressSnapshot(UUID addressId, UUID customerId, String recipientName, String recipientPhone,
			String provinceCode, String provinceName, String wardCode, String wardName, String addressDetail) {
	}

	/** {@code applied} is false when this checkout session had already touched the address. */
	public record AddressTouch(UUID addressId, Instant lastUsedAt, boolean applied) {
	}

	public record Contact(UUID userId, String email, String fullName) {
	}

}
