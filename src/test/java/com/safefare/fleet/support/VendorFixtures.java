package com.safefare.fleet.support;

import com.safefare.fleet.vendor.dto.VendorDtos;

/** Vendor payloads shaped like the API_EN.pdf examples. */
public final class VendorFixtures {

    private VendorFixtures() {
    }

    public static VendorDtos.Vehicle vehicle(long vehicleId, long groupId, String terminalNo, String plate) {
        return new VendorDtos.Vehicle(vehicleId, groupId, plate, "yellow", null, null, terminalNo, "IT-MODEL", 4,
                "[1,2,3,4]", 1, "", null, null, "2027-10-25 10:04:52", null, null, "driver-One", null,
                "12378412543", 0, "", "2023-06-21 11:39:11", "2023-07-29 10:58:05", 1, "");
    }

    public static VendorDtos.RealTimeVehicle realtime(long vehicleId, String terminalNo, String devTime, double lat, double lon) {
        return new VendorDtos.RealTimeVehicle(vehicleId, 1L, "vehicle-13", terminalNo, "group", null, 1, lon, lat,
                120.5, 42.0, "driver-One", 1, devTime, "1 min", "80", 3, 3, 2, 1, null, null, 90, 12.0, 0.0, 1, 1, 1,
                0, 0, 0.0, 0.0, 0.0, "31", "55", 0.0, 0.0, 0.0, 0.0);
    }

    public static VendorDtos.TrackPoint point(String devTime, double lat, double lon) {
        return new VendorDtos.TrackPoint(292L, "", devTime, lon, lat, 30.0, 60, 156.0, 0.0, 1, 1, 0, 1,
                "Engine ON", -1, 0.0, null, 0, "", 0, "", 0, 0, 2, "80");
    }

    public static VendorDtos.AdasAlarm adas(String alarmId, String terminalNo, int alarmType, String time) {
        return new VendorDtos.AdasAlarm(alarmId, 96L, terminalNo, "testVehicle", "Italy", alarmType, "Road Departure",
                time, 2, null, "http://vendor.test/a.mp4", "http://vendor.test/a.jpg", "ED02R", "3s", null, "47",
                "114.340333", "23.012366");
    }
}
