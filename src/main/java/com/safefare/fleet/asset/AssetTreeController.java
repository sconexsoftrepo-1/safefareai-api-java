package com.safefare.fleet.asset;

import com.safefare.fleet.asset.AssetTreeService.TreeDto;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.security.CurrentUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/assets")
public class AssetTreeController {

    private final AssetTreeService assets;

    public AssetTreeController(AssetTreeService assets) {
        this.assets = assets;
    }

    /**
     * Vendor 2.6: groups with their devices and counts (total, expired, per model). vendorUserId is a local
     * vendor-user id from GET /vendor-users; omit it for the API key owner.
     */
    @GetMapping("/tree")
    @PreAuthorize("hasAuthority('device.read')")
    public ApiResponse<TreeDto> tree(@RequestParam(required = false) Long vendorUserId) {
        return ApiResponse.sourced(assets.tree(CurrentUser.tenantId(), vendorUserId));
    }
}
