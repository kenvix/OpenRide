package org.openride.app

import android.graphics.*
import org.openride.core.AimaMatrixFrame
import org.openride.core.AimaMatrixPattern
import java.nio.ByteBuffer
import kotlin.math.min

internal data class MatrixImageDraft(val width: Int, val height: Int, val frames: List<AimaMatrixFrame>, val preview: Bitmap)

internal fun decodeMatrixImage(encoded: ByteArray, width: Int, height: Int): MatrixImageDraft {
    require((width to height) in listOf(19 to 13,32 to 32))
    val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
    BitmapFactory.decodeByteArray(encoded,0,encoded.size,bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法读取图片" }
    require(bounds.outWidth.toLong()*bounds.outHeight <= 4_194_304) { "图片尺寸不能超过 419 万像素" }
    val timings=gifFrameTimes(encoded)
    val movie=if(timings != null) Movie.decodeByteArray(encoded,0,encoded.size) ?: error("无法读取 GIF 动画") else null
    val bitmap=if(movie == null) ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(encoded))) { decoder, info, _ ->
        decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
        var sample=1
        while(info.size.width/sample > 512 || info.size.height/sample > 512) sample*=2
        decoder.setTargetSampleSize(sample)
    } else null
    val sourceWidth=movie?.width() ?: checkNotNull(bitmap).width
    val sourceHeight=movie?.height() ?: checkNotNull(bitmap).height
    require(sourceWidth > 0 && sourceHeight > 0)
    val scale=min(width.toFloat()/sourceWidth,height.toFloat()/sourceHeight)
    val output=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
    val canvas=Canvas(output)
    val pixels=IntArray(width*height)
    val paint=Paint(Paint.FILTER_BITMAP_FLAG)
    val frames=(timings ?: listOf(0 to 1000)).map { (time,duration) ->
        canvas.drawColor(Color.BLACK)
        canvas.save()
        canvas.translate((width-sourceWidth*scale)/2f,(height-sourceHeight*scale)/2f)
        canvas.scale(scale,scale)
        if(movie != null) { movie.setTime(time); movie.draw(canvas,0f,0f,paint) }
        else canvas.drawBitmap(checkNotNull(bitmap),0f,0f,paint)
        canvas.restore()
        output.getPixels(pixels,0,width,0,0,width,height)
        val colors=ByteArray(pixels.size) { i -> AimaMatrixPattern.colorIndex(Color.red(pixels[i]),Color.green(pixels[i]),Color.blue(pixels[i])).toByte() }
        AimaMatrixFrame(duration,colors)
    }
    val preview=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
    preview.setPixels(frames.first().colors.map { value ->
        val color=value.toInt() and 255
        Color.rgb((color/36)*51,(color%36/6)*51,(color%6)*51)
    }.toIntArray(),0,width,0,0,width,height)
    return MatrixImageDraft(width,height,frames,preview)
}

internal fun gifFrameTimes(data: ByteArray): List<Pair<Int,Int>>? {
    if(data.size < 6 || data.copyOfRange(0,6).toString(Charsets.US_ASCII) !in listOf("GIF87a","GIF89a")) return null
    fun byte(index: Int): Int { require(index in data.indices) { "GIF 数据不完整" }; return data[index].toInt() and 255 }
    fun word(index: Int)=byte(index) or (byte(index+1) shl 8)
    fun tableSize(packed: Int)=if(packed and 128 != 0) 3*(1 shl ((packed and 7)+1)) else 0
    fun skipBlocks(start: Int): Int {
        var cursor=start
        while(true) {
            val length=byte(cursor++)
            if(length == 0) return cursor
            require(cursor+length <= data.size) { "GIF 数据不完整" }
            cursor+=length
        }
    }
    require(data.size >= 13) { "GIF 数据不完整" }
    var cursor=13+tableSize(byte(10))
    var duration=100
    var time=0
    val result=ArrayList<Pair<Int,Int>>()
    while(cursor < data.size) {
        when(byte(cursor)) {
            0x3B -> break
            0x21 -> {
                if(byte(cursor+1) == 0xF9) {
                    require(byte(cursor+2) == 4) { "GIF 动画控制数据无效" }
                    duration=(word(cursor+4)*10).takeIf { it > 0 } ?: 100
                }
                cursor=skipBlocks(cursor+2)
            }
            0x2C -> {
                require(result.size < 127) { "GIF 动画最多支持 127 帧" }
                val packed=byte(cursor+9)
                cursor+=10+tableSize(packed)
                byte(cursor++)
                cursor=skipBlocks(cursor)
                result.add(time to duration)
                time+=duration
                duration=100
            }
            else -> error("GIF 数据格式无效")
        }
    }
    require(result.isNotEmpty()) { "GIF 动画没有可用画面" }
    return result
}
