package org.openride.core

sealed interface AimaPeripheralSetting {
    val command: Int
    fun payload(): ByteArray
    val statusIndex: Int get() = 0

    data class DrivingConditions(val automatic: Boolean, val weather: Int, val road: Int) : AimaPeripheralSetting {
        override val command=33
        override fun payload(): ByteArray {
            require(weather in 0..3 && road in 0..3)
            return bytes(if(automatic) 1 else 0,weather,road,0)
        }
    }

    data class AvailableModes(val economy: Boolean, val comfort: Boolean, val sport: Boolean,
        val custom1: Boolean, val custom2: Boolean) : AimaPeripheralSetting {
        override val command=47
        override fun payload(): ByteArray {
            val modes=listOf(economy,comfort,sport,custom1,custom2)
            require(modes.any { it }) { "At least one driving mode is required" }
            return bytes(33,modes.foldIndexed(0) { index, mask, enabled -> if(enabled) mask or (1 shl index) else mask })
        }
    }

    data class Rgb(val target: Int, val type: Int, val values: List<Int>) : AimaPeripheralSetting {
        override val command = 59
        override fun payload(): ByteArray {
            require(target in 1..4 && values.all { it in 0..255 })
            require(when(type) {
                0 -> values.size == 1 && values[0] in 0..100
                1 -> if(target == 1) values.size == 3 else values.size == 1 && values[0] in listOf(5,30,35,180,185,210,215)
                2 -> if(target == 3) values.size == 5 && values[0] in 0..2 else target == 1 && values.size == 1 && values[0] in listOf(0,1,16,32,33)
                5 -> values.size == 1 && if(target == 1) values[0] in 0..4 else target == 3 && values[0] in listOf(0,2,3,4)
                else -> false
            }) { "Invalid RGB setting" }
            return bytes(target,type)+values.bytes()
        }
    }

    data class Matrix(val type: Int, val value: Int, val patterns: List<Int> = emptyList()) : AimaPeripheralSetting {
        override val command = 58
        override val statusIndex = 2
        override fun payload(): ByteArray {
            val data = when(type) {
                0,1,2,0xA2 -> { require(value in 0..65535 && patterns.isEmpty()); le16(value) }
                0x10 -> { require(value in 0..100 && patterns.isEmpty()); bytes(value) }
                0x11 -> { require(value in 0..1 && patterns.isEmpty()); bytes(value) }
                0x14 -> { require(value in listOf(0,120) && patterns.isEmpty()); bytes(value) }
                0x62 -> {
                    require(value in 1..57600 || value == 60000)
                    require(patterns.isNotEmpty() && patterns.size % 2 == 0 && patterns.size <= 100 && patterns.all { it in 0..65535 })
                    bytes(238)+le16(value)+le16(65535)+patterns.flatMap { le16(it).toList() }.toByteArray()
                }
                else -> error("Unsupported matrix setting")
            }
            return bytes(2,type)+data
        }
    }

    class MatrixImage(val id: Int, val frameCount: Int, val frameIndex: Int, val compressed: Boolean,
        val delay: Int, val packetCount: Int, val packetIndex: Int, data: ByteArray) : AimaPeripheralSetting {
        private val content=data.copyOf()
        override val command=58
        override val statusIndex=2
        val type=0xA1
        override fun payload(): ByteArray {
            require(id in 0..65535 && frameCount in 1..127 && frameIndex in 1..frameCount && delay in 1..250)
            require(packetCount in 1..255 && packetIndex in 1..packetCount && content.size in 1..128)
            return bytes(2,type)+le16(id)+bytes(frameCount,frameIndex or if(compressed) 128 else 0,delay,packetCount,packetIndex)+content
        }
    }

    data class Dashboard(val type: Int, val value: Int) : AimaPeripheralSetting {
        override val command = 53
        override fun payload(): ByteArray {
            require(when(type) { 1 -> value in 0..1; 2 -> value in listOf(1,2,4); 3 -> value in 1..3; else -> false })
            return bytes(type,value)
        }
    }

    data class Voice(val type: Int, val value: Int) : AimaPeripheralSetting {
        override val command = 63
        override val statusIndex = 1
        override fun payload(): ByteArray {
            require(when(type) { 0 -> value in 0..2; 2 -> value == 0 || value in 1..30; 3 -> value in 0..4; else -> false })
            return bytes(type,value)
        }
    }

    data class Radar(val selector: Int, val value: Int) : AimaPeripheralSetting {
        override val command = 54
        override val statusIndex = 1
        override fun payload(): ByteArray = when(selector) {
            33,34,43 -> {
                require(value in 0..999)
                val digits = (value*10).toString().padStart(4,'0')
                bytes(selector,digits.substring(0,2).toInt(16),digits.substring(2,4).toInt(16))
            }
            49 -> {
                require(value in 0..100)
                bytes(selector,when(value) { in 11..49 -> 40; in 50..89 -> 100; else -> value })
            }
            else -> error("Unsupported radar setting")
        }
    }

    data class Dvr(val selector: Int, val value: Int) : AimaPeripheralSetting {
        override val command = 66
        override val statusIndex = 1
        override fun payload(): ByteArray {
            require(selector in listOf(0,1,2,16,17,32,33,34,35,48,49,50,51))
            require(value in if(selector in listOf(32,33,48,49,50,51)) 0..2 else 0..1)
            return bytes(selector,value)
        }
    }

