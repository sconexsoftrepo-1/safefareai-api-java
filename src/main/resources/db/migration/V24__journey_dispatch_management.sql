/*
  Journey and dispatch management: a driver shift holds many dispatches, each dispatch is one From-To journey made
  of the vendor trips (dbo.trips) driven during it, with the stops between them and a destination arrival the driver
  confirms. Additive only: nullable columns on dbo.dispatches and two new tables. No existing column, constraint or
  row is changed, and dbo.trips rows are never modified by the association.

  dbo.dispatches
    shift_id                     driver shift the dispatch was started in
    origin_place_id              Google Place ID of the pickup (From) address
    destination_place_id         Google Place ID of the destination (To) address
    waypoints                    JSON array of intermediate waypoints: [{lat, lon, address, placeId}]
    route_polyline               planned route as an encoded polyline
    estimated_distance_m         planned route distance
    estimated_duration_s         planned route duration
    destination_dwell_s          seconds inside the destination zone before an arrival is detected (NULL = default)
    arrival_status               NULL (not detected) / DETECTED / NOT_YET / CONFIRMED
    arrival_detected_at          GPS time the vehicle entered the destination zone for the detected arrival
    arrival_notified_at          when the driver was asked to confirm the arrival
    arrival_responded_at         when the driver answered (Not Yet, or Complete after a detected arrival)

  dbo.dispatch_trip_segments     one row per vendor trip associated with a dispatch. A trip may belong to two
                                 dispatches (it ran across the end of one and the start of the next); coverage_start /
                                 coverage_end is the part inside this dispatch. trip_start_time / trip_end_time copy
                                 the vendor trip times at the last association; the trip row itself is untouched.
    status                       LINKED (whole trip inside) / PARTIAL (trip started before or ran past the dispatch)
                                 / REVIEW (ambiguous: overlaps another dispatch of the vehicle) / REJECTED (by a user)
    match_type                   TIME_OVERLAP / ACTIVE_AT_START (trip already running when the driver started)
    counted_distance_km          distance counted for the dispatch; NULL when the part inside could not be isolated
    resolved_by / resolved_at    a user decided a REVIEW segment; the background job then keeps that status

  dbo.dispatch_stops             intervals between consecutive associated trips. kind STOP = the vehicle stayed in one
                                 place; TRACKING_GAP = no GPS evidence, or it moved without a recorded trip. status
                                 DETECTED until the driver or a user confirms (with a category) or rejects it;
                                 OBSOLETE when a confirmed interval no longer exists after late trip data.
*/

ALTER TABLE dbo.dispatches ADD
    shift_id               bigint        NULL,
    origin_place_id        varchar(300)  NULL,
    destination_place_id   varchar(300)  NULL,
    waypoints              nvarchar(max) NULL,
    route_polyline         nvarchar(max) NULL,
    estimated_distance_m   int           NULL,
    estimated_duration_s   int           NULL,
    destination_dwell_s    int           NULL,
    arrival_status         varchar(10)   NULL,
    arrival_detected_at    datetime2(3)  NULL,
    arrival_notified_at    datetime2(3)  NULL,
    arrival_responded_at   datetime2(3)  NULL;
GO

ALTER TABLE dbo.dispatches ADD
    CONSTRAINT fk_dispatches_shift FOREIGN KEY (shift_id) REFERENCES dbo.driver_shifts (id),
    CONSTRAINT ck_dispatches_arrival_status CHECK (arrival_status IS NULL
        OR arrival_status IN ('DETECTED','NOT_YET','CONFIRMED')),
    CONSTRAINT ck_dispatches_dest_dwell CHECK (destination_dwell_s IS NULL OR destination_dwell_s BETWEEN 10 AND 3600),
    CONSTRAINT ck_dispatches_est_distance CHECK (estimated_distance_m IS NULL OR estimated_distance_m >= 0),
    CONSTRAINT ck_dispatches_est_duration CHECK (estimated_duration_s IS NULL OR estimated_duration_s >= 0);
GO

CREATE INDEX ix_dispatches_shift ON dbo.dispatches (shift_id) WHERE shift_id IS NOT NULL;
GO

