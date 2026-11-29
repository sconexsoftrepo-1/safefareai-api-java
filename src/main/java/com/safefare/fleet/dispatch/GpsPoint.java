package com.safefare.fleet.dispatch;

import java.time.Instant;

/** One stored GPS position (dbo.device_positions); speedKmh may be null. */
record GpsPoint(Instant time, double lat, double lon, Float speedKmh) {
}
