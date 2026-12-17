package com.example.identity_service.repository;

import com.example.identity_service.entity.Customer;
import com.example.identity_service.entity.CustomerStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CustomerRepository extends JpaRepository<Customer, UUID> {

	@Query("select c from Customer c join fetch c.user where c.customerId = :customerId")
	Optional<Customer> findWithUserById(UUID customerId);

	interface ContactSummary {
		UUID getUserId();
		String getFullName();
		String getEmail();
	}

	@Query("""
			select u.userId as userId, u.fullName as fullName, u.email as email
			from Customer c join c.user u where c.customerId in :customerIds
			""")
	List<ContactSummary> findContactSummaries(List<UUID> customerIds);

	/** Serializes address-book changes of one customer, so the address limit holds under concurrent requests. */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select c from Customer c where c.customerId = :customerId")
	Optional<Customer> findLockedById(UUID customerId);

	/**
	 * Admin list: optional status, and {@code pattern} ({@code like}, {@code \} escape, already lower-case) on the
	 * user's name, email or phone.
	 */
	@Query("""
			select c from Customer c join c.user u
			where (:status is null or c.status = :status)
			  and (lower(u.fullName) like :pattern escape '\\' or u.email like :pattern escape '\\'
			       or u.phoneNumber like :pattern escape '\\')""")
	Page<Customer> findForAdmin(CustomerStatus status, String pattern, Pageable pageable);

}
