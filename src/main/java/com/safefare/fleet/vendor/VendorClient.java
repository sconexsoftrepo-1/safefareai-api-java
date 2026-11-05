package com.safefare.fleet.vendor;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Map;
import java.util.Optional;

/**
 * HTTP client for the GPSTrackTech API (API_EN.pdf). Sends the documented common headers
 * ({@code key}, {@code version}, {@code Accept-Language}) and classifies every outcome into a
 * {@link VendorStatus}. It never retries: several vendor GET endpoints are destructive
 * (1.3, 2.3, 6.3, 10.5, 8.x), so retry policy belongs to the caller. The key is never logged.
 */
@Component
public class VendorClient {

    private static final Logger log = LoggerFactory.getLogger(VendorClient.class);
    private static final int MAX_LOGGED_MESSAGE = 200;

    private final RestClient http;
    private final ObjectMapper mapper;
    private final VendorCredentialResolver credentials;
    private final VendorProperties properties;

    public VendorClient(RestClient vendorRestClient, ObjectMapper mapper, VendorCredentialResolver credentials,
                        VendorProperties properties) {
        this.http = vendorRestClient;
        this.mapper = mapper;
        this.credentials = credentials;
        this.properties = properties;
    }

    public <T> VendorResult<T> get(long tenantId, String path, Map<String, ?> query, TypeReference<T> type) {
        return call(tenantId, HttpMethod.GET, path, query, null, type);
    }

    public <T> VendorResult<T> post(long tenantId, String path, Object body, TypeReference<T> type) {
        return call(tenantId, HttpMethod.POST, path, Map.of(), body, type);
    }

    /** Multipart form upload (9.1 /voice/addVoice). */
    public <T> VendorResult<T> postForm(long tenantId, String path, MultiValueMap<String, ?> form, TypeReference<T> type) {
        return call(tenantId, HttpMethod.POST, path, Map.of(), form, type);
    }

    private <T> VendorResult<T> call(long tenantId, HttpMethod method, String path, Map<String, ?> query, Object body,
                                     TypeReference<T> type) {
        Optional<VendorCredentials> creds = credentials.resolve(tenantId);
        if (creds.isEmpty()) {
            return VendorResult.notConfigured();
        }
        VendorCredentials c = creds.get();
        URI uri = uri(c.baseUrl(), path, query);
        long started = System.nanoTime();
        VendorResult<T> result;
        try {
            RestClient.RequestBodySpec spec = http.method(method).uri(uri)
                    .header("key", c.key())
                    .header("version", c.apiVersion() == null ? properties.apiVersion() : c.apiVersion())
                    .header("Accept-Language", properties.language())
                    .accept(MediaType.APPLICATION_JSON);
            if (body instanceof MultiValueMap<?, ?>) {
                spec.contentType(MediaType.MULTIPART_FORM_DATA).body(body);
            } else if (body != null) {
                spec.contentType(MediaType.APPLICATION_JSON).body(body);
            }
            result = spec.exchange((req, res) -> {
                int status = res.getStatusCode().value();
                byte[] bytes = res.getBody().readAllBytes();
                return interpret(status, bytes, type);
            }, true);
        } catch (ResourceAccessException e) {
            result = networkFailure(e);
        }
        log.info("vendor {} {} -> {} http={} code={} ({} ms)", method, path, result.status(), result.httpStatus(),
                result.vendorCode(), (System.nanoTime() - started) / 1_000_000);
        if (!result.isSuccess() && result.vendorMessage() != null) {
            log.warn("vendor {} {} message: {}", method, path, abbreviate(result.vendorMessage()));
        }
        return result;
    }

    <T> VendorResult<T> interpret(int httpStatus, byte[] bytes, TypeReference<T> type) {
        if (httpStatus >= 500) {
            return VendorResult.failure(VendorStatus.HTTP_SERVER_ERROR, httpStatus, null, null, true);
        }
        if (httpStatus >= 400) {
            return VendorResult.failure(VendorStatus.HTTP_CLIENT_ERROR, httpStatus, null, null, true);
        }
        JsonNode root;
        try {
            root = mapper.readTree(bytes);
        } catch (IOException e) {
            return VendorResult.failure(VendorStatus.INVALID_RESPONSE, httpStatus, null, "Body is not JSON", true);
        }
        if (root == null || !root.isObject() || !root.path("code").canConvertToInt()) {
            return VendorResult.failure(VendorStatus.INVALID_RESPONSE, httpStatus, null, "Missing envelope code", true);
        }
        int code = root.path("code").asInt();
        String msg = root.path("msg").isTextual() ? root.path("msg").asText() : null;
        VendorStatus status = switch (code) {
            case 200 -> VendorStatus.SUCCESS;
            case 400 -> VendorStatus.BAD_REQUEST;
            case 401 -> VendorStatus.PERMISSION_DENIED;
            case 500 -> VendorStatus.VENDOR_FAILURE;
            case 503 -> VendorStatus.RATE_LIMITED;
            case 504 -> VendorStatus.AUTH_FAILED;
            case 505 -> VendorStatus.VENDOR_TIMEOUT;
            default -> VendorStatus.UNKNOWN_CODE;
        };
        if (status != VendorStatus.SUCCESS) {
            return VendorResult.failure(status, httpStatus, code, msg, true);
        }
        JsonNode dataNode = root.get("data");
        Long total = root.path("total").canConvertToLong() ? root.path("total").asLong() : null;
        if (dataNode == null || dataNode.isNull()) {
            return VendorResult.success(null, total);
        }
        try {
            return VendorResult.success(mapper.convertValue(dataNode, type), total);
        } catch (IllegalArgumentException e) {
            return VendorResult.failure(VendorStatus.INVALID_RESPONSE, httpStatus, code, "Unexpected data shape", true);
        }
    }

    private static <T> VendorResult<T> networkFailure(ResourceAccessException e) {
        Throwable cause = e.getCause() == null ? e : e.getCause();
        if (cause instanceof HttpConnectTimeoutException || cause instanceof ConnectException
                || cause instanceof UnknownHostException || cause instanceof NoRouteToHostException) {
            return VendorResult.failure(VendorStatus.NETWORK_ERROR, null, null, cause.getClass().getSimpleName(), false);
        }
        if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
            return VendorResult.failure(VendorStatus.TIMEOUT, null, null, cause.getClass().getSimpleName(), true);
        }
        // Connection reset or similar after the request was written: outcome unknown.
        return VendorResult.failure(VendorStatus.NETWORK_ERROR, null, null, cause.getClass().getSimpleName(), true);
    }

    private static URI uri(String baseUrl, String path, Map<String, ?> query) {
        UriComponentsBuilder b = UriComponentsBuilder.fromUriString(baseUrl).path(path);
        query.forEach((k, v) -> {
            if (v != null) {
                b.queryParam(k, v);
            }
        });
        return b.encode().build().toUri();
    }

    private static String abbreviate(String s) {
        return s.length() <= MAX_LOGGED_MESSAGE ? s : s.substring(0, MAX_LOGGED_MESSAGE) + "...";
    }
}
