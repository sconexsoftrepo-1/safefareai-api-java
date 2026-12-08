package com.safefare.fleet.vendor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.command.CommandService;
import com.safefare.fleet.command.CommandType;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.geofence.GeofenceService;
import com.safefare.fleet.report.ReportService;
import com.safefare.fleet.video.VideoService;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Parsing and validation of the vendor 4.x-10.x payloads, based on the API_EN.pdf examples. */
class VendorParsingTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final VendorTimes utc = new VendorTimes(ZoneOffset.UTC);

    @Test
    void parsesCompactRecordingTimes() {
        assertThat(utc.parse("20231017235000")).isEqualTo(Instant.parse("2023-10-17T23:50:00Z"));
        assertThat(utc.parse("2023101723500")).isNull();
    }

    @Test
    void parsesRecordingListExample() throws Exception {
        VendorDtos.RecordList list = mapper.readValue("""
                {"listFile":[{"deviceId":"13600000003","channel":1,"begintime":"20231017235000",
                 "endtime":"20231017235959","datatype":0,"codetype":1,"fireSize":1}]}""", VendorDtos.RecordList.class);
        assertThat(list.listFile()).singleElement().satisfies(f -> {
            assertThat(f.channel()).isEqualTo(1);
            assertThat(f.fireSize()).isEqualTo(1.0);
        });
    }

    @Test
    void parkingReportAcceptsBothDocumentedDurationNames() throws Exception {
        VendorDtos.ActivityPeriod a = mapper.readValue("{\"deviceId\":\"1\",\"drivingTime\":\"0s\"}", VendorDtos.ActivityPeriod.class);
        VendorDtos.ActivityPeriod b = mapper.readValue("{\"deviceId\":\"1\",\"parkingTime\":\"5m\"}", VendorDtos.ActivityPeriod.class);
        assertThat(a.duration()).isEqualTo("0s");
        assertThat(b.duration()).isEqualTo("5m");
    }

    @Test
    void parsesVendorDurations() throws Exception {
        Method seconds = ReportService.class.getDeclaredMethod("seconds", String.class);
        seconds.setAccessible(true);
        assertThat(seconds.invoke(null, "0s")).isEqualTo(0);
        assertThat(seconds.invoke(null, "1h 2m 3s")).isEqualTo(3723);
        assertThat(seconds.invoke(null, "2d3h")).isEqualTo(183600);
        assertThat(seconds.invoke(null, "10 min")).isEqualTo(600);
        assertThat(seconds.invoke(null, "-")).isNull();
        assertThat(seconds.invoke(null, "abc 5s")).isNull();
    }

    @Test
    void parsesRecordingCalendar() throws Exception {
        Method days = VideoService.class.getDeclaredMethod("days", String.class);
        days.setAccessible(true);
        assertThat(days.invoke(null, "4,20,21,24,25,26")).isEqualTo(List.of(4, 20, 21, 24, 25, 26));
        assertThat(days.invoke(null, "")).isEqualTo(List.of());
        assertThat(days.invoke(null, "32,x,3")).isEqualTo(List.of(3));
    }

    @Test
    void mapsFenceColoursAndRules() throws Exception {
        Method color = GeofenceService.class.getDeclaredMethod("color", String.class);
        color.setAccessible(true);
        Method rules = GeofenceService.class.getDeclaredMethod("rules", String.class);
        rules.setAccessible(true);
        assertThat(color.invoke(null, "#1E90FF")).isEqualTo("#1e90ff");
        assertThat(color.invoke(null, "3")).isEqualTo("#F44336");
        assertThat(color.invoke(null, "red")).isNull();
        assertThat(rules.invoke(null, "3,14")).isEqualTo(List.of(3, 14));
        assertThat(rules.invoke(null, " 1, 2 ,x")).isEqualTo(List.of(1, 2));
    }

    @Test
    void parsesFenceDetailExample() throws Exception {
        VendorDtos.Path p = mapper.readValue("""
                {"pathId":470,"pathName":"123","global":1,"pathType":0,"ruleType":"3,14","userId":1,"param":0,
                 "maxSpeed":1,"text":null,"paramText":{"inSpeedLimit":"61","timeRange":"15:39:54-16:39:54"},
                 "color":"#1e90ff","areaType":1,
                 "pointList":[{"pathId":470,"pointId":1,"oriLon":126.539695,"oriLat":42.186519}],
                 "selectType":1,"selectIds":"31716,297",
                 "issued":[{"text":"2222","ruleType":3,"displayUsage":8,"playCount":2,"voiceId":null}]}""",
                VendorDtos.Path.class);
        assertThat(p.pathId()).isEqualTo(470L);
        assertThat(p.paramText().inSpeedLimit()).isEqualTo("61");
        assertThat(p.issued()).singleElement().satisfies(b -> assertThat(b.displayUsage()).isEqualTo(8));
    }

    // ---- 8.x ---------------------------------------------------------------------------------------

    @Test
    void validatesCommandParameters() throws Exception {
        Method validate = CommandService.class.getDeclaredMethod("validate", CommandType.class, Map.class);
        validate.setAccessible(true);
        assertThat(validate.invoke(null, CommandType.OVERSPEED, Map.of("text", "80,10"))).isEqualTo(Map.of("text", "80,10"));
        assertThat(validate.invoke(null, CommandType.WAKE_UP, null)).isEqualTo(Map.of());
        assertThat(validate.invoke(null, CommandType.ADAS_PARAMS, Map.of("adasParam", Map.of("volume", 6))))
                .isEqualTo(Map.of("adasParam", Map.of("volume", 6)));

        assertRejected(validate, CommandType.OVERSPEED, Map.of("text", "fast"));
        assertRejected(validate, CommandType.OVERSPEED, Map.of());
        assertRejected(validate, CommandType.OIL_ELECTRIC, Map.of("oilSetType", "4"));
        assertRejected(validate, CommandType.TEXT_MESSAGE, Map.of("text", "hi", "terminalNo", "123"));
        assertRejected(validate, CommandType.TEXT_MESSAGE, Map.of("text", Map.of("nested", 1)));
        assertRejected(validate, CommandType.PASSTHROUGH, Map.of("passThroughType", "1", "content", "zz"));
    }

    @Test
    void criticalCommandsAreTheOnesThatActOnTheVehicle() {
        assertThat(java.util.Arrays.stream(CommandType.values()).filter(CommandType::critical).toList())
                .containsExactlyInAnyOrder(CommandType.MILEAGE_RESET, CommandType.OIL_ELECTRIC, CommandType.OUTPUT_CONTROL,
                        CommandType.LISTEN_IN, CommandType.REMOTE_OPERATE, CommandType.PASSTHROUGH);
    }

    // Outcome strings are "Outcome[status=..., commandNo=..., failReason=...]".

    @Test
    void interpretsSuccessAndFailLists() throws Exception {
        JsonNode data = mapper.readTree("""
                {"successList":[{"terminalNo":"15924332470","commandNo":"5fa9"},"15929853720"],
                 "failList":[{"terminalNo":"23658452122","failMsg":"vehicle.not.permission"}]}""");
        Map<String, ?> outcomes = outcomes(CommandType.TEXT_MESSAGE, data,
                "15924332470", "15929853720", "23658452122", "99999999999");
        assertThat(outcomes.get("15924332470").toString()).contains("status=SENT", "commandNo=5fa9");
        // A bare terminal number was accepted but carries no commandNo: untrackable, not a confirmed failure.
        assertThat(outcomes.get("15929853720").toString()).contains("status=TIMEOUT", "commandNo=null", "cannot be tracked");
        assertThat(outcomes.get("23658452122").toString()).contains("status=FAILED", "vehicle.not.permission");
        assertThat(outcomes.get("99999999999").toString()).contains("status=FAILED", "Not reported");
    }

    @Test
    void propertiesQueryReturnsOneCommandNo() throws Exception {
        Map<String, ?> outcomes = outcomes(CommandType.PROPERTIES_QUERY,
                mapper.readTree("{\"commandNo\":\"20f3c80a\"}"), "13600000003");
        assertThat(outcomes.get("13600000003").toString()).contains("status=SENT", "commandNo=20f3c80a");
    }

    /** Accepted (code 200) without a commandNo: TIMEOUT with the untrackable reason, never FAILED. */
    @Test
    void propertiesQueryWithoutCommandNoIsUntrackable() throws Exception {
        for (JsonNode data : new JsonNode[]{null, mapper.nullNode(), mapper.readTree("{}"),
                mapper.readTree("{\"commandNo\":\"\"}"), mapper.readTree("{\"commandNo\":null}")}) {
            assertThat(outcomes(CommandType.PROPERTIES_QUERY, data, "13600000003").get("13600000003").toString())
                    .as(String.valueOf(data)).contains("status=TIMEOUT", "commandNo=null", "cannot be tracked");
        }
    }

    /** The live vendor answers 8.1 with successList / failList instead of the documented {commandNo}. */
    @Test
    void propertiesQueryReadsCommandNoFromTheActualSuccessList() throws Exception {
        JsonNode data = mapper.readTree("""
                {"successList":[{"terminalNo":"71080050829","commandNo":"97433e17-f201-4af9-a430-360d36188476"}],
                 "failList":[]}""");
        assertThat(outcomes(CommandType.PROPERTIES_QUERY, data, "71080050829").get("71080050829").toString())
                .contains("status=SENT", "commandNo=97433e17-f201-4af9-a430-360d36188476");
    }

    @Test
    void propertiesQueryTakesTheCommandNoOfTheRequestedTerminalOnly() throws Exception {
        JsonNode data = mapper.readTree("""
                {"successList":[{"terminalNo":"11111111111","commandNo":"other-1"},
                                {"terminalNo":"71080050829","commandNo":"mine"},
                                {"terminalNo":"22222222222","commandNo":"other-2"}],
                 "failList":[]}""");
        assertThat(outcomes(CommandType.PROPERTIES_QUERY, data, "71080050829").get("71080050829").toString())
                .contains("status=SENT", "commandNo=mine");
        JsonNode othersOnly = mapper.readTree("""
                {"successList":[{"terminalNo":"11111111111","commandNo":"other-1"}],"failList":[]}""");
        assertThat(outcomes(CommandType.PROPERTIES_QUERY, othersOnly, "71080050829").get("71080050829").toString())
                .contains("status=FAILED", "commandNo=null", "Not reported");
    }

    @Test
    void propertiesQuerySuccessListWithoutUsableCommandNoIsUntrackable() throws Exception {
        for (String data : new String[]{
                "{\"successList\":[{\"terminalNo\":\"71080050829\"}],\"failList\":[]}",
                "{\"successList\":[{\"terminalNo\":\"71080050829\",\"commandNo\":null}],\"failList\":[]}",
                "{\"successList\":[{\"terminalNo\":\"71080050829\",\"commandNo\":\"  \"}],\"failList\":[]}",
                "{\"successList\":[\"71080050829\"],\"failList\":[]}"}) {
            assertThat(outcomes(CommandType.PROPERTIES_QUERY, mapper.readTree(data), "71080050829")
                    .get("71080050829").toString()).as(data).contains("status=TIMEOUT", "commandNo=null", "cannot be tracked");
        }
        // Empty lists: the vendor did not accept this device at all.
        assertThat(outcomes(CommandType.PROPERTIES_QUERY, mapper.readTree("{\"successList\":[],\"failList\":[]}"),
                "71080050829").get("71080050829").toString()).contains("status=FAILED", "Not reported");
    }

    @Test
    void propertiesQueryDeviceInFailListIsFailedWithTheVendorReason() throws Exception {
        JsonNode withMsg = mapper.readTree("""
                {"successList":[],"failList":[{"terminalNo":"71080050829","failMsg":"vehicle.offline"}]}""");
        assertThat(outcomes(CommandType.PROPERTIES_QUERY, withMsg, "71080050829").get("71080050829").toString())
                .contains("status=FAILED", "commandNo=null", "vehicle.offline");
        JsonNode bare = mapper.readTree("{\"successList\":[],\"failList\":[\"71080050829\"]}");
        assertThat(outcomes(CommandType.PROPERTIES_QUERY, bare, "71080050829").get("71080050829").toString())
                .contains("status=FAILED", "commandNo=null", "Rejected by the vendor");
        JsonNode inBoth = mapper.readTree("""
                {"successList":[{"terminalNo":"71080050829","commandNo":"x"}],
                 "failList":[{"terminalNo":"71080050829","failMsg":"vehicle.offline"}]}""");
        assertThat(outcomes(CommandType.PROPERTIES_QUERY, inBoth, "71080050829").get("71080050829").toString())
                .contains("status=FAILED", "vehicle.offline");
    }

    /** Every instruction: tracked SENT, confirmed FAILED, untrackable TIMEOUT. Nothing accepted stays untracked. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(CommandType.class)
    void everyInstructionDistinguishesTrackedRejectedAndUntrackable(CommandType type) throws Exception {
        String t = "13600000003";
        assertThat(outcomes(type, mapper.readTree("{\"successList\":[{\"terminalNo\":\"" + t + "\",\"commandNo\":\"c1\"}],\"failList\":[]}"), t)
                .get(t).toString()).contains("status=SENT", "commandNo=c1");
        assertThat(outcomes(type, mapper.readTree("{\"successList\":[],\"failList\":[{\"terminalNo\":\"" + t + "\",\"failMsg\":\"device.offline\"}]}"), t)
                .get(t).toString()).contains("status=FAILED", "device.offline");
        assertThat(outcomes(type, mapper.readTree("{\"successList\":[],\"failList\":[\"" + t + "\"]}"), t)
                .get(t).toString()).contains("status=FAILED", "Rejected by the vendor");
        assertThat(outcomes(type, mapper.readTree("{\"successList\":[{\"terminalNo\":\"other\",\"commandNo\":\"c2\"}]}"), t)
                .get(t).toString()).contains("status=FAILED", "Not reported");
        for (JsonNode untrackable : new JsonNode[]{null, mapper.nullNode(), mapper.readTree("{}"),
                mapper.readTree("{\"commandNo\":\"\"}"),
                mapper.readTree("{\"successList\":[\"" + t + "\"]}"),
                mapper.readTree("{\"successList\":[{\"terminalNo\":\"" + t + "\"}]}"),
                mapper.readTree("{\"successList\":[{\"terminalNo\":\"" + t + "\",\"commandNo\":\" \"}]}")}) {
            String o = outcomes(type, untrackable, t).get(t).toString();
            assertThat(o).as(type + " " + untrackable).contains("status=TIMEOUT", "commandNo=null", "cannot be tracked",
                    "check the device before sending it again");
            assertThat(o).doesNotContain("status=SENT", "status=FAILED");
        }
    }

    private Map<String, ?> outcomes(CommandType type, JsonNode data, String... terminals) throws Exception {
        Method m = CommandService.class.getDeclaredMethod("outcomes", CommandType.class, List.class, JsonNode.class);
        m.setAccessible(true);
        List<Device> devices = java.util.Arrays.stream(terminals).map(t -> new Device(1L, 1L, t, t, (short) 1)).toList();
        CommandService service = new CommandService(null, null, null, null, null, null, null, mapper);
        @SuppressWarnings("unchecked")
        Map<String, ?> result = (Map<String, ?>) m.invoke(service, type, devices, data);
        return result;
    }

    private static void assertRejected(Method validate, CommandType type, Map<String, Object> params) {
        assertThatThrownBy(() -> {
            try {
                validate.invoke(null, type, params);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        }).isInstanceOf(ApiException.class);
    }
}
