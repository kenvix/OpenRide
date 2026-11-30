package org.openride.core

import kotlin.math.roundToInt

class AimaMatrixFrame(val durationMs: Int, colors: ByteArray) {
    val colors=colors.copyOf()
    init { require(durationMs > 0 && this.colors.isNotEmpty() && this.colors.all { (it.toInt() and 255) in 0..215 }) }
}

class AimaMatrixPattern(val id: Int, val width: Int, val height: Int, val frames: List<AimaMatrixFrame>, val gallery: Int = 0) {
    init {
        require((width to height) in listOf(19 to 13,32 to 32))
        require(frames.size in 1..127 && frames.all { it.colors.size == width*height })
        require(id in if(frames.size == 1) 0x9000..0xAFFF else 0xB000..0xCFFF)
        require(gallery in 0..2)
    }

    fun packets(): List<AimaPeripheralSetting.MatrixImage> = frames.flatMapIndexed { index, frame ->
        val compressed=rle(frame.colors)
        val useRle=compressed.size < frame.colors.size
        val data=if(useRle) compressed else frame.colors
        val count=(data.size+127)/128
        (0 until count).map { packet ->
            AimaPeripheralSetting.MatrixImage(id,frames.size,index+1,useRle,(frame.durationMs/100.0).roundToInt().coerceIn(1,250),
                count,packet+1,data.copyOfRange(packet*128,minOf((packet+1)*128,data.size)))
        }
    }

    companion object {
        fun colorIndex(red: Int, green: Int, blue: Int): Int {
            require(red in 0..255 && green in 0..255 && blue in 0..255)
            return ((red+25)/51)*36+((green+25)/51)*6+(blue+25)/51
        }

        private fun rle(data: ByteArray): ByteArray {
            val result=ArrayList<Byte>()
            var index=0
            while(index < data.size) {
                var count=1
                while(index+count < data.size && data[index+count] == data[index] && count < 255) count++
                result.add(count.toByte()); result.add(data[index]); index+=count
            }
            return result.toByteArray()
        }
    }
}

class AimaPatternCancelled : IllegalStateException("Pattern transfer cancelled")
