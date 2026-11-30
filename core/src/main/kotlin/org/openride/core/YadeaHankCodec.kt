package org.openride.core

/** Hank advertisement encoding used by the Yadea Android native module. */
class YadeaHankCodec {
    fun encrypt(data: ByteArray, rotationKey: ByteArray): ByteArray = transform(data,rotationKey,true)
    fun decrypt(data: ByteArray, rotationKey: ByteArray): ByteArray = transform(data,rotationKey,false)

    private fun transform(data: ByteArray, rotationKey: ByteArray, encrypt: Boolean): ByteArray {
        require(data.size in 6..240) { "Invalid Hank advertisement length" }
        require(rotationKey.size == 6) { "The Hank rotation key must contain six bytes" }
        val result = data.copyOf()
        val rotationEnabled = data.size > 6 && data.u8(6) and 2 != 0
        if(!encrypt && rotationEnabled) rotate(result,rotationKey,false)
        val seed = (result.u8(5)+0xA5) and 255
        for(index in result.indices) {
            if(index in 5..7) continue
            val mixed = (index xor seed) and 255
            val mask = (0xA5 xor (0xA5-mixed)) + (0xA5 xor (mixed-0xA5))
            result[index] = (result.u8(index) xor mask).toByte()
        }
        if(encrypt && rotationEnabled) rotate(result,rotationKey,true)
        return result
    }

    private fun rotate(data: ByteArray, rotationKey: ByteArray, right: Boolean) {
        for(index in data.indices) {
            if(index in 5..7) continue
            val distance = rotationKey.u8(index%6) and 7
            val value = data.u8(index)
            data[index] = if(right) ((value ushr distance) or (value shl (8-distance))).toByte()
                else ((value shl distance) or (value ushr (8-distance))).toByte()
        }
    }

    fun deriveKey(seed: ByteArray): ByteArray {
        require(seed.size == 6)
        val result = byteArrayOf(0x42,0x97.toByte(),0xF4.toByte(),0x4B,0x13,0x95.toByte(),0x52,0x35,
            0x24,0x5B,0x24,0x97.toByte(),0x39,0x9D.toByte(),0x7A,0x93.toByte())
        val sum = seed.sumOf { it.toInt() and 255 }
        val squared = sum*sum and 0xFFFF
        listOf(1,3,5,7,8,9).forEach { offset ->
            val index = (squared+offset)%16
            result[index] = (result.u8(index) xor squared).toByte()
        }
        return result
    }

    fun matchesDeviceCode(challenge: ByteArray, code: ByteArray): Boolean {
        require(challenge.size == 6 && code.size == 9)
        fun word(offset: Int) = (code.u8(offset) shl 16) or (code.u8(offset+1) shl 8) or code.u8(offset+2)
        val high = (challenge.u8(5) shl 16) or (challenge.u8(4) shl 8) or challenge.u8(3)
        val low = (challenge.u8(2) shl 16) or (challenge.u8(1) shl 8) or challenge.u8(0)
        return word(3) == (word(0) xor high) && word(6) == (word(0) xor low)
    }

    fun pks(): ByteArray = byteArrayOf(0x5A,0x96.toByte(),0)
    fun pke(): ByteArray = byteArrayOf(0x5A,0x96.toByte(),3)
}
