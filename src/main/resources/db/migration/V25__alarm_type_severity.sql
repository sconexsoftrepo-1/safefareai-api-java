-- Alarm type severities on the 1-4 scale: 1 severe (API name CRITICAL), 2 moderate, 3 general, 4 notice.
-- The vendor's alarm dictionary has no severity, so every type had the column default 3. The vendor sync
-- (ReferenceService.upsertAlarmTypes) never writes default_severity, so these values survive re-syncs.
-- Only default_severity of alarm_types changes. Stored alarms and notifications keep their own severity;
-- new alarms copy the type's value when first stored. Sample DEMO types 901-903 are not touched.
-- Ids that do not exist in a database are simply not updated.

-- 1 = severe (shown as CRITICAL): 21 types
--       21  Collision
--       25  SOS(Driver)
--       38  Fatigue Driving
--       44  Rollover Alarm
--       95  SOS(Passenger)
--      118  Fall alarm
--      143  Manual Panic Alert Trigger
--      144  Vehicle Anti-theft
--      200  Tired
--      206  Forward Collision
--      208  Pedestrian Collision
--      229  No Driver Detected
--      327  SOS(Adas)
--      332  Closed Eyes
--      335  SOS(IPC)
--      340  Rollover
--      342  Collision(Gsensor)
--      346  Driving under the influence
--      347  Driving while intoxicated
--      352  Fire Detection
--      362  Child Presence Detection
UPDATE dbo.alarm_types SET default_severity = 1, updated_at = SYSUTCDATETIME()
 WHERE id IN (21, 25, 38, 44, 95, 118, 143, 144, 200, 206, 208, 229, 327, 332, 335, 340, 342, 346, 347, 352,
               362)
   AND default_severity <> 1;
GO

-- 2 = moderate: 80 types
--        2  Off Route
--        3  Route Overspeed
--       10  Area Overspeed
--       11  Power Supply Low Voltage
--       12  Power Supply Down
--       13  GPS Antenna Open Circuit
--       15  Illegal Remove
--       17  Overspeed
--       28  Camera Missing
--       33  Storage Failure
--       43  GNSS Antenna Short Circuit
--       45  Oil Theft
--       46  Tire Pressure
--       47  ODB Abnormal
--       55  High Temperature
--       56  Low Temperature
--       57  Overload
--       59  Illegal Start
--       60  Illegal Move
--       84  Harsh Cornering
--       85  Harsh Acceleration
--       86  Harsh Braking
--       99  Pet Emergencies
--      102  Logical Overload
--      103  Low Body Temperature
--      104  High Body Temperature
--      105  Low Blood Oxygen
--      106  Low Heart Rate
--      107  High Heart Rate
--      109  Unscheduled Stop within Geofence
--      110  Unscheduled Stop on Route
--      116  Offline
--      125  SIM Card Replacement
--      126  Power OFF
--      128  Tamper Detection
--      132  Fake Base Statlion Detection
--      133  Enclosure Open
--      137  Sharp Turn Left
--      138  Sharp Turn Right
--      139  Tilt
--      140  Sudden Lane Departure
--      141  Vehicle Dynamic Stability Alarm
--      142  Vehicle Angle Abnormality
--      149  Phone Calling
--      151  Harsh Breaking
--      152  Tire Leak Detected
--      153  High Tire Pressure
--      154  Low Tire Pressure
--      155  High Tire Temperature
--      158  Safety Lock Opens
--      201  Phone Call
--      202  Smoke
--      207  Road Departure
--      209  Coverning Camera
--      213  Fasten Seat Belt
--      215  Front Car Close Distance
--      232  Hands OFF Steering Wheel
--      233  Driver Behavior Monitoring Function Failure
--      304  Harsh Acceleration(Adas)
--      305  Harsh Braking(Adas)
--      306  Harsh Cornering(Adas)
--      314  Not Looking Ahead For A Long Time
--      315  Infrared Blocking
--      316  Driver Assistance Function Failure
--      317  Overtime Driving
--      320  Right Rear Approach
--      321  Forward Approach
--      324  Rear Approach
--      325  OverSpeed(Adas)
--      330  Left Rear Approach
--      331  Abnormal Driver ID
--      334  No card swiped alarm
--      338  Fuel Theft
--      341  Watch for Pedestrians
--      345  Alcohol test unfinished
--      348  Refuse alcohol test
--      349  Camera Blocked
--      353  Instructor Brake Alarm(Media)
--      361  Lock Open
--   100001  Passenger Count Mismatch
UPDATE dbo.alarm_types SET default_severity = 2, updated_at = SYSUTCDATETIME()
 WHERE id IN (2, 3, 10, 11, 12, 13, 15, 17, 28, 33, 43, 45, 46, 47, 55, 56, 57, 59, 60, 84,
               85, 86, 99, 102, 103, 104, 105, 106, 107, 109, 110, 116, 125, 126, 128, 132, 133, 137, 138, 139,
               140, 141, 142, 149, 151, 152, 153, 154, 155, 158, 201, 202, 207, 209, 213, 215, 232, 233, 304, 305,
               306, 314, 315, 316, 317, 320, 321, 324, 325, 330, 331, 334, 338, 341, 345, 348, 349, 353, 361, 100001)
   AND default_severity <> 2;
