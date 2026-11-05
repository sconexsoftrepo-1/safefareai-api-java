package com.safefare.fleet.vendoruser;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.vendoruser.VendorUserService.CreateRequest;
import com.safefare.fleet.vendoruser.VendorUserService.UpdateRequest;
import com.safefare.fleet.vendoruser.VendorUserService.VendorUserDto;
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
 * Accounts on the GPSTrackTech platform (vendor 6.x), separate from the BFF's own login users.
 * {@code id} is the local id; {@code vendorUserId} is informational.
 */
@RestController
@RequestMapping("/api/v1/vendor-users")
public class VendorUserController {

    private final VendorUserService users;

    public VendorUserController(VendorUserService users) {
        this.users = users;
    }

    /** 6.4: the key owner and all sub-users as a tree. */
    @GetMapping
    @PreAuthorize("hasAuthority('vendor.user.read')")
    public ApiResponse<List<VendorUserDto>> tree() {
        return ApiResponse.sourced(users.tree(CurrentUser.tenantId()));
    }

    /** 6.6: the account that owns the API key. */
    @GetMapping("/current")
    @PreAuthorize("hasAuthority('vendor.user.read')")
    public ApiResponse<VendorUserDto> current() {
        return ApiResponse.sourced(users.current(CurrentUser.tenantId()));
    }

    /** 6.5 */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('vendor.user.read')")
    public ApiResponse<VendorUserDto> get(@PathVariable long id) {
        return ApiResponse.sourced(users.get(CurrentUser.tenantId(), id));
    }

    /** 6.1: parentId is a local vendor-user id (default: the key owner). */
    @PostMapping
    @PreAuthorize("hasAuthority('vendor.user.create')")
    public ResponseEntity<ApiResponse<VendorUserDto>> create(@Valid @RequestBody CreateRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(users.create(CurrentUser.get(), body)));
    }

    /** 6.2 */
    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('vendor.user.update')")
    public ApiResponse<VendorUserDto> update(@PathVariable long id, @Valid @RequestBody UpdateRequest body) {
        return ApiResponse.ok(users.update(CurrentUser.get(), id, body));
    }

    /** 6.3: also deletes the user's groups and vehicles at the vendor; requires confirm=true. */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('vendor.user.delete')")
    public ApiResponse<Void> delete(@PathVariable long id, @RequestParam(defaultValue = "false") boolean confirm) {
        users.delete(CurrentUser.get(), id, confirm);
        return ApiResponse.ok(null);
    }
}
