package com.safefare.fleet.command;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.command.CommandRepository.CommandRow;
import com.safefare.fleet.command.CommandRepository.TargetRow;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorCredentialResolver;
import com.safefare.fleet.vendor.VendorCredentials;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * {@link CommandService#get} with refresh: closing old untrackable rows, 8.2 / 8.4 polling, the 30-minute timeout for
 * results that stay open and its FUEL_CALIBRATION exception. Real {@link VendorClient} against a {@link MockRestServiceServer}
 * (vendor.test, never the real vendor); repository and transactions are mocks, so no database is used.
 */
class CommandRefreshTest {

    private static final String BASE = "https://vendor.test/api";
    private static final long TENANT = 7L;
    private static final long COMMAND = 900L;
    private static final ObjectMapper MAPPER = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private MockRestServiceServer server;
    private CommandRepository repository;
    private CommandService service;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        VendorCredentialResolver credentials = mock(VendorCredentialResolver.class);
        when(credentials.resolve(TENANT)).thenReturn(Optional.of(new VendorCredentials(BASE, "1.0", "tenant-key")));
        VendorProperties props = new VendorProperties(true, "1.0", "en", Duration.ofSeconds(1), Duration.ofSeconds(1),
                "UTC", 100, Duration.ofDays(7), 100);
        VendorClient vendor = new VendorClient(builder.build(), MAPPER, credentials, props);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> inv.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
        repository = mock(CommandRepository.class);
        service = new CommandService(vendor, new VendorFirst(tx), repository, null, null, tx, null, MAPPER);
    }

    private void command(CommandType type) {
        when(repository.findCommand(TENANT, COMMAND)).thenReturn(Optional.of(new CommandRow(COMMAND, 70L, type.name(),
                type.vendorPath(), "{}", 1, "SENT", Instant.now(), null)));
    }

    private static TargetRow target(long id, String commandNo, String status, Instant sentAt) {
        return new TargetRow(id, COMMAND, 10L + id, "T" + id, commandNo, status, null, null, null, null, 0, sentAt, null);
    }

    private static String result(String commandNo, String result, String resultResponse) {
        return """
                {"code":200,"data":{"commandNo":"%s","result":"%s","resultResponse":%s,"cmdType":8107,"failResult":%s,
                 "plate":"bus-1","vehicleId":9001},"msg":"Success"}""".formatted(commandNo, result, resultResponse,
                "FAIL".equals(result) ? "\"device busy\"" : "null");
    }

    private void vendorResult(String commandNo, String body) {
        server.expect(ExpectedCount.once(), requestTo(BASE + "/command/getResult?commandNo=" + commandNo))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }

    private static Instant minutesAgo(long minutes) {
        return Instant.now().minus(Duration.ofMinutes(minutes));
    }

    // ---- old rows without a commandNo --------------------------------------------------------------------

    @Test
    void oldUntrackableRowIsClosedAsTimeoutWithoutAskingTheVendor() {
        command(CommandType.WAKE_UP);
        TargetRow old = target(1, null, "SENT", minutesAgo(5));
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(old),
                List.of(target(1, null, "TIMEOUT", minutesAgo(5))));

        service.get(TENANT, COMMAND, true);

        server.verify(); // no request at all
        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("TIMEOUT"), isNull(), isNull(), isNull(),
                eq(CommandService.UNTRACKABLE), notNull());
        verify(repository).updateCommandStatus(eq(TENANT), eq(COMMAND), eq("FAILED"), notNull());
    }

    @Test
    void oldQueuedRowWithoutCommandNoIsClosedToo() {
        command(CommandType.TEXT_MESSAGE);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, null, "QUEUED", null)),
                List.of(target(1, null, "TIMEOUT", null)));

        service.get(TENANT, COMMAND, true);

        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("TIMEOUT"), isNull(), isNull(), isNull(),
                eq(CommandService.UNTRACKABLE), notNull());
    }

    @Test
    void readWithoutRefreshWritesNothing() {
        command(CommandType.WAKE_UP);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, null, "SENT", minutesAgo(5)),
                target(2, "c-2", "SENT", minutesAgo(60))));

        service.get(TENANT, COMMAND, false);

        server.verify();
        verify(repository, never()).updateTargetResult(anyLong(), anyLong(), anyString(), any(), any(), any(), any(), any());
        verify(repository, never()).updateCommandStatus(anyLong(), anyLong(), anyString(), any());
    }

    @Test
    void untrackableRowIsClosedAndTheTrackedOneIsPolled() {
        command(CommandType.TEXT_MESSAGE);
        when(repository.targets(TENANT, COMMAND)).thenReturn(
                List.of(target(1, null, "SENT", minutesAgo(5)), target(2, "c-2", "SENT", minutesAgo(5))),
                List.of(target(1, null, "TIMEOUT", minutesAgo(5)), target(2, "c-2", "SENT", minutesAgo(5))),
                List.of(target(1, null, "TIMEOUT", minutesAgo(5)), target(2, "c-2", "SUCCESS", minutesAgo(5))));
        vendorResult("c-2", result("c-2", "SUCCESS", "null"));

        service.get(TENANT, COMMAND, true);

        server.verify(); // exactly one 8.2 call, for c-2
        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("TIMEOUT"), isNull(), isNull(), isNull(),
                eq(CommandService.UNTRACKABLE), notNull());
        verify(repository).updateTargetResult(eq(TENANT), eq(2L), eq("SUCCESS"), eq("SUCCESS"), eq(8107), isNull(),
                isNull(), notNull());
        // TIMEOUT + SENT -> PARTIAL after the close; TIMEOUT + SUCCESS -> PARTIAL after the poll.
        verify(repository, org.mockito.Mockito.times(2)).updateCommandStatus(eq(TENANT), eq(COMMAND), eq("PARTIAL"), any());
    }

    // ---- final results are kept ----------------------------------------------------------------------------

    @Test
    void propertiesQuerySuccessStillStoresTheDeviceProperties() {
        command(CommandType.PROPERTIES_QUERY);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, "c-1", "SENT", minutesAgo(2))),
                List.of(target(1, "c-1", "SUCCESS", minutesAgo(2))));
        vendorResult("c-1", result("c-1", "SUCCESS", """
                {"terminalModel":"BSJ-GH11","iccid":"89860620220049568087","hardwareVersion":"GH11_V1.01","firmwareVersion":"FW-1"}"""));

        service.get(TENANT, COMMAND, true);

        server.verify();
        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("SUCCESS"), eq("SUCCESS"), eq(8107), notNull(),
                isNull(), notNull());
        verify(repository).updateDeviceProperties(eq(TENANT), eq(11L), eq("89860620220049568087"), eq("BSJ-GH11"),
                eq("GH11_V1.01"), eq("FW-1"), anyString());
        verify(repository).updateCommandStatus(eq(TENANT), eq(COMMAND), eq("SUCCESS"), notNull());
    }

    @Test
    void failResultIsAConfirmedFailureEvenAfterTheTimeout() {
        command(CommandType.WAKE_UP);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, "c-1", "SENT", minutesAgo(90))),
                List.of(target(1, "c-1", "FAILED", minutesAgo(90))));
        vendorResult("c-1", result("c-1", "FAIL", "null"));

        service.get(TENANT, COMMAND, true);

        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("FAILED"), eq("FAIL"), eq(8107), isNull(),
                eq("device busy"), notNull());
    }

    @Test
    void successAfterTheTimeoutIsStillSuccess() {
        command(CommandType.WAKE_UP);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, "c-1", "SENT", minutesAgo(90))),
                List.of(target(1, "c-1", "SUCCESS", minutesAgo(90))));
        vendorResult("c-1", result("c-1", "SUCCESS", "null"));

        service.get(TENANT, COMMAND, true);

        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("SUCCESS"), eq("SUCCESS"), eq(8107), isNull(),
                isNull(), notNull());
    }

    // ---- Part C: open results ------------------------------------------------------------------------------

    @Test
    void openResultOlderThan30MinutesTimesOutAndKeepsTheVendorResult() {
        command(CommandType.WAKE_UP);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, "c-1", "SENT", minutesAgo(31))),
                List.of(target(1, "c-1", "TIMEOUT", minutesAgo(31))));
        vendorResult("c-1", result("c-1", "PENDING", "null"));

        service.get(TENANT, COMMAND, true);

        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("TIMEOUT"), eq("PENDING"), eq(8107), isNull(),
                eq(CommandService.NO_FINAL_RESULT), notNull());
        verify(repository).updateCommandStatus(eq(TENANT), eq(COMMAND), eq("FAILED"), notNull());
    }

    @Test
    void openResultYoungerThan30MinutesStaysSent() {
        command(CommandType.WAKE_UP);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, "c-1", "SENT", minutesAgo(29))));
        vendorResult("c-1", result("c-1", "PENDING", "null"));

        service.get(TENANT, COMMAND, true);

        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("SENT"), eq("PENDING"), eq(8107), isNull(),
                isNull(), isNull());
        verify(repository).updateCommandStatus(eq(TENANT), eq(COMMAND), eq("SENT"), isNull());
    }

    @Test
    void fuelCalibrationIsTheOnlyTypeExemptFromTheTimeout() {
        assertThat(CommandService.NO_RESULT_TIMEOUT).isSameAs(CommandType.FUEL_CALIBRATION);
        assertThat(CommandType.FUEL_CALIBRATION.section()).isEqualTo("8.20");
        assertThat(CommandType.FUEL_CALIBRATION.vendorPath()).isEqualTo("/command/fuelSet");
    }

    /** 8.20 FUEL_CALIBRATION: a non-final vendor result after 30 minutes stays SENT. */
    @ParameterizedTest
    @ValueSource(longs = {31, 600})
    void fuelCalibrationResultThatStaysOpenIsNotTimedOut(long minutes) {
        command(CommandType.FUEL_CALIBRATION);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, "c-1", "SENT", minutesAgo(minutes))));
        vendorResult("c-1", result("c-1", "PENDING", "null"));

        service.get(TENANT, COMMAND, true);

        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("SENT"), eq("PENDING"), eq(8107), isNull(),
                isNull(), isNull());
        verify(repository, never()).updateTargetResult(anyLong(), anyLong(), eq("TIMEOUT"), any(), any(), any(), any(), any());
        verify(repository).updateCommandStatus(eq(TENANT), eq(COMMAND), eq("SENT"), isNull());
    }

    /** 8.21-8.23 follow the normal rule: a non-final vendor result after 30 minutes becomes TIMEOUT. */
    @ParameterizedTest
    @EnumSource(value = CommandType.class, names = {"TEMPERATURE_THRESHOLD", "LOAD_CALIBRATION", "AIN_CALIBRATION"})
    void otherCalibrationResultThatStaysOpenTimesOut(CommandType type) {
        command(type);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, "c-1", "SENT", minutesAgo(31))),
                List.of(target(1, "c-1", "TIMEOUT", minutesAgo(31))));
        vendorResult("c-1", result("c-1", "PENDING", "null"));

        service.get(TENANT, COMMAND, true);

        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("TIMEOUT"), eq("PENDING"), eq(8107), isNull(),
                eq(CommandService.NO_FINAL_RESULT), notNull());
        verify(repository).updateCommandStatus(eq(TENANT), eq(COMMAND), eq("FAILED"), notNull());
    }

    /** Before 30 minutes, 8.21-8.23 stay SENT like any other instruction. */
    @ParameterizedTest
    @EnumSource(value = CommandType.class, names = {"TEMPERATURE_THRESHOLD", "LOAD_CALIBRATION", "AIN_CALIBRATION"})
    void otherCalibrationResultYoungerThan30MinutesStaysSent(CommandType type) {
        command(type);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, "c-1", "SENT", minutesAgo(29))));
        vendorResult("c-1", result("c-1", "PENDING", "null"));

        service.get(TENANT, COMMAND, true);

        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("SENT"), eq("PENDING"), eq(8107), isNull(),
                isNull(), isNull());
    }

    /** Final vendor results are stored as-is for FUEL_CALIBRATION too, also after 30 minutes. */
    @ParameterizedTest
    @ValueSource(strings = {"SUCCESS", "FAIL"})
    void fuelCalibrationFinalResultAfterTheTimeoutIsStored(String vendorResult) {
        command(CommandType.FUEL_CALIBRATION);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, "c-1", "SENT", minutesAgo(31))));
        vendorResult("c-1", result("c-1", vendorResult, "null"));

        service.get(TENANT, COMMAND, true);

        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("SUCCESS".equals(vendorResult) ? "SUCCESS" : "FAILED"),
                eq(vendorResult), eq(8107), isNull(), any(), notNull());
    }

    @Test
    void missingResultOlderThan30MinutesTimesOutWithTheSameReason() {
        command(CommandType.WAKE_UP);
        when(repository.targets(TENANT, COMMAND)).thenReturn(List.of(target(1, "c-1", "SENT", minutesAgo(31))),
                List.of(target(1, "c-1", "TIMEOUT", minutesAgo(31))));
        vendorResult("c-1", "{\"code\":200,\"data\":null,\"msg\":\"Success\"}");

        service.get(TENANT, COMMAND, true);

        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("TIMEOUT"), isNull(), isNull(), isNull(),
                eq(CommandService.NO_FINAL_RESULT), notNull());
    }

    // ---- 8.4 batch -------------------------------------------------------------------------------------------

    @Test
    void severalOpenTargetsArePolledWithOneBatchRequest() {
        command(CommandType.TEXT_MESSAGE);
        when(repository.targets(TENANT, COMMAND)).thenReturn(
                List.of(target(1, "c-1", "SENT", minutesAgo(2)), target(2, "c-2", "SENT", minutesAgo(2))),
                List.of(target(1, "c-1", "SUCCESS", minutesAgo(2)), target(2, "c-2", "FAILED", minutesAgo(2))));
        server.expect(ExpectedCount.once(), requestTo(BASE + "/command/getBatchResult"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"commandNoList\":[\"c-1\",\"c-2\"]}", true))
                .andRespond(withSuccess("""
                        {"code":200,"data":[
                          {"commandNo":"c-1","result":"SUCCESS","resultResponse":null,"cmdType":7,"failResult":null,"plate":"a","vehicleId":1},
                          {"commandNo":"c-2","result":"FAIL","resultResponse":null,"cmdType":7,"failResult":"busy","plate":"b","vehicleId":2}],
                         "msg":"Success"}""", MediaType.APPLICATION_JSON));

        service.get(TENANT, COMMAND, true);

        server.verify();
        verify(repository).updateTargetResult(eq(TENANT), eq(1L), eq("SUCCESS"), eq("SUCCESS"), eq(7), isNull(), isNull(), notNull());
        verify(repository).updateTargetResult(eq(TENANT), eq(2L), eq("FAILED"), eq("FAIL"), eq(7), isNull(), eq("busy"), notNull());
        verify(repository).updateCommandStatus(eq(TENANT), eq(COMMAND), eq("PARTIAL"), notNull());
    }
}
