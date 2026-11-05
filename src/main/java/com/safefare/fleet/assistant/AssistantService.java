package com.safefare.fleet.assistant;

import com.safefare.fleet.dashboard.DashboardService;
import com.safefare.fleet.dashboard.DashboardService.ActiveTrips;
import com.safefare.fleet.dashboard.DashboardService.DeviceHealth;
import com.safefare.fleet.dashboard.DashboardService.SafetySummary;
import com.safefare.fleet.dashboard.DashboardService.VehicleCounts;
import com.safefare.fleet.driver.DriverService;
import com.safefare.fleet.driver.DriverService.DriverDto;
import com.safefare.fleet.safety.SafetyService;
import com.safefare.fleet.safety.SafetyService.ScoreDto;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.workforce.WorkforceService;
import com.safefare.fleet.workforce.WorkforceService.AvailabilityOverviewDto;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * AI Fleet Assistant: rule-based answers from local fleet data. There is no external AI integration; a question is
 * matched to an intent by keywords and answered with a short text plus the underlying data.
 */
@Service
public class AssistantService {

    public enum Intent { LICENCE_EXPIRY, RISKY_DRIVERS, DRIVER_AVAILABILITY, ACTIVE_TRIPS, OPEN_ALERTS, DEVICE_HEALTH,
        FLEET_STATUS, OVERVIEW, HELP }

    public record Prompt(String text, Intent intent) {
    }

    public record AnswerDto(String question, Intent intent, String answer, Object data, List<String> suggestions,
                            boolean simulated) {
    }

    public static final List<Prompt> PROMPTS = List.of(
            new Prompt("How many vehicles are online right now?", Intent.FLEET_STATUS),
            new Prompt("Show today's open safety alerts", Intent.OPEN_ALERTS),
            new Prompt("How many trips are active?", Intent.ACTIVE_TRIPS),
            new Prompt("Which drivers have the lowest safety scores?", Intent.RISKY_DRIVERS),
            new Prompt("Whose driving licence expires soon?", Intent.LICENCE_EXPIRY),
            new Prompt("Who is on leave or available today?", Intent.DRIVER_AVAILABILITY),
            new Prompt("Are any devices offline or low on battery?", Intent.DEVICE_HEALTH),
            new Prompt("Give me a fleet summary", Intent.OVERVIEW));

    private final DashboardService dashboard;
    private final SafetyService safety;
    private final DriverService drivers;
    private final WorkforceService workforce;

    public AssistantService(DashboardService dashboard, SafetyService safety, DriverService drivers,
                            WorkforceService workforce) {
        this.dashboard = dashboard;
        this.safety = safety;
        this.drivers = drivers;
        this.workforce = workforce;
    }

