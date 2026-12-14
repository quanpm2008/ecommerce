package com.example.identity_service.repository;

import com.example.identity_service.entity.Seller;
import com.example.identity_service.entity.SellerApprovalStatus;
import com.example.identity_service.entity.SellerStatus;
import com.example.identity_service.entity.RoleCode;
import com.example.identity_service.entity.UserStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SellerRepository extends JpaRepository<Seller, UUID> {

	/**
	 * Holds a transaction-scoped lock on a normalized shop name (trimmed, whitespace collapsed, lowercase), so two
	 * transactions checking the same name with {@link #existsActiveShopName} run one after the other.
	 */
	@Query(value = """
			select 1 from (select pg_advisory_xact_lock(hashtext('identity.shop-name:'
			    || lower(regexp_replace(btrim(:name), '\\s+', ' ', 'g'))))) locked""", nativeQuery = true)
	Integer lockShopName(String name);

	/**
	 * Whether another seller account (not {@code exceptSellerId}) whose application is PENDING or APPROVED already has
	 * this shop name (G-01, REQ-IDN-002: {@code users.full_name}, same normalization as {@link #lockShopName}). A
	 * REJECTED seller does not hold its name.
	 */
	@Query(value = """
			select exists (select 1 from sellers s join users u on u.user_id = s.seller_id
			where lower(regexp_replace(btrim(u.full_name), '\\s+', ' ', 'g'))
			      = lower(regexp_replace(btrim(:name), '\\s+', ' ', 'g'))
			  and s.approval_status in ('PENDING', 'APPROVED')
			  and s.seller_id <> :exceptSellerId)""", nativeQuery = true)
	boolean existsActiveShopName(String name, UUID exceptSellerId);

	/**
	 * Sellers a buyer may see (G-06): User ACTIVE, Seller APPROVED + ACTIVE and an unrevoked SELLER role, whose shop
	 * name matches {@code namePattern} without Vietnamese diacritics or case (P-37,
	 * {@code search_key()} of V11; {@code like} with {@code \} as escape character).
	 */
	default Page<Seller> findPublic(String namePattern, Pageable pageable) {
		return findVisible(null, namePattern, UserStatus.ACTIVE, SellerApprovalStatus.APPROVED, SellerStatus.ACTIVE,
				RoleCode.SELLER, pageable);
	}

	/** One seller if visible under the same G-06 rule as {@link #findPublic}. */
	default Optional<Seller> findPublicById(UUID sellerId) {
		return findVisible(sellerId, "%", UserStatus.ACTIVE, SellerApprovalStatus.APPROVED, SellerStatus.ACTIVE,
				RoleCode.SELLER, Pageable.unpaged()).stream().findFirst();
	}

	@Query(value = """
			select s from Seller s join fetch s.user u
			where (:sellerId is null or s.sellerId = :sellerId)
			  and u.status = :userStatus and s.approvalStatus = :approvalStatus and s.status = :sellerStatus
			  and exists (select 1 from UserRole ur where ur.id.userId = s.sellerId and ur.role.code = :role
			              and ur.revokedAt is null)
			  and cast(function('search_key', u.fullName) as String)
			      like cast(function('search_key', :namePattern) as String) escape '\\'""",
			countQuery = """
			select count(s) from Seller s join s.user u
			where (:sellerId is null or s.sellerId = :sellerId)
			  and u.status = :userStatus and s.approvalStatus = :approvalStatus and s.status = :sellerStatus
			  and exists (select 1 from UserRole ur where ur.id.userId = s.sellerId and ur.role.code = :role
			              and ur.revokedAt is null)
			  and cast(function('search_key', u.fullName) as String)
			      like cast(function('search_key', :namePattern) as String) escape '\\'""")
	Page<Seller> findVisible(UUID sellerId, String namePattern, UserStatus userStatus,
			SellerApprovalStatus approvalStatus, SellerStatus sellerStatus, RoleCode role, Pageable pageable);

	/** Sellers with their users in one query, for batch status lookups. */
	@Query("select s from Seller s join fetch s.user where s.sellerId in :sellerIds")
	List<Seller> findWithUserByIdIn(Collection<UUID> sellerIds);

	/**
	 * Admin list, including pending applications: optional approval status and status, and {@code pattern}
	 * ({@code like}, {@code \} escape, already lower-case) on the shop name ({@code fullName}), email or phone.
	 */
	@Query("""
			select s from Seller s join s.user u
			where (:approvalStatus is null or s.approvalStatus = :approvalStatus)
			  and (:status is null or s.status = :status)
			  and (lower(u.fullName) like :pattern escape '\\' or u.email like :pattern escape '\\'
			       or u.phoneNumber like :pattern escape '\\')""")
	Page<Seller> findForAdmin(SellerApprovalStatus approvalStatus, SellerStatus status, String pattern,
			Pageable pageable);

}
