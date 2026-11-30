package org.openride.core

enum class FeatureGroup { SECURITY, LIGHTS, RIDING, CONVENIENCE }

/** Parameter layouts from AimaVehicleControl in the 5.9.6 SDK. */
enum class VehicleFeature(
    val group: FeatureGroup,
    val standardCommand: Int,
    val trailingZero: Boolean = false,
    val queryCommand: Int? = null,
    val momentary: Boolean = false,
    val values: IntRange = 0..1,
) {
    SEAT_LOCK(FeatureGroup.CONVENIENCE, 11, momentary = true),
    BOOT_LOCK(FeatureGroup.CONVENIENCE, 0, momentary = true),
    NATIVE_SENSING(FeatureGroup.SECURITY, 0),
    MUTE(FeatureGroup.SECURITY, 3),
    ALARM(FeatureGroup.SECURITY, 17),
    ALARM_SENSITIVITY(FeatureGroup.SECURITY, 29, queryCommand = 29, values = 0..4),
    AUTO_DEFENSE(FeatureGroup.SECURITY, 9, queryCommand = 14),
    AUTO_POWER_OFF(FeatureGroup.SECURITY, 10, queryCommand = 15, values = 0..65535),
    DEDICATED_MODE(FeatureGroup.SECURITY, 8, true, 9),
    PARKING_POWER_OFF(FeatureGroup.SECURITY, 26, true, 26),
    GUIDE_HOME(FeatureGroup.LIGHTS, 12, queryCommand = 20),
    PROJECTION_LIGHT(FeatureGroup.LIGHTS, 28, queryCommand = 28),
    AUTO_HEADLIGHT(FeatureGroup.LIGHTS, 27),
    SEAT_POWER_ON(FeatureGroup.CONVENIENCE, 19),
    SEAT_SENSOR(FeatureGroup.CONVENIENCE, 41, true),
    SIDE_STAND_POWER_ON(FeatureGroup.CONVENIENCE, 52),
    SIDE_STAND_SENSOR(FeatureGroup.CONVENIENCE, 21, true),
    PUSH_ASSIST(FeatureGroup.RIDING, 23, true),
    ENERGY_RECOVERY(FeatureGroup.RIDING, 22, true, 41, values = 0..3),
    HILL_ASSIST(FeatureGroup.RIDING, 20, true),
    TRACTION_CONTROL(FeatureGroup.RIDING, 18, true),
    DESCENT_ASSIST(FeatureGroup.RIDING, 30, true),
    PRECISE_BATTERY(FeatureGroup.RIDING, 35, true),
    DRIVER_HABIT(FeatureGroup.RIDING, 34, true),
    HEAD_BACK(FeatureGroup.RIDING, 32, true),
    ELECTRONIC_PARKING(FeatureGroup.RIDING, 31, true),
    BLUETOOTH_AUDIO(FeatureGroup.CONVENIENCE, 48),
    LOUDSPEAKER(FeatureGroup.CONVENIENCE, 71),
    BATTERY_CAPACITY(FeatureGroup.CONVENIENCE, 50, queryCommand = 50, values = 11..49),
    SCOOTER_GEAR(FeatureGroup.RIDING, 0, values = 1..3),
    SCOOTER_DISTANCE_UNIT(FeatureGroup.CONVENIENCE, 0),
    SCOOTER_HEADLIGHT(FeatureGroup.LIGHTS, 0),
    CRUISE_CONTROL(FeatureGroup.RIDING, 0),
    FACTORY_RESET(FeatureGroup.CONVENIENCE, 0, momentary = true);

    fun supports(protocol: AimaProtocol): Boolean = when {
        protocol == VehicleProtocol.YADEA_TTP -> this == SEAT_LOCK
        protocol == VehicleProtocol.YADEA_CLASSIC -> this == SEAT_LOCK
        protocol in listOf(VehicleProtocol.YADEA_SCOOTER,VehicleProtocol.YADEA_SCOOTER_TTP) -> this in listOf(
            SCOOTER_GEAR,SCOOTER_DISTANCE_UNIT,SCOOTER_HEADLIGHT,ENERGY_RECOVERY,CRUISE_CONTROL,TRACTION_CONTROL) ||
            (this == FACTORY_RESET && protocol == VehicleProtocol.YADEA_SCOOTER)
        this == BOOT_LOCK -> protocol in listOf(AimaProtocol.V1,AimaProtocol.V2,AimaProtocol.V3_BIND)
        this == NATIVE_SENSING -> protocol in listOf(AimaProtocol.V2,AimaProtocol.V3_BIND)
        this == AUTO_POWER_OFF -> protocol != AimaProtocol.V1
        protocol in listOf(AimaProtocol.STANDARD,AimaProtocol.STANDARD_2_1) -> standardCommand > 0
        else -> this == SEAT_LOCK
    }

    fun standardPayload(value: Int): ByteArray {
        require(standardCommand in 1..127) { "Feature is unavailable on this protocol" }
        require(value in values && (!momentary || value == 1)) { "Invalid vehicle feature value" }
        if(this == AUTO_POWER_OFF) return byteArrayOf(value.toByte(),(value ushr 8).toByte())
        return if(trailingZero) byteArrayOf(value.toByte(), 0) else byteArrayOf(value.toByte())
    }

    val requiresPower: Boolean get() = (trailingZero && this != PARKING_POWER_OFF) || this == BATTERY_CAPACITY
    val choices: List<Int> get() = if(this == AUTO_POWER_OFF) listOf(0,180,300,600) else values.toList()
    fun choices(protocol: VehicleProtocol): List<Int> = if(this == ENERGY_RECOVERY && protocol.brand == VehicleBrand.YADEA) listOf(1,2,3) else choices
    fun canRead(protocol: AimaProtocol): Boolean = if(protocol in listOf(VehicleProtocol.YADEA_SCOOTER,VehicleProtocol.YADEA_SCOOTER_TTP))
        this in listOf(SCOOTER_GEAR,SCOOTER_DISTANCE_UNIT,SCOOTER_HEADLIGHT,ENERGY_RECOVERY,CRUISE_CONTROL)
        else queryCommand != null && protocol in listOf(AimaProtocol.STANDARD,AimaProtocol.STANDARD_2_1)
}

data class FeatureValue(val value: Int, val readBack: Boolean)

class VehicleCommandRejected(val status: Int) : IllegalStateException("Vehicle rejected the setting ($status)")

interface ConfigurableVehicleDriver : AuthenticatedVehicleDriver {
    fun setFeature(feature: VehicleFeature, value: Int): FeatureValue
    fun readFeature(feature: VehicleFeature): FeatureValue
}
