package com.safefare.fleet.command;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceTargets;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.command.CommandRepository.CommandRow;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorCredentialResolver;
import com.safefare.fleet.vendor.VendorCredentials;
import com.safefare.fleet.vendor.VendorProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * {@link CommandService#send} for the 8.x instructions down to the HTTP request. The real {@link VendorClient} talks to
 * a {@link MockRestServiceServer} (base URL vendor.test, never the real vendor); the repository, device lookup, audit
 * and transactions are mocks, so no database is used.
 */
class CommandSendTest {

    private static final String BASE = "https://vendor.test/api";
    private static final long TENANT = 7L;
    private static final long USER = 70L;
    private static final String T1 = "13600000003";
    private static final String T2 = "13600000004";
    private static final String ACCEPTED_T1 = """
            {"code":200,"data":{"successList":[{"terminalNo":"%s","commandNo":"c-1"}],"failList":[]},"msg":"Success"}""".formatted(T1);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MockRestServiceServer server;
    private DeviceTargets targets;
    private CommandRepository repository;
    private AuditService audit;
    private CommandService service;
    private final AuthPrincipal actor = new AuthPrincipal(USER, TENANT, null, 1L, "ADMIN",
            Set.of("command.send", "command.critical"));

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        VendorCredentialResolver credentials = mock(VendorCredentialResolver.class);
        when(credentials.resolve(TENANT)).thenReturn(Optional.of(new VendorCredentials(BASE, "1.0", "tenant-key")));
        VendorProperties props = new VendorProperties(true, "1.0", "en", Duration.ofSeconds(1), Duration.ofSeconds(1),
                "UTC", 100, Duration.ofDays(7), 100);
        VendorClient vendor = new VendorClient(builder.build(), MAPPER, credentials, props);
        targets = mock(DeviceTargets.class);
        repository = mock(CommandRepository.class);
        audit = mock(AuditService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> inv.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
        service = new CommandService(vendor, null, repository, targets, null, tx, audit, MAPPER);
        when(repository.insertCommand(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyInt(), anyString(), any()))
                .thenReturn(600L);
        when(repository.findCommand(anyLong(), anyLong())).thenReturn(Optional.of(new CommandRow(600L, USER, "X", "/x", "{}",
                1, "SENT", Instant.now(), null)));
        when(repository.targets(anyLong(), anyLong())).thenReturn(List.of());
    }

    private static Device device(long id, String terminal) {
        Device d = new Device(TENANT, 1L, terminal, "bus-" + id, (short) 1);
        ReflectionTestUtils.setField(d, "id", id);
        d.setVendorVehicleId(9000L + id);
        return d;
    }

    private void devices(CommandType type, Device... list) {
        when(targets.resolve(eq(TENANT), any(), eq(type.singleDevice() ? 1 : CommandService.MAX_TARGETS)))
                .thenReturn(List.of(list));
    }

    private static Map<String, Object> json(String json) {
        try {
            return MAPPER.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private CommandService.CommandDto send(CommandType type, Map<String, Object> params, long... deviceIds) {
        List<Long> ids = deviceIds.length == 0 ? List.of(11L) : java.util.Arrays.stream(deviceIds).boxed().toList();
        return service.send(actor, new CommandService.CommandRequest(type, ids, params, true));
    }

    // ---- POST bodies ------------------------------------------------------------------------------------

    /** Each document example is posted unchanged with terminalNo as a comma-separated string. */
    @ParameterizedTest
    @EnumSource(value = CommandType.class, names = {"ADAS_PARAMS", "DMS_PARAMS", "TIMED_PHOTO", "CUSTOM_VOICE",
            "OUTPUT_CONTROL", "BLUETOOTH", "FUEL_CALIBRATION", "TEMPERATURE_THRESHOLD", "LOAD_CALIBRATION",
            "AIN_CALIBRATION", "REMOTE_OPERATE"})
    void documentExampleIsPostedWithTerminalNoAsAString(CommandType type) throws Exception {
        devices(type, device(11L, T1));
        Map<String, Object> params = json(CommandParamsTest.documentExamples().get(type));
        Map<String, Object> expected = new LinkedHashMap<>(params);
        expected.put("terminalNo", T1);
        server.expect(ExpectedCount.once(), requestTo(BASE + type.vendorPath()))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json(MAPPER.writeValueAsString(expected), true))
                .andRespond(withSuccess(ACCEPTED_T1, MediaType.APPLICATION_JSON));

        send(type, params);

        server.verify();
        verify(repository).insertTarget(eq(TENANT), eq(600L), eq(11L), eq(T1), eq("c-1"), eq("SENT"), isNull(),
                any(Instant.class), isNull());
    }

    @Test
    void partialAdasIsForwardedWithOnlyTheFieldsSentAndNumericStringsAsNumbers() {
        devices(CommandType.ADAS_PARAMS, device(11L, T1), device(12L, T2));
        server.expect(ExpectedCount.once(), requestTo(BASE + "/command/adasParamSet"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"adasParam":{"volume":6,"speedThreshold":50},"terminalNo":"%s,%s"}""".formatted(T1, T2), true))
                .andRespond(withSuccess("""
                        {"code":200,"data":{"successList":[{"terminalNo":"%s","commandNo":"c-1"},{"terminalNo":"%s","commandNo":"c-2"}],
                         "failList":[]},"msg":"Success"}""".formatted(T1, T2), MediaType.APPLICATION_JSON));

        send(CommandType.ADAS_PARAMS, json("{\"adasParam\":{\"volume\":\"6\",\"speedThreshold\":\"50\"}}"), 11L, 12L);

        server.verify();
        // The stored payload is the normalised one as well.
        verify(repository).insertCommand(eq(TENANT), eq(USER), eq("ADAS_PARAMS"), eq("/command/adasParamSet"),
                eq("{\"adasParam\":{\"volume\":6,\"speedThreshold\":50}}"), eq(2), eq("SENT"), isNull());
    }

    @Test
    void decimalStringsArePostedAsNumbers() {
        devices(CommandType.FUEL_CALIBRATION, device(11L, T1));
        server.expect(ExpectedCount.once(), requestTo(BASE + "/command/fuelSet"))
                .andExpect(content().json("""
                        {"scales":[{"oilNo":1,"oilNumber":100.5,"scale":10,"unit":2}],"terminalNo":"%s"}""".formatted(T1), true))
                .andRespond(withSuccess(ACCEPTED_T1, MediaType.APPLICATION_JSON));

        send(CommandType.FUEL_CALIBRATION, json("{\"scales\":[{\"oilNo\":\"1\",\"oilNumber\":\"100.5\",\"scale\":\"10\",\"unit\":\"2\"}]}"));

        server.verify();
    }

    // ---- invalid requests never reach the vendor or the database ----------------------------------------

    @Test
    void invalidRequestsDoNotCallTheVendorOrStoreAnything() {
        server.expect(ExpectedCount.never(), requestTo(org.hamcrest.Matchers.startsWith(BASE)));
        List<Map.Entry<CommandType, String>> invalid = List.of(
                Map.entry(CommandType.ADAS_PARAMS, "{\"adasParam\":{}}"),
                Map.entry(CommandType.ADAS_PARAMS, "{\"adasParam\":{\"volume\":9}}"),
                Map.entry(CommandType.ADAS_PARAMS, "{\"adasParam\":{\"volum\":6}}"),
                Map.entry(CommandType.DMS_PARAMS, "{\"dmsParam\":{\"volume\":\"loud\"}}"),
                Map.entry(CommandType.BLUETOOTH, "{\"bluetoothSet\":{\"displayType\":1,\"interval\":10,\"lineType\":3,\"name\":\"t\",\"pin\":\"1\",\"restart\":0}}"),
                Map.entry(CommandType.FUEL_CALIBRATION, "{\"scales\":[]}"),
                Map.entry(CommandType.TEMPERATURE_THRESHOLD, "{\"temperatureParam\":[{\"high\":20}]}"),
                Map.entry(CommandType.REMOTE_OPERATE, "{\"operateTerminal\":{}}"),
                Map.entry(CommandType.WORK_MODE, "{\"workType\":\"3\",\"clockTime\":\"08:00:00\"}"),
                Map.entry(CommandType.WORK_MODE, "{\"workType\":\"1\",\"timeInterval\":\"5\"}"));
        for (Map.Entry<CommandType, String> c : invalid) {
            assertThatThrownBy(() -> send(c.getKey(), json(c.getValue())))
                    .as("%s %s", c.getKey(), c.getValue())
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> org.assertj.core.api.Assertions.assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_VALUE));
        }
        server.verify();
        verifyNoInteractions(targets, repository, audit);
    }

    @Test
    void criticalInstructionWithoutConfirmationIsRejectedBeforeTheVendor() {
        server.expect(ExpectedCount.never(), requestTo(org.hamcrest.Matchers.startsWith(BASE)));
        assertThatThrownBy(() -> service.send(actor, new CommandService.CommandRequest(CommandType.REMOTE_OPERATE,
                List.of(11L), json("{\"operateTerminal\":{\"restart\":1}}"), false)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.errorCode()).isEqualTo(ErrorCode.CONFIRMATION_REQUIRED));
        AuthPrincipal noCritical = new AuthPrincipal(USER, TENANT, null, 1L, "OPERATOR", Set.of("command.send"));
        assertThatThrownBy(() -> service.send(noCritical, new CommandService.CommandRequest(CommandType.REMOTE_OPERATE,
                List.of(11L), json("{\"operateTerminal\":{\"restart\":1}}"), true)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
        server.verify();
        verifyNoInteractions(targets, repository);
    }

    // ---- GET instructions: 8.17 and the watch-only 8.25-8.27 ----------------------------------------------

    @Test
    void workModeIsSentAsQueryParameters() {
        devices(CommandType.WORK_MODE, device(11L, T1));
        server.expect(ExpectedCount.once(), requestTo(BASE + "/command/workModeCodeSet?workType=7&timeInterval=5&terminalNo=" + T1))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(ACCEPTED_T1, MediaType.APPLICATION_JSON));

        send(CommandType.WORK_MODE, json("{\"workType\":\"7\",\"timeInterval\":\"5\"}"));

        server.verify();
    }

    @Test
    void watchOnlyInstructionsAreSentWithoutDeviceTypeChecks() {
        devices(CommandType.LOCATION_INTERVAL, device(11L, T1));
        devices(CommandType.LOCATION_NOW, device(11L, T1));
        server.expect(ExpectedCount.once(), requestTo(BASE + "/command/locationIntervalSet?timeInterval=30&terminalNo=" + T1))
                .andExpect(method(HttpMethod.GET)).andRespond(withSuccess(ACCEPTED_T1, MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.once(), requestTo(BASE + "/command/locationInfoGet?terminalNo=" + T1))
                .andExpect(method(HttpMethod.GET)).andRespond(withSuccess(ACCEPTED_T1, MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.once(), requestTo(BASE + "/command/requestCallSos?terminalNo=" + T1))
                .andExpect(method(HttpMethod.GET)).andRespond(withSuccess(ACCEPTED_T1, MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.once(), requestTo(BASE + "/command/remoteOperateTerminal"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"operateTerminal\":{\"shutDown\":1},\"terminalNo\":\"" + T1 + "\"}", true))
                .andRespond(withSuccess(ACCEPTED_T1, MediaType.APPLICATION_JSON));

        send(CommandType.LOCATION_INTERVAL, Map.of("timeInterval", "30"));
        send(CommandType.LOCATION_NOW, null);
        send(CommandType.SOS_CALL, null);
        send(CommandType.REMOTE_OPERATE, json("{\"operateTerminal\":{\"shutDown\":\"1\"}}"));

        server.verify();
    }

    // ---- vendor answers -> target statuses -----------------------------------------------------------------

    @Test
    void vendorRejectionsAreFailedWithTheVendorReason() {
        devices(CommandType.LOCATION_NOW, device(11L, T1));
        server.expect(requestTo(BASE + "/command/locationInfoGet?terminalNo=" + T1))
                .andRespond(withSuccess("""
                        {"code":200,"data":{"successList":[],"failList":["%s"]},"msg":"Success"}""".formatted(T1),
                        MediaType.APPLICATION_JSON));
        send(CommandType.LOCATION_NOW, null);
        verify(repository).insertCommand(eq(TENANT), eq(USER), eq("LOCATION_NOW"), anyString(), anyString(), eq(1), eq("FAILED"), notNull());
        verify(repository).insertTarget(eq(TENANT), eq(600L), eq(11L), eq(T1), isNull(), eq("FAILED"),
                eq(CommandService.REJECTED), any(Instant.class), notNull());
    }

    @Test
    void vendorRejectionWithMessageKeepsTheMessage() {
        devices(CommandType.SOS_CALL, device(11L, T1));
        server.expect(requestTo(BASE + "/command/requestCallSos?terminalNo=" + T1))
                .andRespond(withSuccess("""
                        {"code":200,"data":{"successList":[],"failList":[{"terminalNo":"%s","failMsg":"device.offline"}]},"msg":"Success"}"""
                        .formatted(T1), MediaType.APPLICATION_JSON));
        send(CommandType.SOS_CALL, null);
        verify(repository).insertTarget(eq(TENANT), eq(600L), eq(11L), eq(T1), isNull(), eq("FAILED"),
                eq("device.offline"), any(Instant.class), notNull());
    }

    /** Accepted without a commandNo: TIMEOUT (untrackable), never FAILED and never left SENT. */
    @Test
    void acceptedWithoutCommandNoIsUntrackableNotFailed() {
        devices(CommandType.TEXT_MESSAGE, device(11L, T1), device(12L, T2));
        server.expect(requestTo(BASE + "/command/textDownload?text=hi&terminalNo=" + T1 + "," + T2))
                .andRespond(withSuccess("""
                        {"code":200,"data":{"successList":[{"terminalNo":"%s","commandNo":"c-1"},"%s"],"failList":[]},"msg":"Success"}"""
                        .formatted(T1, T2), MediaType.APPLICATION_JSON));

        send(CommandType.TEXT_MESSAGE, Map.of("text", "hi"), 11L, 12L);

        verify(repository).insertCommand(eq(TENANT), eq(USER), eq("TEXT_MESSAGE"), anyString(), anyString(), eq(2), eq("PARTIAL"), isNull());
        verify(repository).insertTarget(eq(TENANT), eq(600L), eq(11L), eq(T1), eq("c-1"), eq("SENT"), isNull(),
                any(Instant.class), isNull());
        verify(repository).insertTarget(eq(TENANT), eq(600L), eq(12L), eq(T2), isNull(), eq("TIMEOUT"),
                eq(CommandService.UNTRACKABLE), any(Instant.class), notNull());
    }

    @Test
    void acceptedWithoutAnyDataIsUntrackableForEveryDevice() {
        devices(CommandType.WAKE_UP, device(11L, T1));
        server.expect(requestTo(BASE + "/command/wakenDevice?terminalNo=" + T1))
                .andRespond(withSuccess("{\"code\":200,\"data\":null,\"msg\":\"Success\"}", MediaType.APPLICATION_JSON));

        send(CommandType.WAKE_UP, null);

        verify(repository).insertCommand(eq(TENANT), eq(USER), eq("WAKE_UP"), anyString(), anyString(), eq(1), eq("FAILED"), notNull());
        verify(repository).insertTarget(eq(TENANT), eq(600L), eq(11L), eq(T1), isNull(), eq("TIMEOUT"),
                eq(CommandService.UNTRACKABLE), any(Instant.class), notNull());
    }
}
