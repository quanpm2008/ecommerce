package com.example.identity_service.repository;

import com.example.identity_service.entity.RoleCode;
import com.example.identity_service.entity.UserRole;
import com.example.identity_service.entity.UserRoleId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public interface UserRoleRepository extends JpaRepository<UserRole, UserRoleId> {

	interface ActiveGrant {
		RoleCode getRoleCode();
		String getPermissionCode();
	}

	@Query("""
			select r.code as roleCode, p.code as permissionCode
			from UserRole ur join ur.role r left join r.permissions p
			where ur.id.userId = :userId and ur.revokedAt is null
			""")
	List<ActiveGrant> findActiveGrants(UUID userId);

	@Query("select ur.role.code from UserRole ur where ur.id.userId = :userId and ur.revokedAt is null")
	Set<RoleCode> findActiveRoleCodes(UUID userId);

	@Query("""
			select distinct p.code from UserRole ur join ur.role r join r.permissions p
			where ur.id.userId = :userId and ur.revokedAt is null""")
	Set<String> findActivePermissionCodes(UUID userId);

	/** Which of {@code userIds} currently hold the role. */
	@Query("""
			select ur.id.userId from UserRole ur
			where ur.id.userId in :userIds and ur.role.code = :code and ur.revokedAt is null""")
	Set<UUID> findHoldersOfActiveRole(Collection<UUID> userIds, RoleCode code);

}
