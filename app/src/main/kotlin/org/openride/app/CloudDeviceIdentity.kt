package org.openride.app

import android.content.Context
import java.util.UUID

internal object CloudDeviceIdentity {
    @Synchronized fun get(context: Context): String {
        val preferences=context.getSharedPreferences("cloud_device",Context.MODE_PRIVATE)
        preferences.getString("id",null)?.takeIf { runCatching { UUID.fromString(it) }.isSuccess }?.let { return it }
        return UUID.randomUUID().toString().also { id ->
            check(preferences.edit().putString("id",id).commit()) { "无法保存登录设备信息" }
        }
    }
}
