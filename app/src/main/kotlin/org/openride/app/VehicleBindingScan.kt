package org.openride.app

import android.annotation.SuppressLint
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@SuppressLint("MissingPermission")
internal fun <T: Any> scanBindingAdvertisement(context: Context, address: String, timeoutSeconds: Long,
    inspect: (ByteArray) -> T?): T? {
    if(!context.bluetoothPermissionsGranted()) throw CloudFailure("请授予蓝牙权限后重试")
    val scanner=context.adapter()?.bluetoothLeScanner ?: throw CloudFailure("请开启手机蓝牙")
    val completed=CountDownLatch(1)
    val accepted=AtomicReference<T?>(null)
    val scanError=AtomicInteger(0)
    val startedAt=SystemClock.elapsedRealtimeNanos()
    val callback=object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if(!result.device.address.equals(address,true) || result.timestampNanos < startedAt) return
            val record=result.scanRecord?.bytes ?: return
            val value=inspect(record) ?: return
            accepted.set(value); completed.countDown()
        }
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES,it) }
        }
        override fun onScanFailed(errorCode: Int) { scanError.set(errorCode); completed.countDown() }
    }
    try {
        scanner.startScan(listOf(ScanFilter.Builder().setDeviceAddress(address).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build(),callback)
        completed.await(timeoutSeconds,TimeUnit.SECONDS)
        if(scanError.get() != 0) throw CloudFailure("无法扫描车辆，请稍后重试")
        return accepted.get()
    } finally { runCatching { scanner.stopScan(callback) } }
}

internal data class AimaBindingAdvertisement(val skipPhysicalVerification: Boolean, val isEbike: Boolean, val supplier: Int) {
    companion object {
        fun parse(record: ByteArray): AimaBindingAdvertisement? {
            var offset=0
            while(offset < record.size) {
                val length=record[offset].toInt() and 255
                if(length == 0 || offset+length >= record.size) return null
                if(length == 27 && (record[offset+1].toInt() and 255) == 255 &&
                    (record[offset+2].toInt() and 255) == 0xA8 && (record[offset+3].toInt() and 255) == 1) {
                    val flags=record[offset+5].toInt() and 255
                    val version=record[offset+23].toInt() and 255
                    return AimaBindingAdvertisement(version >= 1 || flags and 128 != 0,
                        (record[offset+4].toInt() and 255) ushr 4 == 13,record[offset+25].toInt() and 255)
                }
                offset+=length+1
            }
            return null
        }
    }
}
