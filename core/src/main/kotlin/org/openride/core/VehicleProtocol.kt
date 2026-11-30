package org.openride.core

enum class VehicleBrand { AIMA, YADEA }

enum class VehicleProtocol(val brand: VehicleBrand = VehicleBrand.AIMA) {
    V1, V2, V3_BIND, STANDARD, STANDARD_2_1, YADEA_TTP(VehicleBrand.YADEA),
    YADEA_CLASSIC(VehicleBrand.YADEA), YADEA_SCOOTER(VehicleBrand.YADEA), YADEA_SCOOTER_TTP(VehicleBrand.YADEA);

    val supportsPowerControl: Boolean get() = this !in listOf(YADEA_SCOOTER,YADEA_SCOOTER_TTP)
    val supportsFind: Boolean get() = this !in listOf(YADEA_SCOOTER,YADEA_SCOOTER_TTP)
}
