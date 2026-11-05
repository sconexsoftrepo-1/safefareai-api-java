package com.safefare.fleet.user;

import com.safefare.fleet.role.Role;
import com.safefare.fleet.tenant.Tenant;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Request and response bodies for users, the current user and preferences. Never expose password data. */
public final class UserDtos {

    static final String PHONE = "^[+0-9 ()-]{5,30}$";
    static final String LOCALE = "^[a-z]{2}(_[A-Z]{2})?$";

    private UserDtos() {
    }

    public record RoleRef(Long id, String code, String description) {
        static RoleRef of(Role r) {
            return new RoleRef(r.getId(), r.getCode(), r.getDescription());
        }
    }

    /**
     * The signed-in user. {@code platform} is true for the Safe-Fare Admin (no tenant: tenantId, tenantCode and
     * tenantName are null; tenant-scoped APIs need the X-Tenant-Id header). {@code permissions} are the effective
     * permissions (tenant-specific for tenant users).
     */
    public record CurrentUserDto(Long id, Long tenantId, String tenantCode, String tenantName, boolean platform,
                                 String displayName, String email, String phone, String locale, String timezone,
                                 Long parentUserId, RoleRef role, Set<String> permissions, Instant lastLoginAt) {
        public static CurrentUserDto of(User u, Tenant t, Set<String> permissions) {
            return new CurrentUserDto(u.getId(), u.getTenantId(), t == null ? null : t.getCode(),
                    t == null ? null : t.getName(), u.isPlatform(), u.getDisplayName(), u.getEmail(), u.getPhone(),
                    u.getLocale(), u.getTimezone(), u.getParentUserId(), RoleRef.of(u.getRole()),
                    new TreeSet<>(permissions), u.getLastLoginAt());
        }
    }

    public record UserSummaryDto(Long id, String displayName, String email, String phone, String status,
                                 RoleRef role, Long parentUserId, boolean locked, Instant lastLoginAt,
                                 Instant createdAt) {
        static UserSummaryDto of(User u, Instant now) {
            return new UserSummaryDto(u.getId(), u.getDisplayName(), u.getEmail(), u.getPhone(), u.getStatus(),
                    RoleRef.of(u.getRole()), u.getParentUserId(), u.isLocked(now), u.getLastLoginAt(), u.getCreatedAt());
        }
    }

    public record UserDetailDto(Long id, String displayName, String email, String phone, String status, RoleRef role,
                                Long parentUserId, boolean locked, String locale, String timezone,
                                int failedLoginCount, Instant lockedUntil, Instant lastLoginAt, Instant createdAt,
                                Instant updatedAt) {
        static UserDetailDto of(User u, Instant now) {
            return new UserDetailDto(u.getId(), u.getDisplayName(), u.getEmail(), u.getPhone(), u.getStatus(),
                    RoleRef.of(u.getRole()), u.getParentUserId(), u.isLocked(now), u.getLocale(), u.getTimezone(),
                    u.getFailedLoginCount(), u.getLockedUntil(), u.getLastLoginAt(), u.getCreatedAt(), u.getUpdatedAt());
        }
    }

    public record UserTreeNode(Long id, String displayName, String roleCode, String status, List<UserTreeNode> children) {
        UserTreeNode(User u) {
            this(u.getId(), u.getDisplayName(), u.getRole().getCode(), u.getStatus(), new ArrayList<>());
        }
    }

    public record CreateUserRequest(@NotBlank @Size(max = 150) String displayName,
                                    @Email @Size(max = 320) String email,
                                    @Pattern(regexp = PHONE) String phone,
                                    @NotNull @Size(max = 72) String password,
                                    @NotNull Long roleId,
                                    Long parentUserId,
                                    @Pattern(regexp = LOCALE) String locale,
                                    @Size(max = 50) String timezone) {
    }

    public record UpdateUserRequest(@NotBlank @Size(max = 150) String displayName,
                                    @Email @Size(max = 320) String email,
                                    @Pattern(regexp = PHONE) String phone,
                                    @NotNull Long roleId,
                                    Long parentUserId,
                                    @Pattern(regexp = LOCALE) String locale,
                                    @Size(max = 50) String timezone) {
    }

    public record StatusRequest(@NotNull @Pattern(regexp = "ACTIVE|DISABLED") String status) {
    }

    public record PasswordResetRequest(@NotNull @Size(max = 72) String newPassword) {
    }

    public record ChangePasswordRequest(@NotNull @Size(max = 72) String currentPassword,
                                        @NotNull @Size(max = 72) String newPassword) {
    }

    public record UpdateMeRequest(@Size(min = 1, max = 150) String displayName,
                                  @Email @Size(max = 320) String email,
                                  @Pattern(regexp = PHONE) String phone,
                                  @Pattern(regexp = LOCALE) String locale,
                                  @Size(max = 50) String timezone) {
    }

    public record PreferencesDto(@NotNull @Pattern(regexp = "^[a-z0-9_]{1,30}$") String theme,
                                 boolean nightModeEnabled,
                                 LocalTime nightModeFrom,
                                 LocalTime nightModeTo,
                                 boolean mapClusterEnabled,
                                 @NotNull @Size(max = 20) List<@Pattern(regexp = "^[a-z0-9_.-]{1,40}$") String> homeModules,
                                 @NotNull @Size(max = 30) List<@Pattern(regexp = "^[a-z0-9_.-]{1,40}$") String> deviceInfoFields,
                                 @NotNull @Pattern(regexp = "GRID_1|GRID_4|GRID_9|GRID_16") String videoLayout,
                                 @Min(1) @Max(120) Short videoAutoStopMin,
                                 @NotNull @Size(max = 200) List<@NotNull Integer> trackAlarmTypeIds,
                                 @Min(0) @Max(600) short alarmPopupCloseSec,
                                 @Min(1) @Max(50) short alarmPopupMax,
                                 short expiryReminderDays,
                                 @NotNull @Pattern(regexp = "NONE|BADGE|POPUP_AND_BADGE") String expiryReminderMode,
                                 Instant updatedAt) {
        static PreferencesDto of(UserPreferences p) {
            return new PreferencesDto(p.getTheme(), p.isNightModeEnabled(), p.getNightModeFrom(), p.getNightModeTo(),
                    p.isMapClusterEnabled(), p.getHomeModules(), p.getDeviceInfoFields(), p.getVideoLayout(),
                    p.getVideoAutoStopMin(), p.getTrackAlarmTypeIds(), p.getAlarmPopupCloseSec(), p.getAlarmPopupMax(),
                    p.getExpiryReminderDays(), p.getExpiryReminderMode(), p.getUpdatedAt());
        }
    }
}
