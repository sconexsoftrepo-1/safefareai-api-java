package com.safefare.fleet.asset;

import com.safefare.fleet.asset.AssetDtos.GroupDto;
import com.safefare.fleet.asset.AssetDtos.GroupRequest;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.Sourced;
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
import java.util.Map;

@RestController
@RequestMapping("/api/v1/groups")
public class GroupController {

    private final GroupService groups;

    public GroupController(GroupService groups) {
        this.groups = groups;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('group.read')")
    public ApiResponse<List<GroupDto>> list() {
        Sourced<List<GroupDto>> s = groups.list(CurrentUser.tenantId());
        return ApiResponse.sourced(new Sourced<>(s.data(), (long) s.data().size(), s.info()));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('group.read')")
    public ApiResponse<GroupDto> get(@PathVariable long id) {
        return ApiResponse.sourced(groups.get(CurrentUser.tenantId(), id));
    }

    /** 201 with the group, or 202 when the vendor accepted it but its id is not yet resolvable. */
    @PostMapping
    @PreAuthorize("hasAuthority('group.create')")
    public ResponseEntity<ApiResponse<GroupDto>> create(@Valid @RequestBody GroupRequest body) {
        GroupService.CreateResult result = groups.create(CurrentUser.get(), body);
        return result.syncPending()
                ? ResponseEntity.accepted().body(ApiResponse.accepted(null, Map.of("syncPending", true)))
                : ResponseEntity.status(201).body(ApiResponse.created(result.group()));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('group.update')")
    public ApiResponse<GroupDto> update(@PathVariable long id, @Valid @RequestBody GroupRequest body) {
        return ApiResponse.ok(groups.update(CurrentUser.get(), id, body));
    }

    /** The vendor also deletes the group's devices; pass cascadeDevices=true to confirm. */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('group.delete')")
    public ApiResponse<Void> delete(@PathVariable long id, @RequestParam(defaultValue = "false") boolean cascadeDevices) {
        groups.delete(CurrentUser.get(), id, cascadeDevices);
        return ApiResponse.ok(null);
    }
}
