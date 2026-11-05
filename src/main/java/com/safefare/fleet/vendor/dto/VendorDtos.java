package com.safefare.fleet.vendor.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * Endpoint-specific GPSTrackTech payloads. Field names follow the vendor exactly, including its typos
 * ({@code activationTme}, {@code drvingMileage}). Unknown fields are ignored. The device
 * {@code serviceCode} ("APP Login password") is intentionally absent from every read type.
 */
public final class VendorDtos {

    private VendorDtos() {
    }

    // ---- 1.x devices -------------------------------------------------------------------------------

    /** 1.1 response, 1.4, 1.5, 1.8, 2.6 vehicleList items. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Vehicle(Long vehicleId, Long groupId, String plate, String plateColor, Integer vehicleType, String sim,
                          String terminalNo, String terminalType, Integer cameraNum, String cameraLine, Integer protocol,
                          String remark, String drivingLicense, String activationTme, String expireDate,
                          String insuranceDueDate, String maintainDate, String driverName, String driverCard,
                          String driverPhone, Integer driverGender, String driverRemark, String createTime,
                          String updateTime, Integer vehicleTypeEnum, String frameNo) {
    }

    /** 1.1 / 1.2 request body. {@code vehicleId} is set only for 1.2. Null fields are omitted. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VehicleWrite(Long vehicleId, Long groupId, String plate, String plateColor, Integer vehicleType,
                               String sim, String terminalNo, String terminalType, Integer cameraNum, Integer protocol,
                               String serviceCode, String remark, String drivingLicense, String insuranceDueDate,
                               String maintainDate, String driverName, String driverCard, String driverPhone,
                               Integer driverGender, String driverRemark, String frameNo) {
    }

    /** 1.6 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TerminalType(String name, List<ProtocolOption> protocols) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProtocolOption(String value, Integer key) {
    }

    /** 1.7 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ObjectType(Integer id, String en) {
    }

    // ---- 2.x groups --------------------------------------------------------------------------------

    /** 2.4, 2.5 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Group(Long groupId, String groupName, String email, String phone) {
    }

    /** 2.6 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record GroupWithVehicles(Long groupId, String groupName, String email, String phone,
                                    List<Vehicle> vehicleList) {
    }

    /** 2.1 / 2.2 request body. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record GroupWrite(Long groupId, String groupName, String email, String phone, Long userId) {
    }

    // ---- 3.x location and track --------------------------------------------------------------------

    /** 3.1 request: queryType "0" device name, "1" device ID (terminal number). */
    public record RealTimeQuery(String queryType, List<String> queryParams) {
    }

    /** 3.1 response data. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RealTimeInfo(String requestTime, Integer bkdCount, Integer onlineNum, Integer offlineNum,
                               List<RealTimeVehicle> list) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RealTimeVehicle(Long vehicleId, Long groupId, String plate, String terminalNo, String groupName,
                                  String expireDate, Integer vehicleState, Double lon, Double lat, Double mileage,
                                  Double speed, String driverName, Integer posState, String devTime, String formatTime,
                                  String power, Integer gsmSin, Integer netModel, Integer gsmSinMode, Integer accState,
                                  String alarm, String videoAlarm, Integer direct, Double high, Double recorderSpeed,
                                  Integer videoType, Integer vehicleTypeEnum, Integer protocol, Integer expired,
                                  Integer loadStatus, Double loadValue, Double wholeWeigh, Double loadWeigh,
                                  String temperature, String humidity, Double firstOilScale, Double firstOilMete,
                                  Double secondOilScale, Double secondOilMete) {
    }

    /** 3.2 response data. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Track(TrackBaseInfo baseInfo, List<TrackPoint> trackList, Integer trackTotal,
                        Double relativeMileage, String runTime, String firstTime, String lastTime) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TrackBaseInfo(Long vehicleId, Long groupId, String plate, String terminalNo, String terminalType) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TrackPoint(Long vehicleId, String driver, String devTime, Double lon, Double lat, Double speed,
                             Integer direct, Double mileage, Double relativeMileage, Integer accState,
                             Integer positionState, Integer stopTime, Integer runState, String sensorState,
                             Integer loadStatus, Double sensorSpeed, String temperature, Integer returnPass,
                             String typeAlarm, Integer alarmSource, String alarmLevel, Integer alarmLevelInt,
                             Integer timeSecond, Integer pointType, String power) {
    }

    // ---- 5.x alarms --------------------------------------------------------------------------------

    /** 5.1 / 5.8 request (5.4 has no time range). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AlarmQuery(List<Integer> ids, Integer pageNumber, Integer pageSize, List<String> queryParams,
                             Integer queryType, String startTime, String endTime) {
    }

    /** 5.1 response item (active safety / AI events). {@code alarmId} is the stable vendor id. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AdasAlarm(String alarmId, Long vehicleId, String deviceId, String deviceName, String group,
                            Integer alarmType, String alarmName, String alarmTime, Integer mediaType, String filePath,
                            String aviPath, String imagePath, String deviceType, String duration, String driverName,
                            String speed, String lon, String lat) {
    }

    /** 5.4 / 5.8 response item (routine alarms). No vendor id; alarmType is a label. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RoutineAlarm(String deviceName, String deviceId, String group, String alarmType, String startTime,
                               String endTime, String speed, String direction, String mileage, String lonAndLat,
                               String timeOfDuration) {
    }

    /** 5.7 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AlarmType(String label, Integer id, Integer type, String value) {
    }

    /** 1.9 request body. */
    public record VehicleTransfer(List<Long> vehicleIds, Long groupId, Long oldUserId, Long newUserId) {
    }

