package com.safefare.fleet.user;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.user.UserDtos.CreateUserRequest;
import com.safefare.fleet.user.UserDtos.PasswordResetRequest;
import com.safefare.fleet.user.UserDtos.StatusRequest;
import com.safefare.fleet.user.UserDtos.UpdateUserRequest;
import com.safefare.fleet.user.UserDtos.UserDetailDto;
import com.safefare.fleet.user.UserDtos.UserSummaryDto;
import com.safefare.fleet.user.UserDtos.UserTreeNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Local application users of the caller's tenant. */
@RestController
@RequestMapping("/api/v1/users")
public class UserController {

    private final UserService users;

    public UserController(UserService users) {
        this.users = users;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('user.read')")
    public ApiResponse<List<UserSummaryDto>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @Pattern(regexp = "ACTIVE|INVITED|DISABLED") String status,
            @RequestParam(required = false) Long roleId,
            @RequestParam(required = false) Long parentUserId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize,
            @RequestParam(required = false) String sort) {
        return ApiResponse.page(users.list(CurrentUser.get(), keyword, status, roleId, parentUserId, pageNumber, pageSize, sort));
    }

    @GetMapping("/tree")
    @PreAuthorize("hasAuthority('user.read')")
    public ApiResponse<List<UserTreeNode>> tree() {
        return ApiResponse.list(users.tree(CurrentUser.get()));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('user.read')")
    public ApiResponse<UserDetailDto> get(@PathVariable long id) {
        return ApiResponse.ok(users.get(CurrentUser.get(), id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('user.create')")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<UserDetailDto> create(@Valid @RequestBody CreateUserRequest body) {
        return ApiResponse.created(users.create(CurrentUser.get(), body));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('user.update')")
    public ApiResponse<UserDetailDto> update(@PathVariable long id, @Valid @RequestBody UpdateUserRequest body) {
        return ApiResponse.ok(users.update(CurrentUser.get(), id, body));
    }

    @PatchMapping("/{id}/status")
    @PreAuthorize("hasAuthority('user.update')")
    public ApiResponse<UserDetailDto> status(@PathVariable long id, @Valid @RequestBody StatusRequest body) {
        return ApiResponse.ok(users.setStatus(CurrentUser.get(), id, body.status()));
    }

    @PostMapping("/{id}/password")
    @PreAuthorize("hasAuthority('user.update')")
    public ApiResponse<Void> resetPassword(@PathVariable long id, @Valid @RequestBody PasswordResetRequest body) {
        users.resetPassword(CurrentUser.get(), id, body.newPassword());
        return ApiResponse.ok(null);
    }

    @PostMapping("/{id}/unlock")
    @PreAuthorize("hasAuthority('user.update')")
    public ApiResponse<UserDetailDto> unlock(@PathVariable long id) {
        return ApiResponse.ok(users.unlock(CurrentUser.get(), id));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('user.delete')")
    public ApiResponse<Void> delete(@PathVariable long id) {
        users.delete(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }
}
