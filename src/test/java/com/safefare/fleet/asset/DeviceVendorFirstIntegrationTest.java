package com.safefare.fleet.asset;

import com.safefare.fleet.reference.DeviceModel;
import com.safefare.fleet.reference.DeviceModelRepository;
import com.safefare.fleet.reference.ObjectType;
import com.safefare.fleet.reference.ObjectTypeRepository;
import com.safefare.fleet.reference.ProtocolRepository;
import com.safefare.fleet.support.IntegrationTestBase;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorStatus;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.safefare.fleet.support.VendorFixtures.vehicle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DeviceVendorFirstIntegrationTest extends IntegrationTestBase {

    private static final String LIST = "/vehicle/getChildVehicle";

    @Autowired
    private DeviceGroupRepository groups;
    @Autowired
    private DeviceRepository devices;
    @Autowired
    private DeviceModelRepository models;
    @Autowired
    private ObjectTypeRepository objectTypes;
    @Autowired
    private ProtocolRepository protocols;

    private void vendorList(long tenantId, VendorResult<?> result) {
        doReturn(result).when(vendor).get(eq(tenantId), eq(LIST), anyMap(), any());
    }

    private long devicesOf(long tenantId) {
        return count("SELECT COUNT(*) FROM dbo.devices WHERE tenant_id = ? AND deleted_at IS NULL", tenantId);
    }

    @Test
    void vendorSuccessIsUpsertedByVendorIdWithoutDuplicates() throws Exception {
        Session s = session("ADMIN");
        vendorList(s.tenantId(), VendorResult.success(List.of(
                vehicle(9001, 501, "45171231513", "vehicle-13"),
                vehicle(9002, 501, "45171231514", "vehicle-14")), null));

        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(2))
                    .andExpect(jsonPath("$.extend.source").value("VENDOR"))
                    .andExpect(jsonPath("$.extend.persisted").value(true))
                    .andExpect(jsonPath("$.data[0].vendorVehicleId").value(9001))
                    .andExpect(jsonPath("$.data[0].driver.name").value("driver-One"));
        }
        assertThat(devicesOf(s.tenantId())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM dbo.device_groups WHERE tenant_id = ? AND vendor_group_id = 501", s.tenantId()))
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.devices WHERE tenant_id = ? AND expires_at = '2027-10-25T10:04:52'",
                s.tenantId())).isEqualTo(2);
    }

    @Test
    void transientFailureServesPreviouslySynchronizedData() throws Exception {
        Session s = session("ADMIN");
        vendorList(s.tenantId(), VendorResult.success(List.of(vehicle(9001, 501, "45171231513", "vehicle-13")), null));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer())).andExpect(status().isOk());

        vendorList(s.tenantId(), VendorResult.failure(VendorStatus.NETWORK_ERROR, null, null, null, false));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.extend.source").value("LOCAL"))
                .andExpect(jsonPath("$.extend.stale").value(true))
                .andExpect(jsonPath("$.extend.fallbackReason").value("VENDOR_UNREACHABLE"))
                .andExpect(jsonPath("$.extend.syncedAt").isNotEmpty());

        vendorList(s.tenantId(), VendorResult.failure(VendorStatus.HTTP_SERVER_ERROR, 503, null, null, true));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer()))
                .andExpect(jsonPath("$.extend.fallbackReason").value("VENDOR_ERROR"));
    }

    @Test
    void emptyVendorResultServesLocalDataMarkedAsCached() throws Exception {
        Session s = session("ADMIN");
        vendorList(s.tenantId(), VendorResult.success(List.of(vehicle(9001, 501, "45171231513", "vehicle-13")), null));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer())).andExpect(status().isOk());

        vendorList(s.tenantId(), VendorResult.success(List.of(), null));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer()))
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.extend.source").value("LOCAL"))
                .andExpect(jsonPath("$.extend.fallbackReason").value("VENDOR_EMPTY"));
    }

    @Test
    void noLocalDataGivesExplicitUnavailableResponse() throws Exception {
        Session s = session("ADMIN");
        vendorList(s.tenantId(), VendorResult.notConfigured());
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.extend.errorCode").value("DATA_UNAVAILABLE"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void authValidationAndHttp4xxErrorsAreNotHiddenByFallback() throws Exception {
        Session s = session("ADMIN");
        vendorList(s.tenantId(), VendorResult.success(List.of(vehicle(9001, 501, "45171231513", "vehicle-13")), null));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer())).andExpect(status().isOk());

        vendorList(s.tenantId(), VendorResult.failure(VendorStatus.AUTH_FAILED, 200, 504, "bad key", true));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer()))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.extend.errorCode").value("VENDOR_AUTH_FAILED"));

        vendorList(s.tenantId(), VendorResult.failure(VendorStatus.PERMISSION_DENIED, 200, 401, null, true));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer())).andExpect(status().isForbidden());

        vendorList(s.tenantId(), VendorResult.failure(VendorStatus.HTTP_CLIENT_ERROR, 400, null, null, true));
        String body = mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer()))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("bad key");
    }

    @Test
    void tenantIsolationIsCheckedBeforeAnyVendorCall() throws Exception {
        Session a = session("ADMIN");
        Session b = session("ADMIN");
        vendorList(b.tenantId(), VendorResult.success(List.of(vehicle(9001, 501, "45171231513", "vehicle-13")), null));
        mvc.perform(get("/api/v1/devices").header("Authorization", b.bearer())).andExpect(status().isOk());
        long deviceOfB = devices.findAllActive(b.tenantId()).get(0).getId();

        mvc.perform(get("/api/v1/devices/" + deviceOfB).header("Authorization", a.bearer())).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/devices/" + deviceOfB).header("Authorization", a.bearer())).andExpect(status().isNotFound());
        verify(vendor, never()).get(eq(a.tenantId()), eq("/vehicle/getVehicle"), anyMap(), any());
        verify(vendor, never()).get(eq(a.tenantId()), eq("/vehicle/delVehicle"), anyMap(), any());
    }

    // ---- writes ---------------------------------------------------------------------------------

    private Map<String, Object> deviceRequest(long groupId, String terminalNo) {
        Map<String, Object> m = new HashMap<>();
        m.put("groupId", groupId);
        m.put("name", "IT Truck");
        m.put("terminalNo", terminalNo);
        m.put("modelName", "IT-MODEL");
        m.put("protocol", 1);
        m.put("objectTypeId", 99001);
        m.put("cameraCount", 4);
        m.put("serviceCode", "000000");
        return m;
    }

    private long linkedGroup(long tenantId) {
        DeviceModel model = new DeviceModel("IT-MODEL");
        model.getProtocols().add(protocols.findById((short) 1).orElseThrow());
        models.save(model);
        objectTypes.save(new ObjectType(99001, "IT Car", (short) 1));
        return groups.save(new DeviceGroup(tenantId, 777L, "IT Group")).getId();
    }

    @Test
    void createWritesToVendorFirstAndStoresTheConfirmedDevice() throws Exception {
        Session s = session("ADMIN");
        long groupId = linkedGroup(s.tenantId());
        doReturn(VendorResult.success(vehicle(9100, 777, "13265326521", "IT Truck"), null))
                .when(vendor).post(eq(s.tenantId()), eq("/vehicle/addVehicle"), any(), any());

        postJson("/api/v1/devices", s.token(), deviceRequest(groupId, "13265326521"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.vendorVehicleId").value(9100))
                .andExpect(jsonPath("$.data.groupId").value(groupId));
        assertThat(count("SELECT COUNT(*) FROM dbo.devices WHERE tenant_id = ? AND vendor_vehicle_id = 9100", s.tenantId()))
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND action = 'DEVICE_CREATE' AND after_data LIKE '%000000%'",
                s.tenantId())).as("serviceCode must not be audited").isZero();
    }

    @Test
    void uncertainOrRejectedVendorWritesChangeNothingLocally() throws Exception {
        Session s = session("ADMIN");
        long groupId = linkedGroup(s.tenantId());

        doReturn(VendorResult.failure(VendorStatus.TIMEOUT, null, null, null, true))
                .when(vendor).post(eq(s.tenantId()), eq("/vehicle/addVehicle"), any(), any());
        postJson("/api/v1/devices", s.token(), deviceRequest(groupId, "13265326521"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.extend.errorCode").value("VENDOR_OUTCOME_UNKNOWN"));

        doReturn(VendorResult.failure(VendorStatus.BAD_REQUEST, 200, 400, "param error", true))
                .when(vendor).post(eq(s.tenantId()), eq("/vehicle/addVehicle"), any(), any());
        postJson("/api/v1/devices", s.token(), deviceRequest(groupId, "13265326521"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("VENDOR_REQUEST_REJECTED"));

        doReturn(VendorResult.notConfigured()).when(vendor).post(anyLong(), anyString(), any(), any());
        postJson("/api/v1/devices", s.token(), deviceRequest(groupId, "13265326521"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.extend.errorCode").value("VENDOR_NOT_CONFIGURED"));

        assertThat(devicesOf(s.tenantId())).isZero();
    }

    @Test
    void documentedTerminalNumberRulesAreValidatedBeforeCallingTheVendor() throws Exception {
        Session s = session("ADMIN");
        long groupId = linkedGroup(s.tenantId());
        postJson("/api/v1/devices", s.token(), deviceRequest(groupId, "132653265211234"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_VALUE"));
        verify(vendor, never()).post(anyLong(), eq("/vehicle/addVehicle"), any(), any());
    }

    @Test
    void confirmedDeleteIsSoftAndExcludedFromLaterFallback() throws Exception {
        Session s = session("ADMIN");
        vendorList(s.tenantId(), VendorResult.success(List.of(
                vehicle(9001, 501, "45171231513", "vehicle-13"), vehicle(9002, 501, "45171231514", "vehicle-14")), null));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer())).andExpect(status().isOk());
        long id = devices.findByTenantIdAndVendorVehicleId(s.tenantId(), 9001L).orElseThrow().getId();

        doReturn(VendorResult.success(null, null)).when(vendor).get(eq(s.tenantId()), eq("/vehicle/delVehicle"), anyMap(), any());
        mvc.perform(delete("/api/v1/devices/" + id).header("Authorization", s.bearer())).andExpect(status().isOk());

        vendorList(s.tenantId(), VendorResult.failure(VendorStatus.TIMEOUT, null, null, null, true));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer()))
                .andExpect(jsonPath("$.extend.source").value("LOCAL"))
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data[0].vendorVehicleId").value(9002));
    }

    @Test
    void groupDeleteRequiresCascadeConfirmationWhenDevicesExist() throws Exception {
        Session s = session("ADMIN");
        vendorList(s.tenantId(), VendorResult.success(List.of(vehicle(9001, 501, "45171231513", "vehicle-13")), null));
        mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer())).andExpect(status().isOk());
        long groupId = groups.findByTenantIdAndVendorGroupId(s.tenantId(), 501L).orElseThrow().getId();

        mvc.perform(delete("/api/v1/groups/" + groupId).header("Authorization", s.bearer()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.extend.errorCode").value("GROUP_HAS_DEVICES"));
        verify(vendor, never()).get(anyLong(), eq("/group/remove"), anyMap(), any());

        doReturn(VendorResult.success(null, null)).when(vendor).get(eq(s.tenantId()), eq("/group/remove"), anyMap(), any());
        mvc.perform(delete("/api/v1/groups/" + groupId).param("cascadeDevices", "true").header("Authorization", s.bearer()))
                .andExpect(status().isOk());
        assertThat(devicesOf(s.tenantId())).isZero();
    }

    @Test
    void groupCreateWithoutReturnedIdIsResolvedByName() throws Exception {
        Session s = session("ADMIN");
        doReturn(VendorResult.success(null, null)).when(vendor).post(eq(s.tenantId()), eq("/group/add"), any(), any());
        doReturn(VendorResult.success(List.of(new VendorDtos.Group(880L, "Night Shift", null, null)), null))
                .when(vendor).get(eq(s.tenantId()), eq("/group/list"), anyMap(), any());

        postJson("/api/v1/groups", s.token(), Map.of("name", "Night Shift"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.vendorGroupId").value(880));
    }

    @Test
    void safeFareAdminCreatesGroupInSelectedTenantWithoutOwner() throws Exception {
        Session s = session("ADMIN");
        PlatformSession p = platform();
        doReturn(VendorResult.success(null, null)).when(vendor).post(eq(s.tenantId()), eq("/group/add"), any(), any());
        doReturn(VendorResult.success(List.of(new VendorDtos.Group(881L, "Platform Made", null, null)), null))
                .when(vendor).get(eq(s.tenantId()), eq("/group/list"), anyMap(), any());

        // Before the fix the admin was stored as owner_user_id, which violates FK (tenant_id, owner_user_id).
        long id = body(postJson("/api/v1/groups?tenantId=" + s.tenantId(), p.token(), Map.of("name", "Platform Made"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.vendorGroupId").value(881))).at("/data/id").asLong();
        assertThat(count("SELECT COUNT(*) FROM dbo.device_groups WHERE id = ? AND tenant_id = ? AND owner_user_id IS NULL",
                id, s.tenantId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND actor_user_id = ? AND action = 'GROUP_CREATE'",
                s.tenantId(), p.user().getId())).isEqualTo(1);
    }
}
