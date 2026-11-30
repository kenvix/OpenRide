package org.openride.core

enum class VehicleBrand { AIMA, YADEA }

enum class VehicleProtocol(val brand: VehicleBrand = VehicleBrand.AIMA) {
    V1, V2, V3_BIND, STANDARD, STANDARD_2_1, YADEA_TTP(VehicleBrand.YADEA)
}
