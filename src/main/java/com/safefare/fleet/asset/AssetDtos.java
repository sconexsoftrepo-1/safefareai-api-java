package com.safefare.fleet.asset;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/** BFF bodies for groups and devices. IDs are local; vendor ids are informational. */
public final class AssetDtos {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AssetDtos() {
    }

    public record GroupDto(Long id, Long vendorGroupId, String name, String email, String phone, Instant syncedAt) {
        static GroupDto of(DeviceGroup g) {
            return new GroupDto(g.getId(), g.getVendorGroupId(), g.getName(), g.getEmail(), g.getPhone(), g.getSyncedAt());
        }
    }

    public record GroupRequest(@NotBlank @Size(max = 150) String name,
                               @Email @Size(max = 200) String email,
                               @Pattern(regexp = "^[+0-9 ()-]{5,30}$") String phone) {
    }

    public record DriverInfo(String name, String card, String phone, Short gender, String drivingLicense, String remark) {
    }

    /** Terminal attributes reported by instruction 8.1 (PROPERTIES_QUERY); null until queried. */
    public record TerminalInfo(String iccid, String model, String hardwareVersion, String firmwareVersion,
                               Instant syncedAt) {
    }

    /** {@code vehicleId}: local vehicle (GET /vehicles/{id}) the device is fitted in, null when not linked. */
    public record DeviceDto(Long id, Long vendorVehicleId, Long vehicleId, Long groupId, String name, String terminalNo, Integer modelId,
                            short protocolCode, Integer objectTypeId, String plateColor, String simNumber,
                            short cameraCount, List<Integer> cameraLines, String frameNo, String remark,
                            Instant activatedAt, Instant expiresAt, Instant insuranceDueAt, Instant maintenanceDueAt,
                            DriverInfo driver, TerminalInfo terminal, Instant vendorCreatedAt, Instant vendorUpdatedAt,
                            Instant syncedAt) {
        static DeviceDto of(Device d) {
            return new DeviceDto(d.getId(), d.getVendorVehicleId(), d.getVehicleId(), d.getGroupId(), d.getName(), d.getTerminalNo(),
                    d.getModelId(), d.getProtocolCode(), d.getObjectTypeId(), d.getPlateColor(), d.getSimNumber(),
                    d.getCameraCount(), lines(d.getCameraLines()), d.getFrameNo(), d.getRemark(), d.getActivatedAt(),
                    d.getExpiresAt(), d.getInsuranceDueAt(), d.getMaintenanceDueAt(),
                    new DriverInfo(d.getDriverName(), d.getDriverCard(), d.getDriverPhone(), d.getDriverGender(),
                            d.getDrivingLicense(), d.getDriverRemark()),
                    new TerminalInfo(d.getIccid(), d.getTerminalModel(), d.getHardwareVersion(), d.getFirmwareVersion(),
                            d.getPropertiesSyncedAt()),
                    d.getVendorCreatedAt(), d.getVendorUpdatedAt(), d.getSyncedAt());
        }
    }

    /**
     * Add / edit device (vendor 1.1 / 1.2). {@code modelName} is the vendor terminalType (from
     * /reference/device-models), {@code objectTypeId} the vendor vehicleType (from /reference/object-types).
     * {@code serviceCode} is forwarded to the vendor and never stored or returned.
     * <p>{@code vehicleId} links the device to a local vehicle (GET /vehicles/available); it is local only and not
     * sent to the vendor. On update, null keeps the current link and {@code unlinkVehicle=true} removes it.
     */
    public record DeviceRequest(@NotNull Long groupId,
                                @NotBlank @Size(max = 100) String name,
                                @NotBlank @Pattern(regexp = "^[0-9A-Za-z]{11,20}$") String terminalNo,
                                @NotBlank @Size(max = 60) String modelName,
                                @NotNull @Min(1) @Max(3) Integer protocol,
                                @NotNull Integer objectTypeId,
                                @NotNull @Min(0) @Max(16) Integer cameraCount,
                                @Size(max = 30) String plateColor,
                                @Size(max = 30) String simNumber,
                                @Size(max = 20) String serviceCode,
                                @Size(max = 500) String remark,
                                @Size(max = 60) String frameNo,
                                Instant insuranceDueAt,
                                Instant maintenanceDueAt,
                                @Size(max = 150) String driverName,
                                @Size(max = 60) String driverCard,
                                @Size(max = 30) String driverPhone,
                                @Min(0) @Max(1) Integer driverGender,
                                @Size(max = 60) String drivingLicense,
                                @Size(max = 500) String driverRemark,
                                Boolean confirmChargeableChange,
                                Long vehicleId,
                                Boolean unlinkVehicle) {
    }

    static List<Integer> lines(String json) {
        try {
            return json == null ? List.of() : MAPPER.readValue(json, new TypeReference<List<Integer>>() { });
        } catch (Exception e) {
            return List.of();
        }
    }
}
