package com.safefare.fleet.asset;

import com.safefare.fleet.asset.AssetDtos.DeviceDto;
import com.safefare.fleet.asset.AssetDtos.DeviceRequest;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/devices")
public class DeviceController {

    private final DeviceService devices;

    public DeviceController(DeviceService devices) {
        this.devices = devices;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('device.read')")
    public ApiResponse<List<DeviceDto>> list(
            @RequestParam(required = false) Long groupId,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.sourcedPage(devices.list(CurrentUser.tenantId(), groupId, keyword, pageNumber, pageSize));
    }

    /** 1.9: moves devices to another group, possibly of another vendor user. */
    @PostMapping("/transfer")
    @PreAuthorize("hasAuthority('device.update')")
    public ApiResponse<List<DeviceDto>> transfer(@Valid @RequestBody DeviceService.TransferRequest body) {
        return ApiResponse.list(devices.transfer(CurrentUser.get(), body));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('device.read')")
    public ApiResponse<DeviceDto> get(@PathVariable long id) {
        return ApiResponse.sourced(devices.get(CurrentUser.tenantId(), id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('device.create')")
    public ResponseEntity<ApiResponse<DeviceDto>> create(@Valid @RequestBody DeviceRequest body) {
        DeviceService.CreateResult result = devices.create(CurrentUser.get(), body);
        return result.syncPending()
                ? ResponseEntity.accepted().body(ApiResponse.accepted(null, Map.of("syncPending", true)))
                : ResponseEntity.status(201).body(ApiResponse.created(result.device()));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('device.update')")
    public ApiResponse<DeviceDto> update(@PathVariable long id, @Valid @RequestBody DeviceRequest body) {
        return ApiResponse.ok(devices.update(CurrentUser.get(), id, body));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('device.delete')")
    public ApiResponse<Void> delete(@PathVariable long id) {
        devices.delete(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }
}
