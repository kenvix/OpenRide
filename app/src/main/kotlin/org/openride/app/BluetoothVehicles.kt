package org.openride.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

internal fun Context.bluetoothPermissionsGranted() = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT).all {
    ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
}
internal fun Context.adapter(): BluetoothAdapter? = getSystemService(BluetoothManager::class.java)?.adapter

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal class BluetoothVehicles(private val context: Context) {
    val manager: CompanionDeviceManager? get() = context.getSystemService(CompanionDeviceManager::class.java)
    fun connected(): List<AssociatedVehicle> {
        if(!context.bluetoothPermissionsGranted()) return emptyList()
        val bluetooth=context.getSystemService(BluetoothManager::class.java) ?: return emptyList()
        return listOf(BluetoothProfile.GATT,BluetoothProfile.GATT_SERVER).flatMap { profile ->
            runCatching { bluetooth.getConnectedDevices(profile) }.getOrDefault(emptyList())
        }.distinctBy { it.address.uppercase() }.map { device ->
            AssociatedVehicle(device.address.uppercase(),device.name?.takeIf { it.isNotBlank() } ?: "蓝牙设备 ${device.address.takeLast(5)}")
        }
    }
    fun list(): List<AssociatedVehicle> {
        val cdm = manager ?: return emptyList()
        val pairs: List<Pair<String,Int?>> = if (Build.VERSION.SDK_INT >= 33) cdm.myAssociations.mapNotNull { a -> a.deviceMacAddress?.toString()?.let { it to a.id } }
        else cdm.associations.map { it to null }
        return pairs.map { it.first.uppercase() to it.second }.distinctBy { it.first }.map { (address,id) ->
            val name = if (context.bluetoothPermissionsGranted()) runCatching { context.adapter()?.getRemoteDevice(address)?.name }.getOrNull() else null
            AssociatedVehicle(address, name?.takeIf { it.isNotBlank() } ?: "蓝牙车辆 ${address.takeLast(5)}", id)
        }
    }
    fun refresh() { context.rideRepository.vehicles.value = runCatching { list() }.getOrDefault(emptyList()) }
    @RequiresApi(36)
    private fun request(vehicle: AssociatedVehicle) = ObservingDevicePresenceRequest.Builder().setAssociationId(requireNotNull(vehicle.id)).build()
    fun observe(vehicle: AssociatedVehicle, enabled: Boolean) {
        val cdm = manager ?: error("此设备不支持配套设备管理")
        if (Build.VERSION.SDK_INT >= 36) {
            if (enabled) cdm.startObservingDevicePresence(request(vehicle)) else cdm.stopObservingDevicePresence(request(vehicle))
        } else {
            if (enabled) cdm.startObservingDevicePresence(vehicle.address) else cdm.stopObservingDevicePresence(vehicle.address)
        }
    }
    fun remove(vehicle: AssociatedVehicle) {
        val cdm = manager ?: error("此设备不支持配套设备管理")
        runCatching { observe(vehicle,false) }
        if (Build.VERSION.SDK_INT >= 33 && vehicle.id != null) cdm.disassociate(vehicle.id) else cdm.disassociate(vehicle.address)
        refresh()
    }
}
