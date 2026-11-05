package com.safefare.fleet.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceGroup;
import com.safefare.fleet.asset.DeviceGroupRepository;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.reference.AlarmType;
import com.safefare.fleet.reference.AlarmTypeRepository;
import com.safefare.fleet.user.User;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** Fixtures for the operations features (drivers, dispatches, alerts, dashboard). Data is inserted locally only. */
public abstract class OperationsTestBase extends IntegrationTestBase {

    @Autowired
    protected DeviceGroupRepository groups;
    @Autowired
    protected DeviceRepository devices;
    @Autowired
    protected AlarmTypeRepository alarmTypes;

    private DeviceGroup group;
    private int terminalSeq = 0;

    protected Device device(Session s, String name) {
        if (group == null || !group.getTenantId().equals(s.tenantId())) {
            group = groups.save(new DeviceGroup(s.tenantId(), null, "IT Ops Group"));
        }
        String terminal = String.format("1390000%04d", ++terminalSeq);
        Device d = devices.save(new Device(s.tenantId(), group.getId(), terminal, name, (short) 1));
        entityManager.flush();
        return d;
    }

    protected void alarmType(int id, String label, short category, short severity) {
        AlarmType t = new AlarmType(id);
        t.setCode("IT_" + id);
        t.setLabel(label);
        t.setCategory(category);
        t.setDefaultSeverity(severity);
        alarmTypes.save(t);
        entityManager.flush();
    }

    protected long alarm(Session s, long deviceId, int typeId, Instant time, int severity) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.alarms (tenant_id, device_id, alarm_type_id, vendor_alarm_id, alarm_time, severity, media_status)
                OUTPUT inserted.id VALUES (?, ?, ?, ?, ?, ?, 'PENDING')
                """, Long.class, s.tenantId(), deviceId, typeId, "IT" + System.nanoTime(), ts(time), severity);
    }

    protected void alarmMedia(Session s, long alarmId, Instant alarmTime, String type, String url) {
        jdbc.update("INSERT INTO dbo.alarm_media (tenant_id, alarm_id, alarm_time, media_type, vendor_url) VALUES (?, ?, ?, ?, ?)",
                s.tenantId(), alarmId, ts(alarmTime), type, url);
    }

    /** status: 0 offline, 1 driving, 2 parked, 3 never online, 4 expired, 5 idling. */
    protected void latest(Session s, long deviceId, int status, Integer battery, Instant receivedAt) {
        jdbc.update("""
                INSERT INTO dbo.device_latest_state (device_id, tenant_id, device_time, received_at, lat, lon, speed_kmh,
                                                     status_code, battery_pct)
                VALUES (?, ?, ?, ?, 17.385, 78.4867, 42, ?, ?)
                """, deviceId, s.tenantId(), ts(receivedAt), ts(receivedAt), status, battery);
    }

    protected long trip(Session s, long deviceId, Long driverId, Instant start, Instant end, double km) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.trips (tenant_id, device_id, driver_id, start_time, end_time, distance_km, driving_seconds,
                                       idle_seconds, max_speed_kmh, stop_count)
                OUTPUT inserted.id VALUES (?, ?, ?, ?, ?, ?, 1800, 120, 80, 1)
                """, Long.class, s.tenantId(), deviceId, driverId, ts(start), end == null ? null : ts(end), km);
    }

    protected void position(Session s, long deviceId, Instant time, double lat, double lon) {
        jdbc.update("INSERT INTO dbo.device_positions (tenant_id, device_id, device_time, lat, lon, speed_kmh) VALUES (?, ?, ?, ?, ?, 50)",
                s.tenantId(), deviceId, ts(time), lat, lon);
    }

    /** A driver profile created through the API; userId links a sign-in user (driver app). */
    protected long driver(Session owner, String name, Long userId, LocalDate licenceExpires) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("name", name);
        body.put("userId", userId);
        body.put("licenceNo", "DL-" + name.replace(' ', '-'));
        body.put("licenceExpiresOn", licenceExpires == null ? null : licenceExpires.toString());
        body.put("phone", "+91 90000 0000" + (name.length() % 10));
        return body(send(post("/api/v1/drivers"), owner.token(), body)).at("/data/id").asLong();
    }

    /** A DRIVER-role user in the owner's tenant, signed in. */
    protected Session driverUser(Session owner, String local) throws Exception {
        User u = user(owner.tenant(), "DRIVER", local + "@" + owner.tenant().getCode().toLowerCase() + ".test");
        entityManager.flush();
        return new Session(owner.tenant(), u, login(owner.tenant(), u.getEmail()));
    }

    protected ResultActions send(MockHttpServletRequestBuilder request, String token, Object body) throws Exception {
        request.header("Authorization", "Bearer " + token);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        return mvc.perform(request);
    }

    protected ResultActions getAs(String token, String url, String... params) throws Exception {
        MockHttpServletRequestBuilder r = get(url);
        for (int i = 0; i + 1 < params.length; i += 2) {
            r.param(params[i], params[i + 1]);
        }
        return send(r, token, null);
    }

    protected ResultActions postAs(String token, String url, Object body) throws Exception {
        return send(post(url), token, body);
    }

    protected ResultActions putAs(String token, String url, Object body) throws Exception {
        return send(put(url), token, body);
    }

    protected ResultActions patchAs(String token, String url, Object body) throws Exception {
        return send(patch(url), token, body);
    }

    protected JsonNode data(ResultActions result) throws Exception {
        return body(result).path("data");
    }

    protected static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS);
    }

    /** UTC midnight {@code days} from today. */
    protected static Instant day(int days) {
        return LocalDate.now(ZoneOffset.UTC).plusDays(days).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    protected static Timestamp ts(Instant i) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(i, ZoneOffset.UTC));
    }

    protected static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }
}
