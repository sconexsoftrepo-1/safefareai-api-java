package com.safefare.fleet.reference;

import java.util.List;

/**
 * Valid values and allowed transitions of every status-like string field, plus the API conventions for times
 * and paging. Values mirror the DB CHECK constraints (db/migration V1, V6) and the transitions mirror the
 * service rules (DispatchService, WorkforceService, AlertService, DriverService), so clients need not guess.
 */
public final class StatusCatalog {

    /**
     * @param from        statuses the transition is allowed from ([] = record creation)
     * @param to          resulting status
     * @param endpoint    the call that performs it
     * @param sideEffects other records or users affected
     */
    public record Transition(List<String> from, String to, String endpoint, String sideEffects) {
    }

    /** @param field the DTO field(s) carrying the value; @param terminal values with no outgoing transition */
    public record StatusSet(String name, String field, List<String> values, List<String> terminal,
                            List<Transition> transitions, String notes) {
    }

    public record Conventions(String timeZone, String timeRanges, String paging, String dataSource, String errors,
                              String access) {
    }

    public record CatalogDto(List<StatusSet> statusSets, Conventions conventions) {
    }

    private static final List<StatusSet> SETS = List.of(
            new StatusSet("DISPATCH_STATUS", "status in /api/v1/dispatches responses",
                    List.of("ASSIGNED", "ACCEPTED", "DECLINED", "IN_PROGRESS", "COMPLETED", "CANCELLED"),
                    List.of("COMPLETED", "CANCELLED"),
                    List.of(
                            new Transition(List.of(), "ASSIGNED", "POST /api/v1/dispatches",
                                    "Rejected (409) when a BLOCKING check fails (POST /api/v1/dispatches/check). Driver notified."),
                            new Transition(List.of("ASSIGNED", "ACCEPTED", "DECLINED"), "(unchanged)", "PUT /api/v1/dispatches/{id}",
                                    "Edit. Changing the driver cancels pending swap requests and notifies both drivers."),
                            new Transition(List.of("ASSIGNED"), "ACCEPTED", "POST /api/v1/driver/dispatches/{id}/accept",
                                    "Sets respondedAt."),
                            new Transition(List.of("ASSIGNED", "ACCEPTED"), "DECLINED", "POST /api/v1/driver/dispatches/{id}/decline",
                                    "Sets respondedAt and declineReason."),
                            new Transition(List.of("ACCEPTED"), "IN_PROGRESS", "POST /api/v1/driver/dispatches/{id}/start",
                                    "Sets startedAt."),
                            new Transition(List.of("IN_PROGRESS"), "COMPLETED", "POST /api/v1/driver/dispatches/{id}/complete",
                                    "Sets completedAt."),
                            new Transition(List.of("ASSIGNED", "ACCEPTED", "DECLINED"), "CANCELLED",
                                    "POST /api/v1/dispatches/{id}/cancel",
                                    "Cancels the dispatch's PENDING swap requests and notifies the driver. Irreversible.")),
                    "Open (counts as busy for conflict checks): ASSIGNED, ACCEPTED, IN_PROGRESS."),
            new StatusSet("SWAP_STATUS", "status in /api/v1/swap-requests responses", List.of("PENDING", "APPROVED", "REJECTED", "CANCELLED"),
                    List.of("APPROVED", "REJECTED", "CANCELLED"),
                    List.of(
                            new Transition(List.of(), "PENDING", "POST /api/v1/dispatches/{id}/swap-requests (or the driver-app equivalent)",
                                    "Only for dispatches in ASSIGNED, ACCEPTED or DECLINED; one pending request per dispatch (409 otherwise)."),
                            new Transition(List.of("PENDING"), "APPROVED", "POST /api/v1/swap-requests/{id}/approve",
                                    "Reassigns the dispatch to the new driver (must pass BLOCKING checks). Old and new driver and the requester are notified."),
                            new Transition(List.of("PENDING"), "REJECTED", "POST /api/v1/swap-requests/{id}/reject",
                                    "Requester notified."),
                            new Transition(List.of("PENDING"), "CANCELLED", "(automatic)",
                                    "When the dispatch is cancelled or its driver is changed by an edit.")),
                    null),
            new StatusSet("LEAVE_STATUS", "LeaveDto.status", List.of("PENDING", "APPROVED", "REJECTED", "CANCELLED"),
                    List.of("REJECTED", "CANCELLED"),
                    List.of(
                            new Transition(List.of(), "PENDING", "POST /api/v1/leave-requests or POST /api/v1/driver/leave-requests", null),
                            new Transition(List.of("PENDING"), "APPROVED", "POST /api/v1/leave-requests/{id}/approve",
                                    "Driver notified. Dispatches on those days are NOT changed: they are listed in affectedDispatchIds for manual reassignment."),
                            new Transition(List.of("PENDING"), "REJECTED", "POST /api/v1/leave-requests/{id}/reject", "Driver notified."),
                            new Transition(List.of("PENDING", "APPROVED"), "CANCELLED", "POST /api/v1/driver/leave-requests/{id}/cancel",
                                    "Driver only. Approved leave can be cancelled only before its start date. The approver is notified.")),
                    "leaveType: CASUAL, SICK, ANNUAL, UNPAID, OTHER. Dates are inclusive UTC dates."),
            new StatusSet("DRIVER_STATUS", "DriverDto.status", List.of("ACTIVE", "INACTIVE"), List.of(),
                    List.of(new Transition(List.of("ACTIVE", "INACTIVE"), "ACTIVE|INACTIVE", "PUT /api/v1/drivers/{id}",
                            "INACTIVE drivers cannot be assigned, dispatched or start shifts.")),
                    null),
            new StatusSet("DRIVER_AVAILABILITY", "AvailabilityDto.status",
                    List.of("AVAILABLE", "ASSIGNED", "ON_SHIFT", "ON_TRIP", "ON_LEAVE"), List.of(), List.of(),
                    "Derived for a day, read-only. Precedence: ON_LEAVE > ON_TRIP > ON_SHIFT > ASSIGNED > AVAILABLE."),
            new StatusSet("ASSIGNMENT", "AssignmentDto (assignedFrom / assignedTo)", List.of("OPEN", "ENDED"), List.of("ENDED"),
                    List.of(
                            new Transition(List.of(), "OPEN", "POST /api/v1/drivers/{id}/assignments",
                                    "Overlapping assignments are rejected (409) unless replaceCurrent=true, which ends them at the new start."),
                            new Transition(List.of("OPEN"), "ENDED", "POST /api/v1/drivers/{id}/assignments/{assignmentId}/end",
                                    "Sets assignedTo (default now). Dispatches and shifts are not changed.")),
                    "Not a stored field: open means assignedTo is null or in the future."),
            new StatusSet("SHIFT", "ShiftDto.open", List.of("OPEN", "ENDED"), List.of("ENDED"),
                    List.of(
                            new Transition(List.of(), "OPEN", "POST /api/v1/driver/shifts/start",
                                    "One open shift per driver (409 otherwise). Vehicle defaults to the current assignment."),
                            new Transition(List.of("OPEN"), "ENDED", "POST /api/v1/driver/shifts/end",
                                    "Sets endedAt. Open dispatches are not changed. odometerKm may not be below the start reading.")),
                    null),
            new StatusSet("ALERT_HANDLING_STATUS", "AlertRow.handlingStatus (handlingOutcome = resolve outcome)",
                    List.of("NEW", "ACKNOWLEDGED", "IN_PROGRESS", "RESOLVED", "DISMISSED"), List.of(),
                    List.of(
                            new Transition(List.of("NEW"), "ACKNOWLEDGED", "POST /api/v1/alerts/{id}/acknowledge", null),
                            new Transition(List.of("NEW", "ACKNOWLEDGED", "IN_PROGRESS"), "IN_PROGRESS",
                                    "POST /api/v1/alerts/{id}/assign", "Assignee must be an ACTIVE user of the tenant."),
                            new Transition(List.of("NEW", "ACKNOWLEDGED", "IN_PROGRESS"), "RESOLVED",
                                    "POST /api/v1/alerts/{id}/resolve",
                                    "outcome required: CONFIRMED_ALARM, FALSE_POSITIVE, TEST, DISPATCH_EMERGENCY, DISPATCH_TERMINAL, VOICE_COMMAND."),
                            new Transition(List.of("NEW", "ACKNOWLEDGED", "IN_PROGRESS"), "DISMISSED",
                                    "POST /api/v1/alerts/{id}/dismiss", "Outcome FALSE_POSITIVE."),
                            new Transition(List.of("RESOLVED", "DISMISSED"), "ACKNOWLEDGED", "POST /api/v1/alerts/{id}/reopen", null)),
                    "Open: NEW, ACKNOWLEDGED, IN_PROGRESS. Every change is recorded as an action (GET /api/v1/alerts/{id}/actions)."),
            new StatusSet("NOTIFICATION_TYPE", "NotificationDto.type",
                    List.of("ALARM", "AI_EVENT", "GEOFENCE", "DISPATCH", "LEAVE", "SWAP", "SHIFT", "EXPIRY", "MAINTENANCE", "COMMAND", "SENSOR", "SYSTEM"),
                    List.of(), List.of(),
                    "Currently produced: ALARM, AI_EVENT, SENSOR, GEOFENCE, DISPATCH, LEAVE, SWAP, SHIFT. Treat unknown values as SYSTEM. severity 1 (severe), 2 (moderate), 3 (general), 4 (notice)."),
            new StatusSet("COMMAND_STATUS", "CommandDto.status", List.of("PENDING", "SENT", "PARTIAL", "SUCCESS", "FAILED"),
                    List.of("SUCCESS", "FAILED"), List.of(),
                    "Target status (CommandDto.targets[].status): QUEUED, SENT (tracked by vendorCommandNo), SUCCESS, "
                            + "FAILED (confirmed: the vendor rejected it or the device reported FAIL), TIMEOUT (no confirmed result: "
                            + "accepted without a commandNo, or no final result within 30 min; the device may have executed it, "
                            + "see failReason). Refresh with GET /api/v1/commands/{id}?refresh=true."),
            new StatusSet("VIDEO_EXPORT_STATUS", "ExportDto.status",
                    List.of("REQUESTED", "UPLOADING", "READY", "COPYING", "STORED", "FAILED", "EXPIRED"),
                    List.of("STORED", "FAILED", "EXPIRED"), List.of(), "Poll GET /api/v1/video/exports/{id} until READY or FAILED."),
            new StatusSet("GEOFENCE_EVENT_TYPE", "GeofenceEventDto.eventType",
                    List.of("ENTER", "EXIT", "OVERSPEED", "OFFSET", "INCOMPLETE"), List.of(), List.of(), null),
            new StatusSet("MAINTENANCE_REMINDER_STATUS", "ReminderDto.status", List.of("OPEN", "NOTIFIED", "DONE", "CANCELLED"),
                    List.of("DONE", "CANCELLED"),
                    List.of(
                            new Transition(List.of(), "OPEN", "POST /api/v1/maintenance-reminders", null),
                            new Transition(List.of("OPEN", "NOTIFIED"), "OPEN", "PUT /api/v1/maintenance-reminders/{id}",
                                    "Edit resets to OPEN so the new due point is notified again."),
                            new Transition(List.of("OPEN", "NOTIFIED"), "DONE", "POST /api/v1/maintenance-reminders/{id}/complete",
                                    "Sets completedAt."),
                            new Transition(List.of("OPEN", "NOTIFIED"), "CANCELLED", "POST /api/v1/maintenance-reminders/{id}/cancel", null)),
                    "reminderType: INSURANCE, SERVICE, MILEAGE, SERVICE_EXPIRY. NOTIFIED is set by the reminder job (not active yet)."),
            new StatusSet("ALARM_RULE_HANDLING_MODE", "AlarmRuleDto.handlingMode",
                    List.of("HIDE", "DISPLAY_ONLY", "PROCESS", "HIGH_PRIORITY"), List.of(), List.of(),
                    "processMode (AUTO, MANUAL) only with PROCESS; autoOutcome only with AUTO. HIGH_PRIORITY alarms are closed "
                            + "through the 5-step flow (POST /api/v1/alerts/{id}/high-priority-steps). Rules are stored; "
                            + "applying them needs alarm ingestion (not active yet)."),
            new StatusSet("HIGH_PRIORITY_STEP", "StepsDto.steps[].stepNo", List.of("1", "2", "3", "4", "5"), List.of("5"),
                    List.of(new Transition(List.of("previous step"), "next step", "POST /api/v1/alerts/{id}/high-priority-steps",
                            "Steps in order only. Step 1 acknowledges a NEW alert; step 5 needs outcome and resolves the alert.")),
                    "Labels: GET /api/v1/alerts/{id}/high-priority-steps."),
            new StatusSet("REPORT_JOB_STATUS", "report_jobs.status", List.of("QUEUED", "RUNNING", "DONE", "FAILED"),
                    List.of("DONE", "FAILED"), List.of(),
                    "report types: PARKING, DRIVING, MILEAGE, MEDIA, ALARMS, TRIPS, IDLE; formats: CSV, XLSX, PDF."));

