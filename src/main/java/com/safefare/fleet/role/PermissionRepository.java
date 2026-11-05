package com.safefare.fleet.role;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface PermissionRepository extends JpaRepository<Permission, String> {

    @Query("select p from Permission p order by p.code")
    List<Permission> findAllOrdered();

    @Query("select p from Permission p where p.scope = :scope order by p.code")
    List<Permission> findByScopeOrdered(String scope);
}
