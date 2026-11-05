package com.safefare.fleet.asset;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface DeviceRepository extends JpaRepository<Device, Long> {

    /** Includes soft-deleted rows so a vendor record is matched to its existing local row. */
    Optional<Device> findByTenantIdAndVendorVehicleId(Long tenantId, Long vendorVehicleId);

    @Query("select d from Device d where (:tenantId = 0 or d.tenantId = :tenantId) and d.terminalNo = :terminalNo and d.deletedAt is null")
    Optional<Device> findActiveByTerminal(Long tenantId, String terminalNo);

    @Query("select d from Device d where d.id = :id and (:tenantId = 0 or d.tenantId = :tenantId) and d.deletedAt is null")
    Optional<Device> findActive(Long tenantId, Long id);

    /** The non-deleted device fitted in a vehicle (at most one: uq_devices_active_vehicle). */
    @Query("select d from Device d where d.tenantId = :tenantId and d.vehicleId = :vehicleId and d.deletedAt is null")
    Optional<Device> findActiveByVehicle(Long tenantId, Long vehicleId);

    @Query("select d from Device d where (:tenantId = 0 or d.tenantId = :tenantId) and d.deletedAt is null and d.id in :ids")
    List<Device> findActiveByIds(Long tenantId, Collection<Long> ids);

    @Query("select d from Device d where (:tenantId = 0 or d.tenantId = :tenantId) and d.deletedAt is null and d.terminalNo in :terminalNos")
    List<Device> findActiveByTerminals(Long tenantId, Collection<String> terminalNos);

    @Query("select d from Device d where (:tenantId = 0 or d.tenantId = :tenantId) and d.deletedAt is null order by d.name, d.id")
    List<Device> findAllActive(Long tenantId);

    @Query("""
            select d from Device d
            where (:tenantId = 0 or d.tenantId = :tenantId) and d.deletedAt is null
              and (:groupId is null or d.groupId = :groupId)
              and (:keyword is null or lower(d.name) like :keyword or d.terminalNo like :keyword
                   or lower(d.driverName) like :keyword)
            """)
    Page<Device> search(Long tenantId, Long groupId, String keyword, Pageable pageable);

    @Query("select count(d) from Device d where (:tenantId = 0 or d.tenantId = :tenantId) and d.groupId = :groupId and d.deletedAt is null")
    long countActiveInGroup(Long tenantId, Long groupId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Device d set d.deletedAt = :now where (:tenantId = 0 or d.tenantId = :tenantId) and d.groupId = :groupId and d.deletedAt is null")
    int softDeleteInGroup(Long tenantId, Long groupId, Instant now);

    @Query("select max(d.syncedAt) from Device d where (:tenantId = 0 or d.tenantId = :tenantId) and d.deletedAt is null")
    Instant lastSyncedAt(Long tenantId);
}
