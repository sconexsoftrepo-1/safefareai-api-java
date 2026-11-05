package com.safefare.fleet.sensor;

import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.sensor.StopVisitRepository.DeviceKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Detects stop arrivals from GPS even when no IR reading arrives (count_of_people then stays NULL until one does):
 * every {@code fleet.passenger-count.interval}, re-evaluates the last {@code lookback} of every bus that has a stop
 * bound to it and recent positions. It then records the passenger alerts of the last {@code trip-lookback}, so
 * over-capacity and mismatch alerts also follow BMS rows written after the visit (dbo.BMS is filled outside this API).
 * One failing bus does not stop the others. Enable on one instance only.
 */
@Component
@ConditionalOnProperty(prefix = "fleet.passenger-count", name = "enabled", havingValue = "true")
public class StopVisitScheduler {

    private static final Logger log = LoggerFactory.getLogger(StopVisitScheduler.class);

    private final StopVisitRepository visits;
    private final StopVisitService stopVisits;
    private final PassengerCountProperties props;
    private final SensorRepository sensors;
    private final PassengerCountService passengers;

    public StopVisitScheduler(StopVisitRepository visits, StopVisitService stopVisits, PassengerCountProperties props,
                              SensorRepository sensors, PassengerCountService passengers) {
        this.visits = visits;
        this.stopVisits = stopVisits;
        this.props = props;
        this.sensors = sensors;
        this.passengers = passengers;
    }

    @Scheduled(initialDelayString = "${fleet.passenger-count.interval}", fixedDelayString = "${fleet.passenger-count.interval}")
    public void run() {
        MDC.put("requestId", "stop-visits");
        try {
            Instant now = Times.now();
            Instant from = now.minus(props.lookback());
            int updated = 0;
            int alerts = 0;
            for (DeviceKey d : visits.devicesToProcess(from)) {
                try {
                    updated += stopVisits.process(d.deviceId(), from, now);
                    var device = sensors.device(d.tenantId(), d.deviceId()).orElse(null);
                    if (device != null) {
                        alerts += passengers.evaluateAlerts(device, now.minus(props.tripLookback()), now.plusSeconds(1));
                    }
                } catch (RuntimeException e) {
                    log.warn("Stop-visit processing failed: tenant={} device={}: {}", d.tenantId(), d.deviceId(), e.toString());
                }
            }
            if (updated > 0 || alerts > 0) {
                log.info("Stop visits updated: {}, passenger alerts recorded: {}", updated, alerts);
            }
        } catch (RuntimeException e) {
            log.warn("Stop-visit run failed: {}", e.toString());
        } finally {
            MDC.remove("requestId");
        }
    }
}
