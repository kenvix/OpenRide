package org.openride.app

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.util.UUID

internal object VehicleShortcut {
    fun refreshPinned(context: Context,vehicles: List<AssociatedVehicle>) {
        val manager=context.getSystemService(ShortcutManager::class.java)
        val ids=manager.pinnedShortcuts.map { it.id }.toSet()
        val updates=vehicles.filter { "unlock_${it.address.uppercase()}" in ids }.map { info(context,it) }
        if(updates.isNotEmpty()) manager.updateShortcuts(updates)
    }
    const val ACTION="org.openride.app.UNLOCK_VEHICLE"
    private const val ADDRESS="vehicleAddress"
    private const val TOKEN="shortcutToken"
    private fun preferences(context: Context)=context.getSharedPreferences("vehicle_shortcuts",Context.MODE_PRIVATE)
    fun canNotify(context: Context): Boolean {
        val manager=context.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() && manager.getNotificationChannel("vehicle_shortcut_unlock")?.importance != NotificationManager.IMPORTANCE_NONE
    }
    fun address(intent: Intent?)=intent?.getStringExtra(ADDRESS)?.takeIf { it.matches(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")) }
    fun valid(context: Context,intent: Intent?): Boolean {
        val address=address(intent) ?: return false
        val token=intent?.getStringExtra(TOKEN) ?: return false
        return intent.action == ACTION && token == preferences(context).getString(address,null)
    }
    fun pin(context: Context,vehicle: AssociatedVehicle): Boolean {
        val manager=context.getSystemService(ShortcutManager::class.java)
        if(!manager.isRequestPinShortcutSupported) return false
        return manager.requestPinShortcut(info(context,vehicle),null)
    }
    fun info(context: Context,vehicle: AssociatedVehicle): ShortcutInfo {
        val address=vehicle.address.uppercase()
        val prefs=preferences(context)
        val token=prefs.getString(address,null) ?: UUID.randomUUID().toString().also {
            check(prefs.edit().putString(address,it).commit())
        }
        val intent=Intent(context,VehicleUnlockActivity::class.java).setAction(ACTION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            .setData(Uri.parse("openride://unlock/$address")).putExtra(ADDRESS,address).putExtra(TOKEN,token)
        return ShortcutInfo.Builder(context,"unlock_$address")
            .setShortLabel("上电 ${address.takeLast(5)} · ${vehicle.name.take(16)}")
            .setLongLabel("上电 ${vehicle.name}（${address.takeLast(8)}）")
            .setIcon(Icon.createWithResource(context,R.drawable.ic_ride)).setIntent(intent).build()
    }
}

class VehicleUnlockActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if(VehicleShortcut.valid(this,intent) && bluetoothPermissionsGranted() && VehicleShortcut.canNotify(this)) {
            runCatching {
                VehicleShortcut.refreshPinned(this,BluetoothVehicles(this).list())
                ContextCompat.startForegroundService(this,Intent(this,VehicleUnlockService::class.java)
                    .setAction(VehicleShortcut.ACTION).putExtras(intent))
            }
        }
        finish()
    }
}

class VehicleUnlockService : Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var running=false
    @Volatile private var cancelRequested=false
    private var operationJob: Job? = null
    private var runningAddress: String? = null
    override fun onBind(intent: Intent?)=null
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        if(!VehicleShortcut.valid(this,intent)) { if(!running) stopSelf(); return START_NOT_STICKY }
        if(intent?.getBooleanExtra("cancelOperation",false) == true) {
            val target=VehicleShortcut.address(intent)
            if(target == runningAddress || !running) {
                cancelRequested=true
                if(target == runningAddress) vehicleControl.cancelOperation(target)
                operationJob?.cancel()
                running=false
                runningAddress=null
                stopForeground(STOP_FOREGROUND_REMOVE)
                getSystemService(NotificationManager::class.java).apply { cancel(ID); cancel(ID+1) }
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if(!bluetoothPermissionsGranted() || !VehicleShortcut.canNotify(this)) { if(!running) stopSelf(); return START_NOT_STICKY }
        if(running) {
            getSystemService(NotificationManager::class.java).notify(ID+1,NotificationCompat.Builder(this,CHANNEL)
                .setSmallIcon(R.drawable.ic_notification).setContentTitle("已有上电任务，请稍后重试")
                .setContentText(VehicleShortcut.address(intent)?.takeLast(8)).setTimeoutAfter(4000).build())
            return START_NOT_STICKY
        }
        operationJob?.cancel()
        cancelRequested=false
        running=true
        val address=checkNotNull(VehicleShortcut.address(intent))
        runningAddress=address
        val notifications=getSystemService(NotificationManager::class.java)
        val cancelIntent=Intent(this,VehicleUnlockService::class.java).setAction(VehicleShortcut.ACTION)
            .putExtras(checkNotNull(intent)).putExtra("cancelOperation",true)
        val cancelAction=PendingIntent.getService(this,0,cancelIntent,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL,"快捷方式上电",NotificationManager.IMPORTANCE_LOW))
        fun notification(title: String,progress: Boolean)=NotificationCompat.Builder(this,CHANNEL)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle(title)
            .setContentText(address.takeLast(8)).setOnlyAlertOnce(true).setOngoing(progress)
            .setProgress(0,0,progress).apply {
                if(progress) addAction(0,"取消操作",cancelAction) else setTimeoutAfter(4000)
            }.build()
        try {
            if(Build.VERSION.SDK_INT >= 29) startForeground(ID,notification("正在连接车辆并上电",true),ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(ID,notification("正在连接车辆并上电",true))
        } catch(_: Exception) {
            notifications.notify(ID,notification("无法启动上电，请打开应用检查权限",false))
            stopSelf()
            return START_NOT_STICKY
        }
        operationJob=scope.launch {
            val result=try {
                check(bluetoothPermissionsGranted())
                BluetoothVehicles(this@VehicleUnlockService).refresh()
                val repo=rideRepository
                repo.freshSettings()
                val vehicle=repo.vehicles.value.firstOrNull { it.address.equals(address,true) }
                if(vehicle == null) "车辆已移除或尚未关联"
                else {
                    ensureActive()
                    if(cancelRequested) return@launch
                    withContext(Dispatchers.Main) {
                        ensureActive()
                        if(!cancelRequested) notifications.notify(ID,notification("正在上电 ${vehicle.name}",true))
                    }
                    vehicleControl.powerOnFromShortcut(vehicle.address) { cancelRequested }
                }
            } catch(_: Exception) { "上电未完成，请检查蓝牙和车辆钥匙" }
            withContext(Dispatchers.Main) {
                if(cancelRequested) return@withContext
                running=false
                runningAddress=null
                stopForeground(STOP_FOREGROUND_DETACH)
                notifications.notify(ID,notification(result,false))
            }
            delay(4000)
            withContext(Dispatchers.Main) { notifications.cancel(ID); stopSelf() }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    private companion object { const val CHANNEL="vehicle_shortcut_unlock"; const val ID=7301 }
}
