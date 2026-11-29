package com.safefare.fleet.vendor;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class VendorClientTest {

    private static final String BASE = "https://vendor.test/api";
    private static final TypeReference<List<VendorDtos.Group>> GROUPS = new TypeReference<>() { };
    private static final TypeReference<VendorDtos.RealTimeInfo> REALTIME = new TypeReference<>() { };

    private MockRestServiceServer server;
    private VendorClient client;
    private VendorCredentialResolver resolver;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        resolver = mock(VendorCredentialResolver.class);
        when(resolver.resolve(anyLong())).thenReturn(Optional.of(new VendorCredentials(BASE, "1.0", "secret-key")));
        VendorProperties props = new VendorProperties(true, "1.0", "en", Duration.ofSeconds(1), Duration.ofSeconds(1),
                "UTC", 100, Duration.ofDays(7), 100);
        client = new VendorClient(builder.build(), new ObjectMapper(), resolver, props);
    }

    private void respond(String path, String body) {
        server.expect(requestTo(BASE + path)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }

    @Test
    void successSendsDocumentedHeadersAndConvertsData() {
        server.expect(requestTo(BASE + "/group/list"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("key", "secret-key"))
                .andExpect(header("version", "1.0"))
                .andExpect(header("Accept-Language", "en"))
                .andRespond(withSuccess("""
                        {"code":200,"msg":"Success","data":[{"groupId":280,"groupName":"test11","email":null,"phone":null}],
                         "total":null,"extend":null}""", MediaType.APPLICATION_JSON));

        VendorResult<List<VendorDtos.Group>> r = client.get(1, "/group/list", Map.of(), GROUPS);

        assertThat(r.status()).isEqualTo(VendorStatus.SUCCESS);
        assertThat(r.data()).singleElement().satisfies(g -> {
            assertThat(g.groupId()).isEqualTo(280L);
            assertThat(g.groupName()).isEqualTo("test11");
        });
        server.verify();
    }

    @Test
    void postSendsJsonBody() {
        server.expect(requestTo(BASE + "/monitor/getRealTimeInfo"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.queryType").value("1"))
                .andExpect(jsonPath("$.queryParams[0]").value("45171231513"))
                .andRespond(withSuccess("""
                        {"code":200,"msg":"Success","data":{"onlineNum":0,"offlineNum":1,"list":[]},"total":null,"extend":null}""",
                        MediaType.APPLICATION_JSON));

        VendorResult<VendorDtos.RealTimeInfo> r = client.post(1, "/monitor/getRealTimeInfo",
                new VendorDtos.RealTimeQuery("1", List.of("45171231513")), REALTIME);

        assertThat(r.isSuccess()).isTrue();
        assertThat(r.data().offlineNum()).isEqualTo(1);
    }

    @Test
    void nullDataIsSuccessWithoutData() {
        respond("/group/list", "{\"code\":200,\"msg\":\"Success\",\"data\":null,\"total\":null,\"extend\":null}");
        VendorResult<List<VendorDtos.Group>> r = client.get(1, "/group/list", Map.of(), GROUPS);
        assertThat(r.status()).isEqualTo(VendorStatus.SUCCESS);
        assertThat(r.data()).isNull();
    }

    @Test
    void applicationLevelCodesAreDistinguishedFromHttpSuccess() {
        Map<Integer, VendorStatus> expected = Map.of(
                400, VendorStatus.BAD_REQUEST,
                401, VendorStatus.PERMISSION_DENIED,
                500, VendorStatus.VENDOR_FAILURE,
                503, VendorStatus.RATE_LIMITED,
                504, VendorStatus.AUTH_FAILED,
                505, VendorStatus.VENDOR_TIMEOUT,
                999, VendorStatus.UNKNOWN_CODE);
        expected.forEach((code, status) -> {
            VendorResult<?> r = client.interpret(200,
                    ("{\"code\":" + code + ",\"msg\":\"x\",\"data\":null}").getBytes(), GROUPS);
            assertThat(r.status()).as("code %s", code).isEqualTo(status);
            assertThat(r.vendorCode()).isEqualTo(code);
            assertThat(r.httpStatus()).isEqualTo(200);
        });
    }

    @Test
    void rateLimitedPathIsNotCalledAgainUntilTheVendorsWaitIsOver() {
        respond("/alarm/getAlarmInfo",
                "{\"code\":503,\"msg\":\"Rate limit exceeded. Please retry in 48 seconds.\",\"subCode\":\"server.busy.retry\"}");
        respond("/group/list", "{\"code\":200,\"msg\":\"Success\",\"data\":[],\"total\":null,\"extend\":null}");

        assertThat(client.post(1, "/alarm/getAlarmInfo", Map.of(), GROUPS).status()).isEqualTo(VendorStatus.RATE_LIMITED);
        // Second call is answered locally: the mock server expects no second /alarm/getAlarmInfo request.
        VendorResult<?> again = client.post(1, "/alarm/getAlarmInfo", Map.of(), GROUPS);
        assertThat(again.status()).isEqualTo(VendorStatus.RATE_LIMITED);
        assertThat(again.maybeSent()).isFalse();
        // Other paths are unaffected.
        assertThat(client.get(1, "/group/list", Map.of(), GROUPS).isSuccess()).isTrue();
        server.verify();
    }

    @Test
    void retryAfterUsesTheVendorsWait() {
        assertThat(VendorClient.retryAfter("Rate limit exceeded. Please retry in 48 seconds.")).isEqualTo(Duration.ofSeconds(49));
        assertThat(VendorClient.retryAfter("busy")).isEqualTo(VendorClient.DEFAULT_COOLDOWN);
        assertThat(VendorClient.retryAfter(null)).isEqualTo(VendorClient.DEFAULT_COOLDOWN);
        assertThat(VendorClient.retryAfter("retry in 99999 seconds")).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void http5xxIsServerError() {
        server.expect(requestTo(BASE + "/group/list")).andRespond(withStatus(HttpStatus.BAD_GATEWAY));
        assertThat(client.get(1, "/group/list", Map.of(), GROUPS).status()).isEqualTo(VendorStatus.HTTP_SERVER_ERROR);
    }

    @Test
    void http4xxIsClientErrorWithStatusPreserved() {
        server.expect(requestTo(BASE + "/group/list")).andRespond(withStatus(HttpStatus.NOT_FOUND));
        VendorResult<?> r = client.get(1, "/group/list", Map.of(), GROUPS);
        assertThat(r.status()).isEqualTo(VendorStatus.HTTP_CLIENT_ERROR);
        assertThat(r.httpStatus()).isEqualTo(404);
    }

    @Test
    void nonJsonBodyIsInvalidResponse() {
        server.expect(requestTo(BASE + "/group/list")).andRespond(withSuccess("<html>gateway</html>", MediaType.TEXT_HTML));
        assertThat(client.get(1, "/group/list", Map.of(), GROUPS).status()).isEqualTo(VendorStatus.INVALID_RESPONSE);
    }

    @Test
    void unexpectedDataShapeIsInvalidResponse() {
        respond("/group/list", "{\"code\":200,\"msg\":\"Success\",\"data\":\"not-a-list\"}");
        assertThat(client.get(1, "/group/list", Map.of(), GROUPS).status()).isEqualTo(VendorStatus.INVALID_RESPONSE);
    }

    @Test
    void readTimeoutIsTimeoutAndMaySent() {
        server.expect(requestTo(BASE + "/group/list")).andRespond(withException(new SocketTimeoutException("read timed out")));
        VendorResult<?> r = client.get(1, "/group/list", Map.of(), GROUPS);
        assertThat(r.status()).isEqualTo(VendorStatus.TIMEOUT);
        assertThat(r.maybeSent()).isTrue();
    }

    @Test
    void connectionRefusedIsNetworkErrorNotSent() {
        server.expect(requestTo(BASE + "/group/list")).andRespond(withException(new ConnectException("refused")));
        VendorResult<?> r = client.get(1, "/group/list", Map.of(), GROUPS);
        assertThat(r.status()).isEqualTo(VendorStatus.NETWORK_ERROR);
        assertThat(r.maybeSent()).isFalse();
    }

    @Test
    void missingCredentialsMeansNotConfiguredAndNoRequest() {
        when(resolver.resolve(anyLong())).thenReturn(Optional.empty());
        VendorResult<?> r = client.get(1, "/group/list", Map.of(), GROUPS);
        assertThat(r.status()).isEqualTo(VendorStatus.NOT_CONFIGURED);
        assertThat(r.maybeSent()).isFalse();
        server.verify(); // no request expected
    }

    @Test
    void credentialsToStringHidesKey() {
        assertThat(new VendorCredentials(BASE, "1.0", "secret-key").toString()).doesNotContain("secret-key");
    }
}
