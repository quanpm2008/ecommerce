package com.example.identity_service.service;

import com.example.identity_service.entity.RoleCode;
import com.example.identity_service.repository.UserRoleRepository;
import com.example.identity_service.security.Permissions;
import com.example.identity_service.repository.CustomerRepository;
import com.example.identity_service.entity.CustomerStatus;
import com.example.identity_service.repository.SellerRepository;
import com.example.identity_service.entity.SellerStatus;
import com.example.identity_service.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Effective permissions: the baseline policy plus the permissions of the account's one active role, read from the
 * database every time. A DISABLED user has none. Profile status (BANNED, PENDING, ...) and ownership are checked
 * separately by each endpoint.
 */
@Service
@RequiredArgsConstructor
public class PermissionResolver {

	private final UserRoleRepository userRoles;

	private final CustomerRepository customers;

	private final SellerRepository sellers;

	/**
	 * A BANNED account (profile banned, user still ACTIVE) keeps only {@link BannedAllowlist} for its current
	 * {@code accessMode}, never more than its role grants.
	 */
	@Transactional(readOnly = true)
	public SortedSet<String> permissionsOf(User user) {
		SortedSet<String> permissions = new TreeSet<>();
		if (!user.isActive()) {
			return permissions;
		}
		permissions.addAll(Permissions.BASELINE);
		permissions.addAll(userRoles.findActivePermissionCodes(user.getUserId()));
		return restrictBanned(user, profileBanned(user), permissions);
	}

	AuthorizationGrants authorizationGrants(User user, boolean profileBanned) {
		var roles = new TreeSet<String>();
		var permissions = new TreeSet<>(Permissions.BASELINE);
		for (var grant : userRoles.findActiveGrants(user.getUserId())) {
			roles.add(grant.getRoleCode().name());
			if (grant.getPermissionCode() != null) {
				permissions.add(grant.getPermissionCode());
			}
		}
		return new AuthorizationGrants(List.copyOf(roles), List.copyOf(restrictBanned(user, profileBanned, permissions)));
	}

	private static SortedSet<String> restrictBanned(User user, boolean profileBanned, SortedSet<String> permissions) {
		if (profileBanned) {
			permissions.retainAll(BannedAllowlist.of(user.getAccountType(), user.getAccessMode()));
		}
		return permissions;
	}

	record AuthorizationGrants(List<String> roles, List<String> permissions) {
	}

	/** Whether the account's Customer or Seller profile is banned (G-14), so a denial is {@code ACCOUNT_BANNED}. */
	@Transactional(readOnly = true)
	public boolean isBanned(UUID userId) {
		return customers.findById(userId).map(customer -> customer.getStatus() == CustomerStatus.BANNED).orElse(false)
				|| sellers.findById(userId).map(seller -> seller.getStatus() == SellerStatus.BANNED).orElse(false);
	}

	private boolean profileBanned(User user) {
		return switch (user.getAccountType()) {
			case CUSTOMER -> customers.findById(user.getUserId())
					.map(customer -> customer.getStatus() == CustomerStatus.BANNED).orElse(false);
			case SELLER -> sellers.findById(user.getUserId())
					.map(seller -> seller.getStatus() == SellerStatus.BANNED).orElse(false);
			case ADMIN -> false;
		};
	}

	@Transactional(readOnly = true)
	public Set<RoleCode> activeRolesOf(User user) {
		return userRoles.findActiveRoleCodes(user.getUserId());
	}

}
