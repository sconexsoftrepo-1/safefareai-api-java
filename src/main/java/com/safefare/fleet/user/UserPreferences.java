package com.safefare.fleet.user;

import com.safefare.fleet.common.persistence.JsonLists;
import com.safefare.fleet.common.persistence.Times;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Id;
import jakarta.persistence.Entity;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.Nationalized;

import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "user_preferences")
public class UserPreferences {

    @Id
    @Column(name = "user_id")
    private Long userId;

    /** Null for the Safe-Fare Admin (platform user). */
    @Column(name = "tenant_id")
    private Long tenantId;

    @Column(nullable = false, length = 30)
    private String theme = "sky_blue";

    @Column(name = "night_mode_enabled", nullable = false)
    private boolean nightModeEnabled;

    @Column(name = "night_mode_from")
    private LocalTime nightModeFrom;

    @Column(name = "night_mode_to")
    private LocalTime nightModeTo;

    @Column(name = "map_cluster_enabled", nullable = false)
    private boolean mapClusterEnabled = true;

    @Nationalized
    @Convert(converter = JsonLists.StringListConverter.class)
    @Column(name = "home_modules", nullable = false, columnDefinition = "nvarchar(max)")
    private List<String> homeModules = new ArrayList<>();

    @Nationalized
    @Convert(converter = JsonLists.StringListConverter.class)
    @Column(name = "device_info_fields", nullable = false, columnDefinition = "nvarchar(max)")
    private List<String> deviceInfoFields = new ArrayList<>();

    @Column(name = "video_layout", nullable = false, length = 20)
    private String videoLayout = "GRID_4";

    @Column(name = "video_auto_stop_min")
    private Short videoAutoStopMin;

    @Nationalized
    @Convert(converter = JsonLists.IntegerListConverter.class)
    @Column(name = "track_alarm_type_ids", nullable = false, columnDefinition = "nvarchar(max)")
    private List<Integer> trackAlarmTypeIds = new ArrayList<>();

    @Column(name = "alarm_popup_close_sec", nullable = false)
    private short alarmPopupCloseSec = 30;

    @Column(name = "alarm_popup_max", nullable = false)
    private short alarmPopupMax = 10;

    @Column(name = "expiry_reminder_days", nullable = false)
    private short expiryReminderDays = 7;

    @Column(name = "expiry_reminder_mode", nullable = false, length = 20)
    private String expiryReminderMode = "POPUP_AND_BADGE";

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected UserPreferences() {
    }

    /** A transient instance holding the V1 column defaults. */
    public static UserPreferences defaults(Long tenantId, Long userId) {
        UserPreferences p = new UserPreferences();
        p.tenantId = tenantId;
        p.userId = userId;
        return p;
    }

    @PrePersist
    @PreUpdate
    void touch() {
        updatedAt = Times.now();
    }

    public Long getUserId() { return userId; }
    public Long getTenantId() { return tenantId; }
    public String getTheme() { return theme; }
    public void setTheme(String theme) { this.theme = theme; }
    public boolean isNightModeEnabled() { return nightModeEnabled; }
    public void setNightModeEnabled(boolean v) { this.nightModeEnabled = v; }
    public LocalTime getNightModeFrom() { return nightModeFrom; }
    public void setNightModeFrom(LocalTime v) { this.nightModeFrom = v; }
    public LocalTime getNightModeTo() { return nightModeTo; }
    public void setNightModeTo(LocalTime v) { this.nightModeTo = v; }
    public boolean isMapClusterEnabled() { return mapClusterEnabled; }
    public void setMapClusterEnabled(boolean v) { this.mapClusterEnabled = v; }
    public List<String> getHomeModules() { return homeModules; }
    public void setHomeModules(List<String> v) { this.homeModules = v; }
    public List<String> getDeviceInfoFields() { return deviceInfoFields; }
    public void setDeviceInfoFields(List<String> v) { this.deviceInfoFields = v; }
    public String getVideoLayout() { return videoLayout; }
    public void setVideoLayout(String v) { this.videoLayout = v; }
    public Short getVideoAutoStopMin() { return videoAutoStopMin; }
    public void setVideoAutoStopMin(Short v) { this.videoAutoStopMin = v; }
    public List<Integer> getTrackAlarmTypeIds() { return trackAlarmTypeIds; }
    public void setTrackAlarmTypeIds(List<Integer> v) { this.trackAlarmTypeIds = v; }
    public short getAlarmPopupCloseSec() { return alarmPopupCloseSec; }
    public void setAlarmPopupCloseSec(short v) { this.alarmPopupCloseSec = v; }
    public short getAlarmPopupMax() { return alarmPopupMax; }
    public void setAlarmPopupMax(short v) { this.alarmPopupMax = v; }
    public short getExpiryReminderDays() { return expiryReminderDays; }
    public void setExpiryReminderDays(short v) { this.expiryReminderDays = v; }
    public String getExpiryReminderMode() { return expiryReminderMode; }
    public void setExpiryReminderMode(String v) { this.expiryReminderMode = v; }
    public Instant getUpdatedAt() { return updatedAt; }
}
