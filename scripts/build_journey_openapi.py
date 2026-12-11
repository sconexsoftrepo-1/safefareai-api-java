"""Builds docs/openapi-journey-dispatch.json: only the Journey & Dispatch, shift, notification and master trip
report operations of docs/openapi.json, every schema they reference, and the recorded responses of
docs/samples/*.json as examples (regenerate those with ApiSampleExportIntegrationTest).

    python scripts/build_journey_openapi.py
"""
import copy
import json
import os
import re

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
FULL = os.path.join(ROOT, "docs", "openapi.json")
SAMPLES = os.path.join(ROOT, "docs", "samples")
OUT = os.path.join(ROOT, "docs", "openapi-journey-dispatch.json")
MAX_ARRAY = 5  # long arrays (route points, lists) are cut in the embedded examples

# (path, method) -> tag. Order is the order of the output.
OPERATIONS = [
    ("/api/v1/dispatches", "post", "1 Dispatch (fleet users)"),
    ("/api/v1/dispatches", "get", "1 Dispatch (fleet users)"),
    ("/api/v1/dispatches/{id}", "get", "1 Dispatch (fleet users)"),
    ("/api/v1/dispatches/{id}", "put", "1 Dispatch (fleet users)"),
    ("/api/v1/dispatches/check", "post", "1 Dispatch (fleet users)"),
    ("/api/v1/dispatches/{id}/journey", "get", "2 Journey (fleet users)"),
    ("/api/v1/dispatches/{id}/journey/reconcile", "post", "2 Journey (fleet users)"),
    ("/api/v1/dispatches/trip-segments/review", "get", "2 Journey (fleet users)"),
    ("/api/v1/dispatches/{id}/trip-segments/{segmentId}/resolve", "post", "2 Journey (fleet users)"),
    ("/api/v1/dispatches/{id}/stops/{stopId}", "put", "2 Journey (fleet users)"),
    ("/api/v1/driver/assignment", "get", "3 Driver app"),
    ("/api/v1/driver/shifts/start", "post", "3 Driver app"),
    ("/api/v1/driver/shifts/current", "get", "3 Driver app"),
    ("/api/v1/driver/shifts/end", "post", "3 Driver app"),
    ("/api/v1/driver/dispatches", "get", "3 Driver app"),
    ("/api/v1/driver/dispatches/{id}", "get", "3 Driver app"),
    ("/api/v1/driver/dispatches/{id}/accept", "post", "3 Driver app"),
    ("/api/v1/driver/dispatches/{id}/decline", "post", "3 Driver app"),
    ("/api/v1/driver/dispatches/{id}/start", "post", "3 Driver app"),
    ("/api/v1/driver/dispatches/{id}/complete", "post", "3 Driver app"),
    ("/api/v1/driver/dispatches/{id}/arrival/not-yet", "post", "3 Driver app"),
    ("/api/v1/driver/dispatches/{id}/journey", "get", "3 Driver app"),
    ("/api/v1/driver/dispatches/{id}/stops/{stopId}", "put", "3 Driver app"),
    ("/api/v1/notifications", "get", "4 Notifications"),
    ("/api/v1/notifications/poll", "get", "4 Notifications"),
    ("/api/v1/notifications/unread-count", "get", "4 Notifications"),
    ("/api/v1/notifications/{id}/read", "post", "4 Notifications"),
    ("/api/v1/notifications/{id}/unread", "post", "4 Notifications"),
    ("/api/v1/notifications/read-all", "post", "4 Notifications"),
    ("/api/v1/me/push-tokens", "post", "4 Notifications"),
    ("/api/v1/reports/master-trips", "get", "5 Master trip reports"),
    ("/api/v1/reports/master-trips/{masterTripId}", "get", "5 Master trip reports"),
    ("/api/v1/reports/trips/{tripId}", "get", "5 Master trip reports"),
    ("/api/v1/reference/statuses", "get", "6 Reference"),
]

