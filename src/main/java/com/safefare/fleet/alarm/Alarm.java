package com.safefare.fleet.alarm;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Nationalized;

import java.time.Instant;

/**
 * Alarm / AI event. Natural key (tenant_id, vendor_alarm_id, alarm_time). The table PK is (id, alarm_time);
 * {@code id} is an IDENTITY and unique on its own, so it is the entity identifier. Handling fields are
 * managed locally and never written by vendor sync.
 */
@Entity
@Table(name = "alarms")
public class Alarm {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "device_id", nullable = false)
    private Long deviceId;

    @Column(name = "driver_id")
    private Long driverId;

    @Column(name = "alarm_type_id", nullable = false)
    private Integer alarmTypeId;

    @Column(name = "vendor_alarm_id", nullable = false, length = 40)
    private String vendorAlarmId;

    @Column(name = "alarm_time", nullable = false)
    private Instant alarmTime;

    @Column(name = "ended_at")
    private Instant endedAt;

    @Column(nullable = false)
    private short severity = 3;

    @Column(nullable = false)
    private short source = 1;

    @Column(name = "speed_kmh")
    private Float speedKmh;

    private Double lat;

    private Double lon;

    @Column(length = 300)
    private String address;

    @Column(name = "duration_seconds")
    private Integer durationSeconds;

    @Column(name = "media_status", nullable = false, length = 15)
    private String mediaStatus = "PENDING";

    @Column(name = "handling_status", nullable = false, length = 15)
    private String handlingStatus = "NEW";

    @Column(name = "handling_outcome", length = 20)
    private String handlingOutcome;

    @Column(name = "handled_by")
    private Long handledBy;

    @Column(name = "handled_at")
    private Instant handledAt;

    @Column(name = "rule_id")
    private Long ruleId;

    @Nationalized
    @Column(name = "raw_payload", columnDefinition = "nvarchar(max)")
    private String rawPayload;

    @Column(name = "ingested_at", nullable = false)
    private Instant ingestedAt;

    protected Alarm() {
    }

    public Alarm(Long tenantId, Long deviceId, Integer alarmTypeId, String vendorAlarmId, Instant alarmTime,
                 Instant ingestedAt) {
        this.tenantId = tenantId;
        this.deviceId = deviceId;
        this.alarmTypeId = alarmTypeId;
        this.vendorAlarmId = vendorAlarmId;
        this.alarmTime = alarmTime;
        this.ingestedAt = ingestedAt;
    }

    public Long getId() { return id; }
    public Long getTenantId() { return tenantId; }
    public Long getDeviceId() { return deviceId; }
    public Integer getAlarmTypeId() { return alarmTypeId; }
    public String getVendorAlarmId() { return vendorAlarmId; }
    public Instant getAlarmTime() { return alarmTime; }
    public Instant getEndedAt() { return endedAt; }
    public void setEndedAt(Instant endedAt) { this.endedAt = endedAt; }
    public short getSeverity() { return severity; }
    public void setSeverity(short severity) { this.severity = severity; }
    public Float getSpeedKmh() { return speedKmh; }
    public void setSpeedKmh(Float speedKmh) { this.speedKmh = speedKmh; }
    public Double getLat() { return lat; }
    public void setLat(Double lat) { this.lat = lat; }
    public Double getLon() { return lon; }
    public void setLon(Double lon) { this.lon = lon; }
    public Integer getDurationSeconds() { return durationSeconds; }
    public void setDurationSeconds(Integer durationSeconds) { this.durationSeconds = durationSeconds; }
    public String getMediaStatus() { return mediaStatus; }
    public void setMediaStatus(String mediaStatus) { this.mediaStatus = mediaStatus; }
    public String getHandlingStatus() { return handlingStatus; }
    public void setRawPayload(String rawPayload) { this.rawPayload = rawPayload; }
    public Instant getIngestedAt() { return ingestedAt; }
}
