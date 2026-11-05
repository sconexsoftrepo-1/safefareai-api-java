package com.safefare.fleet.search;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.search.SearchService.Hit;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Global Search. Sections: vehicles, drivers, alerts, geofences, users (by permission); total = number of hits. */
@RestController
@RequestMapping("/api/v1/search")
@PreAuthorize("hasAuthority('device.read')")
public class SearchController {

    private final SearchService search;

    public SearchController(SearchService search) {
        this.search = search;
    }

    @GetMapping
    public ApiResponse<Map<String, List<Hit>>> search(@RequestParam String q,
                                                      @RequestParam(defaultValue = "5") @Min(1) @Max(20) int limit) {
        Map<String, List<Hit>> result = search.search(CurrentUser.get(), q, limit);
        return ApiResponse.ok(result, result.values().stream().mapToLong(List::size).sum(), null);
    }
}
