package com.safefare.fleet.polling;

import com.safefare.fleet.alarm.AlarmService;
import com.safefare.fleet.alarm.AlarmService.AlarmDto;
import com.safefare.fleet.alarm.AlarmService.AlarmQuery;
import com.safefare.fleet.alarm.AlarmService.Kind;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.asset.DeviceTargets;
import com.safefare.fleet.common.api.DataSourceInfo.Source;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.monitor.MonitorService;
import com.safefare.fleet.trip.TripBuilder;
import com.safefare.fleet.vendor.VendorAccount;
import com.safefare.fleet.vendor.VendorAccountRepository;
import com.safefare.fleet.vendor.VendorCredentialResolver;
import com.safefare.fleet.vendor.VendorProperties;
import com.safefare.fleet.video.VideoRepository;
import com.safefare.fleet.video.VideoService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Page;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps local data current without a user on the screen: live state (vendor 3.1, dbo.device_latest_state and
 * dbo.device_positions), AI / routine alarms (vendor 5.1 / 5.8, dbo.alarms) and the status of open video exports
 * (vendor 4.5, dbo.video_export_jobs) and trips built from the vendor track (vendor 3.2, dbo.trips), for every tenant
 * with a configured vendor account. It reuses the same services as the GET endpoints, so the dashboard and /alerts
 * read what this stores. One failing tenant, alarm kind or device does not stop the others.
 * <p>
 * Runs in every application instance; with several instances, enable it on one only.
 */
@Component
@ConditionalOnProperty(prefix = "fleet.polling", name = "enabled", havingValue = "true")
public class VendorPoller {

    private static final Logger log = LoggerFactory.getLogger(VendorPoller.class);
    private static final int PAGE_SIZE = PageRequests.MAX_PAGE_SIZE;

    private final VendorAccountRepository accounts;
    private final VendorCredentialResolver credentials;
    private final DeviceRepository devices;
    private final MonitorService monitor;
    private final AlarmService alarms;
    private final VideoService video;
    private final VideoRepository exports;
    private final TripBuilder trips;
    private final PollingProperties polling;
    private final VendorProperties vendor;
    /** tenant:kind -> end of the last window fetched completely from the vendor (in memory: a start catches up). */
    private final Map<String, Instant> alarmsFetchedUntil = new ConcurrentHashMap<>();

    public VendorPoller(VendorAccountRepository accounts, VendorCredentialResolver credentials, DeviceRepository devices,
                        MonitorService monitor, AlarmService alarms, VideoService video, VideoRepository exports,
                        TripBuilder trips, PollingProperties polling, VendorProperties vendor) {
        this.accounts = accounts;
        this.credentials = credentials;
        this.devices = devices;
        this.monitor = monitor;
        this.alarms = alarms;
        this.video = video;
        this.exports = exports;
        this.trips = trips;
        this.polling = polling;
        this.vendor = vendor;
    }

    @Scheduled(initialDelayString = "${fleet.polling.realtime-interval}", fixedDelayString = "${fleet.polling.realtime-interval}")
    public void pollRealtime() {
        MDC.put("requestId", "poll-realtime");
        try {
            for (long tenantId : tenants()) {
                try {
                    monitor.realtime(tenantId, null);
                } catch (RuntimeException e) {
                    log.warn("Realtime poll failed for tenant {}: {}", tenantId, e.toString());
                }
            }
        } finally {
            MDC.remove("requestId");
        }
    }

    @Scheduled(initialDelayString = "${fleet.polling.alarm-interval}", fixedDelayString = "${fleet.polling.alarm-interval}")
    public void pollAlarms() {
        MDC.put("requestId", "poll-alarms");
        try {
            Instant to = Times.now();
            for (long tenantId : tenants()) {
                // The alarm search accepts at most maxQueryDevices devices per request.
                List<Long> ids = DeviceTargets.linked(devices.findAllActive(tenantId)).stream().map(Device::getId).toList();
                for (Kind kind : Kind.values()) {
                    String key = tenantId + ":" + kind;
                    Instant from = alarmWindowStart(alarmsFetchedUntil.get(key), to);
                    boolean complete = true;
                    for (int i = 0; i < ids.size(); i += vendor.maxQueryDevices()) {
                        List<Long> batch = ids.subList(i, Math.min(i + vendor.maxQueryDevices(), ids.size()));
                        try {
                            complete &= pollAlarmPages(tenantId, kind, from, to, batch);
                        } catch (RuntimeException e) {
                            complete = false;
                            log.warn("{} alarm poll failed for tenant {} ({} .. {}), retried next run: {}", kind,
                                    tenantId, from, to, e.toString());
                        }
                    }
                    if (complete) {
                        alarmsFetchedUntil.put(key, to);
                    }
                }
            }
        } finally {
            MDC.remove("requestId");
        }
    }

