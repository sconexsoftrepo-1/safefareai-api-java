package com.safefare.fleet.vehicle;

import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceGroup;
import com.safefare.fleet.reference.DeviceModel;
import com.safefare.fleet.reference.DeviceModelRepository;
import com.safefare.fleet.reference.ObjectType;
import com.safefare.fleet.reference.ObjectTypeRepository;
import com.safefare.fleet.reference.ProtocolRepository;
import com.safefare.fleet.support.OperationsTestBase;
import com.safefare.fleet.support.VendorFixtures;
import com.safefare.fleet.user.User;
import com.safefare.fleet.vendor.VendorResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Vehicle registry (POST/GET /api/v1/vehicles) and device-vehicle linking through the device create/update APIs. */
class VehicleIntegrationTest extends OperationsTestBase {

    private static final String VEHICLES = "/api/v1/vehicles";

    @Autowired
    private DeviceModelRepository models;
    @Autowired
    private ObjectTypeRepository objectTypes;
    @Autowired
    private ProtocolRepository protocols;

    private long vehicle(Session s, String number, Object... extra) throws Exception {
        Map<String, Object> body = map(extra);
        body.put("vehicleNumber", number);
        return data(postAs(s.token(), VEHICLES, body).andExpect(status().isCreated())).path("id").asLong();
    }

    /** Fits a device in the vehicle directly in the database (independent of the device API). */
    private Device fitted(Session s, long vehicleId, String deviceName) {
        Device d = device(s, deviceName);
        jdbc.update("UPDATE dbo.devices SET vehicle_id = ? WHERE id = ?", vehicleId, d.getId());
        return d;
    }

    private long vehicleIdOfDevice(long deviceId) {
        entityManager.flush();
        Long v = jdbc.queryForObject("SELECT vehicle_id FROM dbo.devices WHERE id = ?", Long.class, deviceId);
        return v == null ? 0 : v;
    }

    // ---- vehicle registry ----------------------------------------------------------------------

