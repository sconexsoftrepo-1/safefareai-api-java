package com.safefare.fleet.sensor;

import com.safefare.fleet.sensor.SensorDtos.SensorReadingRequest;
import com.safefare.fleet.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrent ingestion of the same and overlapping readings for one bus, in real (committed) transactions. Every
 * row this test creates is removed afterwards.
 */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SensorConcurrencyIntegrationTest extends IntegrationTestBase {

    private static final double LAT = 17.385000;
    private static final double LON = 78.486700;

    @Autowired
    private SensorService sensors;

    private Long tenant;
    private Long group;
    private Long device;
    private Long fence;

    @Test
    void concurrentBatchesStoreEachReadingOnceAndOneStopVisit() throws Exception {
        String code = "IT-CONC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        tenant = jdbc.queryForObject("INSERT INTO dbo.tenants (code, name, s3_prefix) OUTPUT INSERTED.id VALUES (?, ?, ?)",
                Long.class, code, "Concurrency " + code, code.toLowerCase() + "/");
        group = jdbc.queryForObject("INSERT INTO dbo.device_groups (tenant_id, name) OUTPUT INSERTED.id VALUES (?, 'Buses')",
                Long.class, tenant);
        device = jdbc.queryForObject("""
                INSERT INTO dbo.devices (tenant_id, group_id, name, terminal_no, protocol_code) OUTPUT INSERTED.id
                VALUES (?, ?, 'Bus', ?, 1)""", Long.class, tenant, group, "C" + code.replace("-", ""));
        fence = jdbc.queryForObject("INSERT INTO dbo.geofences (tenant_id, name, shape_type) OUTPUT INSERTED.id VALUES (?, 'Stop A', 'POINT')",
                Long.class, tenant);
        jdbc.update("INSERT INTO dbo.geofence_points (geofence_id, seq, lon, lat) VALUES (?, 1, ?, ?)", fence, LON, LAT);
        jdbc.update("INSERT INTO dbo.geofence_bindings (geofence_id, target_type, target_id) VALUES (?, 'DEVICE', ?)", fence, device);
        Instant t = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(1, ChronoUnit.HOURS);
        for (int i = 0; i <= 120; i += 15) {
            jdbc.update("INSERT INTO dbo.device_positions (tenant_id, device_id, device_time, lat, lon, speed_kmh) VALUES (?, ?, ?, ?, ?, 0)",
                    tenant, device, LocalDateTime.ofInstant(t.plusSeconds(i), ZoneOffset.UTC), LAT, LON);
        }

        // 8 workers: each sends the same 10 shared readings plus 5 of its own, all at the same moment.
        int workers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            int worker = w;
            Callable<Integer> job = () -> {
                List<SensorReadingRequest> batch = new ArrayList<>();
                for (int i = 0; i < 10; i++) {
                    batch.add(ir("IR-1", t.plusSeconds(i * 10L), String.valueOf(20 + i)));
                }
                for (int i = 0; i < 5; i++) {
                    batch.add(ir("IR-W" + worker, t.plusSeconds(i * 10L), String.valueOf(i)));
                }
                start.await();
                return sensors.ingest(tenant, batch).created();
            };
            results.add(pool.submit(job));
        }
        start.countDown();
        int created = 0;
        for (Future<Integer> f : results) {
            created += f.get(120, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(created).isEqualTo(10 + workers * 5);
        assertThat(rows("SELECT COUNT(*) FROM dbo.sensor WHERE device_id = ?")).isEqualTo(10L + workers * 5);
        assertThat(rows("SELECT COUNT(*) FROM dbo.stops WHERE device_id = ?")).isEqualTo(1L);
        // Latest reading at the stop: shared IR-1 at t+90 s = 29 (worker sensors end at t+40 s).
        assertThat(jdbc.queryForObject("SELECT count_of_people FROM dbo.stops WHERE device_id = ?", Integer.class, device))
                .isEqualTo(29);
    }

    @AfterEach
    void cleanUp() {
        if (device != null) {
            jdbc.update("DELETE FROM dbo.stops WHERE device_id = ?", device);
            jdbc.update("DELETE FROM dbo.sensor WHERE device_id = ?", device);
            jdbc.update("DELETE FROM dbo.device_positions WHERE device_id = ?", device);
        }
        if (fence != null) {
            jdbc.update("DELETE FROM dbo.geofences WHERE id = ?", fence); // points and bindings cascade
        }
        if (device != null) {
            jdbc.update("DELETE FROM dbo.devices WHERE id = ?", device);
        }
        if (group != null) {
            jdbc.update("DELETE FROM dbo.device_groups WHERE id = ?", group);
        }
        if (tenant != null) {
            jdbc.update("DELETE FROM dbo.tenants WHERE id = ?", tenant);
        }
    }

    /** Plain JDBC: this test has no transaction, so the base class count() (which flushes JPA) cannot be used. */
    private long rows(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class, device);
        return n == null ? 0 : n;
    }

    private SensorReadingRequest ir(String sensorId, Instant time, String value) {
        return new SensorReadingRequest(sensorId, SensorRepository.IR_SENSOR, null, device, time, value, null);
    }
}
