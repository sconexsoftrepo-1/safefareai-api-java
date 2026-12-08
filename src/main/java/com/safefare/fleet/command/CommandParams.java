package com.safefare.fleet.command;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Field rules for the JSON bodies of the POST instructions (API_EN.pdf 8.6, 8.7, 8.13, 8.14, 8.18-8.23, 8.28) and
 * the parameter combinations of 8.17. {@link CommandService#validate} has already checked the top-level keys.
 * <ul>
 *   <li>A nested field is required only where the document's table says {@code true}; a blank column is optional.
 *       ADAS / DMS (8.6 / 8.7) accept partial objects: only the fields sent are checked.</li>
 *   <li>Unknown fields, wrong types and out-of-range values are rejected; nothing invalid reaches the vendor.</li>
 *   <li>Numbers may be JSON numbers or numeric strings; they are forwarded as JSON numbers. A field the document
 *       gives no range for is checked for its type only.</li>
 *   <li>ADAS / DMS ranges are 0 up to the documented maximum, or the documented "not modified" marker 0xFF
 *       (0xFFFF where stated). The lower bound is 0 because the document's own examples send 0 everywhere.</li>
 * </ul>
 */
final class CommandParams {

    private static final long FF = 0xFF;
    private static final long FFFF = 0xFFFF;
    private static final long MAX_INT = Integer.MAX_VALUE;
    private static final Pattern NUMERIC = Pattern.compile("^-?\\d+(\\.\\d+)?$");
    private static final Pattern DIGITS_1_6 = Pattern.compile("^\\d{1,6}$");

    private CommandParams() {
    }

    // ---- rules ----------------------------------------------------------------------------------------

    /** Checks one value and returns what is forwarded to the vendor. */
    interface Rule {
        Object apply(String path, Object value);
    }

    private static ApiException invalid(String path, String message) {
        return new ApiException(ErrorCode.INVALID_VALUE, "params." + path + " " + message);
    }

    private static BigDecimal number(String path, Object value) {
        if (value instanceof Number n && !(value instanceof Double d && (d.isNaN() || d.isInfinite()))
                && !(value instanceof Float f && (f.isNaN() || f.isInfinite()))) {
            return new BigDecimal(n.toString());
        }
        if (value instanceof String s && NUMERIC.matcher(s).matches()) {
            return new BigDecimal(s);
        }
        throw invalid(path, "must be a number");
    }

    /** Whole number in [min, max], or one of {@code markers}. */
    static Rule integer(long min, long max, long... markers) {
        return (path, value) -> {
            BigDecimal n = number(path, value);
            if (n.signum() != 0 && n.stripTrailingZeros().scale() > 0) {
                throw invalid(path, "must be a whole number");
            }
            long v;
            try {
                v = n.longValueExact();
            } catch (ArithmeticException e) {
                throw invalid(path, range(min, max, markers));
            }
            boolean marker = false;
            for (long m : markers) {
                marker |= v == m;
            }
            if (!marker && (v < min || v > max)) {
                throw invalid(path, range(min, max, markers));
            }
            return v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE ? (Object) (int) v : (Object) v;
        };
    }

    private static String range(long min, long max, long... markers) {
        StringBuilder s = new StringBuilder("must be a whole number from " + min + " to " + max);
        for (long m : markers) {
            s.append(" or ").append(m);
        }
        return s.toString();
    }

    static Rule flag() {
        return oneOf(0, 1);
    }

    static Rule oneOf(long... values) {
        return (path, value) -> {
            Object v = integer(Long.MIN_VALUE, Long.MAX_VALUE).apply(path, value);
            for (long allowed : values) {
                if (((Number) v).longValue() == allowed) {
                    return v;
                }
            }
            StringBuilder s = new StringBuilder("must be one of ");
            for (int i = 0; i < values.length; i++) {
                s.append(i == 0 ? "" : ", ").append(values[i]);
            }
            throw invalid(path, s.toString());
        };
    }

    /** Any number (the document gives no range); a numeric string becomes a number. */
    static Rule decimal() {
        return CommandParams::number;
    }

    /** Non-blank text matching {@code format} (null = any). With {@code acceptInteger}, a whole JSON number becomes text. */
    static Rule text(Pattern format, boolean acceptInteger) {
        return (path, value) -> {
            String s;
            if (value instanceof String str) {
                s = str;
            } else if (acceptInteger && value instanceof Number) {
                BigDecimal n = number(path, value);
                if (n.signum() < 0 || (n.signum() != 0 && n.stripTrailingZeros().scale() > 0)) {
                    throw invalid(path, "must be text" + (format == null ? "" : " matching " + format.pattern()));
                }
                s = n.toBigInteger().toString();
            } else {
                throw invalid(path, "must be text");
            }
            if (s.isBlank()) {
                throw invalid(path, "must not be blank");
            }
            if (format != null && !format.matcher(s).matches()) {
                throw invalid(path, "must match " + format.pattern());
            }
            return s;
        };
    }

    /** JSON object: unknown fields rejected, required fields present, null optional fields dropped. */
    static final class Obj implements Rule {
        private final Map<String, Rule> fields = new LinkedHashMap<>();
        private final Set<String> required = new LinkedHashSet<>();
        private boolean nonEmpty;

        Obj req(String name, Rule rule) {
            fields.put(name, rule);
            required.add(name);
            return this;
        }

        Obj opt(String name, Rule rule) {
            fields.put(name, rule);
            return this;
        }

        /** At least one field must be sent (objects whose fields are all optional). */
        Obj nonEmpty() {
            nonEmpty = true;
            return this;
        }

        Set<String> fieldNames() {
            return fields.keySet();
        }

        @Override
        public Object apply(String path, Object value) {
            if (!(value instanceof Map<?, ?> map)) {
                throw invalid(path, "must be an object");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                Rule rule = fields.get(key);
                if (rule == null) {
                    throw invalid(path + "." + key, "is not a documented field");
                }
                if (e.getValue() != null) {
                    out.put(key, rule.apply(path + "." + key, e.getValue()));
                }
            }
            for (String name : required) {
                if (!out.containsKey(name)) {
                    throw invalid(path + "." + name, "is required");
                }
            }
            if (nonEmpty && out.isEmpty()) {
                throw invalid(path, "must contain at least one field");
            }
            return out;
        }
    }

    static Obj object() {
        return new Obj();
    }

    /** Non-empty JSON array of {@code item}. */
    static Rule list(Rule item) {
        return (path, value) -> {
            if (!(value instanceof List<?> list)) {
                throw invalid(path, "must be an array");
            }
            if (list.isEmpty()) {
                throw invalid(path, "must not be empty");
            }
            List<Object> out = new ArrayList<>(list.size());
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) == null) {
                    throw invalid(path + "[" + i + "]", "must be an object");
                }
                out.add(item.apply(path + "[" + i + "]", list.get(i)));
            }
            return out;
        };
    }

    // ---- 8.6 / 8.7: every field optional (partial objects), ranges from the document ------------------

    private static Obj settings(Map<String, Rule> fields) {
        Obj o = object().nonEmpty();
        fields.forEach(o::opt);
        return o;
    }

    private static Rule upTo(long max) {
        return integer(0, max, FF);
    }

    private static Rule upToFfff(long max) {
        return integer(0, max, FFFF);
    }

    /** 8.6 adasParam: the 55 table fields plus ldAlarmSpeedThreshold, which only the example shows. */
    static final Obj ADAS = settings(adas());

    private static Map<String, Rule> adas() {
        Map<String, Rule> f = new LinkedHashMap<>();
        f.put("clAlarmAmount", upTo(10));
        f.put("clAlarmPhotographAmount", upTo(10));
        f.put("clAlarmPhotographInterval", upTo(10));
        f.put("clAlarmSpeedThreshold", upTo(220));
        f.put("clAlarmTimePeriod", upTo(120));
        f.put("clAlarmVideoTime", upTo(60));
        f.put("enbaleActivePhoto", flag());
        f.put("fcAlarmPhotographAmount", upTo(10));
        f.put("fcAlarmPhotographInterval", upTo(10));
        f.put("fcAlarmSpeedInterval", upTo(220));
        f.put("fcAlarmTimeInterval", upTo(50));
        f.put("fcAlarmVideoTime", upTo(60));
        for (String s : List.of("Cl", "Fc", "Ld", "Od", "Pc", "Rl", "Tc")) {
            f.put("first" + s + "Alarm", flag());
        }
        f.put("ldAlarmPhotographAmount", upTo(10));
        f.put("ldAlarmPhotographInterval", upTo(10));
        f.put("ldAlarmSpeedThreshold", upTo(220));
        f.put("ldAlarmVideoTime", upTo(60));
        f.put("odAlarmDistanceThreshold", upTo(50));
        f.put("odAlarmPhotographAmount", upTo(10));
        f.put("odAlarmPhotographInterval", upTo(10));
        f.put("odAlarmSpeedThreshold", upTo(220));
        f.put("odAlarmVideoTime", upTo(60));
        f.put("onePhotoAmount", upTo(10));
        f.put("onePhotoTimeInterval", upTo(10));
        f.put("pcAlarmPhotographAmount", upTo(10));
        f.put("pcAlarmPhotographInterval", upTo(10));
        f.put("pcAlarmSpeedInterval", upTo(220));
        f.put("pcAlarmTimeInterval", upTo(50));
        f.put("pcAlarmVideoTime", upTo(60));
        f.put("photoTactics", upTo(3));
        f.put("photographDistanceInterval", upToFfff(60_000));
        f.put("photographResolution", upTo(6));
        f.put("photographTimeInterval", upToFfff(3600));
        f.put("roadSignRecognition", flag());
        f.put("roadSignRecognitionPhotographAmount", upTo(10));
        f.put("roadSignRecognitionPhotographInterval", upTo(10));
        for (String s : List.of("Cl", "Fc", "Ld", "Od", "Pc", "Tc")) {
            f.put("second" + s + "Alarm", flag());
        }
        f.put("speedThreshold", upTo(220));
        f.put("tcAlarmDistanceThreshold", upTo(50));
        f.put("tcAlarmPhotographAmount", upTo(10));
        f.put("tcAlarmPhotographInterval", upTo(10));
        f.put("tcAlarmSpeedInterval", upTo(220));
        f.put("tcAlarmVideoTime", upTo(60));
        f.put("videoResolution", upTo(7));
        f.put("volume", upTo(8));
        return f;
    }

    /** 8.7 dmsParam: the 44 table fields. */
    static final Obj DMS = settings(dms());

    private static Map<String, Rule> dms() {
        Map<String, Rule> f = new LinkedHashMap<>();
        f.put("dndAlarmPhotographAmount", upTo(10));
        f.put("dndAlarmPhotographInterval", upTo(10));
        f.put("dndAlarmSpeedThreshold", upTo(220));
        f.put("dndAlarmVideoTime", upTo(60));
        f.put("driverChangeEvent", flag());
        f.put("driverIdTriggers", upTo(4));
        f.put("enbaleActivePhoto", flag());
        for (String s : List.of("Dnd", "Mhp", "Nl", "Smoke", "Td")) {
            f.put("first" + s + "Alarm", flag());
            f.put("second" + s + "Alarm", flag());
        }
        f.put("mhpAlarmPhotographAmount", upTo(10));
        f.put("mhpAlarmPhotographInterval", upTo(10));
        f.put("mhpAlarmSpeedThreshold", upTo(220));
        f.put("mhpAlarmTimeInterval", upToFfff(3600));
        f.put("mhpAlarmVideoTime", upTo(60));
        f.put("nlAlarmPhotographAmount", upTo(10));
        f.put("nlAlarmPhotographInterval", upTo(10));
        f.put("nlAlarmSpeedThreshold", upTo(220));
        f.put("nlAlarmVideoTime", upTo(60));
        f.put("oncePhotoAmount", upTo(10));
        f.put("oncePhotoTimeInterval", upTo(10));
        f.put("photoTactics", upTo(4));
        f.put("photographDistanceInterval", upToFfff(60_000));
        f.put("photographResolution", upTo(6));
        f.put("photographTimeInterval", upToFfff(3600));
        f.put("smokeAlarmPhotographAmount", upTo(10));
        f.put("smokeAlarmPhotographInterval", upTo(10));
        f.put("smokeAlarmSpeedThreshold", upTo(220));
        f.put("smokeAlarmTimeInterval", upToFfff(3600));
        f.put("smokeAlarmVideoTime", upTo(60));
        f.put("speedThreshold", upTo(220));
        f.put("tdAlarmAmount", upTo(10));
        f.put("tdAlarmPhotographInterval", upTo(10));
        f.put("tdAlarmSpeedThreshold", upTo(220));
        f.put("tdAlarmVideoTime", upTo(60));
        f.put("videoResolution", upTo(7));
        f.put("volume", upTo(8));
        return f;
    }

    // ---- top-level rules per POST instruction -----------------------------------------------------------

    private static final Rule COUNT = integer(0, MAX_INT);

    static final Map<CommandType, Map<String, Rule>> BODIES = bodies();

    private static Map<CommandType, Map<String, Rule>> bodies() {
        Map<CommandType, Map<String, Rule>> b = new EnumMap<>(CommandType.class);
        b.put(CommandType.ADAS_PARAMS, Map.of("adasParam", ADAS));
        b.put(CommandType.DMS_PARAMS, Map.of("dmsParam", DMS));
        b.put(CommandType.TIMED_PHOTO, Map.of("timingPhoto", object()
                .req("channelOne", flag()).req("channelTwo", flag()).req("channelThree", flag())
                .req("channelFour", flag()).req("channelFive", flag())
                .req("memoryFlag", flag()).req("timeInterval", COUNT).req("timeUnit", flag())));
        b.put(CommandType.CUSTOM_VOICE, Map.of("voiceParam", object()
                .req("count", COUNT).req("voicePath", text(null, false))));
        b.put(CommandType.OUTPUT_CONTROL, Map.of(
                "outputControlSet", object()
                        .req("oilCtrl", flag()).req("openDrainOutputOne", flag()).req("openDrainOutputTwo", flag())
                        .req("v3Out", COUNT).req("v5Out", COUNT),
                // Only in the 8.18 example; no values documented.
                "oilSetType", COUNT));
        b.put(CommandType.BLUETOOTH, Map.of("bluetoothSet", object()
                .req("displayType", flag()).req("interval", COUNT).req("lineType", oneOf(1, 2))
                .req("name", text(null, false)).req("pin", text(DIGITS_1_6, true)).req("restart", flag())));
        b.put(CommandType.FUEL_CALIBRATION, Map.of("scales", list(object()
                .req("oilNo", COUNT).req("oilNumber", decimal()).req("scale", decimal()).req("unit", oneOf(1, 2)))));
        b.put(CommandType.TEMPERATURE_THRESHOLD, Map.of(
                "name", text(null, false),
                // The item fields have no "required" value in the document's table.
                "temperatureParam", list(object().nonEmpty()
                        .opt("high", decimal()).opt("low", decimal()).opt("number", COUNT))));
        b.put(CommandType.LOAD_CALIBRATION, Map.of("loadInfoList", list(object()
                .req("channel", COUNT).req("loadAD", decimal()).req("loadQuality", decimal())
                .req("noLoadAD", decimal()).req("noLoadQuality", decimal()))));
        b.put(CommandType.AIN_CALIBRATION, Map.of("sensorReq", object()
                .req("data", list(object()
                        .req("adValue", decimal()).req("channel", COUNT).req("fuelValue", decimal())
                        .req("fullAdValue", decimal()).req("fullFuelValue", decimal())
                        // unit, name and sensor have no "required" value in the document's table.
                        .opt("unit", oneOf(1, 2))))
                .opt("name", text(null, false))
                .opt("sensor", oneOf(0, 1, 2, 3))));
        // No "required" column in the 8.28 table: each operation is optional, at least one must be sent.
        b.put(CommandType.REMOTE_OPERATE, Map.of("operateTerminal", object().nonEmpty()
                .opt("restart", flag()).opt("factoryReset", flag()).opt("shutDown", flag())));
        return b;
    }

    // ---- entry point --------------------------------------------------------------------------------------

    /**
     * Checks the instruction-specific rules and returns the parameters to forward (numeric strings in POST
     * bodies converted to numbers). GET instructions other than 8.17 are returned unchanged.
     */
    static Map<String, Object> check(CommandType type, Map<String, Object> params) {
        if (type == CommandType.WORK_MODE) {
            workMode(params);
            return params;
        }
        Map<String, Rule> rules = BODIES.get(type);
        if (rules == null) {
            return params;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        params.forEach((key, value) -> {
            Rule rule = rules.get(key);
            out.put(key, rule == null ? value : rule.apply(key, value));
        });
        return out;
    }

    /** 8.17: timeInterval only for workType 7 (seconds) / 9 (minutes), clockTime only for 8. All three are optional. */
    private static void workMode(Map<String, Object> params) {
        int workType = Integer.parseInt(String.valueOf(params.get("workType")).trim());
        if (params.get("timeInterval") != null && workType != 7 && workType != 9) {
            throw invalid("timeInterval", "is only used with workType 7 (seconds) or 9 (minutes)");
        }
        if (params.get("clockTime") != null && workType != 8) {
            throw invalid("clockTime", "is only used with workType 8");
        }
    }
}
