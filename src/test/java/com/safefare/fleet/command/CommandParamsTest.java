package com.safefare.fleet.command;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Parameter rules of the 8.x instructions ({@link CommandService#validate} + {@link CommandParams}), checked against
 * API_EN.pdf. Pure unit test: no Spring context, no database, no vendor.
 */
class CommandParamsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Map<String, Object> json(String json) {
        try {
            return MAPPER.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static Map<String, Object> valid(CommandType type, Map<String, Object> params) {
        return CommandService.validate(type, params);
    }

    private static void rejected(CommandType type, Map<String, Object> params, String messagePart) {
        assertThatThrownBy(() -> CommandService.validate(type, params))
                .as("%s %s", type, params)
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_VALUE);
                    assertThat(e.getMessage()).contains(messagePart);
                });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nested(Map<String, Object> params, String key) {
        return (Map<String, Object>) params.get(key);
    }

    /** API_EN.pdf 8.6 request example (adasParam), unchanged. */
    static final String ADAS_EXAMPLE = """
            {"adasParam":{"clAlarmAmount":0,"clAlarmPhotographAmount":0,"clAlarmPhotographInterval":0,
            "clAlarmSpeedThreshold":0,"clAlarmTimePeriod":0,"clAlarmVideoTime":0,"enbaleActivePhoto":0,
            "fcAlarmPhotographAmount":0,"fcAlarmPhotographInterval":0,"fcAlarmSpeedInterval":0,"fcAlarmTimeInterval":0,
            "fcAlarmVideoTime":0,"firstClAlarm":0,"firstFcAlarm":0,"firstLdAlarm":0,"firstOdAlarm":0,"firstPcAlarm":0,
            "firstRlAlarm":0,"firstTcAlarm":0,"ldAlarmPhotographAmount":0,"ldAlarmPhotographInterval":0,
            "ldAlarmSpeedThreshold":0,"ldAlarmVideoTime":0,"odAlarmDistanceThreshold":0,"odAlarmPhotographAmount":0,
            "odAlarmPhotographInterval":0,"odAlarmSpeedThreshold":0,"odAlarmVideoTime":0,"onePhotoAmount":0,
            "onePhotoTimeInterval":0,"pcAlarmPhotographAmount":0,"pcAlarmPhotographInterval":0,"pcAlarmSpeedInterval":0,
            "pcAlarmTimeInterval":0,"pcAlarmVideoTime":0,"photoTactics":0,"photographDistanceInterval":0,
            "photographResolution":0,"photographTimeInterval":0,"roadSignRecognition":0,
            "roadSignRecognitionPhotographAmount":0,"roadSignRecognitionPhotographInterval":0,"secondClAlarm":0,
            "secondFcAlarm":0,"secondLdAlarm":0,"secondOdAlarm":0,"secondPcAlarm":0,"secondTcAlarm":0,
            "speedThreshold":30,"tcAlarmDistanceThreshold":0,"tcAlarmPhotographAmount":0,"tcAlarmPhotographInterval":0,
            "tcAlarmSpeedInterval":0,"tcAlarmVideoTime":0,"videoResolution":0,"volume":6}}""";

    /** API_EN.pdf 8.7 request example (dmsParam), unchanged. */
    static final String DMS_EXAMPLE = """
            {"dmsParam":{"dndAlarmPhotographAmount":0,"dndAlarmPhotographInterval":0,"dndAlarmSpeedThreshold":0,
            "dndAlarmVideoTime":0,"driverChangeEvent":0,"driverIdTriggers":0,"enbaleActivePhoto":0,"firstDndAlarm":0,
            "firstMhpAlarm":0,"firstNlAlarm":0,"firstSmokeAlarm":0,"firstTdAlarm":0,"mhpAlarmPhotographAmount":0,
            "mhpAlarmPhotographInterval":0,"mhpAlarmSpeedThreshold":0,"mhpAlarmTimeInterval":0,"mhpAlarmVideoTime":0,
            "nlAlarmPhotographAmount":0,"nlAlarmPhotographInterval":0,"nlAlarmSpeedThreshold":0,"nlAlarmVideoTime":0,
            "oncePhotoAmount":0,"oncePhotoTimeInterval":0,"photoTactics":0,"photographDistanceInterval":0,
            "photographResolution":0,"photographTimeInterval":0,"secondDndAlarm":0,"secondMhpAlarm":0,"secondNlAlarm":0,
            "secondSmokeAlarm":0,"secondTdAlarm":0,"smokeAlarmPhotographAmount":0,"smokeAlarmPhotographInterval":0,
            "smokeAlarmSpeedThreshold":0,"smokeAlarmTimeInterval":0,"smokeAlarmVideoTime":0,"speedThreshold":0,
            "tdAlarmAmount":0,"tdAlarmPhotographInterval":0,"tdAlarmSpeedThreshold":0,"tdAlarmVideoTime":0,
            "videoResolution":0,"volume":0}}""";

    /** The request examples of API_EN.pdf for every POST instruction (terminalNo is added by the BFF). */
    static Map<CommandType, String> documentExamples() {
        Map<CommandType, String> m = new LinkedHashMap<>();
        m.put(CommandType.ADAS_PARAMS, ADAS_EXAMPLE);
        m.put(CommandType.DMS_PARAMS, DMS_EXAMPLE);
        m.put(CommandType.TIMED_PHOTO, """
                {"timingPhoto":{"channelFive":0,"channelFour":0,"channelOne":0,"channelThree":0,"channelTwo":0,
                "memoryFlag":0,"timeInterval":5,"timeUnit":0}}""");
        m.put(CommandType.CUSTOM_VOICE, """
                {"voiceParam":{"count":1,"voicePath":"http://example.test/voice/temp_1320.wav"}}""");
        m.put(CommandType.OUTPUT_CONTROL, """
                {"oilSetType":0,"outputControlSet":{"oilCtrl":1,"openDrainOutputOne":1,"openDrainOutputTwo":1,"v3Out":1,"v5Out":1}}""");
        m.put(CommandType.BLUETOOTH, """
                {"bluetoothSet":{"displayType":1,"interval":10,"lineType":1,"name":"test","pin":"123456","restart":0}}""");
        m.put(CommandType.FUEL_CALIBRATION, """
                {"scales":[{"oilNo":1,"oilNumber":100.0,"scale":10.0,"unit":1},{"oilNo":2,"oilNumber":200.0,"scale":10.0,"unit":1}]}""");
        m.put(CommandType.TEMPERATURE_THRESHOLD, """
                {"name":"test","temperatureParam":[{"high":20,"low":10,"number":1},{"high":30,"low":5,"number":2}]}""");
        m.put(CommandType.LOAD_CALIBRATION, """
                {"loadInfoList":[{"channel":1,"loadAD":100,"loadQuality":10,"noLoadAD":50,"noLoadQuality":5},
                {"channel":2,"loadAD":200,"loadQuality":10,"noLoadAD":100,"noLoadQuality":5}]}""");
        m.put(CommandType.AIN_CALIBRATION, """
                {"sensorReq":{"data":[{"adValue":100,"channel":1,"fuelValue":10,"fullAdValue":1000,"fullFuelValue":100,"unit":1}],
                "name":"test","sensor":1}}""");
        m.put(CommandType.REMOTE_OPERATE, """
                {"operateTerminal":{"restart":0,"factoryReset":0,"shutDown":0}}""");
        return m;
    }

    // ---- coverage -----------------------------------------------------------------------------------

    @Test
    void everyPostInstructionHasDocumentedRulesForEachTopLevelKey() {
        for (CommandType type : CommandType.values()) {
            if (!type.post()) {
                assertThat(CommandParams.BODIES).doesNotContainKey(type);
                continue;
            }
            Set<String> keys = new HashSet<>(type.required());
            keys.addAll(type.optional());
            assertThat(CommandParams.BODIES.get(type)).as(type.name()).isNotNull();
            assertThat(CommandParams.BODIES.get(type).keySet()).as(type.name()).isEqualTo(keys);
        }
        assertThat(documentExamples().keySet()).containsExactlyInAnyOrderElementsOf(CommandParams.BODIES.keySet());
    }

    @ParameterizedTest
    @EnumSource(value = CommandType.class, names = {"ADAS_PARAMS", "DMS_PARAMS", "TIMED_PHOTO", "CUSTOM_VOICE",
            "OUTPUT_CONTROL", "BLUETOOTH", "FUEL_CALIBRATION", "TEMPERATURE_THRESHOLD", "LOAD_CALIBRATION",
            "AIN_CALIBRATION", "REMOTE_OPERATE"})
    void documentExampleIsAcceptedUnchanged(CommandType type) throws Exception {
        Map<String, Object> example = json(documentExamples().get(type));
        // Same JSON once serialised (numbers may change Java type, e.g. 100.0 -> BigDecimal, never value).
        assertThat(MAPPER.readTree(MAPPER.writeValueAsString(valid(type, example))))
                .isEqualTo(MAPPER.readTree(MAPPER.writeValueAsString(example)));
    }

    @Test
    void adasAndDmsDocumentFieldCounts() {
        assertThat(CommandParams.ADAS.fieldNames()).hasSize(56); // 55 table fields + ldAlarmSpeedThreshold (example only)
        assertThat(CommandParams.DMS.fieldNames()).hasSize(44);
        assertThat(nested(json(ADAS_EXAMPLE), "adasParam").keySet()).containsExactlyInAnyOrderElementsOf(CommandParams.ADAS.fieldNames());
        assertThat(nested(json(DMS_EXAMPLE), "dmsParam").keySet()).containsExactlyInAnyOrderElementsOf(CommandParams.DMS.fieldNames());
    }

    // ---- D1: ADAS / DMS partial objects -------------------------------------------------------------

    @Test
    void partialAdasAndDmsObjectsAreForwardedWithOnlyTheFieldsSent() {
        Map<String, Object> adas = valid(CommandType.ADAS_PARAMS, json("{\"adasParam\":{\"volume\":6,\"speedThreshold\":\"50\"}}"));
        assertThat(nested(adas, "adasParam")).containsExactly(Map.entry("volume", 6), Map.entry("speedThreshold", 50));
        Map<String, Object> dms = valid(CommandType.DMS_PARAMS, json("{\"dmsParam\":{\"firstTdAlarm\":1}}"));
        assertThat(nested(dms, "dmsParam")).containsExactly(Map.entry("firstTdAlarm", 1));
    }

    @Test
    void adasAndDmsRejectEmptyNonObjectAndUnknownFields() {
        rejected(CommandType.ADAS_PARAMS, json("{\"adasParam\":{}}"), "params.adasParam must contain at least one field");
        rejected(CommandType.ADAS_PARAMS, json("{\"adasParam\":\"x\"}"), "params.adasParam must be an object");
        rejected(CommandType.ADAS_PARAMS, json("{\"adasParam\":[1]}"), "params.adasParam must be an object");
        rejected(CommandType.ADAS_PARAMS, json("{\"adasParam\":{\"volum\":6}}"), "params.adasParam.volum is not a documented field");
        rejected(CommandType.ADAS_PARAMS, json("{\"adasParam\":{\"secondRlAlarm\":1}}"), "secondRlAlarm is not a documented field");
        rejected(CommandType.DMS_PARAMS, json("{\"dmsParam\":{}}"), "params.dmsParam must contain at least one field");
        rejected(CommandType.DMS_PARAMS, json("{\"dmsParam\":{\"adasOnly\":1}}"), "is not a documented field");
    }

    @Test
    void adasAndDmsRangesFollowTheDocumentWithTheNotModifiedMarkers() {
        record Case(CommandType type, String field, long max, long marker) { }
        List<Case> cases = List.of(
                new Case(CommandType.ADAS_PARAMS, "volume", 8, 0xFF),
                new Case(CommandType.ADAS_PARAMS, "clAlarmTimePeriod", 120, 0xFF),
                new Case(CommandType.ADAS_PARAMS, "speedThreshold", 220, 0xFF),
                new Case(CommandType.ADAS_PARAMS, "clAlarmVideoTime", 60, 0xFF),
                new Case(CommandType.ADAS_PARAMS, "photoTactics", 3, 0xFF),
                new Case(CommandType.ADAS_PARAMS, "videoResolution", 7, 0xFF),
                new Case(CommandType.ADAS_PARAMS, "photographResolution", 6, 0xFF),
                new Case(CommandType.ADAS_PARAMS, "photographDistanceInterval", 60_000, 0xFFFF),
                new Case(CommandType.ADAS_PARAMS, "photographTimeInterval", 3600, 0xFFFF),
                new Case(CommandType.DMS_PARAMS, "driverIdTriggers", 4, 0xFF),
                new Case(CommandType.DMS_PARAMS, "photoTactics", 4, 0xFF),
                new Case(CommandType.DMS_PARAMS, "mhpAlarmTimeInterval", 3600, 0xFFFF),
                new Case(CommandType.DMS_PARAMS, "smokeAlarmTimeInterval", 3600, 0xFFFF),
                new Case(CommandType.DMS_PARAMS, "volume", 8, 0xFF));
        for (Case c : cases) {
            String key = c.type() == CommandType.ADAS_PARAMS ? "adasParam" : "dmsParam";
            for (long ok : new long[]{0, c.max(), c.marker()}) {
                assertThat(nested(valid(c.type(), Map.of(key, Map.of(c.field(), ok))), key).get(c.field()))
                        .as("%s %s=%d", c.type(), c.field(), ok).isEqualTo((int) ok);
            }
            if (c.max() + 1 != c.marker()) {
                rejected(c.type(), Map.of(key, Map.of(c.field(), c.max() + 1)), "params." + key + "." + c.field() + " must be a whole number from 0 to " + c.max());
            }
            rejected(c.type(), Map.of(key, Map.of(c.field(), -1)), "must be a whole number from 0 to " + c.max());
        }
        // The DMS document's default "60" for volume is outside its own 0-8 range.
        rejected(CommandType.DMS_PARAMS, Map.of("dmsParam", Map.of("volume", 60)), "from 0 to 8");
    }

    @Test
    void adasAndDmsSwitchesAreZeroOrOne() {
        for (String field : List.of("firstClAlarm", "secondTcAlarm", "enbaleActivePhoto", "roadSignRecognition", "firstRlAlarm")) {
            valid(CommandType.ADAS_PARAMS, Map.of("adasParam", Map.of(field, 1)));
            rejected(CommandType.ADAS_PARAMS, Map.of("adasParam", Map.of(field, 2)), "must be one of 0, 1");
            rejected(CommandType.ADAS_PARAMS, Map.of("adasParam", Map.of(field, 255)), "must be one of 0, 1");
        }
        for (String field : List.of("driverChangeEvent", "firstSmokeAlarm", "secondDndAlarm")) {
            valid(CommandType.DMS_PARAMS, Map.of("dmsParam", Map.of(field, "1")));
            rejected(CommandType.DMS_PARAMS, Map.of("dmsParam", Map.of(field, 2)), "must be one of 0, 1");
        }
    }

    // ---- D3: numbers and numeric strings --------------------------------------------------------------

    @Test
    void numericStringsAreConvertedToNumbers() {
        Map<String, Object> out = valid(CommandType.FUEL_CALIBRATION,
                json("{\"scales\":[{\"oilNo\":\"1\",\"oilNumber\":\"100.5\",\"scale\":\"10\",\"unit\":\"2\"}]}"));
        @SuppressWarnings("unchecked")
        Map<String, Object> item = ((List<Map<String, Object>>) out.get("scales")).get(0);
        assertThat(item.get("oilNo")).isEqualTo(1);
        assertThat(item.get("unit")).isEqualTo(2);
        assertThat(item.get("oilNumber")).isEqualTo(new BigDecimal("100.5"));
        assertThat(item.get("scale")).isEqualTo(new BigDecimal("10"));
        // Whole numbers written with a zero fraction are whole numbers.
        assertThat(nested(valid(CommandType.ADAS_PARAMS, json("{\"adasParam\":{\"volume\":6.0}}")), "adasParam").get("volume")).isEqualTo(6);
        assertThat(nested(valid(CommandType.ADAS_PARAMS, json("{\"adasParam\":{\"volume\":\"6.0\"}}")), "adasParam").get("volume")).isEqualTo(6);
        // 8.18 top-level oilSetType (POST body) too.
        assertThat(valid(CommandType.OUTPUT_CONTROL, json("""
                {"oilSetType":"0","outputControlSet":{"oilCtrl":"1","openDrainOutputOne":0,"openDrainOutputTwo":0,"v3Out":1,"v5Out":1}}"""))
                .get("oilSetType")).isEqualTo(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"abc\"", "\"\"", "\" 6\"", "\"6 \"", "\"0xFF\"", "\"1e2\"", "true", "6.5", "\"6.5\"", "[6]", "{\"v\":6}"})
    void invalidNumbersAreRejected(String value) {
        rejected(CommandType.ADAS_PARAMS, json("{\"adasParam\":{\"volume\":" + value + "}}"), "params.adasParam.volume must be");
    }

    @Test
    void decimalFieldsAcceptFractionsAndRejectText() {
        valid(CommandType.LOAD_CALIBRATION, json("{\"loadInfoList\":[{\"channel\":1,\"loadAD\":\"100.25\",\"loadQuality\":10.5,\"noLoadAD\":50,\"noLoadQuality\":\"5\"}]}"));
        rejected(CommandType.LOAD_CALIBRATION, json("{\"loadInfoList\":[{\"channel\":1,\"loadAD\":\"heavy\",\"loadQuality\":10,\"noLoadAD\":50,\"noLoadQuality\":5}]}"),
                "params.loadInfoList[0].loadAD must be a number");
        rejected(CommandType.LOAD_CALIBRATION, json("{\"loadInfoList\":[{\"channel\":1.5,\"loadAD\":1,\"loadQuality\":10,\"noLoadAD\":50,\"noLoadQuality\":5}]}"),
                "params.loadInfoList[0].channel must be a whole number");
    }

    @Test
    void bluetoothPinIsTextOfUpToSixDigits() {
        String base = "{\"bluetoothSet\":{\"displayType\":1,\"interval\":10,\"lineType\":2,\"name\":\"bt\",\"restart\":0,\"pin\":%s}}";
        assertThat(nested(valid(CommandType.BLUETOOTH, json(base.formatted("\"123456\""))), "bluetoothSet").get("pin")).isEqualTo("123456");
        assertThat(nested(valid(CommandType.BLUETOOTH, json(base.formatted("\"0042\""))), "bluetoothSet").get("pin")).isEqualTo("0042");
        assertThat(nested(valid(CommandType.BLUETOOTH, json(base.formatted("123456"))), "bluetoothSet").get("pin")).isEqualTo("123456");
        rejected(CommandType.BLUETOOTH, json(base.formatted("\"1234567\"")), "params.bluetoothSet.pin must match");
        rejected(CommandType.BLUETOOTH, json(base.formatted("\"12a\"")), "params.bluetoothSet.pin must match");
        rejected(CommandType.BLUETOOTH, json(base.formatted("12.5")), "params.bluetoothSet.pin must be text");
        rejected(CommandType.BLUETOOTH, json(base.formatted("true")), "params.bluetoothSet.pin must be text");
    }

    // ---- nested objects: required / optional per the document's tables ---------------------------------

    @Test
    void requiredNestedFieldsFollowTheDocument() {
        rejected(CommandType.BLUETOOTH, json("{\"bluetoothSet\":{\"displayType\":1,\"interval\":10,\"lineType\":1,\"name\":\"t\",\"pin\":\"1\"}}"),
                "params.bluetoothSet.restart is required");
        rejected(CommandType.TIMED_PHOTO, json("{\"timingPhoto\":{\"channelOne\":0,\"channelTwo\":0,\"channelThree\":0,\"channelFour\":0,\"memoryFlag\":0,\"timeInterval\":5,\"timeUnit\":0}}"),
                "params.timingPhoto.channelFive is required");
        rejected(CommandType.CUSTOM_VOICE, json("{\"voiceParam\":{\"count\":1}}"), "params.voiceParam.voicePath is required");
        rejected(CommandType.CUSTOM_VOICE, json("{\"voiceParam\":{\"count\":1,\"voicePath\":\"  \"}}"), "params.voiceParam.voicePath must not be blank");
        rejected(CommandType.OUTPUT_CONTROL, json("{\"outputControlSet\":{\"oilCtrl\":1,\"openDrainOutputOne\":1,\"openDrainOutputTwo\":1,\"v3Out\":1}}"),
                "params.outputControlSet.v5Out is required");
        rejected(CommandType.FUEL_CALIBRATION, json("{\"scales\":[{\"oilNo\":1,\"oilNumber\":1,\"scale\":1}]}"), "params.scales[0].unit is required");
        rejected(CommandType.LOAD_CALIBRATION, json("{\"loadInfoList\":[{\"channel\":1,\"loadAD\":1,\"loadQuality\":1,\"noLoadAD\":1}]}"),
                "params.loadInfoList[0].noLoadQuality is required");
        rejected(CommandType.AIN_CALIBRATION, json("{\"sensorReq\":{\"name\":\"t\"}}"), "params.sensorReq.data is required");
        // A required field sent as null is missing.
        rejected(CommandType.CUSTOM_VOICE, json("{\"voiceParam\":{\"count\":null,\"voicePath\":\"p\"}}"), "params.voiceParam.count is required");
    }

    @Test
    void fieldsWithoutARequiredValueInTheDocumentAreOptional() {
        // 8.23: unit, name and sensor have no "required" value.
        Map<String, Object> ain = valid(CommandType.AIN_CALIBRATION, json(
                "{\"sensorReq\":{\"data\":[{\"adValue\":1,\"channel\":1,\"fuelValue\":1,\"fullAdValue\":2,\"fullFuelValue\":2}]}}"));
        assertThat(nested(ain, "sensorReq")).containsOnlyKeys("data");
        // 8.21 items: high / low / number have no "required" value, but an item must say something.
        valid(CommandType.TEMPERATURE_THRESHOLD, json("{\"name\":\"t\",\"temperatureParam\":[{\"high\":20}]}"));
        rejected(CommandType.TEMPERATURE_THRESHOLD, json("{\"name\":\"t\",\"temperatureParam\":[{}]}"),
                "params.temperatureParam[0] must contain at least one field");
        // 8.28: no "required" column; at least one operation.
        assertThat(nested(valid(CommandType.REMOTE_OPERATE, json("{\"operateTerminal\":{\"restart\":\"1\"}}")), "operateTerminal"))
                .containsExactly(Map.entry("restart", 1));
        rejected(CommandType.REMOTE_OPERATE, json("{\"operateTerminal\":{}}"), "params.operateTerminal must contain at least one field");
        // An optional field sent as null is dropped, not forwarded.
        Map<String, Object> withNull = new HashMap<>(Map.of("restart", 1));
        withNull.put("shutDown", null);
        assertThat(nested(valid(CommandType.REMOTE_OPERATE, Map.of("operateTerminal", withNull)), "operateTerminal"))
                .containsExactly(Map.entry("restart", 1));
    }

    @Test
    void documentedAllowedValuesAreEnforced() {
        String bt = "{\"bluetoothSet\":{\"displayType\":%s,\"interval\":10,\"lineType\":%s,\"name\":\"t\",\"pin\":\"1\",\"restart\":%s}}";
        rejected(CommandType.BLUETOOTH, json(bt.formatted(1, 3, 0)), "params.bluetoothSet.lineType must be one of 1, 2");
        rejected(CommandType.BLUETOOTH, json(bt.formatted(2, 1, 0)), "params.bluetoothSet.displayType must be one of 0, 1");
        rejected(CommandType.BLUETOOTH, json(bt.formatted(1, 1, 2)), "params.bluetoothSet.restart must be one of 0, 1");
        rejected(CommandType.FUEL_CALIBRATION, json("{\"scales\":[{\"oilNo\":1,\"oilNumber\":1,\"scale\":1,\"unit\":3}]}"), "must be one of 1, 2");
        rejected(CommandType.AIN_CALIBRATION, json("{\"sensorReq\":{\"sensor\":4,\"data\":[{\"adValue\":1,\"channel\":1,\"fuelValue\":1,\"fullAdValue\":2,\"fullFuelValue\":2}]}}"),
                "params.sensorReq.sensor must be one of 0, 1, 2, 3");
        rejected(CommandType.TIMED_PHOTO, json("{\"timingPhoto\":{\"channelOne\":0,\"channelTwo\":0,\"channelThree\":0,\"channelFour\":0,\"channelFive\":0,\"memoryFlag\":0,\"timeInterval\":5,\"timeUnit\":2}}"),
                "params.timingPhoto.timeUnit must be one of 0, 1");
        rejected(CommandType.OUTPUT_CONTROL, json("{\"outputControlSet\":{\"oilCtrl\":2,\"openDrainOutputOne\":1,\"openDrainOutputTwo\":1,\"v3Out\":1,\"v5Out\":1}}"),
                "params.outputControlSet.oilCtrl must be one of 0, 1");
        rejected(CommandType.REMOTE_OPERATE, json("{\"operateTerminal\":{\"factoryReset\":5}}"), "must be one of 0, 1");
        rejected(CommandType.CUSTOM_VOICE, json("{\"voiceParam\":{\"count\":-1,\"voicePath\":\"p\"}}"), "params.voiceParam.count must be a whole number from 0");
    }

    @Test
    void unknownNestedFieldsAreRejected() {
        rejected(CommandType.BLUETOOTH, json("{\"bluetoothSet\":{\"displayType\":1,\"interval\":10,\"lineType\":1,\"name\":\"t\",\"pin\":\"1\",\"restart\":0,\"mac\":\"x\"}}"),
                "params.bluetoothSet.mac is not a documented field");
        rejected(CommandType.FUEL_CALIBRATION, json("{\"scales\":[{\"oilNo\":1,\"oilNumber\":1,\"scale\":1,\"unit\":1,\"tank\":2}]}"),
                "params.scales[0].tank is not a documented field");
    }

    @Test
    void arraysMustBeNonEmptyArraysOfObjects() {
        rejected(CommandType.FUEL_CALIBRATION, json("{\"scales\":[]}"), "params.scales must not be empty");
        rejected(CommandType.FUEL_CALIBRATION, json("{\"scales\":{\"oilNo\":1}}"), "params.scales must be an array");
        rejected(CommandType.FUEL_CALIBRATION, json("{\"scales\":[1]}"), "params.scales[0] must be an object");
        rejected(CommandType.FUEL_CALIBRATION, json("{\"scales\":[null]}"), "params.scales[0] must be an object");
        rejected(CommandType.AIN_CALIBRATION, json("{\"sensorReq\":{\"data\":[]}}"), "params.sensorReq.data must not be empty");
    }

    // ---- Issue 2: 8.21 name -----------------------------------------------------------------------------

    @Test
    void temperatureThresholdNameIsRequired() {
        assertThat(CommandType.TEMPERATURE_THRESHOLD.required()).containsExactly("name", "temperatureParam");
        assertThat(CommandType.TEMPERATURE_THRESHOLD.optional()).isEmpty();
        rejected(CommandType.TEMPERATURE_THRESHOLD, json("{\"temperatureParam\":[{\"high\":20,\"low\":10,\"number\":1}]}"),
                "params.name is required for TEMPERATURE_THRESHOLD");
        rejected(CommandType.TEMPERATURE_THRESHOLD, json("{\"name\":\" \",\"temperatureParam\":[{\"high\":20}]}"),
                "params.name is required for TEMPERATURE_THRESHOLD");
        rejected(CommandType.TEMPERATURE_THRESHOLD, json("{\"name\":5,\"temperatureParam\":[{\"high\":20}]}"), "params.name must be text");
    }

    // ---- D4: 8.17 work mode -----------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"workType\":\"7\",\"timeInterval\":\"5\"}",
            "{\"workType\":7,\"timeInterval\":5}",
            "{\"workType\":\"9\",\"timeInterval\":\"30\"}",
            "{\"workType\":\"8\",\"clockTime\":\"23:59:59\"}",
            "{\"workType\":\"8\",\"clockTime\":\"00:00:00\"}",
            "{\"workType\":\"5\",\"smartModeParam\":\"1555,1400,1600,1800;20\"}",
            "{\"workType\":\"2\",\"smartModeParam\":\"0000;1\"}",
            // The document marks timeInterval / clockTime as not required ("flase"), so they stay optional.
            "{\"workType\":\"7\"}",
            "{\"workType\":\"9\"}",
            "{\"workType\":9}",
            "{\"workType\":\"8\"}",
            "{\"workType\":\"12\"}",
            "{\"workType\":9,\"timeInterval\":120}",
            "{\"workType\":\"7\",\"timeInterval\":\"5\",\"smartModeParam\":\"0800;30\"}",
            "{\"workType\":\"5\",\"smartModeParam\":\"0800,2359;60\"}",
            "{\"workType\":\"5\",\"smartModeParam\":\"0800,1200,2359;60\"}"})
    void workModeCombinationsAccepted(String params) {
        Map<String, Object> p = json(params);
        assertThat(valid(CommandType.WORK_MODE, p)).isEqualTo(p);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"workType\":\"3\",\"clockTime\":\"08:00:00\"}|params.clockTime is only used with workType 8",
            "{\"workType\":\"7\",\"clockTime\":\"08:00:00\"}|params.clockTime is only used with workType 8",
            "{\"workType\":\"1\",\"timeInterval\":\"5\"}|params.timeInterval is only used with workType 7 (seconds) or 9 (minutes)",
            "{\"workType\":\"8\",\"timeInterval\":\"5\"}|params.timeInterval is only used with workType 7",
            "{\"workType\":\"12\",\"timeInterval\":\"5\"}|params.timeInterval is only used with workType 7",
            "{\"workType\":6,\"timeInterval\":5}|params.timeInterval is only used with workType 7",
            "{\"workType\":\"9\",\"clockTime\":\"08:00:00\"}|params.clockTime is only used with workType 8",
            "{\"workType\":\"1\",\"clockTime\":\"08:00:00\"}|params.clockTime is only used with workType 8",
            "{\"workType\":\"8\",\"clockTime\":\"08:00\"}|params.clockTime must match",
            "{\"workType\":\"5\",\"smartModeParam\":\";20\"}|params.smartModeParam must match",
            "{\"workType\":\"5\",\"smartModeParam\":\"15:55;20\"}|params.smartModeParam must match",
            "{\"workType\":\"5\",\"smartModeParam\":\"1555;\"}|params.smartModeParam must match",
            "{\"workType\":\"5\",\"smartModeParam\":\"1555,;20\"}|params.smartModeParam must match",
            "{\"workType\":\"8\",\"clockTime\":\"24:00:00\"}|params.clockTime must match",
            "{\"workType\":\"8\",\"clockTime\":\"12:60:00\"}|params.clockTime must match",
            "{\"workType\":\"8\",\"clockTime\":\"8:00:00\"}|params.clockTime must match",
            "{\"workType\":\"7\",\"timeInterval\":\"0\"}|params.timeInterval must match",
            "{\"workType\":\"7\",\"timeInterval\":\"abc\"}|params.timeInterval must match",
            "{\"workType\":\"5\",\"smartModeParam\":\"1555,1400,1600,1800,1900;20\"}|params.smartModeParam must match",
            "{\"workType\":\"5\",\"smartModeParam\":\"2560;20\"}|params.smartModeParam must match",
            "{\"workType\":\"5\",\"smartModeParam\":\"1555\"}|params.smartModeParam must match",
            "{\"workType\":\"13\"}|params.workType must match"})
    void workModeCombinationsRejected(String testCase) {
        String[] parts = testCase.split("\\|");
        rejected(CommandType.WORK_MODE, json(parts[0]), parts[1]);
    }

    // ---- GET instructions keep their behaviour -------------------------------------------------------------

    @Test
    void getInstructionValuesAreNotConverted() {
        assertThat(valid(CommandType.OIL_ELECTRIC, Map.of("oilSetType", "1"))).isEqualTo(Map.of("oilSetType", "1"));
        assertThat(valid(CommandType.OIL_ELECTRIC, Map.of("oilSetType", 1))).isEqualTo(Map.of("oilSetType", 1));
        assertThat(valid(CommandType.TEXT_MESSAGE, Map.of("text", "Hello driver"))).isEqualTo(Map.of("text", "Hello driver"));
        assertThat(valid(CommandType.LOCATION_INTERVAL, Map.of("timeInterval", "30"))).isEqualTo(Map.of("timeInterval", "30"));
        assertThat(valid(CommandType.PROPERTIES_QUERY, null)).isEmpty();
    }
}
