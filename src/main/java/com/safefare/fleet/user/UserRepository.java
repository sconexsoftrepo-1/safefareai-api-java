package com.safefare.fleet.user;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

/**
 * Every query is scoped by tenant and excludes soft-deleted users unless stated otherwise. Platform users
 * (the Safe-Fare Admin, tenant_id NULL) are only reachable through the platform-specific queries below.
 */
public interface UserRepository extends JpaRepository<User, Long> {

    @EntityGraph(attributePaths = "role")
    @Query("""
            select u from User u
            where (:tenantId = 0 or u.tenantId = :tenantId) and u.deletedAt is null
              and (u.email = :login or u.phone = :login)
            """)
    List<User> findForLogin(Long tenantId, String login);

    @EntityGraph(attributePaths = "role")
    @Query("select u from User u where u.id = :id and (:tenantId = 0 or u.tenantId = :tenantId) and u.deletedAt is null")
    Optional<User> findActive(Long tenantId, Long id);

    @EntityGraph(attributePaths = "role")
    @Query("""
            select u from User u
            where (:tenantId = 0 or u.tenantId = :tenantId) and u.deletedAt is null
              and (:status is null or u.status = :status)
              and (:roleId is null or u.role.id = :roleId)
              and (:parentUserId is null or u.parentUserId = :parentUserId)
              and (:keyword is null or lower(u.displayName) like :keyword
                   or lower(u.email) like :keyword or u.phone like :keyword)
            """)
    Page<User> search(Long tenantId, String keyword, String status, Long roleId, Long parentUserId, Pageable pageable);

    @EntityGraph(attributePaths = "role")
    @Query("select u from User u where (:tenantId = 0 or u.tenantId = :tenantId) and u.email = :email and u.deletedAt is null")
    Optional<User> findActiveByEmail(Long tenantId, String email);

    @EntityGraph(attributePaths = "role")
    @Query("select u from User u where (:tenantId = 0 or u.tenantId = :tenantId) and u.deletedAt is null order by u.displayName")
    List<User> findAllActive(Long tenantId);

    @Query("select count(u) from User u where (:tenantId = 0 or u.tenantId = :tenantId) and u.parentUserId = :parentId and u.deletedAt is null")
    long countChildren(Long tenantId, Long parentId);

    @Query("select count(u) from User u where u.role.code = :roleCode and u.deletedAt is null")
    long countActiveWithRole(String roleCode);

    /** Login of the Safe-Fare Admin: only users without a tenant. */
    @EntityGraph(attributePaths = "role")
    @Query("""
            select u from User u
            where u.tenantId is null and u.deletedAt is null
              and (u.email = :login or u.phone = :login)
            """)
    List<User> findPlatformForLogin(String login);

    /** The caller's own account (tenant or platform), e.g. for /me. */
    @EntityGraph(attributePaths = "role")
    @Query("select u from User u where u.id = :id and u.deletedAt is null")
    Optional<User> findActiveById(Long id);

    @EntityGraph(attributePaths = "role")
    @Query("select u from User u where u.tenantId is null and u.deletedAt is null order by u.id")
    List<User> findPlatformUsers();
}
