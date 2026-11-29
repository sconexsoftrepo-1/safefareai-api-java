package com.safefare.fleet.alarm;

import com.safefare.fleet.alarm.AlarmService.AlarmDto;
import com.safefare.fleet.alarm.AlarmService.AlarmQuery;
import com.safefare.fleet.alarm.AlarmService.Kind;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.asset.DeviceTargets;
import com.safefare.fleet.common.api.DataSourceInfo.Source;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.vendor.VendorProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;

import java.time.Instant;
import java.util.List;

/** TEMPORARY one-off backfill against the shared DB in real UTC (vendor times read as Asia/Kolkata). Delete after use. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "fleet.polling.enabled=false",
        "fleet.passenger-count.enabled=false",
        "fleet.bootstrap.enabled=false",
        "fleet.bootstrap.platform-admin.enabled=false",
        "spring.flyway.enabled=false",
        "fleet.vendor.time-zone=Asia/Kolkata"
})
class TmpAlarmBackfillRun {

    private static final long TENANT = 1;

    @Autowired AlarmService alarms;
    @Autowired DeviceRepository devices;
    @Autowired VendorProperties vendor;

    @Test
    void backfill() throws InterruptedException {
        Instant from = Instant.parse(System.getProperty("bf.from"));
        Instant to = Instant.now();
        System.out.println("BACKFILL window (real UTC) " + from + " .. " + to);
        List<Long> ids = DeviceTargets.linked(devices.findAllActive(TENANT)).stream().map(Device::getId).toList();
        System.out.println("BACKFILL linked devices: " + ids.size());
        for (Kind kind : Kind.values()) {
            for (int i = 0; i < ids.size(); i += vendor.maxQueryDevices()) {
                List<Long> batch = ids.subList(i, Math.min(i + vendor.maxQueryDevices(), ids.size()));
                int page = 1;
                int retries = 0;
                while (page <= 50) {
                    Sourced<Page<AlarmDto>> r = alarms.search(TENANT, new AlarmQuery(kind, from, to, null, batch, page, 100));
                    if (r.info().source() != Source.VENDOR) {
                        if (++retries > 15) {
                            System.out.println("BACKFILL GAVE UP " + kind + " page " + page + ": " + r.info().fallbackReason());
                            break;
                        }
                        System.out.println("BACKFILL " + kind + " page " + page + " no vendor data (" + r.info().fallbackReason() + "), waiting 65s");
                        Thread.sleep(65_000);
                        continue;
                    }
                    retries = 0;
                    System.out.println("BACKFILL " + kind + " page " + page + ": " + r.data().getNumberOfElements()
                            + " of total " + r.data().getTotalElements());
                    if (!r.data().hasNext()) {
                        break;
                    }
                    page++;
                    Thread.sleep(20_000);
                }
                Thread.sleep(20_000);
            }
        }
        System.out.println("BACKFILL DONE");
    }
}