    data class Controller(val index: Int, val value: Int) : AimaPeripheralSetting {
        override val command = 51
        override fun payload(): ByteArray { require(index in 0..3 && value in 0..255); return bytes(index,value) }
    }

    data class Player(val mode: Int, val minimumSpeed: Int, val maximumSpeed: Int, val speed: Int,
        val acceleration: List<Int>, val recovery: Int, val traction: Int, val sensitivity: Int,
        val theme: Int, val name: String) : AimaPeripheralSetting {
        override val command = 60
        override fun payload(): ByteArray {
            require(mode in 1..2 && minimumSpeed in 0..255 && maximumSpeed in minimumSpeed..255 && speed in minimumSpeed..maximumSpeed)
            require(acceleration.size == 10 && acceleration.all { it in 0..255 })
            require(recovery in 0..3 && traction in 0..2 && sensitivity in 0..2 && theme in 0..3)
            val text=name.toByteArray(Charsets.UTF_8)
            require(text.size <= 203)
            return bytes(mode,minimumSpeed,maximumSpeed,speed)+acceleration.bytes()+bytes(recovery,traction,sensitivity,theme,text.size)+text
        }
    }

    data class Light(val type: Int, val enabled: Boolean) : AimaPeripheralSetting {
        override val command = 61
        override val statusIndex = 1
        override fun payload(): ByteArray { require(type in 0..1); return bytes(type,if(enabled) 1 else 0) }
    }

    data class NavigationDisplay(val mode: Int) : AimaPeripheralSetting {
        override val command = 49
        override fun payload(): ByteArray { require(mode in listOf(0,1,2,16)); return bytes(mode,1) }
    }

    data class Time(val epochSeconds: Long, val holiday: Int = 0, val birthday: Boolean = false) : AimaPeripheralSetting {
        override val command = 44
        override fun payload(): ByteArray {
            require(epochSeconds in 0..0xFFFFFFFFL && holiday in 0..255)
            val value=ByteArray(4) { (epochSeconds ushr ((3-it)*8)).toByte() }
            return value+bytes(holiday,if(birthday) 1 else 0)
        }
    }
}

internal fun List<Int>.bytes() = map(Int::toByte).toByteArray()
internal fun bytes(vararg value: Int) = value.toList().bytes()
internal fun le16(value: Int) = bytes(value and 255,value ushr 8)

data class AimaControllerLimits(val ranges: List<IntRange>) {
    companion object {
        fun decode(data: ByteArray): AimaControllerLimits {
            require(data.size >= 8) { "Incomplete controller limits" }
            return AimaControllerLimits((0..3).map { index ->
                val a = data.u8(index*2); val b = data.u8(index*2+1)
                minOf(a,b)..maxOf(a,b)
            })
        }
    }
}

data class AimaDvrSettings(val values: Map<Int,Int>) {
    companion object {
        fun decode(data: ByteArray): AimaDvrSettings {
            require(data.size >= 5) { "Incomplete DVR settings" }
            return AimaDvrSettings(mapOf(0 to (data.u8(1) and 1),1 to (data.u8(1) ushr 1 and 1),
                2 to (data.u8(1) ushr 2 and 1),16 to (data.u8(2) and 1),17 to (data.u8(2) ushr 1 and 1),
                32 to (data.u8(3) and 3),33 to (data.u8(3) ushr 6 and 3),34 to (data.u8(3) ushr 2 and 1),
                35 to (data.u8(3) ushr 4 and 1),48 to (data.u8(4) and 3),49 to (data.u8(4) ushr 4 and 3),
                50 to (data.u8(4) ushr 6 and 3),51 to (data.u8(4) ushr 2 and 3)))
        }
    }
}

internal fun AimaStandardVehicleDriver.writePeripheral(setting: AimaPeripheralSetting, cancelled: () -> Boolean = { false }): Int {
    val payload = setting.payload()
    if(setting is AimaPeripheralSetting.Controller) {
        val limits = AimaControllerLimits.decode(execute(2,51,byteArrayOf()).data)
        require(setting.value in limits.ranges[setting.index]) { "Controller setting exceeds the vehicle limits" }
    }
    val data = if(setting is AimaPeripheralSetting.MatrixImage) execute(1,setting.command,payload,matrixTimeoutMs,cancelled).data
        else execute(1,setting.command,payload,cancelled=cancelled).data
    require(data.size > setting.statusIndex) { "Incomplete peripheral setting reply" }
    if(setting is AimaPeripheralSetting.Matrix) require(data.u8(0) == 2 && data.u8(1) == setting.type)
    if(setting is AimaPeripheralSetting.MatrixImage) require(data.u8(0) == 2 && data.u8(1) == setting.type)
    if(setting.statusIndex == 1) require(data.u8(0) == payload.u8(0)) { "Unrelated peripheral setting reply" }
    val status = data.u8(setting.statusIndex)
    if(setting is AimaPeripheralSetting.Dvr && status in 0x10..0x13) return status
    if(status != 0) throw VehicleCommandRejected(status)
    return status
}
