package com.safefare.fleet.polling;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Background polling of GPSTrackTech. Intervals are the delay between the end of one run and the start of the
 * next, so a slow vendor never causes overlapping runs.
 *
 * @param alarmLookback how far back each alarm poll looks; overlapping windows are safe (alarms are upserted)
 * @param alarmCatchup  how far back the first alarm poll after a start, and a poll after failed runs, reaches: alarms
 *                      raised while the application was stopped or the vendor refused calls are fetched then
 * @param maxAlarmPages page limit per tenant, device batch and alarm kind in one run
 * @param exportMaxAge  open video exports older than this are no longer polled (GET /video/exports/{id} still checks)
 * @param maxExportsPerRun open video exports checked per tenant in one run, oldest first
 * @param tripLookback  how far back trips are built for a device without a recent trip
 */
@ConfigurationProperties(prefix = "fleet.polling")
public record PollingProperties(boolean enabled, Duration realtimeInterval, Duration alarmInterval,
                                Duration alarmLookback, int maxAlarmPages, Duration exportInterval,
                                Duration exportMaxAge, int maxExportsPerRun, Duration tripInterval,
                                Duration tripLookback, Duration alarmCatchup) {
}
