package com.safefare.fleet.user;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.auth.AuthService;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.reference.AlarmTypeRepository;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.security.PasswordPolicy;
import com.safefare.fleet.tenant.Tenant;
import com.safefare.fleet.tenant.TenantRepository;
import com.safefare.fleet.user.UserDtos.CurrentUserDto;
import com.safefare.fleet.user.UserDtos.PreferencesDto;
import com.safefare.fleet.user.UserDtos.UpdateMeRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public class MeService {

    private static final Set<Short> EXPIRY_DAYS = Set.of((short) 0, (short) 3, (short) 7, (short) 30);

    private final UserService userService;
    private final TenantRepository tenants;
    private final UserPreferencesRepository preferences;
    private final AlarmTypeRepository alarmTypes;
    private final PasswordEncoder passwordEncoder;
    private final AuthService auth;
    private final AuditService audit;

    public MeService(UserService userService, TenantRepository tenants, UserPreferencesRepository preferences,
                     AlarmTypeRepository alarmTypes, PasswordEncoder passwordEncoder, AuthService auth,
                     AuditService audit) {
        this.userService = userService;
        this.tenants = tenants;
        this.preferences = preferences;
        this.alarmTypes = alarmTypes;
        this.passwordEncoder = passwordEncoder;
        this.auth = auth;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public CurrentUserDto me(AuthPrincipal me) {
        User user = userService.loadSelf(me);
        return CurrentUserDto.of(user, tenant(me), me.permissions());
    }

    @Transactional
    public CurrentUserDto update(AuthPrincipal me, UpdateMeRequest req) {
        User user = userService.loadSelf(me);
        if (req.displayName() != null) {
            user.setDisplayName(req.displayName().trim());
        }
        if (req.email() != null) {
            user.setEmail(UserService.blankToNull(req.email()));
        }
        if (req.phone() != null) {
            user.setPhone(UserService.blankToNull(req.phone()));
        }
        UserService.requireContact(user.getEmail(), user.getPhone());
        if (req.locale() != null) {
            user.setLocale(req.locale());
        }
        if (req.timezone() != null) {
            user.setTimezone(validZone(req.timezone()));
        }
        return CurrentUserDto.of(user, tenant(me), me.permissions());
    }

    /** Ends every refresh-token session; the client signs in again with the new password. */
    @Transactional
    public void changePassword(AuthPrincipal me, String currentPassword, String newPassword) {
        User user = userService.loadSelf(me);
        if (user.getPasswordHash() == null || !passwordEncoder.matches(currentPassword, user.getPasswordHash())) {
            throw new ApiException(ErrorCode.CURRENT_PASSWORD_INCORRECT);
        }
        PasswordPolicy.check(newPassword, user.getEmail(), user.getPhone());
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        auth.revokeAll(me.userId(), null);
        audit.record(me.homeTenantId(), me.userId(), "PASSWORD_CHANGE", "USER", me.userId(), null, null);
    }

    @Transactional(readOnly = true)
    public PreferencesDto preferences(AuthPrincipal me) {
        return PreferencesDto.of(preferences.findById(me.userId())
                .orElseGet(() -> UserPreferences.defaults(me.homeTenantId(), me.userId())));
    }

    @Transactional
    public PreferencesDto savePreferences(AuthPrincipal me, PreferencesDto req) {
        if (!EXPIRY_DAYS.contains(req.expiryReminderDays())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "expiryReminderDays must be 0, 3, 7 or 30");
        }
        if (req.nightModeEnabled() && (req.nightModeFrom() == null || req.nightModeTo() == null)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "nightModeFrom and nightModeTo are required when night mode is enabled");
        }
        Set<Integer> typeIds = new HashSet<>(req.trackAlarmTypeIds());
        if (!typeIds.isEmpty() && alarmTypes.countByIdIn(typeIds) != typeIds.size()) {
            throw new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown alarm type id in trackAlarmTypeIds");
        }
        userService.loadSelf(me);
        UserPreferences p = preferences.findById(me.userId())
                .orElseGet(() -> UserPreferences.defaults(me.homeTenantId(), me.userId()));
        p.setTheme(req.theme());
        p.setNightModeEnabled(req.nightModeEnabled());
        p.setNightModeFrom(req.nightModeFrom());
        p.setNightModeTo(req.nightModeTo());
        p.setMapClusterEnabled(req.mapClusterEnabled());
        p.setHomeModules(List.copyOf(req.homeModules()));
        p.setDeviceInfoFields(List.copyOf(req.deviceInfoFields()));
        p.setVideoLayout(req.videoLayout());
        p.setVideoAutoStopMin(req.videoAutoStopMin());
        p.setTrackAlarmTypeIds(List.copyOf(req.trackAlarmTypeIds()));
        p.setAlarmPopupCloseSec(req.alarmPopupCloseSec());
        p.setAlarmPopupMax(req.alarmPopupMax());
        p.setExpiryReminderDays(req.expiryReminderDays());
        p.setExpiryReminderMode(req.expiryReminderMode());
        return PreferencesDto.of(preferences.saveAndFlush(p));
    }

    /** The user's own tenant; null for the Safe-Fare Admin. */
    private Tenant tenant(AuthPrincipal me) {
        if (me.isPlatform()) {
            return null;
        }
        return tenants.findById(me.homeTenantId()).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    }

    private static String validZone(String zone) {
        try {
            return ZoneId.of(zone).getId();
        } catch (DateTimeException e) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "Unknown time zone");
        }
    }
}
