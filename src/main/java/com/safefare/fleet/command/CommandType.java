package com.safefare.fleet.command;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Terminal instructions (API_EN.pdf 8.x). GET instructions take scalar query parameters; POST
 * instructions take a JSON body whose top-level keys are listed here and whose nested objects are
 * forwarded unchanged (the document defines their fields). {@code terminalNo} / {@code vehicleId} are
 * filled by the BFF from the selected devices and must not be passed.
 * <p>
 * Critical instructions act on the vehicle's power, fuel or firmware state, or open a microphone; they
 * need the {@code command.critical} permission and {@code confirm=true}.
 * <p>
 * Nested POST bodies are checked against the document by {@link CommandParams}. 8.25-8.28 only work on watch
 * devices; the BFF has no reliable device-type data, so the vendor's failList decides. A tracked result that
 * is still not final after 30 minutes becomes TIMEOUT for every instruction except {@link #FUEL_CALIBRATION}.
 */
public enum CommandType {

    PROPERTIES_QUERY("8.1", "/command/propertiesQuery", false, false, true, List.of(), List.of(), Map.of()),
    WAKE_UP("8.3", "/command/wakenDevice", false, false, false, List.of(), List.of(), Map.of()),
    TEXT_MESSAGE("8.5", "/command/textDownload", false, false, false, List.of("text"), List.of(),
            Map.of("text", "^.{1,200}$")),
    ADAS_PARAMS("8.6", "/command/adasParamSet", true, false, false, List.of("adasParam"), List.of(), Map.of()),
    DMS_PARAMS("8.7", "/command/dmsParamSet", true, false, false, List.of("dmsParam"), List.of(), Map.of()),
    MILEAGE_RESET("8.8", "/command/vehicleOdometerReadSet", false, true, false, List.of("text"), List.of(),
            Map.of("text", "^\\d{1,9}(\\.\\d{1,3})?$")),
    /** oilSetType 1 disconnect oil and electricity, 2 connect, 3 terminal reset. */
    OIL_ELECTRIC("8.9", "/command/oilElectricSet", false, true, false, List.of("oilSetType"), List.of(),
            Map.of("oilSetType", "^[123]$")),
    /** text "speedKmh,durationSeconds". */
    OVERSPEED("8.10", "/command/travelParamSet", false, false, false, List.of("text"), List.of(),
            Map.of("text", "^\\d{1,3},\\d{1,5}$")),
    /** text "engineOnSeconds,engineOffSeconds" (0 = not applicable). */
    REPORT_INTERVAL("8.11", "/command/backParamSet", false, false, false, List.of("text"), List.of(),
            Map.of("text", "^\\d{1,6},\\d{1,6}$")),
    /** text "channel(0-16),resolution(1-8)". */
    INSTANT_PHOTO("8.12", "/command/instantShot", false, false, false, List.of("text"), List.of(),
            Map.of("text", "^([0-9]|1[0-6]),[1-8]$")),
    TIMED_PHOTO("8.13", "/command/timingPhotoSet", true, false, false, List.of("timingPhoto"), List.of(), Map.of()),
    CUSTOM_VOICE("8.14", "/command/customVoiceDownLoad", true, false, false, List.of("voiceParam"), List.of(), Map.of()),
    /** text "rearSeconds(1-10),sideRearSeconds(1-10)". */
    BSD_PARAMS("8.15", "/command/bsdParamSet", false, false, false, List.of("text"), List.of(),
            Map.of("text", "^([1-9]|10),([1-9]|10)$")),
    /** text "8:00" or "-8:00". */
    TIMEZONE("8.16", "/command/timezoneSet", false, false, false, List.of("text"), List.of(),
            Map.of("text", "^-?\\d{1,2}:\\d{2}$")),
    /**
     * timeInterval only with workType 7 (seconds) or 9 (minutes), clockTime hh:mm:ss only with workType 8 (checked in
     * {@link CommandParams}); smartModeParam "1555,1400,1600,1800;20" = up to 4 hhmm times and a duration in seconds.
     */
    WORK_MODE("8.17", "/command/workModeCodeSet", false, false, false, List.of("workType"),
            List.of("timeInterval", "clockTime", "smartModeParam"),
            Map.of("workType", "^([1-9]|1[0-2])$",
                    "timeInterval", "^[1-9]\\d{0,8}$",
                    "clockTime", "^([01]\\d|2[0-3]):[0-5]\\d:[0-5]\\d$",
                    "smartModeParam", "^([01]\\d|2[0-3])[0-5]\\d(,([01]\\d|2[0-3])[0-5]\\d){0,3};\\d{1,9}$")),
    OUTPUT_CONTROL("8.18", "/command/outputControlSet", true, true, false, List.of("outputControlSet"),
            List.of("oilSetType"), Map.of()),
    BLUETOOTH("8.19", "/command/bluetoothSet", true, false, false, List.of("bluetoothSet"), List.of(), Map.of()),
    FUEL_CALIBRATION("8.20", "/command/fuelSet", true, false, false, List.of("scales"), List.of(), Map.of()),
    /** The 8.21 table marks name as required. */
    TEMPERATURE_THRESHOLD("8.21", "/command/temperatureSet", true, false, false, List.of("name", "temperatureParam"),
            List.of(), Map.of()),
    LOAD_CALIBRATION("8.22", "/command/loadSet", true, false, false, List.of("loadInfoList"), List.of(), Map.of()),
    AIN_CALIBRATION("8.23", "/command/ainSet", true, false, false, List.of("sensorReq"), List.of(), Map.of()),
    /** text: phone number the device calls back so the caller can listen in. */
    LISTEN_IN("8.24", "/command/phoneMonitor", false, true, false, List.of("text"), List.of(),
            Map.of("text", "^\\+?[0-9]{3,20}$")),
    LOCATION_INTERVAL("8.25", "/command/locationIntervalSet", false, false, false, List.of("timeInterval"), List.of(),
            Map.of("timeInterval", "^\\d{1,6}$")),
    LOCATION_NOW("8.26", "/command/locationInfoGet", false, false, false, List.of(), List.of(), Map.of()),
    SOS_CALL("8.27", "/command/requestCallSos", false, false, false, List.of(), List.of(), Map.of()),
    REMOTE_OPERATE("8.28", "/command/remoteOperateTerminal", true, true, false, List.of("operateTerminal"), List.of(),
            Map.of()),
    PASSTHROUGH("8.29", "/command/passThroughSet", false, true, false, List.of("passThroughType", "content"), List.of(),
            Map.of("passThroughType", "^\\d{1,5}$", "content", "^[0-9A-Fa-f]{2,2000}$"));

    /** Description for clients (GET /commands/types). */
    public record Definition(CommandType type, String section, String vendorPath, String method, boolean critical,
                             boolean singleDevice, List<String> required, List<String> optional,
                             Map<String, String> formats) {
    }

    private final String section;
    private final String vendorPath;
    private final boolean post;
    private final boolean critical;
    private final boolean singleDevice;
    private final List<String> required;
    private final List<String> optional;
    private final Map<String, Pattern> formats;

    CommandType(String section, String vendorPath, boolean post, boolean critical, boolean singleDevice,
                List<String> required, List<String> optional, Map<String, String> formats) {
        this.section = section;
        this.vendorPath = vendorPath;
        this.post = post;
        this.critical = critical;
        this.singleDevice = singleDevice;
        this.required = required;
        this.optional = optional;
        Map<String, Pattern> compiled = new LinkedHashMap<>();
        formats.forEach((k, v) -> compiled.put(k, Pattern.compile(v)));
        this.formats = Map.copyOf(compiled);
    }

    public String section() {
        return section;
    }

    public String vendorPath() {
        return vendorPath;
    }

    public boolean post() {
        return post;
    }

    public boolean critical() {
        return critical;
    }

    public boolean singleDevice() {
        return singleDevice;
    }

    public List<String> required() {
        return required;
    }

    public List<String> optional() {
        return optional;
    }

    public Map<String, Pattern> formats() {
        return formats;
    }

    /** The registered type for a stored code, or null for codes recorded before this registry (e.g. INSTANT_SHOT). */
    public static CommandType fromCode(String code) {
        if (code == null) {
            return null;
        }
        try {
            return valueOf(code);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public Definition definition() {
        Map<String, String> f = new LinkedHashMap<>();
        formats.forEach((k, v) -> f.put(k, v.pattern()));
        return new Definition(this, section, vendorPath, post ? "POST" : "GET", critical, singleDevice, required,
                optional, f);
    }
}