GO

-- 3 = general: 28 types
--        7  Exit Area
--        9  Entry Area
--       14  Vibration
--       92  Idling(Over 10 minutes)
--       93  Leave Geofence
--       94  Enter Geofence
--      108  Device Idling Alarm
--      111  Geofence Boundary Entry
--      112  Geofence Boundary Exit
--      115  Separate
--      117  Parking Overstay
--      121  Enter GPS Blind Zone
--      124  Low Power Protection
--      127  Airplane Mode Activation
--      129  Door Detection
--      130  Battery Low Power Shutdown
--      134  Internal Low Battery
--      145  Button-activated Alert Upload
--      146  Enter Geofence
--      147  Exit Geofence
--      150  Network Alarm
--      156  TPMS Sensor Low Battery
--      157  TPMS Sensor Signal Lost
--      231  Driver Change
--      328  Vibration(Adas)
--      329  Not Wearing Mask
--      333  Yawn
--      339  Refueling
UPDATE dbo.alarm_types SET default_severity = 3, updated_at = SYSUTCDATETIME()
 WHERE id IN (7, 9, 14, 92, 93, 94, 108, 111, 112, 115, 117, 121, 124, 127, 129, 130, 134, 145, 146, 147,
               150, 156, 157, 231, 328, 329, 333, 339)
   AND default_severity <> 3;
GO

-- 4 = notice: 40 types
--       58  Light
--       87  Engine Start
--       88  Engine OFF
--       89  Engine Idling On
--       90  Engine Idling OFF
--       91  Engine Stop
--       96  Full Charge
--       97  Remaining Power 50%
--       98  Remaining Power 20%
--      100  Power ON
--      101  Power OFF
--      113  Stopping
--      114  Approaching
--      122  Exit GPS Blind Zone
--      123  Gps First Fix
--      131  Voice
--      135  Low Power Mode Activation
--      136  Charger Connection
--      148  SMS Alarm
--      159  Engine ON
--      160  Engine OFF
--      226  Road Sign Recognition Event
--      227  Active Capture
--      230  Automatic Capture
--      322  Engine Start(Adas)
--      323  Engine OFF(Adas)
--      326  Human Detection
--      336  Face Counting
--      337  Driver identification
--      343  The car ahead is moving away
--      344  Alcohol test normal
--      350  Motion Detection
--      351  Vehicle Detection
--      354  DIN_L2
--      355  DIN_H2
--      356  Left-turn
--      357  Right-turn
--      358  DIN_L1
--      359  DIN_H4
--      360  DIN_H1
UPDATE dbo.alarm_types SET default_severity = 4, updated_at = SYSUTCDATETIME()
 WHERE id IN (58, 87, 88, 89, 90, 91, 96, 97, 98, 100, 101, 113, 114, 122, 123, 131, 135, 136, 148, 159,
               160, 226, 227, 230, 322, 323, 326, 336, 337, 343, 344, 350, 351, 354, 355, 356, 357, 358, 359, 360)
   AND default_severity <> 4;
GO
