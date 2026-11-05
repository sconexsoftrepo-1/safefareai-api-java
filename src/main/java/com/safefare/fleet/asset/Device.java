package com.safefare.fleet.asset;

import com.safefare.fleet.common.persistence.Times;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.Nationalized;

import java.time.Instant;

/**
 * Device (vendor "vehicle", 1.x). Stable key: (tenant_id, vendor_vehicle_id); terminal_no is unique per
 * tenant among non-deleted devices. Driver fields are the vendor's on-device driver data (V4).
 */
@Entity
@Table(name = "devices")
public class Device {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "group_id", nullable = false)
    private Long groupId;

    @Column(name = "vendor_vehicle_id")
    private Long vendorVehicleId;

    /** Local dbo.vehicles id the device is fitted in (V13); never sent to or synced from the vendor. */
    @Column(name = "vehicle_id")
    private Long vehicleId;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(name = "terminal_no", nullable = false, length = 20)
    private String terminalNo;

    @Column(name = "model_id")
    private Integer modelId;

    @Column(name = "protocol_code", nullable = false)
    private Short protocolCode;

    @Column(name = "object_type_id")
    private Integer objectTypeId;

    @Column(name = "plate_color", length = 30)
    private String plateColor;

    @Column(name = "sim_number", length = 30)
    private String simNumber;

    @Column(name = "camera_count", nullable = false)
    private short cameraCount;

    @Nationalized
    @Column(name = "camera_lines", nullable = false, columnDefinition = "nvarchar(max)")
    private String cameraLines = "[]";

    @Column(name = "frame_no", length = 60)
    private String frameNo;

    @Column(length = 500)
    private String remark;

    @Column(name = "activated_at")
    private Instant activatedAt;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "insurance_due_at")
    private Instant insuranceDueAt;

    @Column(name = "maintenance_due_at")
    private Instant maintenanceDueAt;

    @Column(name = "vendor_created_at")
    private Instant vendorCreatedAt;

    @Column(name = "vendor_updated_at")
    private Instant vendorUpdatedAt;

    @Column(name = "driving_license", length = 60)
    private String drivingLicense;

    @Column(name = "driver_name", length = 150)
    private String driverName;

    @Column(name = "driver_card", length = 60)
    private String driverCard;

    @Column(name = "driver_phone", length = 30)
    private String driverPhone;

    @Column(name = "driver_gender")
    private Short driverGender;

    @Column(name = "driver_remark", length = 500)
    private String driverRemark;

    @Column(name = "synced_at")
    private Instant syncedAt;

    /** Terminal attributes from instruction 8.1, written by CommandRepository; read-only here. */
    @Column(name = "iccid", length = 30, insertable = false, updatable = false)
    private String iccid;

    @Column(name = "terminal_model", length = 60, insertable = false, updatable = false)
    private String terminalModel;

    @Column(name = "hardware_version", length = 60, insertable = false, updatable = false)
    private String hardwareVersion;

    @Column(name = "firmware_version", length = 200, insertable = false, updatable = false)
    private String firmwareVersion;

    @Column(name = "properties_synced_at", insertable = false, updatable = false)
    private Instant propertiesSyncedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    protected Device() {
    }

    public Device(Long tenantId, Long groupId, String terminalNo, String name, Short protocolCode) {
        this.tenantId = tenantId;
        this.groupId = groupId;
        this.terminalNo = terminalNo;
        this.name = name;
        this.protocolCode = protocolCode;
    }

    @PrePersist
    void onCreate() {
        createdAt = updatedAt = Times.now();
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Times.now();
    }

    public Long getId() { return id; }
    public Long getTenantId() { return tenantId; }
    public Long getGroupId() { return groupId; }
    public void setGroupId(Long groupId) { this.groupId = groupId; }
    public Long getVendorVehicleId() { return vendorVehicleId; }
    public void setVendorVehicleId(Long vendorVehicleId) { this.vendorVehicleId = vendorVehicleId; }
    public Long getVehicleId() { return vehicleId; }
    public void setVehicleId(Long vehicleId) { this.vehicleId = vehicleId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getTerminalNo() { return terminalNo; }
    public void setTerminalNo(String terminalNo) { this.terminalNo = terminalNo; }
    public Integer getModelId() { return modelId; }
    public void setModelId(Integer modelId) { this.modelId = modelId; }
    public Short getProtocolCode() { return protocolCode; }
    public void setProtocolCode(Short protocolCode) { this.protocolCode = protocolCode; }
    public Integer getObjectTypeId() { return objectTypeId; }
    public void setObjectTypeId(Integer objectTypeId) { this.objectTypeId = objectTypeId; }
    public String getPlateColor() { return plateColor; }
    public void setPlateColor(String plateColor) { this.plateColor = plateColor; }
    public String getSimNumber() { return simNumber; }
    public void setSimNumber(String simNumber) { this.simNumber = simNumber; }
    public short getCameraCount() { return cameraCount; }
    public void setCameraCount(short cameraCount) { this.cameraCount = cameraCount; }
    public String getCameraLines() { return cameraLines; }
    public void setCameraLines(String cameraLines) { this.cameraLines = cameraLines; }
    public String getFrameNo() { return frameNo; }
    public void setFrameNo(String frameNo) { this.frameNo = frameNo; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
    public Instant getActivatedAt() { return activatedAt; }
    public void setActivatedAt(Instant v) { this.activatedAt = v; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant v) { this.expiresAt = v; }
    public Instant getInsuranceDueAt() { return insuranceDueAt; }
    public void setInsuranceDueAt(Instant v) { this.insuranceDueAt = v; }
    public Instant getMaintenanceDueAt() { return maintenanceDueAt; }
    public void setMaintenanceDueAt(Instant v) { this.maintenanceDueAt = v; }
    public Instant getVendorCreatedAt() { return vendorCreatedAt; }
    public void setVendorCreatedAt(Instant v) { this.vendorCreatedAt = v; }
    public Instant getVendorUpdatedAt() { return vendorUpdatedAt; }
    public void setVendorUpdatedAt(Instant v) { this.vendorUpdatedAt = v; }
    public String getDrivingLicense() { return drivingLicense; }
    public void setDrivingLicense(String v) { this.drivingLicense = v; }
    public String getDriverName() { return driverName; }
    public void setDriverName(String v) { this.driverName = v; }
    public String getDriverCard() { return driverCard; }
    public void setDriverCard(String v) { this.driverCard = v; }
    public String getDriverPhone() { return driverPhone; }
    public void setDriverPhone(String v) { this.driverPhone = v; }
    public Short getDriverGender() { return driverGender; }
    public void setDriverGender(Short v) { this.driverGender = v; }
    public String getDriverRemark() { return driverRemark; }
    public void setDriverRemark(String v) { this.driverRemark = v; }
    public Instant getSyncedAt() { return syncedAt; }
    public void setSyncedAt(Instant syncedAt) { this.syncedAt = syncedAt; }
    public String getIccid() { return iccid; }
    public String getTerminalModel() { return terminalModel; }
    public String getHardwareVersion() { return hardwareVersion; }
    public String getFirmwareVersion() { return firmwareVersion; }
    public Instant getPropertiesSyncedAt() { return propertiesSyncedAt; }
    public Instant getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Instant deletedAt) { this.deletedAt = deletedAt; }
}
