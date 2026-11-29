package com.safefare.fleet.alarm;

import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceGroup;
import com.safefare.fleet.asset.DeviceGroupRepository;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.reference.AlarmType;
import com.safefare.fleet.reference.AlarmTypeRepository;
import com.safefare.fleet.support.IntegrationTestBase;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorStatus;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static com.safefare.fleet.support.VendorFixtures.adas;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AlarmIntegrationTest extends IntegrationTestBase {

    private static final int ADAS_TYPE = 990207;
    private static final int ROUTINE_TYPE = 990017;

    @Autowired
    private DeviceGroupRepository groups;
    @Autowired
    private DeviceRepository devices;
    @Autowired
    private AlarmTypeRepository alarmTypes;

    private Session s;
    private Device device;

    @BeforeEach
    void fixtures() throws Exception {
        s = session("OPERATOR");
        DeviceGroup g = groups.save(new DeviceGroup(s.tenantId(), 501L, "IT Group"));
        Device linked = new Device(s.tenantId(), g.getId(), "13600000003", "testVehicle", (short) 1);
        linked.setVendorVehicleId(96L);
        device = devices.save(linked);
        type(ADAS_TYPE, "IT_RD", "Road Departure", (short) 2, (short) 2);
        type(ROUTINE_TYPE, "IT_OVERSPEED", "IT Overspeed", AlarmType.CATEGORY_GENERAL, (short) 3);
    }

    private void type(int id, String code, String label, short category, short severity) {
        AlarmType t = new AlarmType(id);
        t.setCode(code);
        t.setLabel(label);
        t.setCategory(category);
        t.setDefaultSeverity(severity);
        alarmTypes.save(t);
    }

    private String ai() throws Exception {
        return mvc.perform(get("/api/v1/alarms/ai").header("Authorization", s.bearer())
                        .param("from", "2026-10-24T00:00:00Z").param("to", "2026-10-24T23:59:59Z")
                        .param("alarmTypeIds", String.valueOf(ADAS_TYPE)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    @Test
    void aiEventsAreUpsertedByVendorAlarmIdWithMediaLinks() throws Exception {
        doReturn(VendorResult.success(List.of(adas("1717013641667051520", "13600000003", ADAS_TYPE, "2026-10-24 11:02:02")), 1L))
                .when(vendor).post(eq(s.tenantId()), eq("/alarm/recentlyAdasList"), any(), any());
        ai();
        String body = ai();
        assertThat(body).contains("\"source\":\"VENDOR\"").contains("\"severity\":2").contains("a.mp4");
        assertThat(count("SELECT COUNT(*) FROM dbo.alarms WHERE tenant_id = ? AND vendor_alarm_id = '1717013641667051520'",
                s.tenantId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.alarm_media WHERE tenant_id = ?", s.tenantId())).isEqualTo(2);

        doReturn(VendorResult.failure(VendorStatus.NETWORK_ERROR, null, null, null, false))
                .when(vendor).post(eq(s.tenantId()), eq("/alarm/recentlyAdasList"), any(), any());
        mvc.perform(get("/api/v1/alarms/ai").header("Authorization", s.bearer())
                        .param("from", "2026-10-24T00:00:00Z").param("to", "2026-10-24T23:59:59Z")
                        .param("alarmTypeIds", String.valueOf(ADAS_TYPE)))
                .andExpect(jsonPath("$.extend.source").value("LOCAL"))
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data[0].deviceId").value(device.getId()))
                .andExpect(jsonPath("$.data[0].videoUrl").value("http://vendor.test/a.mp4"))
                .andExpect(jsonPath("$.data[0].alarmTime").value("2026-10-24T16:32:02+05:30"));
    }

    @Test
    void vendorPathsAreReturnedAsFullLinksAndStoredUnchanged() throws Exception {
        String base = "https://y.gpstracktech.com/workoss/adas/";
        doReturn(VendorResult.success(List.of(new VendorDtos.AdasAlarm("1717013641667051599", 96L, "13600000003", "testVehicle",
                "Italy", ADAS_TYPE, "Road Departure", "2026-10-24 11:02:02", 2, null, "/workoss/adas/a.mp4",
                "/workoss/adas/a.jpg", "ED02R", "3s", null, "47", "114.340333", "23.012366")), 1L))
                .when(vendor).post(eq(s.tenantId()), eq("/alarm/recentlyAdasList"), any(), any());

        ai();
        assertThat(ai()).contains(base + "a.mp4").contains(base + "a.jpg");

        // The next poll must still find the stored value, otherwise each attachment would be stored again.
        assertThat(count("SELECT COUNT(*) FROM dbo.alarm_media WHERE tenant_id = ?", s.tenantId())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM dbo.alarm_media WHERE tenant_id = ? AND vendor_url = '/workoss/adas/a.jpg'",
                s.tenantId())).isEqualTo(1);

        doReturn(VendorResult.failure(VendorStatus.NETWORK_ERROR, null, null, null, false))
                .when(vendor).post(eq(s.tenantId()), eq("/alarm/recentlyAdasList"), any(), any());
        assertThat(ai()).contains("\"source\":\"LOCAL\"").contains(base + "a.mp4").contains(base + "a.jpg");

        Long alarm = jdbc.queryForObject("SELECT id FROM dbo.alarms WHERE tenant_id = ?", Long.class, s.tenantId());
        assertThat(mvc.perform(get("/api/v1/alerts/" + alarm + "/evidence").header("Authorization", s.bearer()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .contains(base + "a.mp4").contains(base + "a.jpg");
    }

    @Test
    void routineAlarmsAreStoredOnlyWhenUnambiguous() throws Exception {
        doReturn(VendorResult.success(List.of(
                new VendorDtos.RoutineAlarm("testVehicle", "13600000003", "Test11", "IT Overspeed", "2026-10-24 10:00:00",
                        "-", "60.0", "30.0", "0.0", "111.409216,43.189065", "-"),
                new VendorDtos.RoutineAlarm("testVehicle", "13600000003", "Test11", "IT Overspeed",
                        "Tue Oct 24 17:36:49 CST 2026", "-", "61.0", "30.0", "0.0", "111.4,43.1", "-")), 2L))
                .when(vendor).post(eq(s.tenantId()), eq("/alarm/getAlarmInfo"), any(), any());

        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/v1/alarms/routine").header("Authorization", s.bearer())
                            .param("from", "2026-10-24T00:00:00Z").param("to", "2026-10-24T23:59:59Z")
                            .param("alarmTypeIds", String.valueOf(ROUTINE_TYPE)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(2))
                    .andExpect(jsonPath("$.data[0].alarmTypeId").value(ROUTINE_TYPE))
                    .andExpect(jsonPath("$.data[1].id").doesNotExist())
                    .andExpect(jsonPath("$.data[1].vendorAlarmTime").value("Tue Oct 24 17:36:49 CST 2026"));
        }
        assertThat(count("SELECT COUNT(*) FROM dbo.alarms WHERE tenant_id = ?", s.tenantId()))
                .as("only the alarm with an unambiguous time is stored, once").isEqualTo(1);
    }
}
