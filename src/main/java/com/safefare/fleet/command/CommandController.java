package com.safefare.fleet.command;

import com.safefare.fleet.command.CommandService.CommandDto;
import com.safefare.fleet.command.CommandService.CommandRequest;
import com.safefare.fleet.command.CommandService.PassThroughDto;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * Terminal instructions (vendor 8.1-8.30). Most instructions only reach devices that are online; the
 * calibration instructions (8.20-8.23) are queued by the vendor.
 */
@RestController
@RequestMapping("/api/v1")
public class CommandController {

    private final CommandService commands;

    public CommandController(CommandService commands) {
        this.commands = commands;
    }

    /** Every instruction with its vendor section, required/optional params and formats. */
    @GetMapping("/commands/types")
    @PreAuthorize("hasAuthority('command.send')")
    public ApiResponse<List<CommandType.Definition>> types() {
        return ApiResponse.list(commands.types());
    }

    /**
     * Sends an instruction to the devices. Critical instructions (OIL_ELECTRIC, OUTPUT_CONTROL, MILEAGE_RESET,
     * LISTEN_IN, REMOTE_OPERATE, PASSTHROUGH) also need command.critical and confirm=true.
     */
    @PostMapping("/commands")
    @PreAuthorize("hasAuthority('command.send')")
    public ResponseEntity<ApiResponse<CommandDto>> send(@Valid @RequestBody CommandRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(commands.send(CurrentUser.get(), body)));
    }

    @GetMapping("/commands")
    @PreAuthorize("hasAuthority('command.send')")
    public ApiResponse<List<CommandDto>> list(
            @RequestParam(required = false) CommandType type,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(commands.list(CurrentUser.tenantId(), type, deviceId, pageNumber, pageSize));
    }

    /** With refresh=true (default) the device results are fetched from the vendor (8.2 / 8.4) and stored. */
    @GetMapping("/commands/{id}")
    @PreAuthorize("hasAuthority('command.send')")
    public ApiResponse<CommandDto> get(@PathVariable long id, @RequestParam(defaultValue = "true") boolean refresh) {
        return ApiResponse.sourced(commands.get(CurrentUser.tenantId(), id, refresh));
    }

    /** 8.30: data the device uploaded through pass-through. Times are ISO-8601 UTC. */
    @GetMapping("/devices/{id}/passthrough-data")
    @PreAuthorize("hasAuthority('device.read')")
    public ApiResponse<List<PassThroughDto>> passThrough(
            @PathVariable long id,
            @RequestParam int type,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        return ApiResponse.sourced(commands.passThrough(CurrentUser.tenantId(), id, type, from, to));
    }
}
