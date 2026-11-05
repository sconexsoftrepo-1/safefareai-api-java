package com.safefare.fleet.asset;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Resolves local device ids from a request into tenant devices. Vendor queries address devices by terminal
 * number (queryType 1), which is unique per tenant, so every caller sends terminal numbers.
 */
@Component
public class DeviceTargets {

    private final DeviceRepository devices;

    public DeviceTargets(DeviceRepository devices) {
        this.devices = devices;
    }

    /** All listed devices, or every active device when the list is empty; at most {@code max}. */
    public List<Device> resolveOrAll(long tenantId, Collection<Long> deviceIds, int max) {
        if (deviceIds == null || deviceIds.isEmpty()) {
            List<Device> all = devices.findAllActive(tenantId);
            if (all.size() > max) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "Select at most " + max + " devices (deviceIds)");
            }
            return all;
        }
        return resolve(tenantId, deviceIds, max);
    }

    /** Exactly the listed devices; unknown or other-tenant ids are reported as not found. */
    public List<Device> resolve(long tenantId, Collection<Long> deviceIds, int max) {
        if (deviceIds == null || deviceIds.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "deviceIds is required");
        }
        Set<Long> unique = new LinkedHashSet<>(deviceIds);
        if (unique.size() > max) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "At most " + max + " devices per request");
        }
        List<Device> found = devices.findActiveByIds(tenantId, unique);
        if (found.size() != unique.size()) {
            throw ApiException.notFound("Device");
        }
        return found;
    }

    public Device one(long tenantId, long deviceId) {
        return devices.findActive(tenantId, deviceId).orElseThrow(() -> ApiException.notFound("Device"));
    }

    /** Devices the vendor knows (synced, with a vendor vehicle id); only these may be sent to the vendor. */
    public static List<Device> linked(Collection<Device> devices) {
        return devices.stream().filter(d -> d.getVendorVehicleId() != null).toList();
    }

    public static List<String> terminals(Collection<Device> devices) {
        return devices.stream().map(Device::getTerminalNo).toList();
    }
}
