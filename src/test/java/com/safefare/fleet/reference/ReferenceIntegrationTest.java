package com.safefare.fleet.reference;

import com.safefare.fleet.support.IntegrationTestBase;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorStatus;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReferenceIntegrationTest extends IntegrationTestBase {

    @Autowired
    private AlarmTypeRepository alarmTypes;

    @Test
    void alarmTypeSyncNeverOverwritesLocallyManagedAttributes() throws Exception {
        // Shared reference data is managed by the Safe-Fare Admin (reference.manage is a platform permission);
        // vendor-backed reads run in the selected tenant.
        PlatformSession admin = platform();
        long tenantId = tenant().getId();
        doReturn(VendorResult.success(List.of(new VendorDtos.AlarmType("IT Forward Collision", 990206, 2, "IT_FCW")), null))
                .when(vendor).get(eq(tenantId), eq("/alarm/getAlarmType"), anyMap(), any());

        mvc.perform(get("/api/v1/reference/alarm-types").param("category", "2").header("Authorization", admin.bearer())
                        .header(TENANT_HEADER, tenantId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.extend.source").value("VENDOR"));
        mvc.perform(patch("/api/v1/reference/alarm-types/990206").header("Authorization", admin.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("defaultSeverity", 1))))
                .andExpect(status().isOk());

        doReturn(VendorResult.success(List.of(new VendorDtos.AlarmType("IT Forward Collision v2", 990206, 2, "IT_FCW")), null))
                .when(vendor).get(eq(tenantId), eq("/alarm/getAlarmType"), anyMap(), any());
        mvc.perform(get("/api/v1/reference/alarm-types").header("Authorization", admin.bearer()).header(TENANT_HEADER, tenantId))
                .andExpect(status().isOk());

        AlarmType stored = alarmTypes.findById(990206).orElseThrow();
        assertThat(stored.getLabel()).isEqualTo("IT Forward Collision v2");
        assertThat(stored.getDefaultSeverity()).isEqualTo((short) 1);
    }

    @Test
    void alarmTypesFilterBySeverityAndCarryTheSeverityName() throws Exception {
        PlatformSession admin = platform();
        long tenantId = tenant().getId();
        doReturn(VendorResult.success(List.of(new VendorDtos.AlarmType("IT SOS", 990025, 3, "IT_SOS")), null))
                .when(vendor).get(eq(tenantId), eq("/alarm/getAlarmType"), anyMap(), any());
        mvc.perform(get("/api/v1/reference/alarm-types").header("Authorization", admin.bearer()).header(TENANT_HEADER, tenantId))
                .andExpect(status().isOk());
        mvc.perform(patch("/api/v1/reference/alarm-types/990025").header("Authorization", admin.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"defaultSeverity\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.severityName").value("CRITICAL"));

        String critical = mvc.perform(get("/api/v1/reference/alarm-types").param("severity", "1")
                        .header("Authorization", admin.bearer()).header(TENANT_HEADER, tenantId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == 990025)].severityName").value("CRITICAL"))
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(critical).at("/data")).allSatisfy(t -> {
            assertThat(t.at("/defaultSeverity").asInt()).isEqualTo(1);
            assertThat(t.at("/severityName").asText()).isEqualTo("CRITICAL");
        });

        String others = mvc.perform(get("/api/v1/reference/alarm-types").param("severity", "3,4")
                        .header("Authorization", admin.bearer()).header(TENANT_HEADER, tenantId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(others).at("/data")).noneMatch(t -> t.at("/id").asInt() == 990025)
                .allMatch(t -> t.at("/defaultSeverity").asInt() >= 3);

        mvc.perform(get("/api/v1/reference/alarm-types").param("severity", "5")
                        .header("Authorization", admin.bearer()).header(TENANT_HEADER, tenantId))
                .andExpect(status().isBadRequest());
    }

    @Test
    void referenceDataFallsBackAndOperatorsCannotEditSharedData() throws Exception {
        Session operator = session("OPERATOR");
        doReturn(VendorResult.success(List.of(new VendorDtos.TerminalType("IT-ED02R",
                List.of(new VendorDtos.ProtocolOption("808", 1)))), null))
                .when(vendor).get(eq(operator.tenantId()), eq("/vehicle/getTerminalType"), anyMap(), any());
        mvc.perform(get("/api/v1/reference/device-models").header("Authorization", operator.bearer()))
                .andExpect(jsonPath("$.extend.source").value("VENDOR"));

        doReturn(VendorResult.failure(VendorStatus.VENDOR_FAILURE, 200, 500, null, true))
                .when(vendor).get(eq(operator.tenantId()), eq("/vehicle/getTerminalType"), anyMap(), any());
        String body = mvc.perform(get("/api/v1/reference/device-models").header("Authorization", operator.bearer()))
                .andExpect(jsonPath("$.extend.source").value("LOCAL"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("IT-ED02R");

        mvc.perform(patch("/api/v1/reference/alarm-types/1").header("Authorization", operator.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":false}"))
                .andExpect(status().isForbidden());
    }
}
