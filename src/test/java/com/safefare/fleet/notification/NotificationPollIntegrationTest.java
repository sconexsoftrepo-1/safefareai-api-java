package com.safefare.fleet.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.alarm.AlarmService;
import com.safefare.fleet.alarm.AlarmService.AlarmQuery;
import com.safefare.fleet.alarm.AlarmService.Kind;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceGroup;
import com.safefare.fleet.asset.DeviceGroupRepository;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.reference.AlarmType;
import com.safefare.fleet.reference.AlarmTypeRepository;
import com.safefare.fleet.support.RbacTestSupport;
import com.safefare.fleet.user.User;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static com.safefare.fleet.support.VendorFixtures.adas;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** New vendor alarms reach ADMIN and FLEET OWNER through the notification panel poll. */
class NotificationPollIntegrationTest extends RbacTestSupport {

    private static final int ADAS_TYPE = 990207;
    private static final int ROUTINE_TYPE = 990017;
    private static final String TERMINAL = "13600000003";
    private static final DateTimeFormatter VENDOR_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    @Autowired
    private DeviceGroupRepository groups;
    @Autowired
    private DeviceRepository devices;
    @Autowired
    private AlarmTypeRepository alarmTypes;
    @Autowired
    private AlarmService alarms;

    private Session admin;
    private String ownerToken;
    private User operator;
    private Device device;

    @BeforeEach
    void setUp() throws Exception {
        admin = session("ADMIN");
        String domain = admin.tenant().getCode().toLowerCase() + ".test";
        User owner = userWithoutGrants(admin.tenant(), "FLEET OWNER", "owner@" + domain);
        operator = userWithoutGrants(admin.tenant(), "OPERATOR", "operator@" + domain);
        ownerToken = login(admin.tenant(), owner.getEmail());
        DeviceGroup group = groups.save(new DeviceGroup(admin.tenantId(), 501L, "IT Group"));
        Device linked = new Device(admin.tenantId(), group.getId(), TERMINAL, "AP29Z0001", (short) 1);
        linked.setVendorVehicleId(96L);
        device = devices.save(linked);
        type(ADAS_TYPE, "IT_PC", "Pedestrian Collision", (short) 2, (short) 2);
        type(ROUTINE_TYPE, "IT_STORAGE", "IT Storage Failure", AlarmType.CATEGORY_GENERAL, (short) 3);
    }

    @Test
    void aNewAiAlarmNotifiesAdminAndFleetOwnerOnce() throws Exception {
        String time = minutesAgo(1);
        stubAi(adas("1717013641667051520", TERMINAL, ADAS_TYPE, time));

        pollVendor(Kind.AI);
        pollVendor(Kind.AI); // the look-back window reads the same alarm again

        JsonNode tab = poll(admin.token()).at("/data/aiEvents");
        assertThat(tab.at("/type").asText()).isEqualTo("AI_EVENT");
        assertThat(tab.at("/unread").asLong()).isEqualTo(1);
        JsonNode item = tab.at("/items/0");
        assertThat(item.at("/title").asText()).startsWith("AP29Z0001:");
        assertThat(item.at("/read").asBoolean()).isFalse();
        assertThat(item.at("/severity").asInt()).isEqualTo(2);
        assertThat(item.at("/severityName").asText()).isEqualTo("MODERATE");
        assertThat(tab.at("/unreadBySeverity/MODERATE").asLong()).isEqualTo(1);
        assertThat(tab.at("/unreadBySeverity/CRITICAL").asLong()).isZero();
        assertThat(item.at("/refType").asText()).isEqualTo("ALARM");
        assertThat(item.at("/details/vendorAlarmTime").asText()).isEqualTo(time);
        assertThat(item.at("/details/alarmId").asText()).isEqualTo(item.at("/refId").asText());
        assertThat(poll(admin.token()).at("/data/alarm/unread").asLong()).isZero();

        assertThat(poll(ownerToken).at("/data/aiEvents/unread").asLong()).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.notifications WHERE user_id = ?", operator.getId())).isZero();
    }

    @Test
    void aNewRoutineAlarmGoesToTheAlarmTab() throws Exception {
        stubRoutine(minutesAgo(1));

        pollVendor(Kind.ROUTINE);

        JsonNode data = poll(admin.token()).at("/data");
        assertThat(data.at("/unreadTotal").asLong()).isEqualTo(1);
        assertThat(data.at("/aiEvents/unread").asLong()).isZero();
        assertThat(data.at("/alarm/unread").asLong()).isEqualTo(1);
        assertThat(data.at("/alarm/items/0/title").asText()).isEqualTo("AP29Z0001:IT Storage Failure");
        assertThat(data.at("/unreadBySeverity/GENERAL").asLong()).isEqualTo(1);
        assertThat(data.at("/alarm/unreadBySeverity/GENERAL").asLong()).isEqualTo(1);
        assertThat(data.at("/aiEvents/unreadBySeverity/GENERAL").asLong()).isZero();
    }

