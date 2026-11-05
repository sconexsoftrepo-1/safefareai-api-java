package com.safefare.fleet.command;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceTargets;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.command.CommandRepository.CommandRow;
import com.safefare.fleet.command.CommandRepository.PassThroughRow;
import com.safefare.fleet.command.CommandRepository.TargetRow;
import com.safefare.fleet.common.api.DataSourceInfo;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorFirst.Local;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorTimes;
import com.safefare.fleet.vendor.dto.VendorDtos;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Terminal instructions (8.x). Sending is a vendor write: nothing is stored unless the vendor accepted the
 * request. The vendor answers per device (successList / failList); accepted targets carry a commandNo whose
 * outcome is read with 8.2 (one) or 8.4 (several) when the command is fetched with refresh=true.
 */
@Service
public class CommandService {

    public record CommandRequest(@NotNull CommandType type, @NotEmpty List<Long> deviceIds, Map<String, Object> params,
                                 boolean confirm) {
    }

    public record TargetDto(Long id, long deviceId, String terminalNo, @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"QUEUED", "SENT", "SUCCESS", "FAILED", "TIMEOUT"}) String status, String vendorCommandNo,
                            String failReason, String vendorResult, Integer vendorCmdType, JsonNode result,
                            Instant sentAt, Instant finishedAt) {
    }

    public record CommandDto(long id, String type, String section, @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"PENDING", "SENT", "PARTIAL", "SUCCESS", "FAILED"}) String status, int targetCount, Long requestedBy,
                             JsonNode params, Instant createdAt, Instant completedAt, List<TargetDto> targets) {
    }

    public record PassThroughDto(Long id, Long deviceId, String vendorMessageId, Integer messageType, String content,
                                 Instant createdAt, Instant updatedAt) {
    }

    /** Vendor limit per instruction (8.x announcement). */
    static final int MAX_TARGETS = 1000;
    /** A target without a result after this long is reported as TIMEOUT. */
    static final Duration RESULT_TIMEOUT = Duration.ofMinutes(30);

    private static final TypeReference<JsonNode> JSON = new TypeReference<>() { };
    private static final TypeReference<VendorDtos.CommandResult> RESULT = new TypeReference<>() { };
    private static final TypeReference<List<VendorDtos.CommandResult>> RESULTS = new TypeReference<>() { };
    private static final TypeReference<List<VendorDtos.PassThroughData>> PASS_THROUGH = new TypeReference<>() { };
    private static final Set<String> OPEN = Set.of("QUEUED", "SENT");
    private static final Pattern DIGITS = Pattern.compile("^\\d{1,9}$");

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final CommandRepository commands;
    private final DeviceTargets targets;
    private final VendorTimes times;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public CommandService(VendorClient vendor, VendorFirst vendorFirst, CommandRepository commands, DeviceTargets targets,
                          VendorTimes times, TransactionTemplate tx, AuditService audit, ObjectMapper mapper) {
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.commands = commands;
        this.targets = targets;
        this.times = times;
        this.tx = tx;
        this.audit = audit;
        this.mapper = mapper;
    }

    public List<CommandType.Definition> types() {
        return Arrays.stream(CommandType.values()).map(CommandType::definition).toList();
    }

    // ---- send ---------------------------------------------------------------------------------------

    public CommandDto send(AuthPrincipal actor, CommandRequest req) {
        long tenantId = actor.tenantId();
        CommandType type = req.type();
        if (type.critical()) {
            if (!actor.has("command.critical")) {
                throw new ApiException(ErrorCode.FORBIDDEN, "This instruction requires the command.critical permission");
            }
            if (!req.confirm()) {
                throw new ApiException(ErrorCode.CONFIRMATION_REQUIRED);
            }
        }
        Map<String, Object> params = validate(type, req.params());
        List<Device> devices = targets.resolve(tenantId, req.deviceIds(), type.singleDevice() ? 1 : MAX_TARGETS);
        if (DeviceTargets.linked(devices).size() != devices.size()) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED,
                    "Some devices are not linked to the vendor (not synced); no instruction was sent");
        }

        VendorResult<JsonNode> result;
        if (type == CommandType.PROPERTIES_QUERY) {
            Device d = devices.get(0);
            result = vendor.get(tenantId, type.vendorPath(), Map.of("vehicleId", d.getVendorVehicleId()), JSON);
        } else {
            String terminalNos = String.join(",", DeviceTargets.terminals(devices));
            if (type.post()) {
                Map<String, Object> body = new LinkedHashMap<>(params);
                body.put("terminalNo", terminalNos);
                result = vendor.post(tenantId, type.vendorPath(), body, JSON);
            } else {
                Map<String, Object> query = new LinkedHashMap<>(params);
                query.put("terminalNo", terminalNos);
                result = vendor.get(tenantId, type.vendorPath(), query, JSON);
            }
        }
        JsonNode data = VendorFirst.requireWriteSuccess(result);
        Map<String, Outcome> outcomes = outcomes(type, devices, data);

        return tx.execute(s -> {
            Instant now = Times.now();
            long accepted = outcomes.values().stream().filter(o -> o.accepted).count();
            String status = accepted == 0 ? "FAILED" : accepted < devices.size() ? "PARTIAL" : "SENT";
            long id = commands.insertCommand(tenantId, actor.userId(), type.name(), type.vendorPath(), json(params),
                    devices.size(), status, accepted == 0 ? now : null);
            for (Device d : devices) {
                Outcome o = outcomes.get(d.getTerminalNo());
                commands.insertTarget(tenantId, id, d.getId(), d.getTerminalNo(), o.commandNo,
                        o.accepted ? "SENT" : "FAILED", o.failReason, now, o.accepted ? null : now);
            }
            audit.record(tenantId, actor.userId(), "COMMAND_SEND", "COMMAND", id, null,
                    Map.of("type", type.name(), "deviceIds", req.deviceIds(), "params", params));
            return load(tenantId, id);
        });
    }

    private record Outcome(boolean accepted, String commandNo, String failReason) {
    }

    /**
     * Interprets the vendor answer. 8.1 returns {commandNo}; the others return successList / failList, whose
     * entries are objects or (8.26-8.29 examples) bare terminal numbers. A null answer means accepted without
     * tracking numbers; devices missing from non-null lists count as failed.
     */
    Map<String, Outcome> outcomes(CommandType type, List<Device> devices, JsonNode data) {
        Map<String, Outcome> result = new HashMap<>();
        if (data == null || data.isNull() || data.isMissingNode()) {
            devices.forEach(d -> result.put(d.getTerminalNo(), new Outcome(true, null, null)));
            return result;
        }
        if (type == CommandType.PROPERTIES_QUERY || (data.has("commandNo") && !data.has("successList"))) {
            String no = text(data.get("commandNo"));
            devices.forEach(d -> result.put(d.getTerminalNo(), new Outcome(true, no, null)));
            return result;
        }
        for (JsonNode n : iterable(data.get("successList"))) {
            String terminal = n.isTextual() ? n.asText() : text(n.get("terminalNo"));
            if (terminal != null) {
                result.put(terminal, new Outcome(true, n.isObject() ? text(n.get("commandNo")) : null, null));
            }
        }
        for (JsonNode n : iterable(data.get("failList"))) {
            String terminal = n.isTextual() ? n.asText() : text(n.get("terminalNo"));
            if (terminal != null) {
                result.put(terminal, new Outcome(false, null, n.isObject() ? text(n.get("failMsg")) : "Rejected by the vendor"));
            }
        }
        devices.forEach(d -> result.putIfAbsent(d.getTerminalNo(), new Outcome(false, null, "Not reported by the vendor")));
        return result;
    }

    /** Required keys present, unknown keys rejected, GET values scalar, documented formats enforced. */
    static Map<String, Object> validate(CommandType type, Map<String, Object> params) {
        Map<String, Object> p = params == null ? Map.of() : params;
        for (String key : p.keySet()) {
            if (!type.required().contains(key) && !type.optional().contains(key)) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "Unsupported parameter for " + type + ": " + key);
            }
        }
        Map<String, Object> clean = new LinkedHashMap<>();
        for (String key : type.required()) {
            Object v = p.get(key);
            if (v == null || (v instanceof String s && s.isBlank())) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "params." + key + " is required for " + type);
            }
        }
        for (Map.Entry<String, Object> e : p.entrySet()) {
            Object v = e.getValue();
            if (v == null) {
                continue;
            }
            boolean scalar = v instanceof String || v instanceof Number || v instanceof Boolean;
            if (!type.post() && !scalar) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "params." + e.getKey() + " must be a single value");
            }
            Pattern format = type.formats().get(e.getKey());
            if (format != null && (!scalar || !format.matcher(String.valueOf(v)).matches())) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "params." + e.getKey() + " must match " + format.pattern());
            }
            clean.put(e.getKey(), v);
        }
        return clean;
    }

    // ---- read and refresh ---------------------------------------------------------------------------

    public Page<CommandDto> list(long tenantId, CommandType type, Long deviceId, int pageNumber, int pageSize) {
        return commands.listCommands(tenantId, type == null ? null : type.name(), deviceId, pageNumber, pageSize)
                .map(c -> dto(c, List.of()));
    }

    /**
     * With {@code refresh}, asks the vendor for the outcome of open targets (8.2 for one commandNo, 8.4
     * batch otherwise) and stores it. Vendor failures leave the stored state, which is then returned as LOCAL.
     */
    public Sourced<CommandDto> get(long tenantId, long id, boolean refresh) {
        CommandRow command = commands.findCommand(tenantId, id).orElseThrow(() -> ApiException.notFound("Command"));
        List<TargetRow> open = commands.targets(tenantId, id).stream()
                .filter(t -> OPEN.contains(t.status()) && t.vendorCommandNo() != null).toList();
        if (!refresh || open.isEmpty()) {
            return Sourced.of(load(tenantId, id), DataSourceInfo.local(null, null));
        }
        VendorResult<List<VendorDtos.CommandResult>> result;
        if (open.size() == 1) {
            VendorResult<VendorDtos.CommandResult> one = vendor.get(tenantId, "/command/getResult",
                    Map.of("commandNo", open.get(0).vendorCommandNo()), RESULT);
            result = one.isSuccess()
                    ? VendorResult.success(one.data() == null ? List.of() : List.of(one.data()), null)
                    : VendorResult.failure(one.status(), one.httpStatus(), one.vendorCode(), one.vendorMessage(), one.maybeSent());
        } else {
            result = vendor.post(tenantId, "/command/getBatchResult", new VendorDtos.CommandNoList(
                    open.stream().map(TargetRow::vendorCommandNo).toList()), RESULTS);
        }
        // Legacy codes (seeded before the registry existed) have no CommandType; their results are still refreshed.
        CommandType type = CommandType.fromCode(command.type());
        return vendorFirst.read(result, list -> false,
                list -> {
                    applyResults(tenantId, command, open, list, type);
                    return load(tenantId, id);
                },
                list -> load(tenantId, id),
                () -> Local.of(load(tenantId, id), false, null));
    }

    private void applyResults(long tenantId, CommandRow command, List<TargetRow> open,
                              List<VendorDtos.CommandResult> results, CommandType type) {
        Map<String, VendorDtos.CommandResult> byNo = results.stream().filter(r -> r.commandNo() != null)
                .collect(Collectors.toMap(VendorDtos.CommandResult::commandNo, Function.identity(), (a, b) -> a));
        Instant now = Times.now();
        for (TargetRow t : open) {
            VendorDtos.CommandResult r = byNo.get(t.vendorCommandNo());
            if (r == null) {
                if (t.sentAt() != null && t.sentAt().plus(RESULT_TIMEOUT).isBefore(now)) {
                    commands.updateTargetResult(tenantId, t.id(), "TIMEOUT", null, null, null, "No result from the vendor", now);
                }
                continue;
            }
            String vendorResult = r.result() == null ? null : r.result().trim().toUpperCase();
            String status = "SUCCESS".equals(vendorResult) ? "SUCCESS" : "FAIL".equals(vendorResult) ? "FAILED" : "SENT";
            commands.updateTargetResult(tenantId, t.id(), status, vendorResult, r.cmdType(),
                    r.resultResponse() == null || r.resultResponse().isNull() ? null : r.resultResponse().toString(),
                    r.failResult(), "SENT".equals(status) ? null : now);
            if (type == CommandType.PROPERTIES_QUERY && "SUCCESS".equals(status)
                    && r.resultResponse() != null && r.resultResponse().isObject()) {
                JsonNode p = r.resultResponse();
                commands.updateDeviceProperties(tenantId, t.deviceId(), text(p.get("iccid")), text(p.get("terminalModel")),
                        text(p.get("hardwareVersion")), text(p.get("firmwareVersion")), p.toString());
            }
        }
        List<TargetRow> all = commands.targets(tenantId, command.id());
        boolean anyOpen = all.stream().anyMatch(t -> OPEN.contains(t.status()));
        long ok = all.stream().filter(t -> "SUCCESS".equals(t.status())).count();
        String status = anyOpen ? (all.stream().anyMatch(t -> "FAILED".equals(t.status())) ? "PARTIAL" : "SENT")
                : ok == all.size() ? "SUCCESS" : ok == 0 ? "FAILED" : "PARTIAL";
        commands.updateCommandStatus(tenantId, command.id(), status, anyOpen ? null : now);
    }

    // ---- 8.30 pass-through data ---------------------------------------------------------------------

    /** 8.30 GET /command/queryPassThroughData for one device; stored by (device, vendor id). */
    public Sourced<List<PassThroughDto>> passThrough(long tenantId, long deviceId, int messageType, Instant from, Instant to) {
        if (!from.isBefore(to)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "from must be before to");
        }
        Device device = targets.one(tenantId, deviceId);
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("terminalNo", device.getTerminalNo());
        query.put("passThroughType", messageType);
        query.put("startTime", times.format(from));
        query.put("endTime", times.format(to));
        VendorResult<List<VendorDtos.PassThroughData>> result = device.getVendorVehicleId() == null ? VendorResult.notLinked()
                : vendor.get(tenantId, "/command/queryPassThroughData", query, PASS_THROUGH);
        return vendorFirst.read(result, List::isEmpty,
                data -> {
                    for (VendorDtos.PassThroughData m : data) {
                        if (m.id() != null && m.id().length() <= 40) {
                            commands.upsertPassThrough(tenantId, deviceId, m.id(), integer(m.messageType()), m.content(),
                                    times.parse(m.createTime()), times.parse(m.updateTime()));
                        }
                    }
                    return commands.passThrough(tenantId, deviceId, messageType, from, to).stream().map(CommandService::dto).toList();
                },
                data -> data.stream().map(m -> new PassThroughDto(null, deviceId, m.id(), integer(m.messageType()),
                        m.content(), times.parse(m.createTime()), times.parse(m.updateTime()))).toList(),
                () -> {
                    List<PassThroughDto> rows = commands.passThrough(tenantId, deviceId, messageType, from, to).stream()
                            .map(CommandService::dto).toList();
                    return Local.of(rows, rows.isEmpty(), null);
                });
    }

    // ---- mapping --------------------------------------------------------------------------------------

    private CommandDto load(long tenantId, long id) {
        CommandRow c = commands.findCommand(tenantId, id).orElseThrow(() -> ApiException.notFound("Command"));
        return dto(c, commands.targets(tenantId, id));
    }

    private CommandDto dto(CommandRow c, List<TargetRow> rows) {
        List<TargetDto> list = new ArrayList<>();
        for (TargetRow t : rows) {
            list.add(new TargetDto(t.id(), t.deviceId(), t.terminalNo(), t.status(), t.vendorCommandNo(), t.failReason(),
                    t.vendorResult(), t.vendorCmdType(), parse(t.result()), t.sentAt(), t.finishedAt()));
        }
        CommandType type = CommandType.fromCode(c.type());
        String section = type == null ? null : type.section();
        return new CommandDto(c.id(), c.type(), section, c.status(), c.targetCount(), c.requestedBy(), parse(c.payload()),
                c.createdAt(), c.completedAt(), list);
    }

    private static PassThroughDto dto(PassThroughRow r) {
        return new PassThroughDto(r.id(), r.deviceId(), r.vendorMessageId(), r.messageType(), r.content(),
                r.vendorCreatedAt(), r.vendorUpdatedAt());
    }

    /** Stored results are JSON objects or plain vendor strings; the latter are returned as JSON strings. */
    private JsonNode parse(String value) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.readTree(value);
        } catch (JsonProcessingException e) {
            return mapper.getNodeFactory().textNode(value);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "params are not serializable");
        }
    }

    private static Iterable<JsonNode> iterable(JsonNode node) {
        return node == null || !node.isArray() ? List.of() : node;
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() || node.asText().isBlank() ? null : node.asText();
    }

    private static Integer integer(String value) {
        return value != null && DIGITS.matcher(value.trim()).matches() ? Integer.valueOf(value.trim()) : null;
    }
}
