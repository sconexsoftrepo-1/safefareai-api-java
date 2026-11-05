package com.safefare.fleet.asset;

import com.safefare.fleet.asset.RenewalService.RenewalDto;
import com.safefare.fleet.asset.RenewalService.RenewalRequest;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Device authorization / renewal (vendor 7.1). */
@RestController
@RequestMapping("/api/v1/renewals")
@PreAuthorize("hasAuthority('renewal.manage')")
public class RenewalController {

    private final RenewalService renewals;

    public RenewalController(RenewalService renewals) {
        this.renewals = renewals;
    }

    /** Renews the devices for {@code years}; consumes vendor coins and requires confirm=true. */
    @PostMapping
    public ResponseEntity<ApiResponse<RenewalDto>> renew(@Valid @RequestBody RenewalRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(renewals.renew(CurrentUser.get(), body)));
    }

    @GetMapping
    public ApiResponse<List<RenewalDto>> list(
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(renewals.list(CurrentUser.tenantId(), pageNumber, pageSize));
    }
}
