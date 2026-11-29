package com.safefare.fleet.monitor;

import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceGroup;
import com.safefare.fleet.asset.DeviceGroupRepository;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.support.IntegrationTestBase;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorStatus;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static com.safefare.fleet.support.VendorFixtures.point;
import static com.safefare.fleet.support.VendorFixtures.realtime;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TelemetryIntegrationTest extends IntegrationTestBase {

    @Autowired
    private DeviceGroupRepository groups;
    @Autowired
    private DeviceRepository devices;

    private Device device(long tenantId) {
        DeviceGroup g = groups.save(new DeviceGroup(tenantId, 501L, "IT Group"));
        Device d = new Device(tenantId, g.getId(), "45171231513", "vehicle-13", (short) 1);
        d.setVendorVehicleId(43L);
        return devices.save(d);
    }

    @Test
    void realtimeUpsertsLatestStateAndAppendsPositionsOnce() throws Exception {
        Session s = session("OPERATOR");
        Device d = device(s.tenantId());
        doReturn(VendorResult.success(new VendorDtos.RealTimeInfo("1", 0, 1, 0,
                List.of(realtime(43, "45171231513", "2026-10-24 08:00:00", 17.6868, 83.2185))), null))
                .when(vendor).post(eq(s.tenantId()), eq("/monitor/getRealTimeInfo"), any(), any());

        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/v1/monitor/realtime").header("Authorization", s.bearer()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.extend.source").value("VENDOR"))
                    .andExpect(jsonPath("$.data.onlineCount").value(1))
                    .andExpect(jsonPath("$.data.devices[0].deviceId").value(d.getId()))
                    .andExpect(jsonPath("$.data.devices[0].lat").value(17.6868))
                    .andExpect(jsonPath("$.data.devices[0].batteryPct").value(80))
                    .andExpect(jsonPath("$.data.devices[0].sensors.temperature").value("31"));
        }
        assertThat(count("SELECT COUNT(*) FROM dbo.device_latest_state WHERE device_id = ?", d.getId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.device_positions WHERE device_id = ? AND device_time = '2026-10-24T08:00:00'",
                d.getId())).isEqualTo(1);
    }

    @Test
    void realtimeFallsBackToLastKnownState() throws Exception {
        Session s = session("OPERATOR");
        Device d = device(s.tenantId());
        doReturn(VendorResult.success(new VendorDtos.RealTimeInfo("1", 0, 1, 0,
                List.of(realtime(43, "45171231513", "2026-10-24 08:00:00", 17.6868, 83.2185))), null))
                .when(vendor).post(eq(s.tenantId()), eq("/monitor/getRealTimeInfo"), any(), any());
        mvc.perform(get("/api/v1/monitor/realtime").header("Authorization", s.bearer())).andExpect(status().isOk());

        doReturn(VendorResult.failure(VendorStatus.RATE_LIMITED, 200, 503, null, true))
                .when(vendor).post(eq(s.tenantId()), eq("/monitor/getRealTimeInfo"), any(), any());
        mvc.perform(get("/api/v1/monitor/realtime").param("deviceIds", d.getId().toString()).header("Authorization", s.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.extend.source").value("LOCAL"))
                .andExpect(jsonPath("$.extend.fallbackReason").value("VENDOR_RATE_LIMITED"))
                .andExpect(jsonPath("$.data.devices[0].lat").value(17.6868))
                .andExpect(jsonPath("$.data.devices[0].deviceTime").value("2026-10-24T13:30:00+05:30"));
    }

    @Test
    void trackPointsAreStoredOnceAndServedWhenVendorFails() throws Exception {
        Session s = session("OPERATOR");
        Device d = device(s.tenantId());
        VendorDtos.Track track = new VendorDtos.Track(null, List.of(
                point("2026-10-24 08:00:00", 32.029711, 119.619947),
                point("2026-10-24 08:00:30", 32.030000, 119.620000),
                point("2026-10-24 08:01:00", 0, 0)), 3, 1.2, "60", "2026-10-24 08:00:00", "2026-10-24 08:01:00");
        doReturn(VendorResult.success(track, null)).when(vendor).get(eq(s.tenantId()), eq("/track/getTrackList"), anyMap(), any());

        String url = "/api/v1/devices/" + d.getId() + "/track";
        for (int i = 0; i < 2; i++) {
            mvc.perform(get(url).param("from", "2026-10-24T00:00:00Z").param("to", "2026-10-24T23:59:59Z")
                            .header("Authorization", s.bearer()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.extend.source").value("VENDOR"))
                    .andExpect(jsonPath("$.data.pointCount").value(3));
        }
        assertThat(count("SELECT COUNT(*) FROM dbo.device_positions WHERE device_id = ?", d.getId()))
                .as("unlocated (0,0) point is not stored; repeats are ignored").isEqualTo(2);

        doReturn(VendorResult.failure(VendorStatus.TIMEOUT, null, null, null, true))
                .when(vendor).get(eq(s.tenantId()), eq("/track/getTrackList"), anyMap(), any());
        mvc.perform(get(url).param("from", "2026-10-24T00:00:00Z").param("to", "2026-10-24T23:59:59Z")
                        .header("Authorization", s.bearer()))
                .andExpect(jsonPath("$.extend.source").value("LOCAL"))
                .andExpect(jsonPath("$.data.pointCount").value(2))
                .andExpect(jsonPath("$.data.points[0].deviceTime").value("2026-10-24T13:30:00+05:30"));

        mvc.perform(get(url).param("from", "2026-10-01T00:00:00Z").param("to", "2026-10-24T00:00:00Z")
                        .header("Authorization", s.bearer()))
                .andExpect(status().isBadRequest());
    }
}
