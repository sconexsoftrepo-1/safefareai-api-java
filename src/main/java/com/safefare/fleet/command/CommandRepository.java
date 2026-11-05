package com.safefare.fleet.command;

import com.safefare.fleet.common.persistence.Times;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * dbo.commands / dbo.command_targets (one row per instruction, one per device) and the 8.1 / 8.30 data
 * that commands produce. The vendor commandNo identifies a target's result.
 */
@Repository
public class CommandRepository {

    public record CommandRow(long id, Long requestedBy, String type, String vendorEndpoint, String payload,
                             int targetCount, String status, Instant createdAt, Instant completedAt) {
    }

    public record TargetRow(long id, long commandId, long deviceId, String terminalNo, String vendorCommandNo,
                            String status, String failReason, String result, Integer vendorCmdType, String vendorResult,
                            int pollAttempts, Instant sentAt, Instant finishedAt) {
    }

    public record PassThroughRow(long id, long deviceId, String vendorMessageId, Integer messageType, String content,
                                 Instant vendorCreatedAt, Instant vendorUpdatedAt) {
    }

    private static final String COMMAND_COLUMNS = """
            SELECT id, requested_by, command_type, vendor_endpoint, payload, target_count, status, created_at,
                   completed_at FROM dbo.commands
            """;

