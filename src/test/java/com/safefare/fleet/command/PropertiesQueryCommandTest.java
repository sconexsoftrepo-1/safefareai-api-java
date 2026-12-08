package com.safefare.fleet.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceTargets;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.command.CommandRepository.CommandRow;
import com.safefare.fleet.command.CommandRepository.TargetRow;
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
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Vendor 8.1 terminal attribute query, from {@link CommandService#send} down to the HTTP request. The real
 * {@link VendorClient} talks to a {@link MockRestServiceServer}, so the request line, query string and headers
 * are checked without contacting the vendor. Persistence is a mock: the database round-trip is covered by
 * {@code VendorApiIntegrationTest}.
 */
class PropertiesQueryCommandTest {

    private static final String BASE = "https://vendor.test/api";
    private static final long TENANT = 7L;
    private static final long USER = 70L;
    private static final long DEVICE_ID = 11L;
    private static final long VENDOR_VEHICLE_ID = 9001L;
    private static final String TERMINAL = "13600000003";
    private static final String COMMAND_NO = "20f3c80a-2c46-4bee-9248-74b1f633af1a";

    private MockRestServiceServer server;
    private DeviceTargets targets;
    private CommandRepository repository;
    private AuditService audit;
    private CommandService service;
    private final AuthPrincipal actor = new AuthPrincipal(USER, TENANT, null, 1L, "OPERATOR", Set.of("command.send"));

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        VendorCredentialResolver credentials = mock(VendorCredentialResolver.class);
        when(credentials.resolve(TENANT)).thenReturn(Optional.of(new VendorCredentials(BASE, "1.0", "tenant-key")));
        VendorProperties props = new VendorProperties(true, "1.0", "en", Duration.ofSeconds(1), Duration.ofSeconds(1),
                "UTC", 100, Duration.ofDays(7), 100);
        ObjectMapper mapper = new ObjectMapper();
        VendorClient vendor = new VendorClient(builder.build(), mapper, credentials, props);

        targets = mock(DeviceTargets.class);
        repository = mock(CommandRepository.class);
        audit = mock(AuditService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> inv.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
        service = new CommandService(vendor, null, repository, targets, null, tx, audit, mapper);
    }

    private static Device device(Long vendorVehicleId) {
        Device d = new Device(TENANT, 1L, TERMINAL, "bus-1", (short) 1);
        ReflectionTestUtils.setField(d, "id", DEVICE_ID);
        d.setVendorVehicleId(vendorVehicleId);
        return d;
    }

    private void devicesResolveTo(Device d) {
        when(targets.resolve(TENANT, List.of(DEVICE_ID), 1)).thenReturn(List.of(d));
    }

    private void vendorAnswers(String body) {
        server.expect(requestTo(BASE + "/command/propertiesQuery?vehicleId=" + VENDOR_VEHICLE_ID))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("key", "tenant-key"))
                .andExpect(header("version", "1.0"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }

    private CommandService.CommandRequest request(Map<String, Object> params) {
        return new CommandService.CommandRequest(CommandType.PROPERTIES_QUERY, List.of(DEVICE_ID), params, false);
    }

    @Test
    void sendsGetWithVendorVehicleIdAndStoresTheCommandNo() {
        devicesResolveTo(device(VENDOR_VEHICLE_ID));
        vendorAnswers("""
                {"code":200,"data":{"commandNo":"%s"},"msg":"Success","total":null,"extend":null}""".formatted(COMMAND_NO));
        when(repository.insertCommand(eq(TENANT), eq(USER), eq("PROPERTIES_QUERY"), eq("/command/propertiesQuery"),
                eq("{}"), eq(1), eq("SENT"), isNull())).thenReturn(500L);
        Instant now = Instant.now();
        when(repository.findCommand(TENANT, 500L)).thenReturn(Optional.of(new CommandRow(500L, USER, "PROPERTIES_QUERY",
                "/command/propertiesQuery", "{}", 1, "SENT", now, null)));
        when(repository.targets(TENANT, 500L)).thenReturn(List.of(new TargetRow(1L, 500L, DEVICE_ID, TERMINAL, COMMAND_NO,
                "SENT", null, null, null, null, 0, now, null)));

        CommandService.CommandDto dto = service.send(actor, request(null));

        server.verify(); // exactly one GET /command/propertiesQuery?vehicleId=9001 with the tenant's headers
        verify(repository).insertTarget(eq(TENANT), eq(500L), eq(DEVICE_ID), eq(TERMINAL), eq(COMMAND_NO), eq("SENT"),
                isNull(), any(Instant.class), isNull());
        verify(audit).record(eq(TENANT), eq(USER), eq("COMMAND_SEND"), eq("COMMAND"), eq(500L), isNull(), any());
        assertThat(dto.section()).isEqualTo("8.1");
        assertThat(dto.status()).isEqualTo("SENT");
        assertThat(dto.targets()).singleElement().satisfies(t -> assertThat(t.vendorCommandNo()).isEqualTo(COMMAND_NO));
    }

    /** The body the live vendor actually returned for 8.1 (TEMP-DIAG capture): successList keyed by terminalNo. */
    @Test
    void storesTheCommandNoFromTheActualSuccessListResponse() {
        devicesResolveTo(device(VENDOR_VEHICLE_ID));
        vendorAnswers("""
                {"code":200,"data":{"successList":[{"terminalNo":"%s","commandNo":"%s"}],"failList":[]},
                 "msg":"Success","total":null,"extend":null}""".formatted(TERMINAL, COMMAND_NO));
        when(repository.insertCommand(eq(TENANT), eq(USER), eq("PROPERTIES_QUERY"), eq("/command/propertiesQuery"),
                eq("{}"), eq(1), eq("SENT"), isNull())).thenReturn(502L);
        Instant now = Instant.now();
        when(repository.findCommand(TENANT, 502L)).thenReturn(Optional.of(new CommandRow(502L, USER, "PROPERTIES_QUERY",
                "/command/propertiesQuery", "{}", 1, "SENT", now, null)));
        when(repository.targets(TENANT, 502L)).thenReturn(List.of(new TargetRow(1L, 502L, DEVICE_ID, TERMINAL, COMMAND_NO,
                "SENT", null, null, null, null, 0, now, null)));

        CommandService.CommandDto dto = service.send(actor, request(null));

        server.verify();
        verify(repository).insertTarget(eq(TENANT), eq(502L), eq(DEVICE_ID), eq(TERMINAL), eq(COMMAND_NO), eq("SENT"),
                isNull(), any(Instant.class), isNull());
        assertThat(dto.status()).isEqualTo("SENT");
    }

    /**
     * code 200 but no usable commandNo: the target is closed as TIMEOUT (untrackable, not a confirmed failure) instead
     * of SENT forever; with no tracked target the command itself ends FAILED (the command statuses have no TIMEOUT).
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"code\":200,\"data\":null,\"msg\":\"Success\"}",
            "{\"code\":200,\"msg\":\"Success\"}",
            "{\"code\":200,\"data\":{},\"msg\":\"Success\"}",
            "{\"code\":200,\"data\":{\"commandNo\":null},\"msg\":\"Success\"}",
            "{\"code\":200,\"data\":{\"commandNo\":\"\"},\"msg\":\"Success\"}",
            "{\"code\":200,\"data\":{\"commandNo\":\"   \"},\"msg\":\"Success\"}"})
    void successWithoutCommandNoIsRecordedAsUntrackable(String vendorBody) {
        devicesResolveTo(device(VENDOR_VEHICLE_ID));
        vendorAnswers(vendorBody);
        when(repository.insertCommand(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyInt(), anyString(),
                any())).thenReturn(501L);
        Instant now = Instant.now();
        when(repository.findCommand(TENANT, 501L)).thenReturn(Optional.of(new CommandRow(501L, USER, "PROPERTIES_QUERY",
                "/command/propertiesQuery", "{}", 1, "FAILED", now, now)));
        when(repository.targets(TENANT, 501L)).thenReturn(List.of());

        service.send(actor, request(null));

        server.verify();
        verify(repository).insertCommand(eq(TENANT), eq(USER), eq("PROPERTIES_QUERY"), eq("/command/propertiesQuery"),
                eq("{}"), eq(1), eq("FAILED"), notNull());
        verify(repository).insertTarget(eq(TENANT), eq(501L), eq(DEVICE_ID), eq(TERMINAL), isNull(), eq("TIMEOUT"),
                eq(CommandService.UNTRACKABLE), any(Instant.class), notNull());
        verify(audit).record(eq(TENANT), eq(USER), eq("COMMAND_SEND"), eq("COMMAND"), eq(501L), isNull(), any());
    }

    @Test
    void vendorFailureIsReportedAndNothingIsStored() {
        devicesResolveTo(device(VENDOR_VEHICLE_ID));
        vendorAnswers("""
                {"code":500,"data":null,"msg":"Device offline","total":null,"extend":null}""");

        assertThatThrownBy(() -> service.send(actor, request(null)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VENDOR_UNAVAILABLE));
        server.verify();
        verifyNoInteractions(repository, audit);
    }

    @Test
    void vendorRejectionIsReportedAndNothingIsStored() {
        devicesResolveTo(device(VENDOR_VEHICLE_ID));
        vendorAnswers("""
                {"code":400,"data":null,"msg":"vehicleId invalid","total":null,"extend":null}""");

        assertThatThrownBy(() -> service.send(actor, request(null)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VENDOR_REQUEST_REJECTED));
        verifyNoInteractions(repository, audit);
    }

    @Test
    void deviceNotLinkedToTheVendorIsRejectedWithoutAVendorCall() {
        devicesResolveTo(device(null));
        server.expect(org.springframework.test.web.client.ExpectedCount.never(), requestTo(BASE + "/command/propertiesQuery"));

        assertThatThrownBy(() -> service.send(actor, request(null)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.OPERATION_NOT_ALLOWED));
        server.verify();
        verifyNoInteractions(repository, audit);
    }

    @Test
    void parametersAreRejectedBecause81TakesNone() {
        assertThatThrownBy(() -> service.send(actor, request(Map.of("vehicleId", 1))))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_VALUE));
        verifyNoInteractions(targets, repository);
    }

    @Test
    void devicesAreResolvedInTheCallersTenantOneAtATime() {
        when(targets.resolve(anyLong(), any(), anyInt())).thenThrow(ApiException.notFound("Device"));

        assertThatThrownBy(() -> service.send(actor, request(null))).isInstanceOf(ApiException.class);
        verify(targets).resolve(TENANT, List.of(DEVICE_ID), 1);
        verify(repository, never()).insertCommand(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyInt(),
                anyString(), any());
    }

    @Test
    void isARegisteredNonCriticalSingleDeviceGet() {
        CommandType t = CommandType.PROPERTIES_QUERY;
        assertThat(t.vendorPath()).isEqualTo("/command/propertiesQuery");
        assertThat(t.post()).isFalse();
        assertThat(t.critical()).isFalse();
        assertThat(t.singleDevice()).isTrue();
        assertThat(t.required()).isEmpty();
    }
}
