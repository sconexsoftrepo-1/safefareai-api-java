package com.safefare.fleet.geofence;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.geofence.GeofenceService.GeofenceDto;
import com.safefare.fleet.geofence.GeofenceService.GeofenceRequest;
import com.safefare.fleet.geofence.GeofenceService.Shape;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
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

/**
 * Electronic fences (vendor 10.1-10.5). bindIds are local group or device ids; broadcast voiceIds are
 * local voice ids from GET /voices/fence.
 */
@RestController
@RequestMapping("/api/v1/geofences")
public class GeofenceController {

    private final GeofenceService fences;

    public GeofenceController(GeofenceService fences) {
        this.fences = fences;
    }

    /** 10.1, optionally filtered by shape (AREA / LINE) and name. */
    @GetMapping
    @PreAuthorize("hasAuthority('geofence.read')")
    public ApiResponse<List<GeofenceDto>> list(@RequestParam(required = false) Shape shape,
                                               @RequestParam(required = false) String name) {
        return ApiResponse.sourced(fences.list(CurrentUser.tenantId(), shape, name));
    }

    /** 10.2, including bindings and broadcasts. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('geofence.read')")
    public ApiResponse<GeofenceDto> get(@PathVariable long id) {
        return ApiResponse.sourced(fences.get(CurrentUser.tenantId(), id));
    }

    /** 10.3 */
    @PostMapping
    @PreAuthorize("hasAuthority('geofence.create')")
    public ResponseEntity<ApiResponse<GeofenceDto>> create(@Valid @RequestBody GeofenceRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(fences.create(CurrentUser.get(), body)));
    }

    /** 10.4 */
    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('geofence.update')")
    public ApiResponse<GeofenceDto> update(@PathVariable long id, @Valid @RequestBody GeofenceRequest body) {
        return ApiResponse.ok(fences.update(CurrentUser.get(), id, body));
    }

    /** 10.5 */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('geofence.delete')")
    public ApiResponse<Void> delete(@PathVariable long id) {
        fences.delete(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }
}