    public AnswerDto ask(AuthPrincipal me, String question) {
        Intent intent = classify(question);
        long tenantId = me.tenantId();
        return switch (intent) {
            case FLEET_STATUS -> {
                VehicleCounts v = dashboard.vehicles(tenantId);
                yield answer(question, intent, String.format("%d of %d vehicles are online (%d driving, %d idling, %d parked); "
                                + "%d offline, %d never reported and %d with an expired service.", v.online(), v.total(),
                        v.driving(), v.idling(), v.parked(), v.offline(), v.neverOnline(), v.expired()), v);
            }
            case OPEN_ALERTS -> {
                if (!me.has("alarm.read")) {
                    yield denied(question, intent, "alerts");
                }
                SafetySummary s = dashboard.safety(tenantId, null, null);
                String latest = s.latestOpen().stream().limit(3)
                        .map(a -> a.alarmName() + " on " + a.deviceName()).collect(Collectors.joining("; "));
                yield answer(question, intent, String.format("Today there are %d safety events, %d still open and %d severe.%s",
                        s.total(), s.open(), s.severe(), latest.isEmpty() ? "" : " Latest open: " + latest + "."), s);
            }
            case ACTIVE_TRIPS -> {
                ActiveTrips t = dashboard.activeTrips(tenantId);
                yield answer(question, intent, String.format("%d trips are in progress (%d dispatched trips). %d dispatches are "
                                + "scheduled today; %d trips recorded today covering %s km.", t.tripsInProgress(),
                        t.dispatchesInProgress(), t.dispatchesToday(), t.tripsToday(), t.distanceTodayKm()), t);
            }
            case RISKY_DRIVERS -> {
                if (!me.has("alarm.read") && !me.has("driver.read")) {
                    yield denied(question, intent, "driver safety scores");
                }
                List<ScoreDto> lowest = safety.driverScores(tenantId, null, null, 1, 3).getContent();
                String text = lowest.isEmpty() ? "There are no active drivers to score yet."
                        : "Lowest safety scores over the last 30 days: " + lowest.stream()
                        .map(s -> s.name() + " " + s.score() + " (" + s.grade() + ", " + s.alarmCount() + " alarms)")
                        .collect(Collectors.joining("; ")) + ".";
                yield answer(question, intent, text, lowest);
            }
            case LICENCE_EXPIRY -> {
                List<DriverDto> expiring = drivers.licenceExpiries(tenantId, DriverService.LICENCE_WARNING_DAYS);
                String text = expiring.isEmpty() ? "No driving licence expires within the next 30 days."
                        : expiring.size() + " licence(s) expired or expiring within 30 days: " + expiring.stream().limit(5)
                        .map(d -> d.name() + " (" + d.licence().expiresOn() + ")").collect(Collectors.joining(", ")) + ".";
                yield answer(question, intent, text, expiring);
            }
            case DRIVER_AVAILABILITY -> {
                if (!me.has("driver.read")) {
                    yield denied(question, intent, "driver availability");
                }
                AvailabilityOverviewDto a = workforce.availability(tenantId, null);
                yield answer(question, intent, String.format("Of %d active drivers today: %d available, %d assigned, %d on shift, "
                                + "%d on a trip and %d on leave.", a.counts().get("TOTAL"), a.counts().get("AVAILABLE"),
                        a.counts().get("ASSIGNED"), a.counts().get("ON_SHIFT"), a.counts().get("ON_TRIP"),
                        a.counts().get("ON_LEAVE")), a);
            }
            case DEVICE_HEALTH -> {
                DeviceHealth h = dashboard.health(tenantId);
                yield answer(question, intent, String.format("%d devices online, %d offline, %d never reported; %d have not "
                                + "reported for 24 h and %d are below 20%% battery. %d service expiries, %d insurance and %d "
                                + "maintenance dates fall within 30 days.", h.online(), h.offline(), h.neverOnline(),
                        h.staleOver24h(), h.lowBattery(), h.serviceExpiring30Days(), h.insuranceDue30Days(),
                        h.maintenanceDue30Days()), h);
            }
            case OVERVIEW -> {
                DashboardService.OverviewDto o = dashboard.overview(me);
                yield answer(question, intent, String.format("Fleet summary: %d vehicles (%d online), %d trips in progress, "
                                + "%d safety events today (%d open), %d pending leave and %d pending swap requests.",
                        o.vehicles().total(), o.vehicles().online(), o.trips().tripsInProgress(), o.safety().total(),
                        o.safety().open(), o.operations().pendingLeaveRequests(), o.operations().pendingSwapRequests()), o);
            }
            case HELP -> answer(question, intent, "I can answer questions about vehicle status, safety alerts, trips, "
                    + "driver safety scores, licence expiry, driver availability and device health. Try one of the suggestions.",
                    null);
        };
    }

    /** Keyword matching, most specific intent first. */
    static Intent classify(String question) {
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);
        if (containsAny(q, "licence", "license")) {
            return Intent.LICENCE_EXPIRY;
        }
        if (containsAny(q, "risky", "riskiest", "worst", "score", "dangerous", "unsafe")) {
            return Intent.RISKY_DRIVERS;
        }
        if (containsAny(q, "leave", "available", "availability", "absent", "roster")) {
            return Intent.DRIVER_AVAILABILITY;
        }
        if (containsAny(q, "trip", "dispatch", "journey", "on the road")) {
            return Intent.ACTIVE_TRIPS;
        }
        if (containsAny(q, "alert", "alarm", "event", "incident", "violation", "fatigue", "distraction", "collision")) {
            return Intent.OPEN_ALERTS;
        }
        if (containsAny(q, "health", "battery", "stale", "not reporting", "signal", "expir", "maintenance", "insurance")) {
            return Intent.DEVICE_HEALTH;
        }
        if (containsAny(q, "online", "offline", "how many vehicle", "vehicles", "fleet status", "parked", "driving", "idle")) {
            return Intent.FLEET_STATUS;
        }
        if (containsAny(q, "summary", "overview", "dashboard", "status")) {
            return Intent.OVERVIEW;
        }
        return Intent.HELP;
    }

    private static boolean containsAny(String text, String... words) {
        for (String w : words) {
            if (text.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private static AnswerDto answer(String question, Intent intent, String text, Object data) {
        List<String> suggestions = PROMPTS.stream().filter(p -> p.intent() != intent).limit(3).map(Prompt::text).toList();
        return new AnswerDto(question, intent, text, data, suggestions, true);
    }

    private static AnswerDto denied(String question, Intent intent, String what) {
        return answer(question, intent, "You do not have permission to view " + what + ".", null);
    }
}
