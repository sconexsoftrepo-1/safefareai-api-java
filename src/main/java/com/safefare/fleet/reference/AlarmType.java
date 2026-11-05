package com.safefare.fleet.reference;

import com.safefare.fleet.common.persistence.Times;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Vendor alarm dictionary (5.7). code/label/category come from the vendor; default_severity and
 * is_active are managed locally and never overwritten by a sync.
 * Category: 1 video, 2 ADAS, 3 general, 4 DSM, 5 BSD.
 */
@Entity
@Table(name = "alarm_types")
public class AlarmType {

    public static final short CATEGORY_GENERAL = 3;

    @Id
    private Integer id;

    @Column(nullable = false, length = 40)
    private String code;

    @Column(nullable = false, length = 120)
    private String label;

    @Column(nullable = false)
    private short category;

    @Column(name = "default_severity", nullable = false)
    private short defaultSeverity = 3;

    @Column(name = "is_active", nullable = false)
    private boolean active = true;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected AlarmType() {
    }

    public AlarmType(Integer id) {
        this.id = id;
    }

    @PrePersist
    @PreUpdate
    void touch() {
        updatedAt = Times.now();
    }

    public Integer getId() { return id; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
    public short getCategory() { return category; }
    public void setCategory(short category) { this.category = category; }
    public short getDefaultSeverity() { return defaultSeverity; }
    public void setDefaultSeverity(short defaultSeverity) { this.defaultSeverity = defaultSeverity; }
    public boolean isActive() { return active; }
    public void setActive(boolean active) { this.active = active; }
    public Instant getUpdatedAt() { return updatedAt; }
}
