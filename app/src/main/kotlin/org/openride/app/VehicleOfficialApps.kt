package org.openride.app

import org.openride.core.VehicleBrand

internal val VehicleBrand.officialPackage: String get() = when(this) {
    VehicleBrand.AIMA -> "com.adb.useroperation"
    VehicleBrand.YADEA -> "com.yadea.smartmoto"
}

internal val VehicleBrand.officialAppName: String get() = when(this) {
    VehicleBrand.AIMA -> "爱玛出行"
    VehicleBrand.YADEA -> "雅迪智行"
}