CREATE TABLE dbo.dispatch_trip_segments (
    id                   bigint IDENTITY(1,1) CONSTRAINT pk_dispatch_trip_segments PRIMARY KEY,
    tenant_id            bigint        NOT NULL,
    dispatch_id          bigint        NOT NULL,
    trip_id              bigint        NOT NULL,
    device_id            bigint        NOT NULL,
    status               varchar(10)   NOT NULL,
    match_type           varchar(20)   NOT NULL,
    is_partial           bit           NOT NULL DEFAULT 0,
    trip_start_time      datetime2(3)  NOT NULL,
    trip_end_time        datetime2(3)  NULL,
    coverage_start       datetime2(3)  NOT NULL,
    coverage_end         datetime2(3)  NULL,
    counted_distance_km  numeric(10,3) NULL,
    counted_seconds      int           NULL,
    distance_isolated    bit           NOT NULL DEFAULT 1,
    review_reason        nvarchar(300) NULL,
    resolved_by          bigint        NULL,
    resolved_at          datetime2(3)  NULL,
    resolution_note      nvarchar(500) NULL,
    created_at           datetime2(3)  NOT NULL DEFAULT SYSUTCDATETIME(),
    updated_at           datetime2(3)  NOT NULL DEFAULT SYSUTCDATETIME(),
    CONSTRAINT fk_dts_dispatch FOREIGN KEY (tenant_id, dispatch_id) REFERENCES dbo.dispatches (tenant_id, id),
    CONSTRAINT fk_dts_device FOREIGN KEY (tenant_id, device_id) REFERENCES dbo.devices (tenant_id, id),
    CONSTRAINT fk_dts_trip FOREIGN KEY (trip_id) REFERENCES dbo.trips (id) ON DELETE CASCADE,
    CONSTRAINT uq_dts_dispatch_trip UNIQUE (dispatch_id, trip_id),
    CONSTRAINT ck_dts_status CHECK (status IN ('LINKED','PARTIAL','REVIEW','REJECTED')),
    CONSTRAINT ck_dts_match CHECK (match_type IN ('TIME_OVERLAP','ACTIVE_AT_START')),
    CONSTRAINT ck_dts_coverage CHECK (coverage_end IS NULL OR coverage_end >= coverage_start),
    CONSTRAINT ck_dts_trip_range CHECK (trip_end_time IS NULL OR trip_end_time >= trip_start_time)
);
GO
CREATE INDEX ix_dts_trip ON dbo.dispatch_trip_segments (trip_id);
GO
CREATE INDEX ix_dts_review ON dbo.dispatch_trip_segments (tenant_id, created_at DESC) WHERE status = 'REVIEW';
GO

CREATE TABLE dbo.dispatch_stops (
    id                  bigint IDENTITY(1,1) CONSTRAINT pk_dispatch_stops PRIMARY KEY,
    tenant_id           bigint        NOT NULL,
    dispatch_id         bigint        NOT NULL,
    device_id           bigint        NOT NULL,
    prev_trip_id        bigint        NOT NULL,
    next_trip_id        bigint        NULL,
    start_time          datetime2(3)  NOT NULL,
    end_time            datetime2(3)  NOT NULL,
    duration_seconds    int           NOT NULL,
    lat                 float         NULL,
    lon                 float         NULL,
    location_source     varchar(10)   NULL,
    kind                varchar(15)   NOT NULL,
    status              varchar(10)   NOT NULL DEFAULT 'DETECTED',
    category            varchar(10)   NULL,
    position_count      int           NOT NULL DEFAULT 0,
    max_gap_seconds     int           NULL,
    engine_off_seconds  int           NULL,
    drift_m             int           NULL,
    note                nvarchar(500) NULL,
    classified_by       bigint        NULL,
    classified_at       datetime2(3)  NULL,
    created_at          datetime2(3)  NOT NULL DEFAULT SYSUTCDATETIME(),
    updated_at          datetime2(3)  NOT NULL DEFAULT SYSUTCDATETIME(),
    CONSTRAINT fk_dstops_dispatch FOREIGN KEY (tenant_id, dispatch_id) REFERENCES dbo.dispatches (tenant_id, id),
    CONSTRAINT fk_dstops_device FOREIGN KEY (tenant_id, device_id) REFERENCES dbo.devices (tenant_id, id),
    CONSTRAINT uq_dstops_prev_trip UNIQUE (dispatch_id, prev_trip_id),
    CONSTRAINT ck_dstops_range CHECK (end_time >= start_time),
    CONSTRAINT ck_dstops_kind CHECK (kind IN ('STOP','TRACKING_GAP')),
    CONSTRAINT ck_dstops_status CHECK (status IN ('DETECTED','CONFIRMED','REJECTED','OBSOLETE')),
    CONSTRAINT ck_dstops_category CHECK (category IS NULL OR category IN ('FOOD','FUEL','REST','OTHER')),
    CONSTRAINT ck_dstops_location_source CHECK (location_source IS NULL OR location_source IN ('GPS','TRIP_END')),
    CONSTRAINT ck_dstops_point CHECK ((lat IS NULL AND lon IS NULL) OR (lat BETWEEN -90 AND 90 AND lon BETWEEN -180 AND 180))
);
GO
CREATE INDEX ix_dstops_dispatch_time ON dbo.dispatch_stops (dispatch_id, start_time);
GO
