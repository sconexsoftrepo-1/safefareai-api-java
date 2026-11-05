package com.safefare.fleet.trip;

import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceGroup;
import com.safefare.fleet.asset.DeviceGroupRepository;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.support.IntegrationTestBase;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorStatus;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.safefare.fleet.support.VendorFixtures.point;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;

class TripBuilderIntegrationTest extends IntegrationTestBase {

    /** Fixtures are UTC in the "it" profile. */
    private static final DateTimeFormatter VENDOR = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    @Autowired
    private DeviceGroupRepository groups;
    @Autowired
    private DeviceRepository devices;
    @Autowired
    private TripBuilder builder;

    private Device device(long tenantId) {
        DeviceGroup g = groups.save(new DeviceGroup(tenantId, 501L, "IT Group"));
        Device d = new Device(tenantId, g.getId(), "45171231513", "vehicle-13", (short) 1);
        d.setVendorVehicleId(43L);
        return devices.save(d);
    }

    /** Points every 30 s at 30 km/h, heading north 0.0025 degrees (~0.28 km) per point, from {@code start} to {@code end}. */
    private void vendorTrack(long tenantId, Instant start, Instant end) {
        List<VendorDtos.TrackPoint> points = new ArrayList<>();
        int i = 0;
        for (Instant t = start; !t.isAfter(end); t = t.plusSeconds(30), i++) {
            points.add(point(VENDOR.format(t), 17.0 + i * 0.0025, 78.4));
        }
        VendorDtos.Track track = new VendorDtos.Track(null, points, points.size(), null, null, null, null);
        doReturn(VendorResult.success(track, null)).when(vendor).get(eq(tenantId), eq("/track/getTrackList"), anyMap(), any());
    }

    private Map<String, Object> onlyTrip(long deviceId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM dbo.trips WHERE device_id = ?", deviceId);
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    @Test
    void finishedTripIsStoredOnce() throws Exception {
        Session s = session("OPERATOR");
        Device d = device(s.tenantId());
        Instant start = Instant.now().minus(Duration.ofMinutes(20)).truncatedTo(ChronoUnit.SECONDS);
        vendorTrack(s.tenantId(), start, start.plus(Duration.ofMinutes(10)));
        Instant floor = Instant.now().minus(Duration.ofHours(24));

        assertThat(builder.build(s.tenantId(), d, floor)).isEqualTo(1);
        assertThat(builder.build(s.tenantId(), d, floor)).as("same points again: overlaps the stored trip").isZero();

        Map<String, Object> trip = onlyTrip(d.getId());
        assertThat(trip.get("end_time")).isNotNull();
        // 20 steps of 0.0025 degrees of latitude
        assertThat(((Number) trip.get("distance_km")).doubleValue()).isBetween(5.5, 5.6);
        assertThat(((Number) trip.get("driving_seconds")).intValue()).isEqualTo(600);
        assertThat(((Number) trip.get("max_speed_kmh")).floatValue()).isEqualTo(30f);
    }

    @Test
    void openTripIsExtendedThenClosed() {
        long tenantId = tenant().getId();
        Device d = device(tenantId);
        Instant floor = Instant.now().minus(Duration.ofHours(24));
        Instant start = Instant.now().minus(Duration.ofMinutes(30)).truncatedTo(ChronoUnit.SECONDS);

        vendorTrack(tenantId, start, Instant.now().minusSeconds(30));
        assertThat(builder.build(tenantId, d, floor)).isEqualTo(1);
        assertThat(onlyTrip(d.getId()).get("end_time")).as("still moving").isNull();
        double before = ((Number) onlyTrip(d.getId()).get("distance_km")).doubleValue();

        // The vendor now reports the trip ending 10 minutes ago.
        vendorTrack(tenantId, start, Instant.now().minus(Duration.ofMinutes(10)));
        assertThat(builder.build(tenantId, d, floor)).isEqualTo(1);
        Map<String, Object> trip = onlyTrip(d.getId());
        assertThat(trip.get("end_time")).isNotNull();
        assertThat(((Number) trip.get("distance_km")).doubleValue()).isLessThan(before);
    }

    @Test
    void nothingIsWrittenWhenTheVendorDoesNotAnswer() {
        long tenantId = tenant().getId();
        Device d = device(tenantId);
        doReturn(VendorResult.failure(VendorStatus.TIMEOUT, null, null, null, true))
                .when(vendor).get(eq(tenantId), eq("/track/getTrackList"), anyMap(), any());

        assertThatThrownBy(() -> builder.build(tenantId, d, Instant.now().minus(Duration.ofHours(24))))
                .as("no local positions either; the poller logs it and tries again next run")
                .isInstanceOf(ApiException.class);
        assertThat(count("SELECT COUNT(*) FROM dbo.trips WHERE device_id = ?", d.getId())).isZero();
    }
}
