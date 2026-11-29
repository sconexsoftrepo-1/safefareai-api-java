package com.safefare.fleet.polling;

import com.safefare.fleet.alarm.AlarmService;
import com.safefare.fleet.alarm.AlarmService.AlarmDto;
import com.safefare.fleet.alarm.AlarmService.AlarmQuery;
import com.safefare.fleet.alarm.AlarmService.Kind;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.common.api.DataSourceInfo;
import com.safefare.fleet.common.api.DataSourceInfo.FallbackReason;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.monitor.MonitorService;
import com.safefare.fleet.trip.TripBuilder;
import com.safefare.fleet.vendor.VendorAccount;
import com.safefare.fleet.vendor.VendorAccountRepository;
import com.safefare.fleet.vendor.VendorCredentialResolver;
import com.safefare.fleet.vendor.VendorCredentials;
import com.safefare.fleet.vendor.VendorProperties;
import com.safefare.fleet.video.VideoRepository;
import com.safefare.fleet.video.VideoService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VendorPollerTest {

    private static final Instant FROM = Instant.parse("2026-10-31T09:00:00Z");
    private static final Instant TO = Instant.parse("2026-10-31T09:30:00Z");
    private static final VendorCredentials KEY = new VendorCredentials("https://vendor.test/api", "1.0", "key");

    private final VendorAccountRepository accounts = mock(VendorAccountRepository.class);
    private final VendorCredentialResolver credentials = mock(VendorCredentialResolver.class);
    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final MonitorService monitor = mock(MonitorService.class);
    private final AlarmService alarms = mock(AlarmService.class);
    private final VideoService video = mock(VideoService.class);
    private final VideoRepository exports = mock(VideoRepository.class);
    private final TripBuilder trips = mock(TripBuilder.class);

    private final VendorPoller poller = new VendorPoller(accounts, credentials, devices, monitor, alarms, video, exports,
            trips, new PollingProperties(true, Duration.ofSeconds(15), Duration.ofSeconds(30), Duration.ofMinutes(30), 3,
                    Duration.ofSeconds(10), Duration.ofHours(24), 50, Duration.ofMinutes(2), Duration.ofHours(24),
                    Duration.ofHours(12)),
            new VendorProperties(true, "1.0", "en", Duration.ofSeconds(5), Duration.ofSeconds(15), "UTC", 100,
                    Duration.ofDays(7), 2));

    @Test
    void pollsOnlyTenantsWithAResolvableKeyOncePerTenant() {
        List<VendorAccount> active = List.of(account(1L), account(1L), account(2L), account(3L));
        when(accounts.findByStatus(VendorAccount.ACTIVE)).thenReturn(active);
        when(credentials.resolve(1L)).thenReturn(Optional.of(KEY));
        when(credentials.resolve(2L)).thenReturn(Optional.empty());
        when(credentials.resolve(3L)).thenReturn(Optional.of(KEY));

        assertThat(poller.tenants()).containsExactly(1L, 3L);
    }

    @Test
    void realtimeFailureOfOneTenantDoesNotStopTheOthers() {
        tenants(1L, 3L);
        when(monitor.realtime(1L, null)).thenThrow(new IllegalStateException("vendor down"));

        poller.pollRealtime();

        verify(monitor).realtime(1L, null);
        verify(monitor).realtime(3L, null);
    }

    @Test
    void alarmPagesAreFetchedUntilTheLastPage() {
        when(alarms.search(eq(1L), any())).thenReturn(vendorPage(1, 250), vendorPage(2, 250), vendorPage(3, 250));

        poller.pollAlarmPages(1L, Kind.AI, FROM, TO, List.of(10L));

        ArgumentCaptor<AlarmQuery> q = ArgumentCaptor.forClass(AlarmQuery.class);
        verify(alarms, times(3)).search(eq(1L), q.capture());
        assertThat(q.getAllValues()).extracting(AlarmQuery::pageNumber).containsExactly(1, 2, 3);
        assertThat(q.getValue().pageSize()).isEqualTo(100);
        assertThat(q.getValue().from()).isEqualTo(FROM);
        assertThat(q.getValue().to()).isEqualTo(TO);
        assertThat(q.getValue().deviceIds()).containsExactly(10L);
    }

    @Test
    void alarmPagingStopsWhenTheVendorDidNotAnswer() {
        Page<AlarmDto> stored = new PageImpl<>(Collections.nCopies(100, (AlarmDto) null), PageRequest.of(0, 100), 500);
        when(alarms.search(eq(1L), any())).thenReturn(new Sourced<>(stored, null,
                DataSourceInfo.local(FallbackReason.VENDOR_TIMEOUT, null)));

        poller.pollAlarmPages(1L, Kind.ROUTINE, FROM, TO, List.of(10L));

        verify(alarms, times(1)).search(eq(1L), any());
    }

    @Test
    void alarmPagingStopsAtThePageLimit() {
        when(alarms.search(eq(1L), any())).thenAnswer(i -> vendorPage(i.<AlarmQuery>getArgument(1).pageNumber(), 10_000));

        poller.pollAlarmPages(1L, Kind.AI, FROM, TO, List.of(10L));

        verify(alarms, times(3)).search(eq(1L), any());
    }

    @Test
    void alarmsArePolledPerDeviceBatchAndKindAndFailuresAreIsolated() {
        tenants(1L);
        List<Device> active = List.of(device(10L), device(11L), device(12L));
        when(devices.findAllActive(1L)).thenReturn(active);
        when(alarms.search(anyLong(), any())).thenAnswer(i -> {
            AlarmQuery q = i.getArgument(1);
            if (q.kind() == Kind.AI && q.deviceIds().contains(10L)) {
                throw new IllegalStateException("vendor down");
            }
            return vendorPage(1, 1);
        });

        poller.pollAlarms();

        ArgumentCaptor<AlarmQuery> q = ArgumentCaptor.forClass(AlarmQuery.class);
        verify(alarms, times(4)).search(eq(1L), q.capture());
        assertThat(q.getAllValues()).extracting(AlarmQuery::deviceIds)
                .containsExactly(List.of(10L, 11L), List.of(12L), List.of(10L, 11L), List.of(12L));
        assertThat(q.getAllValues()).extracting(AlarmQuery::kind)
                .containsExactly(Kind.AI, Kind.AI, Kind.ROUTINE, Kind.ROUTINE);
    }

    @Test
    void alarmWindowCatchesUpAfterAStartOrFailedRunsWithinTheLimit() {
        Instant now = Instant.parse("2026-11-17T09:30:00Z");
        // first run after a start: the whole catch-up period
        assertThat(poller.alarmWindowStart(null, now)).isEqualTo(now.minus(Duration.ofHours(12)));
        // regular run: lookback before the last complete window
        assertThat(poller.alarmWindowStart(now.minusSeconds(30), now))
                .isEqualTo(now.minusSeconds(30).minus(Duration.ofMinutes(30)));
        // last complete window 3 h ago (rate limited since): back to it, minus the lookback
        assertThat(poller.alarmWindowStart(now.minus(Duration.ofHours(3)), now))
                .isEqualTo(now.minus(Duration.ofHours(3)).minus(Duration.ofMinutes(30)));
        // never further than the catch-up limit
        assertThat(poller.alarmWindowStart(now.minus(Duration.ofDays(3)), now)).isEqualTo(now.minus(Duration.ofHours(12)));
    }

    @Test
    void aFailedAlarmRunIsRetriedFromTheLastCompleteWindow() {
        tenants(1L);
        List<Device> active = List.of(device(10L));
        when(devices.findAllActive(1L)).thenReturn(active);
        when(alarms.search(anyLong(), any()))
                .thenReturn(vendorPage(1, 1), vendorPage(1, 1)) // run 1: AI, ROUTINE complete
                .thenThrow(new IllegalStateException("rate limited")) // run 2: AI fails
                .thenReturn(vendorPage(1, 1)); // run 2 ROUTINE, run 3 AI and ROUTINE

        poller.pollAlarms();
        poller.pollAlarms();
        poller.pollAlarms();

        ArgumentCaptor<AlarmQuery> q = ArgumentCaptor.forClass(AlarmQuery.class);
        verify(alarms, times(6)).search(eq(1L), q.capture());
        List<AlarmQuery> all = q.getAllValues();
        // run 1 catches up 12 h; run 3 AI restarts from run 1's window (run 2 failed), ROUTINE from run 2's
        assertThat(Duration.between(all.get(0).from(), all.get(0).to())).isEqualTo(Duration.ofHours(12));
        assertThat(all.get(4).kind()).isEqualTo(Kind.AI);
        assertThat(all.get(4).from()).isEqualTo(all.get(0).to().minus(Duration.ofMinutes(30)));
        assertThat(all.get(5).from()).isEqualTo(all.get(3).to().minus(Duration.ofMinutes(30)));
    }

    @Test
    void openExportsCreatedWithinTheMaxAgeAreChecked() {
        tenants(1L);
        when(exports.openExportIds(eq(1L), any(), eq(50))).thenReturn(List.of(34L, 35L));
        Instant before = Instant.now();

        poller.pollExports();

        ArgumentCaptor<Instant> createdAfter = ArgumentCaptor.forClass(Instant.class);
        verify(exports).openExportIds(eq(1L), createdAfter.capture(), eq(50));
        assertThat(createdAfter.getValue()).isBetween(before.minus(Duration.ofHours(24)).minusSeconds(5),
                Instant.now().minus(Duration.ofHours(24)).plusSeconds(5));
        verify(video).export(1L, 34L);
        verify(video).export(1L, 35L);
    }

    @Test
    void exportFailuresAreIsolatedPerJobAndTenant() {
        tenants(1L, 3L);
        when(exports.openExportIds(eq(1L), any(), anyInt())).thenThrow(new IllegalStateException("db down"));
        when(exports.openExportIds(eq(3L), any(), anyInt())).thenReturn(List.of(7L, 8L));
        when(video.export(3L, 7L)).thenThrow(new IllegalStateException("vendor down"));

        poller.pollExports();

        verify(video).export(3L, 7L);
        verify(video).export(3L, 8L);
    }

    @Test
    void tripsAreBuiltForEveryLinkedDeviceAndFailuresAreIsolated() {
        tenants(1L);
        Device unlinked = device(12L);
        when(unlinked.getVendorVehicleId()).thenReturn(null);
        List<Device> active = List.of(device(10L), device(11L), unlinked);
        when(devices.findAllActive(1L)).thenReturn(active);
        when(trips.build(eq(1L), eq(active.get(0)), any())).thenThrow(new IllegalStateException("vendor down"));
        Instant before = Instant.now();

        poller.pollTrips();

        ArgumentCaptor<Instant> floor = ArgumentCaptor.forClass(Instant.class);
        verify(trips).build(eq(1L), eq(active.get(0)), any());
        verify(trips).build(eq(1L), eq(active.get(1)), floor.capture());
        verify(trips, times(2)).build(anyLong(), any(), any());
        assertThat(floor.getValue()).isBetween(before.minus(Duration.ofHours(24)).minusSeconds(5),
                Instant.now().minus(Duration.ofHours(24)).plusSeconds(5));
    }

    private void tenants(Long... ids) {
        List<VendorAccount> active = Arrays.stream(ids).map(VendorPollerTest::account).toList();
        when(accounts.findByStatus(VendorAccount.ACTIVE)).thenReturn(active);
        for (Long id : ids) {
            when(credentials.resolve(id)).thenReturn(Optional.of(KEY));
        }
    }

    private static Sourced<Page<AlarmDto>> vendorPage(int pageNumber, long total) {
        int size = (int) Math.max(0, Math.min(100, total - (pageNumber - 1) * 100L));
        Page<AlarmDto> page = new PageImpl<>(Collections.nCopies(size, (AlarmDto) null), PageRequest.of(pageNumber - 1, 100), total);
        return new Sourced<>(page, total, DataSourceInfo.vendor(true));
    }

    private static VendorAccount account(Long tenantId) {
        VendorAccount a = mock(VendorAccount.class);
        when(a.getTenantId()).thenReturn(tenantId);
        return a;
    }

    private static Device device(Long id) {
        Device d = mock(Device.class);
        when(d.getId()).thenReturn(id);
        when(d.getVendorVehicleId()).thenReturn(id * 100);
        return d;
    }
}
