package com.safefare.fleet.common.web;

import com.safefare.fleet.common.error.ErrorCode;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.method.HandlerMethod;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Swagger UI at /swagger-ui/index.html. Sign in with POST /api/v1/auth/login, then paste the
 * accessToken into "Authorize". Disable on public servers with FLEET_SWAGGER_ENABLED=false.
 * <p>
 * Every operation documents its error responses (shared ErrorResponse schema), its required permission
 * (from {@code @PreAuthorize}) and the X-Request-Id header. Public operations (see SecurityConfig) have
 * no bearer requirement.
 */
@Configuration
public class OpenApiConfig {

    private static final String BEARER = "bearerAuth";
    private static final String ERROR_SCHEMA = "ErrorResponse";
    private static final String REF = "#/components/schemas/" + ERROR_SCHEMA;

    /** Operations permitted without a token in SecurityConfig. */
    private static final Set<String> PUBLIC_OPERATIONS = Set.of("POST /api/v1/auth/login", "POST /api/v1/auth/refresh");

    private static final Pattern QUOTED = Pattern.compile("'([^']+)'");

    private static final String DESCRIPTION = """
            Safe-Fare Fleet backend-for-frontend. Valid status values, transitions and these conventions are also \
            served by `GET /api/v1/reference/statuses`.

            **Envelope.** Every response is `{code, msg, data, total, extend}`; `code` equals the HTTP status.

            **Vendor data.** Vendor-backed reads report their source in `extend` (`source` VENDOR or LOCAL, `stale`, \
            `fallbackReason`, `message`). When the vendor (GPSTrackTech) returns no data, `msg` and `extend.message` \
            are **"No data from vendor"** and `extend.fallbackReason` is `VENDOR_EMPTY`. When stored data is served \
            instead, `source` is LOCAL and `stale` is true.

            **Errors.** `extend` is `{errorCode, fieldErrors[], requestId}`. `requestId` equals the `X-Request-Id` \
            response header; send your own `X-Request-Id` to correlate. Status codes: 400 validation or invalid value, \
            401 missing or expired token, 403 missing permission, 404 not found (also for records of another tenant), \
            409 conflict or transition not allowed, 502/503/504 vendor or database problems, 500 unexpected.

            **Times.** Every instant in a response is ISO-8601 with the fleet zone's offset (`fleet.api.time-zone`, \
            default Asia/Kolkata), e.g. `2026-11-30T09:15:00+05:30`: the same instant as the UTC value. Requests may \
            send `Z` or any offset. Ranges are `[from, to)`: `from` inclusive, `to` exclusive; a missing `to` means \
            now. Plain dates and per-day defaults such as "today" are UTC dates.

            **Paging.** `pageNumber` starts at 1; `pageSize` 1-100 (default 20); `total` counts all matching records.

            **Access.** Every record is scoped to the caller's tenant. Each operation lists its required permission. \
            The Safe-Fare Admin (signs in without `tenantCode`) has no tenant of its own: send `?tenantId=<tenant id>` \
            (or the `X-Tenant-Id` header) on create/update/delete operations (list tenants with \
            `GET /api/v1/platform/tenants`), otherwise they answer 400 `TENANT_REQUIRED`; reads without it cover every \
            tenant. Tenant users may omit it; any other tenant's id answers 403 `TENANT_ACCESS_DENIED`. \
            `/api/v1/driver/**` also requires `driver.app` and a user linked to a driver profile, and only returns that driver's data.
            """;