    private static final String TARGET_COLUMNS = """
            SELECT id, command_id, device_id, terminal_no, vendor_command_no, status, fail_reason, result,
                   vendor_cmd_type, vendor_result, poll_attempts, sent_at, finished_at FROM dbo.command_targets
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public CommandRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long insertCommand(long tenantId, long requestedBy, String type, String endpoint, String payload,
                              int targetCount, String status, Instant completedAt) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.commands (tenant_id, requested_by, command_type, vendor_endpoint, payload, target_count,
                                          status, completed_at)
                OUTPUT INSERTED.id
                VALUES (:tenantId, :requestedBy, :type, :endpoint, :payload, :targetCount, :status, :completedAt)
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("requestedBy", requestedBy, Types.BIGINT)
                .addValue("type", type, Types.VARCHAR).addValue("endpoint", endpoint, Types.VARCHAR)
                .addValue("payload", payload, Types.NVARCHAR).addValue("targetCount", targetCount, Types.INTEGER)
                .addValue("status", status, Types.VARCHAR)
                .addValue("completedAt", Times.utc(completedAt), Types.TIMESTAMP), Long.class);
    }

    public void insertTarget(long tenantId, long commandId, long deviceId, String terminalNo, String vendorCommandNo,
                             String status, String failReason, Instant sentAt, Instant finishedAt) {
        jdbc.update("""
                INSERT INTO dbo.command_targets (tenant_id, command_id, device_id, terminal_no, vendor_command_no, status,
                                                 fail_reason, sent_at, finished_at)
                VALUES (:tenantId, :commandId, :deviceId, :terminalNo, :commandNo, :status, :failReason, :sentAt, :finishedAt)
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("commandId", commandId, Types.BIGINT)
                .addValue("deviceId", deviceId, Types.BIGINT).addValue("terminalNo", terminalNo, Types.VARCHAR)
                .addValue("commandNo", vendorCommandNo, Types.VARCHAR).addValue("status", status, Types.VARCHAR)
                .addValue("failReason", truncate(failReason, 200), Types.VARCHAR)
                .addValue("sentAt", Times.utc(sentAt), Types.TIMESTAMP)
                .addValue("finishedAt", Times.utc(finishedAt), Types.TIMESTAMP));
    }

    public Optional<CommandRow> findCommand(long tenantId, long id) {
        return jdbc.queryForList(COMMAND_COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id",
                Map.of("tenantId", tenantId, "id", id)).stream().findFirst().map(CommandRepository::command);
    }

    public Page<CommandRow> listCommands(long tenantId, String type, Long deviceId, int pageNumber, int pageSize) {
        String where = """
                 WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND (:type IS NULL OR command_type = :type)
                   AND (:deviceId IS NULL OR id IN (SELECT command_id FROM dbo.command_targets
                                                    WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId))
                """;
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("type", type, Types.VARCHAR).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("offset", (pageNumber - 1) * pageSize).addValue("size", pageSize);
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.commands" + where, p, Long.class);
        List<CommandRow> rows = jdbc.queryForList(COMMAND_COLUMNS + where
                + " ORDER BY created_at DESC, id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(CommandRepository::command).toList();
        return new PageImpl<>(rows, PageRequest.of(pageNumber - 1, pageSize), total);
    }

    public List<TargetRow> targets(long tenantId, long commandId) {
        return jdbc.queryForList(TARGET_COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND command_id = :commandId ORDER BY id",
                Map.of("tenantId", tenantId, "commandId", commandId)).stream().map(CommandRepository::target).toList();
    }

    public void updateTargetResult(long tenantId, long targetId, String status, String vendorResult, Integer cmdType,
                                   String result, String failReason, Instant finishedAt) {
        jdbc.update("""
                UPDATE dbo.command_targets
                SET status = :status, vendor_result = :vendorResult, vendor_cmd_type = COALESCE(:cmdType, vendor_cmd_type),
                    result = COALESCE(:result, result), fail_reason = COALESCE(:failReason, fail_reason),
                    finished_at = :finishedAt, poll_attempts = poll_attempts + 1
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("id", targetId, Types.BIGINT)
                .addValue("status", status, Types.VARCHAR).addValue("vendorResult", truncate(vendorResult, 20), Types.VARCHAR)
                .addValue("cmdType", cmdType, Types.INTEGER).addValue("result", result, Types.NVARCHAR)
                .addValue("failReason", truncate(failReason, 200), Types.VARCHAR)
                .addValue("finishedAt", Times.utc(finishedAt), Types.TIMESTAMP));
    }

    public void updateCommandStatus(long tenantId, long commandId, String status, Instant completedAt) {
        jdbc.update("UPDATE dbo.commands SET status = :status, completed_at = :completedAt WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id",
                new MapSqlParameterSource().addValue("tenantId", tenantId, Types.BIGINT).addValue("id", commandId, Types.BIGINT)
                        .addValue("status", status, Types.VARCHAR)
                        .addValue("completedAt", Times.utc(completedAt), Types.TIMESTAMP));
    }

    /** 8.1 result: terminal attributes saved on the device. A null value keeps the stored one. */
    public void updateDeviceProperties(long tenantId, long deviceId, String iccid, String model, String hardware,
                                       String firmware, String json) {
        jdbc.update("""
                UPDATE dbo.devices SET iccid = COALESCE(:iccid, iccid), terminal_model = COALESCE(:model, terminal_model),
                       hardware_version = COALESCE(:hardware, hardware_version),
                       firmware_version = COALESCE(:firmware, firmware_version), terminal_properties = :json,
                       properties_synced_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :deviceId
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("iccid", truncate(iccid, 30), Types.VARCHAR).addValue("model", truncate(model, 60), Types.VARCHAR)
                .addValue("hardware", truncate(hardware, 60), Types.VARCHAR)
                .addValue("firmware", truncate(firmware, 200), Types.VARCHAR).addValue("json", json, Types.NVARCHAR)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    // ---- 8.30 pass-through data -------------------------------------------------------------------

    public void upsertPassThrough(long tenantId, long deviceId, String vendorMessageId, Integer messageType,
                                  String content, Instant createdAt, Instant updatedAt) {
        jdbc.update("""
                MERGE dbo.device_passthrough_messages WITH (HOLDLOCK) AS t
                USING (SELECT :tenantId AS tenant_id, :deviceId AS device_id, :messageId AS vendor_message_id) AS s
                   ON t.tenant_id = s.tenant_id AND t.device_id = s.device_id AND t.vendor_message_id = s.vendor_message_id
                WHEN MATCHED THEN UPDATE SET message_type = COALESCE(:messageType, t.message_type),
                     content = COALESCE(:content, t.content), vendor_created_at = COALESCE(:createdAt, t.vendor_created_at),
                     vendor_updated_at = COALESCE(:updatedAt, t.vendor_updated_at), synced_at = :now
                WHEN NOT MATCHED THEN INSERT (tenant_id, device_id, vendor_message_id, message_type, content,
                                              vendor_created_at, vendor_updated_at, synced_at)
                     VALUES (:tenantId, :deviceId, :messageId, :messageType, :content, :createdAt, :updatedAt, :now);
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("messageId", vendorMessageId, Types.VARCHAR).addValue("messageType", messageType, Types.INTEGER)
                .addValue("content", content, Types.NVARCHAR).addValue("createdAt", Times.utc(createdAt), Types.TIMESTAMP)
                .addValue("updatedAt", Times.utc(updatedAt), Types.TIMESTAMP)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    public List<PassThroughRow> passThrough(long tenantId, long deviceId, Integer messageType, Instant from, Instant to) {
        return jdbc.queryForList("""
                SELECT id, device_id, vendor_message_id, message_type, content, vendor_created_at, vendor_updated_at
                FROM dbo.device_passthrough_messages
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId AND (:type IS NULL OR message_type = :type)
                  AND vendor_created_at >= :from AND vendor_created_at < :to
                ORDER BY vendor_created_at, id
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("type", messageType, Types.INTEGER).addValue("from", Times.utc(from), Types.TIMESTAMP)
                .addValue("to", Times.utc(to), Types.TIMESTAMP))
                .stream().map(r -> new PassThroughRow(num(r.get("id")), num(r.get("device_id")),
                        (String) r.get("vendor_message_id"),
                        r.get("message_type") == null ? null : ((Number) r.get("message_type")).intValue(),
                        (String) r.get("content"), Times.fromJdbc(r.get("vendor_created_at")),
                        Times.fromJdbc(r.get("vendor_updated_at")))).toList();
    }

    private static CommandRow command(Map<String, Object> r) {
        return new CommandRow(num(r.get("id")), r.get("requested_by") == null ? null : num(r.get("requested_by")),
                (String) r.get("command_type"), (String) r.get("vendor_endpoint"), (String) r.get("payload"),
                ((Number) r.get("target_count")).intValue(), (String) r.get("status"),
                Times.fromJdbc(r.get("created_at")), Times.fromJdbc(r.get("completed_at")));
    }

    private static TargetRow target(Map<String, Object> r) {
        return new TargetRow(num(r.get("id")), num(r.get("command_id")), num(r.get("device_id")),
                (String) r.get("terminal_no"), (String) r.get("vendor_command_no"), (String) r.get("status"),
                (String) r.get("fail_reason"), (String) r.get("result"),
                r.get("vendor_cmd_type") == null ? null : ((Number) r.get("vendor_cmd_type")).intValue(),
                (String) r.get("vendor_result"), ((Number) r.get("poll_attempts")).intValue(),
                Times.fromJdbc(r.get("sent_at")), Times.fromJdbc(r.get("finished_at")));
    }

    private static long num(Object o) {
        return ((Number) o).longValue();
    }

    static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