    private static final Conventions CONVENTIONS = new Conventions(
            "All instants are ISO-8601 UTC (e.g. 2026-10-29T08:00:00Z); send them with Z or an offset. "
                    + "Plain dates (leave, licence) and per-day buckets are UTC dates.",
            "from is inclusive, to is exclusive: [from, to). A missing to means now; a missing from uses the endpoint's "
                    + "default span. Each endpoint documents its maximum span (400 INVALID_VALUE when exceeded or when from >= to).",
            "pageNumber starts at 1, pageSize 1-100 (default 20). total is the number of matching records across all pages; "
                    + "data holds the requested page only.",
            "Vendor-backed reads carry DataSourceInfo in extend. When the vendor returns nothing, msg and extend.message "
                    + "are \"No data from vendor\"; when stored data is served instead, extend.source is LOCAL and stale is true.",
            "Errors use the same envelope: code = HTTP status, msg = readable text, extend = {errorCode, fieldErrors[], requestId}. "
                    + "requestId equals the X-Request-Id response header.",
            "Every record is scoped to the caller's tenant (from the token). Endpoints list their required permission; "
                    + "/api/v1/driver/** additionally requires driver.app and a user linked to a driver profile and returns only that driver's data.");

    private StatusCatalog() {
    }

    public static CatalogDto catalog() {
        return new CatalogDto(SETS, CONVENTIONS);
    }
}
