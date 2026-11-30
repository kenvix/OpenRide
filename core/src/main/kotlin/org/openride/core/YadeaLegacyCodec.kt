package org.openride.core

import java.time.LocalDateTime

data class YadeaClassicState(val locked: Boolean?, val powered: Boolean?)

class YadeaClassicCodec {
    fun authentication(address: String, challenge: ByteArray, now: LocalDateTime = LocalDateTime.now()): ByteArray {
        require(address.matches(Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) && challenge.size >= 3)
        val mac = AimaCrypto.fromHex(address.replace(":",""))
        val random = (challenge[0].toInt() shl 16)+(challenge[1].toInt() shl 8)+challenge.u8(2)
        val time = (now.hour shl 16) or (now.minute shl 8) or now.second
        val mixed = random or time
        fun word(offset: Int) = (mac.u8(offset) shl 16) or (mac.u8(offset+1) shl 8) or mac.u8(offset+2)
        fun bytes(value: Int) = byteArrayOf((value ushr 16).toByte(),(value ushr 8).toByte(),value.toByte())
        return bytes(mixed)+bytes(word(0) xor mixed)+bytes(word(3) xor mixed)
    }

    fun command(command: Int): ByteArray = byteArrayOf(7,1,when(command) {
        1 -> 4; 2 -> 14; 3 -> 1; 4 -> 2; 5 -> 3; 6 -> 13; 9 -> 9; 49 -> 10
        else -> throw IllegalArgumentException("Unsupported Classic command")
    }.toByte())

    fun state(packet: ByteArray): YadeaClassicState? {
        if(packet.size < 2 || packet.u8(0) != 4 || packet.u8(1) != 2) return null
        require(packet.size >= 5) { "Incomplete Classic vehicle state" }
        return when(packet.u8(3)) {
            0xF0 -> YadeaClassicState(true,true)
            0xF1 -> YadeaClassicState(false,true)
            0xF2 -> YadeaClassicState(false,false)
            else -> YadeaClassicState(null,null)
        }
    }
}

data class YadeaScooterState(val locked: Boolean, val powered: Boolean, val gear: Int,
    val miles: Boolean, val cruise: Boolean, val headlight: Boolean, val batteryPercent: Int, val voltage: Int)

/** XMODEM frames used by both the NUS and bicycle-service scooter modules. */
class YadeaScooterCodec {
    fun crc16(data: ByteArray): Int {
        var crc = 0
        data.forEach { value ->
            crc = crc xor (value.uByte() shl 8)
            repeat(8) { crc = ((crc shl 1) xor if(crc and 0x8000 != 0) 0x1021 else 0) and 0xFFFF }
        }
        return crc
    }
    fun command(command: Int, positionXor: Boolean = true): ByteArray {
        val values = when(command) {
            1 -> listOf(90,35,2,2,2,1,1)
            2 -> listOf(90,35,2,2,2,0,1)
            3,4,5 -> listOf(90,35,5,5,2,command+30,1)
            6 -> listOf(90,35,2,2,2,0,128)
            7 -> listOf(90,35,2,2,2,128,128)
            8 -> listOf(90,35,4,4,2,32,32)
            9 -> listOf(90,35,4,4,2,0,32)
            10 -> listOf(90,35,2,2,2,64,64)
            11 -> listOf(90,1,32,32,1,0)
            12 -> listOf(90,1,17,17,0)
            13 -> listOf(90,1,29,29,1,1)
            14 -> listOf(90,3,17,17,0)
            15,16,17 -> listOf(90,33,26,26,1,command-14)
            18 -> listOf(90,1,26,26,1,3)
            19 -> listOf(90,35,2,2,2,4,4)
            20 -> listOf(90,35,2,2,2,0,4)
            21 -> listOf(90,33,10,10,1,1)
            22 -> listOf(90,1,29,29,1,2)
            23 -> listOf(90,1,42,42,0)
            24 -> listOf(90,1,13,13,1,0)
            25 -> listOf(90,1,12,12,1,0)
            26 -> listOf(90,1,11,11,3,0,0,0)
            31 -> listOf(90,1,2,2,2,0,4)
            34 -> listOf(90,1,9,9,0)
            35 -> listOf(90,1,16,16,1,0)
            36 -> listOf(90,33,6,6,2,0,255)
            37 -> listOf(90,33,6,6,2,1,255)
            38 -> { require(positionXor) { "Factory reset is unavailable on this scooter module" }; listOf(90,35,3,3,2,1,1) }
            227 -> listOf(90,1,29,29,1,3)
            else -> throw IllegalArgumentException("Unsupported scooter command")
        }
        val body = values.map(Int::toByte).toByteArray()
        val frame = body+be16(crc16(body))
        return if(positionXor) frame.mapIndexed { index, byte -> (byte.uByte() xor (10+index)).toByte() }.toByteArray() else frame
    }

    fun validate(frame: ByteArray): ByteArray {
        require(frame.size >= 7 && frame.u8(0) == 0x5A && frame.u8(4)+7 == frame.size) { "Invalid scooter frame length" }
        require(crc16(frame.copyOf(frame.size-2)) == frame.u16(frame.size-2)) { "Invalid scooter frame checksum" }
        return frame
    }

    fun state(frame: ByteArray): YadeaScooterState? {
        validate(frame)
        if(frame.u8(2) != 1 || frame.u8(4) != 10) return null
        return YadeaScooterState(locked=frame.u8(10) and 0x20 == 0,powered=frame.u8(9) and 0x40 != 0,
            gear=frame.u8(8) and 7,miles=frame.u8(8) and 0x20 != 0,cruise=frame.u8(8) and 0x40 != 0,
            headlight=frame.u8(10) and 8 != 0,batteryPercent=frame.u8(5),voltage=frame.u8(12) or (frame.u8(13) shl 8))
    }

    private fun Byte.uByte() = toInt() and 255
}

internal class YadeaScooterFrames {
    private var pending = byteArrayOf()
    fun append(fragment: ByteArray): List<ByteArray> {
        require(fragment.isNotEmpty() && pending.size+fragment.size <= 4096)
        pending += fragment
        val frames = mutableListOf<ByteArray>()
        while(pending.size >= 5) {
            require(pending.u8(0) == 0x5A) { "Unexpected scooter notification" }
            val length = pending.u8(4)+7
            if(pending.size < length) break
            frames += pending.copyOf(length)
            pending = pending.copyOfRange(length,pending.size)
        }
        return frames
    }
}