    // ---- 4.x video ---------------------------------------------------------------------------------

    /** 4.1 request: queryType 0 device name, 1 device ID. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecordQuery(String startTime, String endTime, Integer queryType, String queryParam, Integer channelNo) {
    }

    /** 4.1 response data. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RecordList(List<RecordFile> listFile) {
    }

    /** 4.1 item; begintime / endtime are compact yyyyMMddHHmmss. The document spells the size both ways. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RecordFile(String deviceId, Integer channel, String begintime, String endtime, Integer datatype,
                             Integer codetype, @JsonAlias({"fileSzie", "fileSize"}) Double fireSize) {
    }

    /** 4.4 request body. */
    public record FtpUpload(String startTime, String endTime, Integer queryType, String queryParam, Integer channel,
                            Integer datatype, Integer codetype) {
    }

    /** 4.4 response data. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FtpUploadTicket(String uuid) {
    }

    /** 4.5 response data: status 0 success (url set), 1 failure, 2 in progress, 3 no record. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UploadResult(String url, Integer status) {
    }

    /** 4.7 response data (valid for five minutes; never stored). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AvSdkToken(String tempTk, String createTime) {
    }

    // ---- 5.2 - 5.6 reports -------------------------------------------------------------------------

    /** 5.2 / 5.3 / 5.5 / 5.6 request (5.3 adds type: 0 image, 1 video). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ReportQuery(String startTime, String endTime, Integer pageNumber, Integer pageSize,
                              List<String> queryParams, Integer queryType, Integer type) {
    }

    /**
     * 5.2 parking and 5.5 driving items. The 5.2 example shows "drivingTime" while its field table names
     * "parkingTime"; both are accepted.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ActivityPeriod(String deviceName, String deviceId, String deviceType, String group, String startTime,
                                 String endTime, @JsonAlias({"parkingTime", "drivingTime"}) String duration) {
    }

    /** 5.6 item (vendor spells drvingMileage). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MileageRow(String deviceName, String deviceId, String group, String plateColor, String drvingMileage,
                             String startMileage, String endMileage, String startTime, String endTime) {
    }

    /** 5.3 item. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MediaItem(String deviceId, String deviceName, String group, Integer channel, Integer multiType,
                            String operatorUser, String operatorTime, Double lon, Double lat, String startTime,
                            String endTime, String filePath, Integer mediaType, String previewPath) {
    }

    // ---- 6.x vendor users --------------------------------------------------------------------------

    /** 6.1 / 6.2 / 6.5 response data. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VendorUser(Long userId, String userName, Long parentId, String email, String phone, String whiteIp,
                             String remark) {
    }

    /** 6.4 tree node. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VendorUserNode(Long id, Long parentId, Integer weight, String name, String userName, String phone,
                                 String email, List<VendorUserNode> children) {
    }

    /** 6.1 request body. The password is forwarded and never stored. */
    public record VendorUserCreate(String userName, String email, String password, String phone, Long parentId) {
    }

    /** 6.2 request body. */
    public record VendorUserUpdate(Long id, String userName, String email, String phone) {
    }

    // ---- 7.1 renewal -------------------------------------------------------------------------------

    public record Recharge(Integer year, List<String> queryParams, Integer queryType) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RechargeResult(@JsonAlias({"Coins", "coins"}) Double coins, Integer successCount) {
    }

    // ---- 8.x commands ------------------------------------------------------------------------------

    /** 8.2 / 8.4 result item. resultResponse is an object (8.1 attributes) or a raw string. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CommandResult(String commandNo, String result, JsonNode resultResponse, Integer cmdType,
                                String failResult, String plate, Long vehicleId) {
    }

    /** 8.4 request body. */
    public record CommandNoList(List<String> commandNoList) {
    }

    /** 8.30 item. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PassThroughData(String id, String vehicleId, String messageType, String content, String createTime,
                                  String updateTime) {
    }

    // ---- 9.x / 10.6 voices -------------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Voice(Long id, String name, Double fileSize, String path, Long userId, Integer importType,
                        String createTime, String ftpPath) {
    }

    // ---- 10.x electronic fences --------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PathPoint(Long pathId, Integer pointId, Double oriLon, Double oriLat) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SpeedLimit(String timeRange, String inSpeedLimit) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Broadcast(Integer ruleType, String text, Integer displayUsage, Integer playCount, Long voiceId) {
    }

    /** 10.1 / 10.2 response item. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Path(Long pathId, String pathName, Integer global, Integer pathType, String ruleType, Long userId,
                       Integer param, Integer maxSpeed, SpeedLimit paramText, String color, Integer areaType,
                       List<PathPoint> pointList, Integer selectType, String selectIds, List<Broadcast> issued,
                       Integer threshold) {
    }

    /** 10.3 / 10.4 request body ({@code pathId} only for 10.4). color is the palette index "0".."5". */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PathWrite(Long pathId, String pathName, Integer pathType, String ruleType, Integer param,
                            Integer maxSpeed, SpeedLimit paramText, String color, Integer areaType,
                            List<PathPoint> pointList, Integer selectType, String selectIds, List<Broadcast> issued,
                            Integer threshold) {
    }

    // ---- 6.6 current vendor user (key owner) -------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CurrentUser(@JsonProperty("userId") Long userId, String userName, Long parentId, String email,
                              String phone, String whiteIp, String remark) {
    }
}
