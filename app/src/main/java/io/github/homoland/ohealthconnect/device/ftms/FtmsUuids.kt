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
}

enum class FtmsMachineType(
    val oppoSportMode: Int,
    val labelZh: String,
    val dataCharUuid: UUID?,
) {
    TREADMILL(21, "跑步机", FtmsUuids.TREADMILL_DATA),
    CROSS_TRAINER(32, "椭圆机", FtmsUuids.CROSS_TRAINER_DATA),
    ROWER(33, "划船机", FtmsUuids.ROWER_DATA),
    INDOOR_BIKE(34, "动感单车", FtmsUuids.INDOOR_BIKE_DATA),
    STEP_CLIMBER(232, "踏步机", FtmsUuids.STEP_CLIMBER_DATA),
    STAIR_CLIMBER(232, "爬楼机", FtmsUuids.STAIR_CLIMBER_DATA),
    UNKNOWN(21, "有氧器材", null),
}

enum class FtmsVendor {
    LIFE_FITNESS,
    GENERIC,
}