    @Bean
    OpenAPI fleetOpenApi() {
        return new OpenAPI()
                .info(new Info().title("Safe-Fare Fleet BFF").version("v1").description(DESCRIPTION))
                .components(new Components()
                        .addSecuritySchemes(BEARER, new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList(BEARER));
    }

    /** Public operations, required permissions and the documented error responses. */
    @Bean
    OperationCustomizer fleetOperationCustomizer() {
        return (operation, handler) -> {
            String permission = permission(handler);
            if (permission != null) {
                operation.addExtension("x-required-permission", permission);
                operation.setDescription(append(operation.getDescription(), "**Required permission:** " + permission));
            }
            return operation;
        };
    }

    /** Runs after paths are built, so the HTTP method and path are known. */
    @Bean
    OpenApiCustomizer fleetErrorResponses() {
        return openApi -> {
            if (openApi.getPaths() == null) {
                return;
            }
            // Added here, not on the base bean: springdoc drops schemas that nothing referenced before this step.
            if (openApi.getComponents() == null) {
                openApi.setComponents(new Components());
            }
            openApi.getComponents().addSchemas(ERROR_SCHEMA, errorSchema());
            openApi.getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, op) -> {
                boolean isPublic = PUBLIC_OPERATIONS.contains(method.name() + " " + path);
                if (isPublic) {
                    op.setSecurity(List.of());
                    op.setDescription(append(op.getDescription(), "**Public:** no bearer token required."));
                } else if (op.getExtensions() == null || !op.getExtensions().containsKey("x-required-permission")) {
                    op.setDescription(append(op.getDescription(), "**Required permission:** none (any signed-in user)"));
                }
                if (!isPublic) {
                    op.addParametersItem(new Parameter().in("header").name("X-Tenant-Id").required(false)
                            .schema(new IntegerSchema().format("int64"))
                            .description("Safe-Fare Admin: the tenant to work in (required for tenant data). "
                                    + "Tenant users: omit, or send their own tenant id."));
                    boolean hasTenantParam = op.getParameters() != null && op.getParameters().stream()
                            .anyMatch(p -> "query".equals(p.getIn()) && "tenantId".equals(p.getName()));
                    if (!hasTenantParam) {
                        op.addParametersItem(new Parameter().in("query").name("tenantId").required(false)
                                .schema(new IntegerSchema().format("int64"))
                                .description("Same as X-Tenant-Id, as a query parameter. Safe-Fare Admin: the tenant "
                                        + "to work in (from GET /api/v1/platform/tenants). Tenant users: omit (the "
                                        + "tenant comes from the access token), or send their own tenant id."));
                    }
                }
                if ("GET".equals(method.name()) && TenantColumnsAdvice.paths().contains(path)) {
                    op.setDescription(append(op.getDescription(), "**Tenant columns:** every row also has `tenantId` "
                            + "(int64) and `tenantName` (string), the tenant the row belongs to. Safe-Fare Admin: "
                            + "send this `tenantId` as `?tenantId=` to operate on the row's tenant."));
                }
                addErrors(op, method.name(), path, isPublic);
            }));
        };
    }

    private static void addErrors(Operation op, String method, String path, boolean isPublic) {
        ApiResponses responses = op.getResponses() == null ? new ApiResponses() : op.getResponses();
        Map<String, String> errors = new LinkedHashMap<>();
        errors.put("400", "VALIDATION_FAILED, MALFORMED_REQUEST, INVALID_VALUE or another 400 error code; see fieldErrors");
        if (isPublic) {
            if (path.endsWith("/login") || path.endsWith("/refresh")) {
                errors.put("401", "INVALID_CREDENTIALS or INVALID_TOKEN");
            }
        } else {
            errors.put("401", "UNAUTHENTICATED or INVALID_TOKEN: missing, invalid or expired access token");
            errors.put("403", "FORBIDDEN: the caller lacks the required permission or record access");
        }
        if (path.contains("{")) {
            errors.put("404", "NOT_FOUND: no such record in the caller's tenant");
        }
        if (!"GET".equals(method)) {
            errors.put("409", "Conflict: duplicate, record in use, transition not allowed (OPERATION_NOT_ALLOWED) "
                    + "or CONFIRMATION_REQUIRED");
        }
        errors.put("500", "INTERNAL_ERROR: unexpected server error; quote requestId");
        errors.put("502", "VENDOR_AUTH_FAILED or VENDOR_RESPONSE_INVALID");
        errors.put("503", "SERVICE_UNAVAILABLE, VENDOR_UNAVAILABLE, VENDOR_NOT_CONFIGURED or DATA_UNAVAILABLE");
        errors.put("504", "VENDOR_OUTCOME_UNKNOWN: check the current state before retrying");
        errors.forEach((status, description) -> {
            if (!responses.containsKey(status)) {
                responses.addApiResponse(status, error(description));
            }
        });
        responses.values().forEach(r -> r.addHeaderObject(RequestCorrelationFilter.HEADER,
                new Header().description("Request id, also in extend.requestId of error responses").schema(new StringSchema())));
        op.setResponses(responses);
    }

    private static ApiResponse error(String description) {
        return new ApiResponse().description(description)
                .content(new Content().addMediaType("application/json", new MediaType().schema(new Schema<>().$ref(REF))));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Schema<?> errorSchema() {
        Schema fieldError = new ObjectSchema()
                .addProperty("field", new StringSchema())
                .addProperty("message", new StringSchema());
        Schema details = new ObjectSchema()
                .addProperty("errorCode", new StringSchema()._enum(Arrays.stream(ErrorCode.values()).map(Enum::name).toList()))
                .addProperty("fieldErrors", new ArraySchema().items(fieldError))
                .addProperty("requestId", new StringSchema());
        return new ObjectSchema()
                .description("Error envelope: code = HTTP status, data and total are null")
                .addProperty("code", new IntegerSchema().example(400))
                .addProperty("msg", new StringSchema().example("Request validation failed"))
                .addProperty("data", new ObjectSchema().nullable(true))
                .addProperty("total", new IntegerSchema().nullable(true))
                .addProperty("extend", details);
    }

    /** The authorities named in the method's (or else the class's) {@code @PreAuthorize}. */
    private static String permission(HandlerMethod handler) {
        PreAuthorize pre = AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(), PreAuthorize.class);
        if (pre == null) {
            pre = AnnotatedElementUtils.findMergedAnnotation(handler.getBeanType(), PreAuthorize.class);
        }
        if (pre == null) {
            return null;
        }
        List<String> names = new ArrayList<>();
        Matcher m = QUOTED.matcher(pre.value());
        while (m.find()) {
            names.add(m.group(1));
        }
        if (names.isEmpty()) {
            return pre.value();
        }
        return String.join(pre.value().contains("hasAnyAuthority") || pre.value().contains(" or ") ? " or " : " and ", names);
    }

    private static String append(String description, String line) {
        return description == null || description.isBlank() ? line : description + "\n\n" + line;
    }
}
