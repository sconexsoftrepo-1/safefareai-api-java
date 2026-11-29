package com.safefare.fleet.dispatch;

import com.safefare.fleet.common.persistence.Times;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the dispatch GPS detection every {@code fleet.dispatch-gps.interval}: automatic start on departure from the
 * origin, automatic completion on arrival at the destination, and GPS trip linking. Enable on one instance only.
 */
@Component
@ConditionalOnProperty(prefix = "fleet.dispatch-gps", name = "enabled", havingValue = "true")
public class DispatchGpsScheduler {

    private static final Logger log = LoggerFactory.getLogger(DispatchGpsScheduler.class);

    private final DispatchGpsService gps;

    public DispatchGpsScheduler(DispatchGpsService gps) {
        this.gps = gps;
    }

    @Scheduled(initialDelayString = "${fleet.dispatch-gps.interval:60s}", fixedDelayString = "${fleet.dispatch-gps.interval:60s}")
    public void run() {
        MDC.put("requestId", "dispatch-gps");
        try {
            int changes = gps.runOnce(Times.now());
            if (changes > 0) {
                log.info("Dispatch GPS run: {} change(s)", changes);
            }
        } catch (RuntimeException e) {
            log.warn("Dispatch GPS run failed: {}", e.toString());
        } finally {
            MDC.remove("requestId");
        }
    }
}
