package com.safefare.fleet.alarmrule;

import com.safefare.fleet.alarmrule.AlarmRuleService.AlarmRuleDto;
import com.safefare.fleet.alarmrule.AlarmRuleService.AlarmRuleRequest;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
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

/** Alarm linkage rules. Reading needs alarm.read; changes need alarm.rule.manage. */
@RestController
@RequestMapping("/api/v1/alarm-rules")
public class AlarmRuleController {

    private final AlarmRuleService rules;

    public AlarmRuleController(AlarmRuleService rules) {
        this.rules = rules;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('alarm.rule.read')")
    public ApiResponse<List<AlarmRuleDto>> list(
            @RequestParam(required = false) Boolean enabled,
            @RequestParam(required = false) @Pattern(regexp = "HIDE|DISPLAY_ONLY|PROCESS|HIGH_PRIORITY") String handlingMode,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(rules.list(CurrentUser.tenantId(), enabled, handlingMode, pageNumber, pageSize));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('alarm.rule.read')")
    public ApiResponse<AlarmRuleDto> get(@PathVariable long id) {
        return ApiResponse.ok(rules.get(CurrentUser.tenantId(), id));
    }

    /** 409 DUPLICATE when the name is already used in the tenant. */
    @PostMapping
    @PreAuthorize("hasAuthority('alarm.rule.create')")
    public ResponseEntity<ApiResponse<AlarmRuleDto>> create(@Valid @RequestBody AlarmRuleRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(rules.create(CurrentUser.get(), body)));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('alarm.rule.update')")
    public ApiResponse<AlarmRuleDto> update(@PathVariable long id, @Valid @RequestBody AlarmRuleRequest body) {
        return ApiResponse.ok(rules.update(CurrentUser.get(), id, body));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('alarm.rule.delete')")
    public ApiResponse<Void> delete(@PathVariable long id) {
        rules.delete(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }
}
