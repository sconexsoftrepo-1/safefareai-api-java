package com.safefare.fleet.vendor;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface VendorAccountRepository extends JpaRepository<VendorAccount, Long> {

    List<VendorAccount> findByTenantIdAndStatus(Long tenantId, String status);

    List<VendorAccount> findByStatus(String status);
}
