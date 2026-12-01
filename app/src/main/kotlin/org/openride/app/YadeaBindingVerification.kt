package org.openride.app

import android.content.Context

internal object YadeaBindingVerification {
    fun await(context: Context, address: String) {
        val accepted=scanBindingAdvertisement(context,address,20) { if(ready(it)) true else null }
        if(accepted != true) throw CloudFailure("未收到车辆的绑定验证广播，请在确认绑定后开启车辆电源")
    }

    private fun ready(record: ByteArray): Boolean {
        var offset=0
        while(offset < record.size) {
            val length=record[offset].toInt() and 255
            if(length == 0 || offset+length >= record.size) return false
            if(length == 26 && (record[offset+1].toInt() and 255) == 255) {
                val status=record[offset+25].toInt() and 255
                if(status == 2 || status == 3) return true
            }
            offset+=length+1
        }
        return false
    }
}