# (path, method, http status) -> [(example name, sample file)]
EXAMPLES = {
    ("/api/v1/dispatches", "post", "201"): [("created", "01-POST-dispatches")],
    ("/api/v1/dispatches", "get", "200"): [("byShift", "27-GET-dispatches-by-shift")],
    ("/api/v1/dispatches/{id}/journey", "get", "200"): [
        ("inProgressArrivalNotYet", "12-GET-dispatch-journey-in-progress"),
        ("partialSegmentLateStart", "30-GET-dispatch-journey-partial-active-at-start")],
    ("/api/v1/dispatches/{id}/journey/reconcile", "post", "200"): [("withReviewSegment", "21-POST-dispatch-journey-reconcile-review")],
    ("/api/v1/dispatches/trip-segments/review", "get", "200"): [("reviewQueue", "22-GET-dispatches-trip-segments-review")],
    ("/api/v1/dispatches/{id}/trip-segments/{segmentId}/resolve", "post", "200"): [("accepted", "23-POST-dispatch-trip-segment-resolve")],
    ("/api/v1/dispatches/{id}/stops/{stopId}", "put", "200"): [("adminCorrection", "24-PUT-dispatch-stop-classify-admin")],
    ("/api/v1/driver/assignment", "get", "200"): [("upcoming", "02-GET-driver-assignment-upcoming")],
    ("/api/v1/driver/shifts/start", "post", "201"): [
        ("normal", "05-POST-driver-shifts-start"),
        ("lateStartVehicleAlreadyMoving", "29-POST-driver-shifts-start-late-active-vendor-trip")],
    ("/api/v1/driver/shifts/current", "get", "200"): [("afterFirstTrip", "16-GET-driver-shifts-current")],
    ("/api/v1/driver/shifts/end", "post", "200"): [("ended", "26-POST-driver-shifts-end")],
    ("/api/v1/driver/shifts/end", "post", "409"): [("tripInProgress", "11-ERROR-409-end-shift-trip-in-progress")],
    ("/api/v1/driver/dispatches", "get", "200"): [("byShift", "28-GET-driver-dispatches-by-shift")],
    ("/api/v1/driver/dispatches/{id}", "get", "200"): [("arrivalDetected", "07-GET-driver-dispatch-arrival-detected")],
    ("/api/v1/driver/dispatches/{id}/accept", "post", "200"): [("accepted", "03-POST-driver-dispatch-accept")],
    ("/api/v1/driver/dispatches/{id}/start", "post", "200"): [("started", "06-POST-driver-dispatch-start")],
    ("/api/v1/driver/dispatches/{id}/start", "post", "409"): [("noShift", "04-ERROR-409-start-without-shift")],
    ("/api/v1/driver/dispatches/{id}/complete", "post", "200"): [
        ("afterDetectedArrival", "15-POST-driver-dispatch-complete"),
        ("withoutGps", "25-POST-driver-dispatch-complete-without-gps")],
    ("/api/v1/driver/dispatches/{id}/arrival/not-yet", "post", "200"): [("notYet", "09-POST-driver-arrival-not-yet")],
    ("/api/v1/driver/dispatches/{id}/arrival/not-yet", "post", "409"): [("noArrivalWaiting", "10-ERROR-409-not-yet-twice")],
    ("/api/v1/driver/dispatches/{id}/journey", "get", "200"): [("completed", "17-GET-driver-dispatch-journey-completed")],
    ("/api/v1/driver/dispatches/{id}/stops/{stopId}", "put", "200"): [("confirmed", "14-PUT-driver-dispatch-stop-classify")],
    ("/api/v1/driver/dispatches/{id}/stops/{stopId}", "put", "400"): [("categoryMissing", "13-ERROR-400-confirm-stop-without-category")],
    ("/api/v1/notifications", "get", "200"): [("dispatchNotifications", "08-GET-notifications-type-DISPATCH")],
    ("/api/v1/reports/master-trips", "get", "200"): [("list", "18-GET-reports-master-trips-list")],
    ("/api/v1/reports/master-trips/{masterTripId}", "get", "200"): [
        ("scenarioAllSections", "19-GET-reports-master-trip-detail"),
        ("realDispatch", "40-GET-reports-master-trip-detail-REAL")],
    ("/api/v1/reports/trips/{tripId}", "get", "200"): [("singleTrip", "20-GET-reports-trip-detail-single")],
    ("/api/v1/reference/statuses", "get", "200"): [("catalog", "31-GET-reference-statuses")],
}

REQUEST_EXAMPLE = {
    "driverId": 12, "deviceId": 34, "title": "Depot to HITEC City (morning run)",
    "fromAddress": "Gachibowli Bus Depot, Hyderabad", "toAddress": "HITEC City Campus, Madhapur",
    "reportingTime": "2026-12-01T08:45:00+05:30",
    "scheduledStart": "2026-12-01T09:00:00+05:30", "scheduledEnd": "2026-12-01T10:30:00+05:30",
    "pickupLat": 17.4401, "pickupLon": 78.3489, "pickupPlaceId": "ChIJx9Lr6tqTyzsRgo2f0Rhz5j0",
    "destinationLat": 17.4401, "destinationLon": 78.3789, "destinationPlaceId": "ChIJ3S-JXmeTyzsRVT5tkAVLwWE",
    "waypoints": [{"lat": 17.4401, "lon": 78.3630, "address": "Indira Nagar stop", "placeId": "ChIJk3e8rP6TyzsR3wqk0u6aS7Y"}],
    "routePolyline": "ye~iBqrr~MAoPCoUEiR", "estimatedDistanceM": 3200, "estimatedDurationS": 900,
    "destinationRadiusM": 200, "destinationDwellSeconds": 120,
    "routeNotes": "Pick up staff at Indira Nagar", "instructions": "Drive carefully near the school zone",
}

