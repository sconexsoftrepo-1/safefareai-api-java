package com.safefare.fleet.asset;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface DeviceGroupRepository extends JpaRepository<DeviceGroup, Long> {

    /** Includes soft-deleted rows so a vendor record is matched to its existing local row. */
    Optional<DeviceGroup> findByTenantIdAndVendorGroupId(Long tenantId, Long vendorGroupId);

    @Query("select g from DeviceGroup g where g.id = :id and (:tenantId = 0 or g.tenantId = :tenantId) and g.deletedAt is null")
    Optional<DeviceGroup> findActive(Long tenantId, Long id);

    @Query("select g from DeviceGroup g where (:tenantId = 0 or g.tenantId = :tenantId) and g.deletedAt is null order by g.name, g.id")
    List<DeviceGroup> findAllActive(Long tenantId);

    @Query("select g from DeviceGroup g where (:tenantId = 0 or g.tenantId = :tenantId) and g.id in :ids")
    List<DeviceGroup> findByIds(Long tenantId, Collection<Long> ids);

    @Query("select count(g) from DeviceGroup g where (:tenantId = 0 or g.tenantId = :tenantId) and g.vendorGroupId in :vendorIds")
    long countByVendorIds(Long tenantId, Collection<Long> vendorIds);
}
