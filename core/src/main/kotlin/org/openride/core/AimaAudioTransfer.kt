package org.openride.core

import java.security.MessageDigest

class AimaAudioClip(data: ByteArray, val slot: Int, val durationTenths: Int, val installConfirmation: Boolean = false) {
    private val content = data.copyOf()
    init { require(content.size in 1..102400 && slot in 1..4 && durationTenths in 1..255) }
    val size: Int get() = content.size
    val packetCount: Int get() = (size+199)/200

    fun targetInfo(): ByteArray {
        val digest = MessageDigest.getInstance("MD5").digest(content).joinToString("") { "%02x".format(it.toInt() and 255) }.toByteArray(Charsets.US_ASCII)
        val target = "Audio$slot".toByteArray(Charsets.US_ASCII).copyOf(10)
        target[9]=durationTenths.toByte()
        return bytes(8,0,0,0)+"1.0.1".toByteArray(Charsets.US_ASCII)+le32(size)+digest+target
    }

    fun packet(index: Int): ByteArray {
        require(index in 0 until packetCount)
        return le32(index)+content.copyOfRange(index*200,minOf((index+1)*200,size))
    }
}

internal fun le32(value: Int) = ByteArray(4) { (value ushr (it*8)).toByte() }
internal fun ByteArray.le32At(offset: Int): Int {
    require(size >= offset+4)
    return u8(offset) or (u8(offset+1) shl 8) or (u8(offset+2) shl 16) or (u8(offset+3) shl 24)
}

class AimaAudioCancelled : IllegalStateException("Audio transfer cancelled")
