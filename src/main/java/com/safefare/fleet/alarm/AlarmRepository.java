package com.safefare.fleet.alarm;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.Optional;

public interface AlarmRepository extends JpaRepository<Alarm, Long> {

    Optional<Alarm> findByTenantIdAndVendorAlarmIdAndAlarmTime(Long tenantId, String vendorAlarmId, Instant alarmTime);

    /**
     * Collections must not be empty (SQL Server rejects "IN ()"); pass {@code allTypes/allDevices = true}
     * with a placeholder list to disable a filter.
     */
    @Query("""
            select a from Alarm a
            where (:tenantId = 0 or a.tenantId = :tenantId) and a.alarmTime >= :from and a.alarmTime <= :to
              and a.alarmTypeId in (select t.id from AlarmType t where t.category in :categories)
              and (:allTypes = true or a.alarmTypeId in :typeIds)
              and (:allDevices = true or a.deviceId in :deviceIds)
            """)
    Page<Alarm> search(Long tenantId, Instant from, Instant to, Collection<Short> categories, boolean allTypes,
                       Collection<Integer> typeIds, boolean allDevices, Collection<Long> deviceIds, Pageable pageable);
}
