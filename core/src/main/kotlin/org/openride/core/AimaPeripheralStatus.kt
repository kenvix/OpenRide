package org.openride.core

enum class AimaPeripheralQuery(val command: Int) { RGB(59), MATRIX(58), VOICE(63), DRIVING(33), RADAR(54) }

data class AimaPeripheralRead(val query: AimaPeripheralQuery, val target: Int = 0, val subtype: Int = 0) {
    init {
        require(when(query) {
            AimaPeripheralQuery.RGB -> target in 1..4 && subtype == 0
            AimaPeripheralQuery.MATRIX -> target in 1..2 && subtype in listOf(0,1,2,96,97,98) && (target == 2 || subtype < 3)
            AimaPeripheralQuery.VOICE, AimaPeripheralQuery.DRIVING, AimaPeripheralQuery.RADAR -> target == 0 && subtype == 0
        })
    }
}

sealed interface AimaPeripheralStatus {
    data class Rgb(val target: Int, val red: Int? = null, val green: Int? = null, val blue: Int? = null,
        val colorIndex: Int? = null, val effect: Int? = null, val theme: Int? = null,
        val mode: Int? = null, val energySaving: Int? = null) : AimaPeripheralStatus
    data class Matrix(val normal: Int? = null, val boot: Int? = null, val off: Int? = null,
        val brightness: Int? = null, val workMode: Int? = null, val bluetoothVolume: Int? = null,
        val energyMode: Int? = null, val firstTaskRemaining: Int? = null, val secondTaskRemaining: Int? = null,
        val patterns: List<Int> = emptyList(), val storage: Int? = null,
        val repeatCount: Int? = null, val time: Int? = null, val frequency: Int? = null) : AimaPeripheralStatus
    data class Voice(val workMode: Int, val networkMode: Int, val workStatus: Int, val signal: Int,
        val dialogueSeconds: Int, val timbre: Int, val bluetoothNetworkMode: Int) : AimaPeripheralStatus
    data class Driving(val automatic: Boolean?, val weather: Int?, val road: Int?) : AimaPeripheralStatus
    data class RadarRange(val minimum: Double, val maximum: Double, val default: Double, val current: Double)
    data class Radar(val distance: RadarRange, val width: RadarRange, val blindArea: RadarRange,
        val sides: RadarRange, val angle: RadarRange, val brightness: Int) : AimaPeripheralStatus
}

