package com.safefare.fleet;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.IntegrationTestBase;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorStatus;
import com.safefare.fleet.vendor.dto.VendorDtos;
import com.safefare.fleet.video.VideoRepository;
import com.safefare.fleet.video.VideoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.safefare.fleet.support.VendorFixtures.vehicle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end checks of the vendor 1.9 / 4.x / 5.x / 6.x / 7.1 / 8.x / 9.x / 10.x endpoints against the real
 * schema: repeated vendor reads must not duplicate rows, and stored data must be served when the vendor fails.
 */
class VendorApiIntegrationTest extends IntegrationTestBase {

    private static final String T1 = "45171231513";
    private static final String T2 = "45171231514";
    private static final VendorResult<Object> DOWN = VendorResult.failure(VendorStatus.NETWORK_ERROR, null, null, null, false);

    @Autowired
    private VideoRepository videoJobs;
    @Autowired
    private VideoService videoService;

    /** Two devices synced from the vendor; returns their local ids. */
    private long[] devices(Session s) throws Exception {
        doReturn(VendorResult.success(List.of(vehicle(9001, 501, T1, "vehicle-13"), vehicle(9002, 501, T2, "vehicle-14")), null))
                .when(vendor).get(eq(s.tenantId()), eq("/vehicle/getChildVehicle"), anyMap(), any());
        JsonNode list = body(mvc.perform(get("/api/v1/devices").header("Authorization", s.bearer())).andExpect(status().isOk()));
        return new long[]{list.at("/data/0/id").asLong(), list.at("/data/1/id").asLong()};
    }

    private void vendorPost(Session s, String path, VendorResult<?> result) {
        doReturn(result).when(vendor).post(eq(s.tenantId()), eq(path), any(), any());
    }

    private void vendorGet(Session s, String path, VendorResult<?> result) {
        doReturn(result).when(vendor).get(eq(s.tenantId()), eq(path), anyMap(), any());
    }

    // ---- 5.x reports ------------------------------------------------------------------------------------