    @Test
    void severityOneIsNamedCriticalOnTheAlarmAndItsNotification() throws Exception {
        type(ADAS_TYPE, "IT_PC", "Pedestrian Collision", (short) 2, (short) 1);
        stubAi(adas("1717013641667051526", TERMINAL, ADAS_TYPE, minutesAgo(1)));

        AlarmService.AlarmDto alarm = pollVendor(Kind.AI).get(0);

        assertThat(alarm.severity()).isEqualTo((short) 1);
        assertThat(alarm.severityName()).isEqualTo("CRITICAL");
        JsonNode data = poll(admin.token()).at("/data");
        assertThat(data.at("/aiEvents/items/0/severityName").asText()).isEqualTo("CRITICAL");
        assertThat(data.at("/unreadBySeverity/CRITICAL").asLong()).isEqualTo(1);
        get_("/api/v1/notifications?type=AI_EVENT", admin.token()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].severityName").value("CRITICAL"));
    }

    @Test
    void anAlarmOlderThanTheMaxAgeIsStoredWithoutANotification() throws Exception {
        stubAi(adas("1717013641667051521", TERMINAL, ADAS_TYPE, minutesAgo(31)));

        pollVendor(Kind.AI);

        assertThat(count("SELECT COUNT(*) FROM dbo.alarms WHERE tenant_id = ?", admin.tenantId())).isEqualTo(1);
        assertThat(poll(admin.token()).at("/data/unreadTotal").asLong()).isZero();
    }

    @Test
    void tabsListNewestFirstUpToTheLimit() throws Exception {
        stubAi(adas("1717013641667051522", TERMINAL, ADAS_TYPE, minutesAgo(1)),
                adas("1717013641667051523", TERMINAL, ADAS_TYPE, minutesAgo(3)),
                adas("1717013641667051524", TERMINAL, ADAS_TYPE, minutesAgo(2)));

        pollVendor(Kind.AI);

        JsonNode tab = body(get_("/api/v1/notifications/poll?limit=2", admin.token()).andExpect(status().isOk()))
                .at("/data/aiEvents");
        assertThat(tab.at("/unread").asLong()).isEqualTo(3);
        assertThat(tab.at("/items")).hasSize(2);
        assertThat(tab.at("/items/0/details/alarmTime").asText())
                .isGreaterThan(tab.at("/items/1/details/alarmTime").asText());
    }

    @Test
    void readAllOfATabLeavesTheOtherTabUnread() throws Exception {
        stubAi(adas("1717013641667051525", TERMINAL, ADAS_TYPE, minutesAgo(1)));
        stubRoutine(minutesAgo(1));
        pollVendor(Kind.AI);
        pollVendor(Kind.ROUTINE);

        call("POST", "/api/v1/notifications/read-all?type=AI_EVENT", admin.token(), null, null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.updated").value(1));

        JsonNode data = poll(admin.token()).at("/data");
        assertThat(data.at("/aiEvents/unread").asLong()).isZero();
        assertThat(data.at("/aiEvents/items")).isEmpty();
        assertThat(data.at("/alarm/unread").asLong()).isEqualTo(1);
        assertThat(poll(ownerToken).at("/data/aiEvents/unread").asLong()).isEqualTo(1); // per user
    }

    @Test
    void theLimitIsValidated() throws Exception {
        get_("/api/v1/notifications/poll?limit=51", admin.token()).andExpect(status().isBadRequest());
    }

    private JsonNode poll(String token) throws Exception {
        return body(get_("/api/v1/notifications/poll", token).andExpect(status().isOk()));
    }

    /** What VendorPoller does for each alarm kind. */
    private List<AlarmService.AlarmDto> pollVendor(Kind kind) {
        Instant to = Instant.now();
        return alarms.search(admin.tenantId(), new AlarmQuery(kind, to.minus(Duration.ofHours(1)), to, null,
                List.of(device.getId()), 1, 100)).data().getContent();
    }

    private void stubAi(VendorDtos.AdasAlarm... data) {
        doReturn(VendorResult.success(List.of(data), (long) data.length))
                .when(vendor).post(eq(admin.tenantId()), eq("/alarm/recentlyAdasList"), any(), any());
    }

    private void stubRoutine(String time) {
        doReturn(VendorResult.success(List.of(new VendorDtos.RoutineAlarm("AP29Z0001", TERMINAL, "Test11", "IT Storage Failure",
                time, "-", "60.0", "30.0", "0.0", "111.409216,43.189065", "-")), 1L))
                .when(vendor).post(eq(admin.tenantId()), eq("/alarm/getAlarmInfo"), any(), any());
    }

    private void type(int id, String code, String label, short category, short severity) {
        AlarmType t = new AlarmType(id);
        t.setCode(code);
        t.setLabel(label);
        t.setCategory(category);
        t.setDefaultSeverity(severity);
        alarmTypes.save(t);
    }

    private static String minutesAgo(int minutes) {
        return VENDOR_TIME.format(Instant.now().minus(Duration.ofMinutes(minutes)));
    }
}