DESCRIPTION = """Journey & Dispatch Management, driver shifts, notifications and master trip reports only
(the full contract is docs/openapi.json). Examples are real responses recorded from the running code
(docs/samples), shortened where an array has more than 5 items.

**Times.** Every instant in a response is ISO-8601 with the fleet zone's offset (default Asia/Kolkata),
e.g. `2026-11-30T09:15:00+05:30`. It is the same instant as the UTC value, so any ISO parser reads it
correctly. Requests may send `Z` or any offset. Plain dates (leave, licence) and "today" defaults are UTC dates.

**Envelope.** `{code, msg, data, total, extend}`; `total` only on lists. Errors: `extend` is
`{errorCode, fieldErrors[], requestId}`. 400 validation, 403 permission, 404 not found, 409 state not allowed.

**Paging.** `pageNumber` from 1, `pageSize` 1-100 (default 20). The journey detail is not paged.

**Status values and transitions.** Each status field lists its values; transitions are in
`GET /api/v1/reference/statuses` (DISPATCH_STATUS, ARRIVAL_STATUS, TRIP_SEGMENT_STATUS, DISPATCH_STOP_STATUS).
"""


def shorten(node):
    if isinstance(node, list):
        items = [shorten(x) for x in node[:MAX_ARRAY]]
        return items
    if isinstance(node, dict):
        return {k: shorten(v) for k, v in node.items()}
    return node


def refs(node, found):
    if isinstance(node, dict):
        for k, v in node.items():
            if k == "$ref" and isinstance(v, str):
                found.add(v.rsplit("/", 1)[-1])
            else:
                refs(v, found)
    elif isinstance(node, list):
        for x in node:
            refs(x, found)


def main():
    full = json.load(open(FULL, encoding="utf-8"))
    paths = {}
    for path, method, tag in OPERATIONS:
        op = copy.deepcopy(full["paths"][path][method])
        op["tags"] = [tag]
        responses = op.get("responses", {})
        # springdoc documents ResponseEntity.status(201) endpoints as 200; the API answers 201
        if any(k == (path, method, "201") for k in EXAMPLES) and "201" not in responses and "200" in responses:
            created = responses.pop("200")
            created["description"] = "Created"
            op["responses"] = {"201": created, **responses}
        for code, response in op.get("responses", {}).items():
            names = EXAMPLES.get((path, method, code))
            if not names:
                continue
            for content in response.get("content", {}).values():
                content["examples"] = {}
                for name, sample in names:
                    file = os.path.join(SAMPLES, sample + ".json")
                    if os.path.exists(file):
                        content["examples"][name] = {"summary": sample,
                                                     "value": shorten(json.load(open(file, encoding="utf-8")))}
        if (path, method) == ("/api/v1/dispatches", "post"):
            for content in op["requestBody"]["content"].values():
                content["example"] = REQUEST_EXAMPLE
        paths.setdefault(path, {})[method] = op
        missing = [k for k in EXAMPLES if k[0] == path and k[1] == method and k[2] not in op.get("responses", {})]
        if missing:
            raise SystemExit("Response code not in contract: %s" % missing)

    schemas = full["components"]["schemas"]
    needed = set()
    refs(paths, needed)
    while True:
        more = set()
        for name in needed:
            refs(schemas[name], more)
        if more <= needed:
            break
        needed |= more
    out = {
        "openapi": full["openapi"],
        "info": {"title": "Safe-Fare Fleet BFF - Journey & Dispatch changes", "version": "2026-11-30",
                 "description": DESCRIPTION},
        "servers": full.get("servers", []),
        "security": full.get("security", []),
        "tags": [{"name": t} for t in dict.fromkeys(tag for _, _, tag in OPERATIONS)],
        "paths": paths,
        "components": {"schemas": {k: schemas[k] for k in sorted(needed)},
                       "securitySchemes": full["components"].get("securitySchemes", {})},
    }
    text = json.dumps(out, indent=2, ensure_ascii=False)
    if re.search(r"/api/v1/(alarms|devices|vehicles|users|roles)\b", json.dumps(out["paths"].keys().__repr__())):
        raise SystemExit("unexpected path")
    open(OUT, "w", encoding="utf-8").write(text)
    print("%s: %d operations, %d schemas, %d KB" % (OUT, len(OPERATIONS), len(needed), len(text) // 1024))


if __name__ == "__main__":
    main()
