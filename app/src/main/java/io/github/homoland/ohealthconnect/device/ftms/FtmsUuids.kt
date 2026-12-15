package io.github.homoland.ohealthconnect.device.ftms

import java.util.UUID

/** Standard Bluetooth SIG FTMS / HRS and Life Fitness proprietary UUID constants. */
object FtmsUuids {
    private const val SIG_BASE_SUFFIX = "-0000-1000-8000-00805f9b34fb"

    fun sig16(shortHex: String): UUID =
        UUID.fromString("0000${shortHex.lowercase().padStart(4, '0')}$SIG_BASE_SUFFIX")

    val FTMS_SERVICE: UUID = sig16("1826")
    val FITNESS_MACHINE_FEATURE: UUID = sig16("2acc")
    val TREADMILL_DATA: UUID = sig16("2acd")
    val CROSS_TRAINER_DATA: UUID = sig16("2ace")
    val STEP_CLIMBER_DATA: UUID = sig16("2acf")
    val STAIR_CLIMBER_DATA: UUID = sig16("2ad0")
    val ROWER_DATA: UUID = sig16("2ad1")
    val INDOOR_BIKE_DATA: UUID = sig16("2ad2")
    val TRAINING_STATUS: UUID = sig16("2ad3")
    val FITNESS_MACHINE_CONTROL_POINT: UUID = sig16("2ad9")
    val FITNESS_MACHINE_STATUS: UUID = sig16("2ada")
    val FTMS_EXT_NOTIFY_CHAR: UUID = UUID.fromString("8a998074-2202-4a82-9bf3-c9f3c2044955")

    val HRS_SERVICE: UUID = sig16("180d")
    val HR_MEASUREMENT: UUID = sig16("2a37")
    val BODY_SENSOR_LOCATION: UUID = sig16("2a38")
    val CCCD: UUID = sig16("2902")

    val CSC_SERVICE: UUID = sig16("1816")
    val CSC_MEASUREMENT: UUID = sig16("2a5b")
    val CYCLING_POWER_SERVICE: UUID = sig16("1818")
    val CYCLING_POWER_MEASUREMENT: UUID = sig16("2a63")

    val LIFE_FITNESS_CONTROL_SERVICE: UUID = UUID.fromString("fb694b90-f49e-4597-8306-171bba78f846")
    val LF_CURRENT_STATE: UUID = UUID.fromString("5da551de-9cb2-11e5-8994-feff819cdc9f")
    val LF_CLIENT_MESSAGE: UUID = UUID.fromString("5da558dc-9cb2-11e5-8994-feff819cdc9f")
    val LF_WORKOUT_SUMMARY: UUID = UUID.fromString("5da552a6-9cb2-11e5-8994-feff819cdc9f")
    val LF_CONSOLE_NOTIFICATION: UUID = UUID.fromString("5da55aa8-9cb2-11e5-8994-feff819cdc9f")
    val LF_PRESET_SUMMARY: UUID = UUID.fromString("5da569e2-9cb2-11e5-8994-feff819cdc9f")

    val LIFE_FITNESS_SERVICE: UUID = UUID.fromString("fb694b91-f49e-4597-8306-171bba78f846")
    val USER_FIRST_NAME: UUID = sig16("2a8a")
    val USER_LAST_NAME: UUID = sig16("2a90")
    val USER_EMAIL: UUID = sig16("2a87")
    val USER_AGE: UUID = sig16("2a80")
    val USER_GENDER: UUID = sig16("2a8c")
    val USER_LANGUAGE: UUID = sig16("2aa2")
    val USER_HMAC: UUID = UUID.fromString("5da54cf2-9cb2-11e5-8994-feff819cdc9f")
    val USER_MEASUREMENT_UNIT: UUID = UUID.fromString("ce78e85e-9cb6-11e5-8994-feff819cdc9f")
    val USER_WEIGHT: UUID = sig16("2a98")
    val USER_HEIGHT: UUID = sig16("2a8e")

    const val FTMS_GENERIC_MODEL = "FTMS_GENERIC"
    const val FTMS_GENERIC_NAME = "通用有氧器材 (FTMS)"
    const val OPPO_TREADMILL_DEVICE_TYPE = 6
    const val OPPO_TREADMILL_RUN_MODE = 10
    val OPPO_TREADMILL_DEVICE_TYPES = setOf(OPPO_TREADMILL_DEVICE_TYPE, OPPO_TREADMILL_RUN_MODE)
    const val OPPO_INDOOR_RUN_SPORT_MODE = 21
    const val OPPO_INDOOR_WALK_SPORT_MODE = 19
    const val OPPO_TREADMILL_CLIMB_SPORT_MODE = 234
}

enum class FtmsTreadmillMode(val sportMode: Int, val labelZh: String) {
    INDOOR_RUN(FtmsUuids.OPPO_INDOOR_RUN_SPORT_MODE, "室内跑步"),
    INDOOR_WALK(FtmsUuids.OPPO_INDOOR_WALK_SPORT_MODE, "室内健走"),
    TREADMILL_CLIMB(FtmsUuids.OPPO_TREADMILL_CLIMB_SPORT_MODE, "跑步机爬坡"),
    ;

    companion object {
        fun fromSportMode(mode: Int): FtmsTreadmillMode =
            entries.firstOrNull { it.sportMode == mode } ?: INDOOR_RUN
    }
}

enum class FtmsMachineType(
    val oppoSportMode: Int,
    val labelZh: String,
    val dataCharUuid: UUID?,
    val advertBitMask: Int = 0,
    val oppoFreqSeriesKey: String? = null,
) {
    TREADMILL(21, "跑步机", FtmsUuids.TREADMILL_DATA, advertBitMask = 0x0001, oppoFreqSeriesKey = "frequency"),
    CROSS_TRAINER(32, "椭圆机", FtmsUuids.CROSS_TRAINER_DATA, advertBitMask = 0x0002, oppoFreqSeriesKey = "ellipticalFreq"),
    STEP_CLIMBER(232, "踏步机", FtmsUuids.STEP_CLIMBER_DATA, advertBitMask = 0x0004),
    STAIR_CLIMBER(232, "爬楼机", FtmsUuids.STAIR_CLIMBER_DATA, advertBitMask = 0x0008),
    ROWER(33, "划船机", FtmsUuids.ROWER_DATA, advertBitMask = 0x0010, oppoFreqSeriesKey = "rowingFreq"),
    INDOOR_BIKE(34, "动感单车", FtmsUuids.INDOOR_BIKE_DATA, advertBitMask = 0x0020),
    UNKNOWN(21, "有氧器材", null, advertBitMask = 0);

    val isClimber: Boolean
        get() = this == STAIR_CLIMBER || this == STEP_CLIMBER

    val usesCadenceLabel: Boolean
        get() = this == CROSS_TRAINER || this == INDOOR_BIKE || isClimber

    companion object {
        val dataTypes: List<FtmsMachineType> = entries.filter { it.dataCharUuid != null }

        fun fromAdvertBitmap(bitmap: Int): FtmsMachineType? =
            dataTypes.firstOrNull { (bitmap and it.advertBitMask) != 0 }

        fun fromDataCharUuid(uuid: UUID): FtmsMachineType? =
            dataTypes.firstOrNull { it.dataCharUuid == uuid }
    }
}

enum class FtmsVendor {
    LIFE_FITNESS,
    GENERIC,
}
