package com.safefare.fleet.role;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

/** Global roles. Tenant-specific permissions are read and written by {@link RoleService} (role_permissions). */
public interface RoleRepository extends JpaRepository<Role, Long> {

    Optional<Role> findByCode(String code);

    @Query("select r from Role r order by r.code")
    List<Role> findAllOrdered();

    /** Counts every user in any tenant (including soft-deleted ones) that references the role. */
    @Query("select count(u) from User u where u.role.id = :roleId")
    long countUsers(Long roleId);

    @Query("select count(u) from User u where u.role.id = :roleId and u.tenantId = :tenantId and u.deletedAt is null")
    long countActiveUsers(Long roleId, Long tenantId);
}
