package com.safefare.fleet.asset;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.dto.VendorDtos;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 7.1 device authorization (renewal) POST /vehicle/vehicleRecharge. It consumes vendor coins, so it needs
 * {@code confirm=true}; every accepted renewal is recorded in dbo.device_renewals. New expiry dates arrive
 * with the next device read (1.4 / 1.8).
 */
@Service
public class RenewalService {

    public record RenewalRequest(@NotEmpty @Size(max = 1000) List<Long> deviceIds, @NotNull @Min(1) @Max(10) Integer years,
                                 boolean confirm) {
    }

    public record RenewalDto(long id, Long requestedBy, int years, List<String> terminalNos, BigDecimal coinsConsumed,
                             Integer successCount, Instant createdAt) {
    }

    private static final TypeReference<VendorDtos.RechargeResult> RESULT = new TypeReference<>() { };
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() { };

    private final VendorClient vendor;
    private final DeviceTargets targets;
    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public RenewalService(VendorClient vendor, DeviceTargets targets, NamedParameterJdbcTemplate jdbc, AuditService audit,
                          ObjectMapper mapper) {
        this.vendor = vendor;
        this.targets = targets;
        this.jdbc = jdbc;
        this.audit = audit;
        this.mapper = mapper;
    }

    public RenewalDto renew(AuthPrincipal actor, RenewalRequest req) {
        long tenantId = actor.tenantId();
        if (!req.confirm()) {
            throw new ApiException(ErrorCode.CONFIRMATION_REQUIRED, "Renewal consumes vendor coins; repeat with confirm=true");
        }
        List<String> terminals = DeviceTargets.terminals(targets.resolve(tenantId, req.deviceIds(), 1000));
        VendorDtos.RechargeResult r = VendorFirst.requireWriteSuccess(vendor.post(tenantId, "/vehicle/vehicleRecharge",
                new VendorDtos.Recharge(req.years(), terminals, 1), RESULT));
        BigDecimal coins = r == null || r.coins() == null ? null : BigDecimal.valueOf(r.coins());
        Integer success = r == null ? null : r.successCount();
        long id = jdbc.queryForObject("""
                INSERT INTO dbo.device_renewals (tenant_id, requested_by, years, terminal_nos, coins_consumed, success_count)
                OUTPUT INSERTED.id VALUES (:tenantId, :userId, :years, :terminals, :coins, :success)
                """, new MapSqlParameterSource().addValue("tenantId", tenantId, Types.BIGINT)
                .addValue("userId", actor.userId(), Types.BIGINT).addValue("years", req.years().shortValue(), Types.SMALLINT)
                .addValue("terminals", json(terminals), Types.NVARCHAR).addValue("coins", coins, Types.DECIMAL)
                .addValue("success", success, Types.INTEGER), Long.class);
        audit.record(tenantId, actor.userId(), "DEVICE_RENEWAL", "DEVICE_RENEWAL", id, null,
                Map.of("deviceIds", req.deviceIds(), "years", req.years()));
        return new RenewalDto(id, actor.userId(), req.years(), terminals, coins, success, Times.now());
    }

    public Page<RenewalDto> list(long tenantId, int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("offset", (pageNumber - 1) * pageSize).addValue("size", pageSize);
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.device_renewals WHERE (:tenantId = 0 OR tenant_id = :tenantId)", p, Long.class);
        List<RenewalDto> rows = jdbc.queryForList("""
                SELECT id, requested_by, years, terminal_nos, coins_consumed, success_count, created_at
                FROM dbo.device_renewals WHERE (:tenantId = 0 OR tenant_id = :tenantId)
                ORDER BY created_at DESC, id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY
                """, p).stream().map(r -> new RenewalDto(((Number) r.get("id")).longValue(),
                r.get("requested_by") == null ? null : ((Number) r.get("requested_by")).longValue(),
                ((Number) r.get("years")).intValue(), strings((String) r.get("terminal_nos")),
                (BigDecimal) r.get("coins_consumed"),
                r.get("success_count") == null ? null : ((Number) r.get("success_count")).intValue(),
                Times.fromJdbc(r.get("created_at")))).toList();
        return new PageImpl<>(rows, PageRequest.of(pageNumber - 1, pageSize), total);
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> strings(String json) {
        try {
            return json == null ? List.of() : mapper.readValue(json, STRINGS);
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }
}