    @Test
    void parkingReportIsStoredOnceAndServedWhenTheVendorIsDown() throws Exception {
        Session s = session("ADMIN");
        devices(s);
        vendorPost(s, "/parkingReport/list", VendorResult.success(List.of(new VendorDtos.ActivityPeriod("vehicle-13", T1,
                "ED02R", "Italy", "2026-10-20 11:21:44", "2026-10-20 12:21:44", "1h 0m 0s")), 1L));
        String url = "/api/v1/reports/parking?from=2026-10-20T00:00:00Z&to=2026-10-21T00:00:00Z";
        for (int i = 0; i < 2; i++) {
            mvc.perform(get(url).header("Authorization", s.bearer())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.extend.source").value("VENDOR"))
                    .andExpect(jsonPath("$.data[0].durationSeconds").value(3600));
        }
        assertThat(count("SELECT COUNT(*) FROM dbo.device_activity_periods WHERE tenant_id = ? AND kind = 'PARKING'",
                s.tenantId())).isEqualTo(1);

        vendorPost(s, "/parkingReport/list", DOWN);
        mvc.perform(get(url).header("Authorization", s.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.extend.source").value("LOCAL"))
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data[0].terminalNo").value(T1));
    }

    @Test
    void devicesNotLinkedToTheVendorAreServedLocallyWithoutAVendorCall() throws Exception {
        Session s = session("ADMIN");
        long group = jdbc.queryForObject("INSERT INTO dbo.device_groups (tenant_id, name) OUTPUT INSERTED.id VALUES (?, 'Local')",
                Long.class, s.tenantId());
        long device = jdbc.queryForObject("""
                INSERT INTO dbo.devices (tenant_id, group_id, name, terminal_no, protocol_code) OUTPUT INSERTED.id
                VALUES (?, ?, 'local-only', '45171239999', 1)""", Long.class, s.tenantId(), group);
        mvc.perform(get("/api/v1/reports/parking?from=2026-10-20T00:00:00Z&to=2026-10-21T00:00:00Z&deviceIds=" + device)
                        .header("Authorization", s.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.extend.fallbackReason").value("NOT_LINKED_TO_VENDOR"))
                .andExpect(jsonPath("$.total").value(0));
        postJson("/api/v1/commands", s.token(), Map.of("type", "WAKE_UP", "deviceIds", List.of(device)))
                .andExpect(status().isConflict());
        verify(vendor, never()).post(eq(s.tenantId()), eq("/parkingReport/list"), any(), any());
        verify(vendor, never()).get(eq(s.tenantId()), eq("/command/wakenDevice"), anyMap(), any());
    }

    @Test
    void mileageAndMediaAreDeduplicated() throws Exception {
        Session s = session("ADMIN");
        devices(s);
        vendorPost(s, "/mileageReport/list", VendorResult.success(List.of(new VendorDtos.MileageRow("vehicle-13", T1, "g",
                "yellow", "12.500", "100.000", "112.500", "2026-10-18", "2026-10-24")), 1L));
        vendorPost(s, "/multi/list", VendorResult.success(List.of(new VendorDtos.MediaItem(T1, "vehicle-13", "g", 1, 0, null,
                "2026-10-20 11:39:37", 114.34025, 23.012316, null, null, "/image/20261020/96/96_1.JPG", 0,
                "http://vendor.test/96_1.JPG")), 1L));
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/v1/reports/mileage?from=2026-10-18T00:00:00Z&to=2026-10-24T23:59:59Z")
                    .header("Authorization", s.bearer())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].distanceKm").value(12.5));
            mvc.perform(get("/api/v1/reports/media?from=2026-10-20T00:00:00Z&to=2026-10-21T00:00:00Z")
                    .header("Authorization", s.bearer())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].previewUrl").value("http://vendor.test/96_1.JPG"));
        }
        assertThat(count("SELECT COUNT(*) FROM dbo.device_mileage_reports WHERE tenant_id = ?", s.tenantId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.device_media WHERE tenant_id = ?", s.tenantId())).isEqualTo(1);
    }

    @Test
    void recentRoutineAlarmsUseTheTwentyFourHourEndpoint() throws Exception {
        Session s = session("ADMIN");
        devices(s);
        vendorPost(s, "/alarm/recentlyList", VendorResult.success(List.of(), 0L));
        mvc.perform(get("/api/v1/alarms/routine/recent").header("Authorization", s.bearer())).andExpect(status().isOk());
    }

    // ---- 8.x commands -----------------------------------------------------------------------------------

    @Test
    void commandIsRecordedPerDeviceAndResultIsRefreshed() throws Exception {
        Session s = session("ADMIN");
        long[] ids = devices(s);
        JsonNode answer = json.readTree("""
                {"successList":[{"terminalNo":"%s","commandNo":"cmd-1"}],
                 "failList":[{"terminalNo":"%s","failMsg":"vehicle.offline"}]}""".formatted(T1, T2));
        vendorGet(s, "/command/textDownload", VendorResult.success(answer, null));

        JsonNode sent = body(postJson("/api/v1/commands", s.token(), Map.of("type", "TEXT_MESSAGE",
                "deviceIds", List.of(ids[0], ids[1]), "params", Map.of("text", "Hello driver")))
                .andExpect(status().isCreated()));
        assertThat(sent.at("/data/status").asText()).isEqualTo("PARTIAL");
        assertThat(sent.at("/data/targets").size()).isEqualTo(2);
        long commandId = sent.at("/data/id").asLong();

        vendorGet(s, "/command/getResult", VendorResult.success(new VendorDtos.CommandResult("cmd-1", "SUCCESS", null, 8300,
                null, "vehicle-13", 9001L), null));
        mvc.perform(get("/api/v1/commands/" + commandId).header("Authorization", s.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PARTIAL"))
                .andExpect(jsonPath("$.data.targets[0].status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.targets[1].status").value("FAILED"))
                .andExpect(jsonPath("$.data.targets[1].failReason").value("vehicle.offline"));
        assertThat(count("SELECT COUNT(*) FROM dbo.command_targets WHERE tenant_id = ? AND command_id = ?",
                s.tenantId(), commandId)).isEqualTo(2);
    }

    @Test
    void criticalCommandsNeedPermissionAndConfirmation() throws Exception {
        Session admin = session("ADMIN");
        long[] ids = devices(admin);
        postJson("/api/v1/commands", admin.token(), Map.of("type", "OIL_ELECTRIC", "deviceIds", List.of(ids[0]),
                "params", Map.of("oilSetType", "1"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.extend.errorCode").value("CONFIRMATION_REQUIRED"));

        Session operator = session("OPERATOR");
        long[] opIds = devices(operator);
        postJson("/api/v1/commands", operator.token(), Map.of("type", "OIL_ELECTRIC", "deviceIds", List.of(opIds[0]),
                "params", Map.of("oilSetType", "1"), "confirm", true)).andExpect(status().isForbidden());
        verify(vendor, never()).get(eq(admin.tenantId()), eq("/command/oilElectricSet"), anyMap(), any());
        verify(vendor, never()).get(eq(operator.tenantId()), eq("/command/oilElectricSet"), anyMap(), any());
    }

    @Test
    void propertiesQuerySendsVendorVehicleIdStoresCommandNoAndSavesAttributes() throws Exception {
        Session s = session("OPERATOR");
        long[] ids = devices(s);
        String commandNo = "20f3c80a-2c46-4bee-9248-74b1f633af1a";
        vendorGet(s, "/command/propertiesQuery", VendorResult.success(json.readTree("{\"commandNo\":\"" + commandNo + "\"}"), null));

        JsonNode sent = body(postJson("/api/v1/commands", s.token(), Map.of("type", "PROPERTIES_QUERY",
                "deviceIds", List.of(ids[0]))).andExpect(status().isCreated()));
        long commandId = sent.at("/data/id").asLong();
        assertThat(sent.at("/data/section").asText()).isEqualTo("8.1");
        assertThat(sent.at("/data/status").asText()).isEqualTo("SENT");
        assertThat(sent.at("/data/targets/0/vendorCommandNo").asText()).isEqualTo(commandNo);
        // vehicleId is the vendor's id from the device sync (9001), not our local device id or the terminal number.
        verify(vendor).get(eq(s.tenantId()), eq("/command/propertiesQuery"), eq(Map.of("vehicleId", 9001L)), any());
        assertThat(jdbc.queryForObject("SELECT vendor_command_no FROM dbo.command_targets WHERE tenant_id = ? AND command_id = ?",
                String.class, s.tenantId(), commandId)).isEqualTo(commandNo);

        vendorGet(s, "/command/getResult", VendorResult.success(new VendorDtos.CommandResult(commandNo, "SUCCESS",
                json.readTree("{\"iccid\":\"8986001\",\"terminalModel\":\"JT808-X\",\"firmwareVersion\":\"v2.1\"}"),
                0x0107, null, "vehicle-13", 9001L), null));
        mvc.perform(get("/api/v1/commands/" + commandId).header("Authorization", s.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.targets[0].result.terminalModel").value("JT808-X"));
        assertThat(jdbc.queryForObject("SELECT terminal_model FROM dbo.devices WHERE id = ?", String.class, ids[0]))
                .isEqualTo("JT808-X");
    }

    @Test
    void propertiesQueryKeepsPermissionTenantAndSingleDeviceRules() throws Exception {
        Session owner = session("OPERATOR");
        long[] ids = devices(owner);

        Session noPermission = sessionWith("OPERATOR", "device.read");
        postJson("/api/v1/commands", noPermission.token(), Map.of("type", "PROPERTIES_QUERY", "deviceIds", List.of(ids[0])))
                .andExpect(status().isForbidden());

        Session otherTenant = session("OPERATOR");
        postJson("/api/v1/commands", otherTenant.token(), Map.of("type", "PROPERTIES_QUERY", "deviceIds", List.of(ids[0])))
                .andExpect(status().isNotFound());

        postJson("/api/v1/commands", owner.token(), Map.of("type", "PROPERTIES_QUERY", "deviceIds", List.of(ids[0], ids[1])))
                .andExpect(status().isBadRequest());

        verify(vendor, never()).get(anyLong(), eq("/command/propertiesQuery"), anyMap(), any());
    }

    // ---- 10.x fences ------------------------------------------------------------------------------------

    @Test
    void fencesAreUpsertedWithPointsAndDeleted() throws Exception {
        Session s = session("ADMIN");
        devices(s);
        VendorDtos.Path fence = new VendorDtos.Path(470L, "Depot", null, 0, "3", null, 0, null, null, "#1e90ff", 3,
                List.of(new VendorDtos.PathPoint(470L, 1, 126.539695, 42.186519),
                        new VendorDtos.PathPoint(470L, 2, 126.484763, 42.078566),
                        new VendorDtos.PathPoint(470L, 3, 126.683891, 42.08672)), null, null, null, null);
        vendorGet(s, "/path/list", VendorResult.success(List.of(fence), null));
        JsonNode listed = null;
        for (int i = 0; i < 2; i++) {
            listed = body(mvc.perform(get("/api/v1/geofences").header("Authorization", s.bearer())).andExpect(status().isOk()));
        }
        assertThat(listed.at("/data/0/points").size()).isEqualTo(3);
        assertThat(listed.at("/data/0/shape").asText()).isEqualTo("AREA");
        assertThat(count("SELECT COUNT(*) FROM dbo.geofences WHERE tenant_id = ? AND deleted_at IS NULL", s.tenantId())).isEqualTo(1);

        long id = listed.at("/data/0/id").asLong();
        vendorGet(s, "/path/remove", VendorResult.success(null, null));
        mvc.perform(delete("/api/v1/geofences/" + id).header("Authorization", s.bearer())).andExpect(status().isOk());
        assertThat(count("SELECT COUNT(*) FROM dbo.geofences WHERE tenant_id = ? AND deleted_at IS NULL", s.tenantId())).isZero();
    }

    @Test
    void fenceRulesAreValidatedBeforeCallingTheVendor() throws Exception {
        Session s = session("ADMIN");
        postJson("/api/v1/geofences", s.token(), Map.of("name", "Bad", "shape", "LINE", "ruleTypes", List.of(3),
                "points", List.of(Map.of("lat", 1.0, "lon", 1.0), Map.of("lat", 2.0, "lon", 2.0))))
                .andExpect(status().isBadRequest());
        verify(vendor, never()).post(eq(s.tenantId()), eq("/path/add"), any(), any());
    }

    // ---- 6.x vendor users, 9.x voices ---------------------------------------------------------------------

    @Test
    void vendorUserTreeIsStoredOnce() throws Exception {
        Session s = session("ADMIN");
        VendorDtos.VendorUserNode child = new VendorDtos.VendorUserNode(192L, 188L, 0, "sub", "sub", null, "", null);
        vendorGet(s, "/user/getUserTree", VendorResult.success(List.of(
                new VendorDtos.VendorUserNode(188L, 1L, 0, "owner", "owner", null, "", List.of(child))), null));
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/v1/vendor-users").header("Authorization", s.bearer())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].vendorUserId").value(188))
                    .andExpect(jsonPath("$.data[0].children[0].vendorUserId").value(192));
        }
        assertThat(count("SELECT COUNT(*) FROM dbo.vendor_users WHERE tenant_id = ?", s.tenantId())).isEqualTo(2);
    }

    @Test
    void fenceVoicesAreStoredOnce() throws Exception {
        Session s = session("ADMIN");
        vendorGet(s, "/path/getVoice", VendorResult.success(List.of(new VendorDtos.Voice(32L, "test", 0.1,
                "/eosUpgrade/1/text_1.wav", null, null, null, "http://127.0.0.1:8000")), null));
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/v1/voices/fence").header("Authorization", s.bearer())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].url").value("http://127.0.0.1:8000/eosUpgrade/1/text_1.wav"));
        }
        assertThat(count("SELECT COUNT(*) FROM dbo.custom_voices WHERE tenant_id = ?", s.tenantId())).isEqualTo(1);
    }

    // ---- 4.x video, 7.1 renewal, 1.9 transfer -----------------------------------------------------------

    @Test
    void recordingsAreStoredOnceAndExportIsTracked() throws Exception {
        Session s = session("ADMIN");
        long[] ids = devices(s);
        vendorPost(s, "/video/devRecordQuery", VendorResult.success(new VendorDtos.RecordList(List.of(
                new VendorDtos.RecordFile(T1, 1, "20261020235000", "20261020235959", 0, 1, 1.0))), null));
        String url = "/api/v1/devices/" + ids[0] + "/recordings?from=2026-10-20T23:00:00Z&to=2026-10-21T00:00:00Z";
        for (int i = 0; i < 2; i++) {
            mvc.perform(get(url).header("Authorization", s.bearer())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].channel").value(1));
        }
        assertThat(count("SELECT COUNT(*) FROM dbo.device_video_files WHERE tenant_id = ?", s.tenantId())).isEqualTo(1);

        vendorPost(s, "/video/devFtpUpload", VendorResult.success(new VendorDtos.FtpUploadTicket("20fad915"), null));
        long job = body(postJson("/api/v1/video/exports", s.token(), Map.of("deviceId", ids[0], "channel", 1,
                "from", "2026-10-20T23:50:00Z", "to", "2026-10-20T23:59:59Z")).andExpect(status().isCreated()))
                .at("/data/id").asLong();
        vendorGet(s, "/cmd/getUploadResult", VendorResult.success(new VendorDtos.UploadResult("http://vendor.test/CH1.MP4", 0), null));
        mvc.perform(get("/api/v1/video/exports/" + job).header("Authorization", s.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("READY"))
                .andExpect(jsonPath("$.data.url").value("http://vendor.test/CH1.MP4"));
    }

    @Test
    void openExportsAreListedForPollingUntilFinished() throws Exception {
        Session s = session("ADMIN");
        long[] ids = devices(s);
        vendorPost(s, "/video/devFtpUpload", VendorResult.success(new VendorDtos.FtpUploadTicket("30fad915"), null));
        long job = body(postJson("/api/v1/video/exports", s.token(), Map.of("deviceId", ids[0], "channel", 1,
                "from", "2026-10-20T23:50:00Z", "to", "2026-10-20T23:59:59Z")).andExpect(status().isCreated()))
                .at("/data/id").asLong();
        Instant hourAgo = Instant.now().minus(Duration.ofHours(1));

        assertThat(videoJobs.openExportIds(s.tenantId(), hourAgo, 50)).containsExactly(job);
        assertThat(videoJobs.openExportIds(s.tenantId(), Instant.now().plus(Duration.ofHours(1)), 50)).isEmpty();

        vendorGet(s, "/cmd/getUploadResult", VendorResult.success(new VendorDtos.UploadResult(null, 3), null));
        videoService.export(s.tenantId(), job);
        assertThat(videoJobs.openExportIds(s.tenantId(), hourAgo, 50)).isEmpty();
    }

    @Test
    void renewalNeedsConfirmationAndIsRecorded() throws Exception {
        Session s = session("ADMIN");
        long[] ids = devices(s);
        postJson("/api/v1/renewals", s.token(), Map.of("deviceIds", List.of(ids[0]), "years", 1))
                .andExpect(status().isConflict());
        vendorPost(s, "/vehicle/vehicleRecharge", VendorResult.success(new VendorDtos.RechargeResult(9.0, 1), null));
        postJson("/api/v1/renewals", s.token(), Map.of("deviceIds", List.of(ids[0]), "years", 1, "confirm", true))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.successCount").value(1));
        assertThat(count("SELECT COUNT(*) FROM dbo.device_renewals WHERE tenant_id = ?", s.tenantId())).isEqualTo(1);
    }

    @Test
    void transferMovesDevicesAfterVendorSuccess() throws Exception {
        Session s = session("ADMIN");
        long[] ids = devices(s);
        doReturn(VendorResult.success(new VendorDtos.CurrentUser(26L, "owner", -1L, null, null, null, null), null))
                .when(vendor).get(eq(s.tenantId()), eq("/user/getCurrentUser"), anyMap(), any());
        doReturn(VendorResult.success(List.of(new VendorDtos.Group(777L, "Target", null, null)), null))
                .when(vendor).get(eq(s.tenantId()), eq("/group/list"), anyMap(), any());
        mvc.perform(get("/api/v1/groups").header("Authorization", s.bearer())).andExpect(status().isOk());
        entityManager.flush();
        long targetGroup = jdbc.queryForObject("SELECT id FROM dbo.device_groups WHERE tenant_id = ? AND vendor_group_id = 777",
                Long.class, s.tenantId());
        vendorPost(s, "/vehicle/transferVehicle", VendorResult.success(null, null));
        postJson("/api/v1/devices/transfer", s.token(), Map.of("deviceIds", List.of(ids[0]), "groupId", targetGroup))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].groupId").value(targetGroup));
        verify(vendor).post(eq(s.tenantId()), eq("/vehicle/transferVehicle"),
                argThat(b -> b instanceof VendorDtos.VehicleTransfer t && t.groupId() == 777L && t.newUserId() == 26L), any());
    }
}