object AimaPeripheralStatusCodec {
    private fun ByteArray.le(index: Int) = u8(index) or (u8(index+1) shl 8)
    fun rgb(data: ByteArray): AimaPeripheralStatus.Rgb {
        require(data.size in listOf(1,3,6,7,8,9) && data.u8(0) in 1..4) { "Incomplete RGB settings" }
        return when(data.size) {
            1 -> AimaPeripheralStatus.Rgb(data.u8(0))
            3 -> AimaPeripheralStatus.Rgb(data.u8(0),colorIndex=data.u8(1),effect=data.u8(2))
            9 -> AimaPeripheralStatus.Rgb(data.u8(0),colorIndex=data.u8(1),effect=data.u8(2),theme=data.u8(7),mode=data.u8(8))
            else -> AimaPeripheralStatus.Rgb(data.u8(0),data.u8(3),data.u8(2),data.u8(1),effect=data.u8(4),
                theme=data.u8(if(data.size == 8) 7 else 5),mode=if(data.size == 8) data.u8(5) else null,
                energySaving=if(data.size == 8) data.u8(6) else null)
        }
    }
    fun matrix(data: ByteArray): AimaPeripheralStatus.Matrix {
        require(data.size >= 2 && data.u8(0) in 1..2) { "Incomplete matrix settings" }
        fun patterns(start: Int): List<Int> {
            require((data.size-start)%2 == 0) { "Incomplete pattern identifiers" }
            return (start until data.size step 2).map { data.le(it) }
        }
        return when(data.u8(1)) {
            0 -> {
                require(data.size >= if(data.u8(0) == 2) 14 else 8) { "Incomplete current matrix settings" }
                AimaPeripheralStatus.Matrix(data.le(2),data.le(4),data.le(6),
                    brightness=if(data.u8(0) == 2) data.u8(8) else null,
                    workMode=if(data.u8(0) == 2) data.u8(9) else null,
                    bluetoothVolume=if(data.u8(0) == 2) data.u8(10) else null,
                    energyMode=if(data.u8(0) == 2) data.u8(11) else null,
                    firstTaskRemaining=if(data.u8(0) == 2) data.u8(12) else null,
                    secondTaskRemaining=if(data.u8(0) == 2) data.u8(13) else null)
            }
            1 -> AimaPeripheralStatus.Matrix(patterns=patterns(2))
            2 -> { require(data.size >= 4); AimaPeripheralStatus.Matrix(storage=data.le(2)) }
            96,97,98 -> {
                require(data.size >= 7)
                AimaPeripheralStatus.Matrix(repeatCount=data.u8(2),time=data.le(3),frequency=data.le(5),patterns=patterns(7))
            }
            else -> error("Unknown matrix query reply")
        }
    }
    fun voice(basic: ByteArray, settings: ByteArray): AimaPeripheralStatus.Voice {
        require(basic.size >= 6 && basic.u8(0) == 2 && settings.size >= 4 && settings.u8(0) == 1)
        return AimaPeripheralStatus.Voice(basic.u8(1) and 3,basic.u8(2) and 3,basic.u8(3),basic.u8(4) and 7,
            settings.u8(2),settings.u8(3),settings.u8(1))
    }
    fun driving(data: ByteArray): AimaPeripheralStatus.Driving {
        require(data.isNotEmpty())
        return AimaPeripheralStatus.Driving(data.u8(0).takeIf { it < 3 }?.let { it == 1 },
            data.getOrNull(1)?.toInt()?.and(255)?.takeIf { it in 0..3 },
            data.getOrNull(2)?.toInt()?.and(255)?.takeIf { it in 0..3 })
    }
    fun radar(data: ByteArray): AimaPeripheralStatus.Radar {
        require(data.size >= 53) { "Incomplete radar settings" }
        fun bcd(index: Int): Int {
            val value=data.u8(index)
            require((value and 15) <= 9 && (value ushr 4) <= 9) { "Invalid radar distance" }
            return (value ushr 4)*10+(value and 15)
        }
        fun range(offset: Int): AimaPeripheralStatus.RadarRange {
            val values=(0..3).map { (bcd(offset+it*2)*100+bcd(offset+it*2+1))/10.0 }
            return AimaPeripheralStatus.RadarRange(values[0],values[1],values[2],values[3])
        }
        return AimaPeripheralStatus.Radar(range(0),range(8),range(16),range(40),
            AimaPeripheralStatus.RadarRange(data.u8(48).toDouble(),data.u8(49).toDouble(),data.u8(50).toDouble(),data.u8(51).toDouble()),data.u8(52))
    }
}

internal fun AimaStandardVehicleDriver.readPeripheral(request: AimaPeripheralRead): AimaPeripheralStatus = when(request.query) {
    AimaPeripheralQuery.RGB -> AimaPeripheralStatusCodec.rgb(queryMatching(59,bytes(request.target)) {
        it.isNotEmpty() && it.u8(0) == request.target
    }.data)
    AimaPeripheralQuery.MATRIX -> AimaPeripheralStatusCodec.matrix(queryMatching(58,bytes(request.target,request.subtype)) {
        it.size >= 2 && it.u8(0) == request.target && it.u8(1) == request.subtype
    }.data)
    AimaPeripheralQuery.VOICE -> AimaPeripheralStatusCodec.voice(
        queryMatching(63,bytes(0)) { it.isNotEmpty() && it.u8(0) == 2 }.data,
        queryMatching(63,bytes(1)) { it.isNotEmpty() && it.u8(0) == 1 }.data)
    AimaPeripheralQuery.DRIVING -> AimaPeripheralStatusCodec.driving(execute(2,33,byteArrayOf()).data)
    AimaPeripheralQuery.RADAR -> AimaPeripheralStatusCodec.radar(execute(2,54,byteArrayOf()).data)
}