    /** Same check as GET /video/exports/{id}: READY (with url), FAILED, or still UPLOADING. */
    @Scheduled(initialDelayString = "${fleet.polling.export-interval}", fixedDelayString = "${fleet.polling.export-interval}")
    public void pollExports() {
        MDC.put("requestId", "poll-exports");
        try {
            Instant createdAfter = Times.now().minus(polling.exportMaxAge());
            for (long tenantId : tenants()) {
                List<Long> open;
                try {
                    open = exports.openExportIds(tenantId, createdAfter, polling.maxExportsPerRun());
                } catch (RuntimeException e) {
                    log.warn("Video export poll failed for tenant {}: {}", tenantId, e.toString());
                    continue;
                }
                for (long id : open) {
                    try {
                        video.export(tenantId, id);
                    } catch (RuntimeException e) {
                        log.warn("Video export {} poll failed for tenant {}: {}", id, tenantId, e.toString());
                    }
                }
            }
        } finally {
            MDC.remove("requestId");
        }
    }

    /** Continues each linked device's trips from its latest trip (at most trip-lookback back). */
    @Scheduled(initialDelayString = "${fleet.polling.trip-interval}", fixedDelayString = "${fleet.polling.trip-interval}")
    public void pollTrips() {
        MDC.put("requestId", "poll-trips");
        try {
            Instant floor = Times.now().minus(polling.tripLookback());
            for (long tenantId : tenants()) {
                List<Device> linked;
                try {
                    linked = DeviceTargets.linked(devices.findAllActive(tenantId));
                } catch (RuntimeException e) {
                    log.warn("Trip poll failed for tenant {}: {}", tenantId, e.toString());
                    continue;
                }
                for (Device device : linked) {
                    try {
                        trips.build(tenantId, device, floor);
                    } catch (RuntimeException e) {
                        log.warn("Trip poll failed for device {} of tenant {}: {}", device.getId(), tenantId, e.toString());
                    }
                }
            }
        } finally {
            MDC.remove("requestId");
        }
    }

    /**
     * Start of the next alarm window: the lookback before the end of the last complete window (or before now), but
     * never further back than the catch-up limit. After a start or failed runs this covers the whole gap.
     */
    Instant alarmWindowStart(Instant fetchedUntil, Instant now) {
        Instant floor = now.minus(polling.alarmCatchup());
        Instant from = (fetchedUntil == null ? floor : fetchedUntil).minus(polling.alarmLookback());
        return from.isBefore(floor) ? floor : from;
    }

    /**
     * Fetches every page of the window (each page is stored by the search); stops when the vendor did not answer.
     * Returns false when the window was not fetched completely from the vendor.
     */
    boolean pollAlarmPages(long tenantId, Kind kind, Instant from, Instant to, List<Long> deviceIds) {
        for (int page = 1; page <= polling.maxAlarmPages(); page++) {
            Sourced<Page<AlarmDto>> result = alarms.search(tenantId,
                    new AlarmQuery(kind, from, to, null, deviceIds, page, PAGE_SIZE));
            if (result.info().source() != Source.VENDOR) {
                // Nothing was stored from the vendor this run (rate limit, network, ...); the next run retries.
                log.warn("{} alarm poll for tenant {} got no vendor data (page {}, {}); retrying next run",
                        kind, tenantId, page, result.info().fallbackReason());
                return false;
            }
            if (!result.data().hasNext()) {
                return true;
            }
        }
        log.warn("{} alarm poll for tenant {} stopped after {} pages; raise fleet.polling.max-alarm-pages",
                kind, tenantId, polling.maxAlarmPages());
        return true;
    }

    /** Tenants with exactly one active vendor account whose key resolves. */
    List<Long> tenants() {
        return accounts.findByStatus(VendorAccount.ACTIVE).stream()
                .map(VendorAccount::getTenantId)
                .distinct()
                .filter(t -> credentials.resolve(t).isPresent())
                .toList();
    }
}