    @Test
    void registerNormalisesNumbersAndIsReadableById() throws Exception {
        Session s = session("ADMIN");
        long id = data(postAs(s.token(), VEHICLES, map("vehicleNumber", "  ts09ab1234 ", "vehicleType", "BUS",
                "make", "Ashok Leyland", "model", "Viking", "yearOfManufacture", 2022, "chassisNumber", "mat123x",
                "color", "White"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.vehicleNumber").value("TS09AB1234"))
                .andExpect(jsonPath("$.data.chassisNumber").value("MAT123X"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.deviceAssigned").value(false))
                .andExpect(jsonPath("$.data.device").doesNotExist()))
                .path("id").asLong();

        getAs(s.token(), VEHICLES + "/" + id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.make").value("Ashok Leyland"))
                .andExpect(jsonPath("$.data.yearOfManufacture").value(2022));
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND action = 'VEHICLE_CREATE' AND entity_id = ?",
                s.tenantId(), String.valueOf(id))).isEqualTo(1);
    }

    @Test
    void duplicateNumberIsRejectedIgnoringCaseAndSpaces() throws Exception {
        Session s = session("ADMIN");
        vehicle(s, "TS09AB1234");
        postAs(s.token(), VEHICLES, map("vehicleNumber", " ts09ab1234"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.extend.errorCode").value("DUPLICATE"));

        // Another tenant may register the same number.
        vehicle(session("ADMIN"), "TS09AB1234");
    }

    @Test
    void invalidBodiesAreRejected() throws Exception {
        Session s = session("ADMIN");
        postAs(s.token(), VEHICLES, map("vehicleNumber", " ")).andExpect(status().isBadRequest());
        postAs(s.token(), VEHICLES, map("vehicleNumber", "X".repeat(21))).andExpect(status().isBadRequest());
        postAs(s.token(), VEHICLES, map("vehicleNumber", "AP01", "status", "BROKEN")).andExpect(status().isBadRequest());
        postAs(s.token(), VEHICLES, map("vehicleNumber", "AP01", "yearOfManufacture", 1850)).andExpect(status().isBadRequest());
        int future = LocalDate.now(ZoneOffset.UTC).getYear() + 2;
        postAs(s.token(), VEHICLES, map("vehicleNumber", "AP01", "yearOfManufacture", future))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("INVALID_VALUE"));
        assertThat(count("SELECT COUNT(*) FROM dbo.vehicles WHERE tenant_id = ?", s.tenantId())).isZero();
    }

    @Test
    void listFiltersByStatusTypeKeywordAndDeviceAssignment() throws Exception {
        Session s = session("ADMIN");
        long fittedId = vehicle(s, "AP01AA0001", "vehicleType", "BUS", "make", "Tata");
        vehicle(s, "AP01AA0002", "vehicleType", "BUS", "make", "Eicher");
        vehicle(s, "AP01AA0003", "vehicleType", "VAN", "status", "INACTIVE");
        Device d = fitted(s, fittedId, "Bus One");

        getAs(s.token(), VEHICLES).andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.data[0].vehicleNumber").value("AP01AA0001"))
                .andExpect(jsonPath("$.data[0].deviceAssigned").value(true))
                .andExpect(jsonPath("$.data[0].device.id").value(d.getId()))
                .andExpect(jsonPath("$.data[0].device.terminalNo").value(d.getTerminalNo()))
                .andExpect(jsonPath("$.data[0].tenantId").value(s.tenantId()));
        getAs(s.token(), VEHICLES, "status", "INACTIVE").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data[0].vehicleNumber").value("AP01AA0003"));
        getAs(s.token(), VEHICLES, "vehicleType", "BUS").andExpect(jsonPath("$.total").value(2));
        getAs(s.token(), VEHICLES, "keyword", "eich").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data[0].vehicleNumber").value("AP01AA0002"));
        getAs(s.token(), VEHICLES, "assigned", "true").andExpect(jsonPath("$.total").value(1));
        getAs(s.token(), VEHICLES, "assigned", "false").andExpect(jsonPath("$.total").value(2));
        getAs(s.token(), VEHICLES, "pageSize", "1", "pageNumber", "2").andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].vehicleNumber").value("AP01AA0002"));
    }

    @Test
    void availableExcludesFittedAndInactiveVehiclesAndDeletedDevicesFreeTheirVehicle() throws Exception {
        Session s = session("ADMIN");
        long fittedId = vehicle(s, "AP02BB0001");
        vehicle(s, "AP02BB0002");
        vehicle(s, "AP02BB0003", "status", "INACTIVE");
        Device d = fitted(s, fittedId, "Van One");

        getAs(s.token(), VEHICLES + "/available").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data[0].vehicleNumber").value("AP02BB0002"));

        jdbc.update("UPDATE dbo.devices SET deleted_at = SYSUTCDATETIME() WHERE id = ?", d.getId());
        getAs(s.token(), VEHICLES + "/available").andExpect(jsonPath("$.total").value(2));
        getAs(s.token(), VEHICLES + "/" + fittedId).andExpect(jsonPath("$.data.deviceAssigned").value(false));
    }

    @Test
    void vehiclesAreIsolatedPerTenant() throws Exception {
        Session a = session("ADMIN");
        Session b = session("ADMIN");
        long ofA = vehicle(a, "KA01CC0001");

        getAs(b.token(), VEHICLES + "/" + ofA).andExpect(status().isNotFound());
        getAs(b.token(), VEHICLES).andExpect(jsonPath("$.total").value(0));
        getAs(b.token(), VEHICLES + "/available").andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void readAndCreateNeedTheirOwnPermissions() throws Exception {
        Session reader = sessionWith("OPERATOR", "vehicle.read");
        getAs(reader.token(), VEHICLES).andExpect(status().isOk());
        postAs(reader.token(), VEHICLES, map("vehicleNumber", "TN01DD0001")).andExpect(status().isForbidden());

        Session none = sessionWith("OPERATOR", "device.read");
        getAs(none.token(), VEHICLES).andExpect(status().isForbidden());
        getAs(none.token(), VEHICLES + "/available").andExpect(status().isForbidden());
        getAs(none.token(), VEHICLES + "/1").andExpect(status().isForbidden());
    }

    @Test
    void safeFareAdminMustSelectATenantToRegister() throws Exception {
        Session s = session("ADMIN");
        PlatformSession p = platform();
        postAs(p.token(), VEHICLES, map("vehicleNumber", "DL01EE0001")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("TENANT_REQUIRED"));

        postAs(p.token(), VEHICLES + "?tenantId=" + s.tenantId(), map("vehicleNumber", "DL01EE0001"))
                .andExpect(status().isCreated());
        assertThat(count("SELECT COUNT(*) FROM dbo.vehicles WHERE tenant_id = ? AND vehicle_number = 'DL01EE0001'",
                s.tenantId())).isEqualTo(1);
    }

    // ---- device-vehicle linking (POST / PUT /api/v1/devices) ------------------------------------

    private long linkedGroup(long tenantId) {
        DeviceModel model = new DeviceModel("IT-MODEL");
        model.getProtocols().add(protocols.findById((short) 1).orElseThrow());
        models.save(model);
        objectTypes.save(new ObjectType(99001, "IT Car", (short) 1));
        return groups.save(new DeviceGroup(tenantId, 777L, "IT Group")).getId();
    }

    private Map<String, Object> deviceRequest(long groupId, String terminalNo, Object... extra) {
        Map<String, Object> m = map(extra);
        m.put("groupId", groupId);
        m.put("name", "IT Truck");
        m.put("terminalNo", terminalNo);
        m.put("modelName", "IT-MODEL");
        m.put("protocol", 1);
        m.put("objectTypeId", 99001);
        m.put("cameraCount", 4);
        m.put("confirmChargeableChange", true);
        return m;
    }

    private void vendorAccepts(Session s, long vendorVehicleId, String terminalNo) {
        doReturn(VendorResult.success(VendorFixtures.vehicle(vendorVehicleId, 777, terminalNo, "IT Truck"), null))
                .when(vendor).post(eq(s.tenantId()), eq("/vehicle/addVehicle"), any(), any());
        doReturn(VendorResult.success(null, null))
                .when(vendor).post(eq(s.tenantId()), eq("/vehicle/updateVehicle"), any(), any());
    }

    /** A device created through the API (vendor stubbed), optionally fitted in a vehicle. */
    private long createDevice(Session s, long groupId, long vendorId, String terminalNo, Long vehicleId) throws Exception {
        vendorAccepts(s, vendorId, terminalNo);
        return data(postAs(s.token(), "/api/v1/devices", deviceRequest(groupId, terminalNo, "vehicleId", vehicleId))
                .andExpect(status().isCreated())).path("id").asLong();
    }

    @Test
    void createWithVehicleIdFitsTheDevice() throws Exception {
        Session s = session("ADMIN");
        long groupId = linkedGroup(s.tenantId());
        long vehicleId = vehicle(s, "TS07FF0001");
        vendorAccepts(s, 9100, "13265326521");

        long deviceId = data(postAs(s.token(), "/api/v1/devices", deviceRequest(groupId, "13265326521", "vehicleId", vehicleId))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.vehicleId").value(vehicleId))).path("id").asLong();

        assertThat(vehicleIdOfDevice(deviceId)).isEqualTo(vehicleId);
        getAs(s.token(), VEHICLES + "/" + vehicleId)
                .andExpect(jsonPath("$.data.deviceAssigned").value(true))
                .andExpect(jsonPath("$.data.device.id").value(deviceId));
        getAs(s.token(), VEHICLES + "/available").andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void createWithoutVehicleIdLeavesTheDeviceUnlinked() throws Exception {
        Session s = session("ADMIN");
        long groupId = linkedGroup(s.tenantId());
        vendorAccepts(s, 9101, "13265326522");
        postAs(s.token(), "/api/v1/devices", deviceRequest(groupId, "13265326522"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.vehicleId").doesNotExist());
    }

    @Test
    void invalidVehicleLinksAreRejectedBeforeTheVendorIsCalled() throws Exception {
        Session s = session("ADMIN");
        long groupId = linkedGroup(s.tenantId());
        long taken = vehicle(s, "TS07GG0001");
        long inactive = vehicle(s, "TS07GG0002", "status", "INACTIVE");
        long ofOtherTenant = vehicle(session("ADMIN"), "TS07GG0003");
        fitted(s, taken, "Already Fitted");

        postAs(s.token(), "/api/v1/devices", deviceRequest(groupId, "13265326523", "vehicleId", taken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.extend.errorCode").value("RESOURCE_IN_USE"));
        postAs(s.token(), "/api/v1/devices", deviceRequest(groupId, "13265326523", "vehicleId", inactive))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.extend.errorCode").value("OPERATION_NOT_ALLOWED"));
        postAs(s.token(), "/api/v1/devices", deviceRequest(groupId, "13265326523", "vehicleId", ofOtherTenant))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("INVALID_REFERENCE"));
        postAs(s.token(), "/api/v1/devices", deviceRequest(groupId, "13265326523", "vehicleId", 999_999_999L))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("INVALID_REFERENCE"));

        verify(vendor, never()).post(anyLong(), eq("/vehicle/addVehicle"), any(), any());
    }

    @Test
    void updateKeepsMovesAndUnlinksTheVehicle() throws Exception {
        Session s = session("ADMIN");
        long groupId = linkedGroup(s.tenantId());
        long first = vehicle(s, "MH12HH0001");
        long second = vehicle(s, "MH12HH0002");
        String terminal = "13265326524";
        long deviceId = createDevice(s, groupId, 9102, terminal, first);
        String url = "/api/v1/devices/" + deviceId;

        // vehicleId omitted: the current link is kept.
        putAs(s.token(), url, deviceRequest(groupId, terminal, "remark", "edited"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.vehicleId").value(first));
        assertThat(vehicleIdOfDevice(deviceId)).isEqualTo(first);

        // Re-sending the same vehicle is accepted even after the vehicle became INACTIVE.
        jdbc.update("UPDATE dbo.vehicles SET status = 'INACTIVE' WHERE id = ?", first);
        putAs(s.token(), url, deviceRequest(groupId, terminal, "vehicleId", first))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.vehicleId").value(first));

        // Moving to another vehicle frees the first one.
        putAs(s.token(), url, deviceRequest(groupId, terminal, "vehicleId", second))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.vehicleId").value(second));
        getAs(s.token(), VEHICLES + "/" + first).andExpect(jsonPath("$.data.deviceAssigned").value(false));
        getAs(s.token(), VEHICLES + "/" + second).andExpect(jsonPath("$.data.device.id").value(deviceId));

        // Both fields together are ambiguous.
        putAs(s.token(), url, deviceRequest(groupId, terminal, "vehicleId", second, "unlinkVehicle", true))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("INVALID_VALUE"));

        putAs(s.token(), url, deviceRequest(groupId, terminal, "unlinkVehicle", true))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.vehicleId").doesNotExist());
        assertThat(vehicleIdOfDevice(deviceId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND action = 'DEVICE_UPDATE' AND entity_id = ?",
                s.tenantId(), String.valueOf(deviceId))).isEqualTo(4);
    }

    @Test
    void updateCannotTakeAVehicleFittedWithAnotherDevice() throws Exception {
        Session s = session("ADMIN");
        long groupId = linkedGroup(s.tenantId());
        long vehicleId = vehicle(s, "GJ05JJ0001");
        Device other = fitted(s, vehicleId, "Other Device");
        String terminal = "13265326525";
        long deviceId = createDevice(s, groupId, 9103, terminal, null);

        putAs(s.token(), "/api/v1/devices/" + deviceId, deviceRequest(groupId, terminal, "vehicleId", vehicleId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.extend.errorCode").value("RESOURCE_IN_USE"));
        verify(vendor, never()).post(anyLong(), eq("/vehicle/updateVehicle"), any(), any());
        assertThat(vehicleIdOfDevice(deviceId)).isZero();
        assertThat(vehicleIdOfDevice(other.getId())).isEqualTo(vehicleId);
    }

    // ---- update / delete -----------------------------------------------------------------------

    @Test
    void updateReplacesAllFieldsAndIsAudited() throws Exception {
        Session s = session("ADMIN");
        long id = vehicle(s, "RJ14KK0001", "make", "Tata", "color", "Red", "remarks", "old");

        putAs(s.token(), VEHICLES + "/" + id, map("vehicleNumber", "rj14kk0009", "make", "Volvo", "status", "INACTIVE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.vehicleNumber").value("RJ14KK0009"))
                .andExpect(jsonPath("$.data.make").value("Volvo"))
                .andExpect(jsonPath("$.data.status").value("INACTIVE"))
                .andExpect(jsonPath("$.data.color").doesNotExist())
                .andExpect(jsonPath("$.data.remarks").doesNotExist());

        // Keeping its own number is not a duplicate.
        putAs(s.token(), VEHICLES + "/" + id, map("vehicleNumber", "RJ14KK0009")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND action = 'VEHICLE_UPDATE' AND entity_id = ?",
                s.tenantId(), String.valueOf(id))).isEqualTo(2);
    }

    @Test
    void updateRejectsNumbersOfOtherVehiclesIncludingDeletedOnes() throws Exception {
        Session s = session("ADMIN");
        long id = vehicle(s, "UP16LL0001");
        vehicle(s, "UP16LL0002");
        long gone = vehicle(s, "UP16LL0003");
        send(delete(VEHICLES + "/" + gone), s.token(), null).andExpect(status().isOk());

        for (String taken : new String[] {"UP16LL0002", "up16ll0003"}) {
            putAs(s.token(), VEHICLES + "/" + id, map("vehicleNumber", taken))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.extend.errorCode").value("DUPLICATE"));
        }
        putAs(s.token(), VEHICLES + "/" + id, map("vehicleNumber", "UP16LL0001", "yearOfManufacture", 1850))
                .andExpect(status().isBadRequest());
        getAs(s.token(), VEHICLES + "/" + id).andExpect(jsonPath("$.data.vehicleNumber").value("UP16LL0001"));
    }

    @Test
    void fittedVehicleCanBeSetInactiveButKeepsItsDevice() throws Exception {
        Session s = session("ADMIN");
        long id = vehicle(s, "HR26MM0001");
        Device d = fitted(s, id, "Fitted");

        putAs(s.token(), VEHICLES + "/" + id, map("vehicleNumber", "HR26MM0001", "status", "INACTIVE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("INACTIVE"))
                .andExpect(jsonPath("$.data.device.id").value(d.getId()));
    }

    @Test
    void deleteIsSoftAndRefusedWhileADeviceIsFitted() throws Exception {
        Session s = session("ADMIN");
        long id = vehicle(s, "PB10NN0001");
        Device d = fitted(s, id, "Fitted");

        send(delete(VEHICLES + "/" + id), s.token(), null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.extend.errorCode").value("RESOURCE_IN_USE"));

        jdbc.update("UPDATE dbo.devices SET vehicle_id = NULL WHERE id = ?", d.getId());
        send(delete(VEHICLES + "/" + id), s.token(), null).andExpect(status().isOk());

        getAs(s.token(), VEHICLES + "/" + id).andExpect(status().isNotFound());
        getAs(s.token(), VEHICLES).andExpect(jsonPath("$.total").value(0));
        send(delete(VEHICLES + "/" + id), s.token(), null).andExpect(status().isNotFound());
        putAs(s.token(), VEHICLES + "/" + id, map("vehicleNumber", "PB10NN0001")).andExpect(status().isNotFound());
        assertThat(count("SELECT COUNT(*) FROM dbo.vehicles WHERE id = ? AND deleted_at IS NOT NULL", id)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND action = 'VEHICLE_DELETE' AND entity_id = ?",
                s.tenantId(), String.valueOf(id))).isEqualTo(1);
    }

    @Test
    void updateAndDeleteAreTenantIsolatedAndNeedTheirOwnPermissions() throws Exception {
        Session a = session("ADMIN");
        long ofA = vehicle(a, "WB02PP0001");
        Session b = session("ADMIN");
        putAs(b.token(), VEHICLES + "/" + ofA, map("vehicleNumber", "WB02PP0001")).andExpect(status().isNotFound());
        send(delete(VEHICLES + "/" + ofA), b.token(), null).andExpect(status().isNotFound());

        Session creator = sessionWith("OPERATOR", "vehicle.read", "vehicle.create");
        long own = vehicle(creator, "WB02PP0002");
        putAs(creator.token(), VEHICLES + "/" + own, map("vehicleNumber", "WB02PP0002")).andExpect(status().isForbidden());
        send(delete(VEHICLES + "/" + own), creator.token(), null).andExpect(status().isForbidden());

        // update / delete work without vehicle.create (the vehicle is created by an ADMIN of the same tenant).
        Session editor = sessionWith("OPERATOR", "vehicle.update", "vehicle.delete");
        User admin = user(editor.tenant(), "ADMIN", "admin@" + editor.tenant().getCode().toLowerCase() + ".test");
        entityManager.flush();
        Session editorsAdmin = new Session(editor.tenant(), admin, login(editor.tenant(), admin.getEmail()));
        long target = vehicle(editorsAdmin, "WB02PP0003");
        putAs(editor.token(), VEHICLES + "/" + target, map("vehicleNumber", "WB02PP0004")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.vehicleNumber").value("WB02PP0004"));
        send(delete(VEHICLES + "/" + target), editor.token(), null).andExpect(status().isOk());
    }
}
