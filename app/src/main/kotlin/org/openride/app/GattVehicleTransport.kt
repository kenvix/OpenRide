package org.openride.app

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Build
import org.openride.core.VehicleTransport
import org.openride.core.VehicleProtocol
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal class GattVehicleTransport(private val context: Context, private val address: String, private val protocol: VehicleProtocol = VehicleProtocol.V1,
    private val autoConnect: Boolean = false, private val onConnectionChanged: (Boolean) -> Unit = {}) : VehicleTransport {
    @Volatile private var cancelled=false
    private fun checkActive() { check(!cancelled && !Thread.currentThread().isInterrupted) { "Vehicle operation cancelled" } }
    companion object {
        private val active=java.util.concurrent.CopyOnWriteArraySet<GattVehicleTransport>()
        fun cancelActive() { active.forEach { it.cancelled=true; it.close() } }
    }
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile var isConnected=false; private set
    @Volatile var generation=0L; private set
    @Volatile var keepConnected=false
    @Volatile private var ready=false
    val isCancelled get() = cancelled
    @Volatile private var rssiRequest: CompletableFuture<Int>? = null
    fun release() { active.remove(this) }
    private var writer: BluetoothGattCharacteristic? = null
    @Volatile private var reader: BluetoothGattCharacteristic? = null
    @Volatile private var mtu = 23
    private val channels = mutableMapOf<Int,BluetoothGattCharacteristic>()
    private val writers = mutableMapOf<Int,BluetoothGattCharacteristic>()
    private val standard get() = protocol == VehicleProtocol.STANDARD || protocol == VehicleProtocol.STANDARD_2_1
    private val yadea get() = protocol.brand == org.openride.core.VehicleBrand.YADEA
    private enum class Operation { CONNECT, SERVICES, MTU, DESCRIPTOR, WRITE, READ }
    @Volatile private var pendingValue: Pair<UUID,CompletableFuture<ByteArray>>? = null
    @Volatile private var operation: Pair<Operation,CompletableFuture<Int>>? = null
    private val indications = LinkedBlockingQueue<Result<ByteArray>>(64)
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if(gatt !== g) return
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                isConnected=false; ready=false; generation++; onConnectionChanged(false)
                val error = IllegalStateException("车辆蓝牙连接已断开（$status）")
                operation?.second?.completeExceptionally(error)
                rssiRequest?.completeExceptionally(error)
                indications.offer(Result.failure(error))
                if(keepConnected && !cancelled) runCatching { g.connect() }
            } else if(newState == BluetoothProfile.STATE_CONNECTED) {
                isConnected=true; generation++; onConnectionChanged(true)
                complete(Operation.CONNECT,status)
            }
        }
        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if(gatt !== g) return
            if(status == BluetoothGatt.GATT_SUCCESS) rssiRequest?.complete(rssi)
            else rssiRequest?.completeExceptionally(IllegalStateException("无法读取车辆信号（$status）"))
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { if(gatt === g) complete(Operation.SERVICES,status) }
        override fun onMtuChanged(g: BluetoothGatt, value: Int, status: Int) {
            if(gatt !== g) return
            if(status == BluetoothGatt.GATT_SUCCESS) mtu = value
            complete(Operation.MTU,status)
        }
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) { if(gatt === g) complete(Operation.DESCRIPTOR,status) }
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) { if(gatt === g) complete(Operation.WRITE,status) }
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if(gatt === g) receivedValue(characteristic,value,status)
        }
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if(Build.VERSION.SDK_INT < 33 && gatt === g) receivedValue(characteristic,characteristic.value ?: byteArrayOf(),status)
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) { if(gatt === g) receive(characteristic,value) }
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if(Build.VERSION.SDK_INT < 33 && gatt === g) receive(characteristic,characteristic.value ?: return)
        }
        private fun receive(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if(characteristic.uuid != reader?.uuid || value.isEmpty()) return
            if(!indications.offer(Result.success(value.copyOf()))) {
                indications.clear()
                indications.offer(Result.failure(IllegalStateException("车辆应答过多，请重新连接")))
            }
        }
    }

    private fun receivedValue(characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        val pending = pendingValue?.takeIf { it.first == characteristic.uuid && operation?.first == Operation.READ } ?: return
        if(status == BluetoothGatt.GATT_SUCCESS) pending.second.complete(value.copyOf())
        else pending.second.completeExceptionally(IllegalStateException("无法读取车辆蓝牙特征（$status）"))
        complete(Operation.READ,status)
    }

    private fun complete(kind: Operation, status: Int) { operation?.takeIf { it.first == kind }?.second?.complete(status) }
    private fun await(kind: Operation, start: () -> Boolean, timeoutMs: Long = 5000) {
        checkActive()
        val future = CompletableFuture<Int>()
        operation = kind to future
        try {
            check(start()) { "无法开始车辆蓝牙操作" }
            check(future.get(timeoutMs,TimeUnit.MILLISECONDS) == BluetoothGatt.GATT_SUCCESS) { "车辆蓝牙操作失败" }
        } finally { operation = null }
    }

    override fun connect() {
        checkActive()
        check(context.bluetoothPermissionsGranted()) { "请授予附近设备权限" }
        active.add(this)
        indications.clear()
        checkActive()
        if(ready && isConnected) {
            if(standard || yadea) selectChannel(0)
            return
        }
        val device = context.adapter()?.getRemoteDevice(address) ?: error("无法获取车辆蓝牙设备")
        try {
            if(gatt == null) {
                mtu=23
                await(Operation.CONNECT,{
                    gatt = device.connectGatt(context,autoConnect,callback,BluetoothDevice.TRANSPORT_LE)
                    gatt != null
                })
            } else if(!isConnected) await(Operation.CONNECT,{
                if(isConnected) { complete(Operation.CONNECT,BluetoothGatt.GATT_SUCCESS); true }
                else checkNotNull(gatt).connect()
            })
            val connected = checkNotNull(gatt)
            channels.clear(); writers.clear()
            await(Operation.SERVICES,{ connected.discoverServices() })
            val subscriptions: List<BluetoothGattCharacteristic>
            if(yadea) {
                fun characteristic(service: String, value: String): BluetoothGattCharacteristic {
                    val selected = connected.services.singleOrNull { it.uuid == UUID.fromString(service) }
                    return selected?.getCharacteristic(UUID.fromString(value)) ?: error("未找到匹配的雅迪蓝牙特征")
                }
                if(protocol == VehicleProtocol.YADEA_SCOOTER) {
                    val service = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
                    channels[0] = characteristic(service,"6e400003-b5a3-f393-e0a9-e50e24dcca9e")
                    writers[0] = characteristic(service,"6e400002-b5a3-f393-e0a9-e50e24dcca9e")
                } else {
                    val authService = "e7810b92-73ae-499d-8c15-faa9aef0c3f2"
                    val classic = protocol == VehicleProtocol.YADEA_CLASSIC
                    val controlService = if(classic) "e7810b82-73ae-499d-8c15-faa9aef0c3f2" else "e7810bd2-73ae-499d-8c15-faa9aef0c3f2"
                    channels[0] = characteristic(authService,"bef8e7e1-9c21-4c9e-b632-bd58c1009f9f")
                    writers[0] = characteristic(authService,"bef8e7e0-9c21-4c9e-b632-bd58c1009f9f")
                    channels[1] = characteristic(controlService,if(classic) "bef8e7db-9c21-4c9e-b632-bd58c1009f9f" else "bef8e820-9c21-4c9e-b632-bd58c1009f9f")
                    writers[1] = characteristic(controlService,if(classic) "bef8e7da-9c21-4c9e-b632-bd58c1009f9f" else "bef8e821-9c21-4c9e-b632-bd58c1009f9f")
                }
                subscriptions = channels.values.toList()
                selectChannel(0)
            } else if(standard) {
                val services = connected.services.filter { service ->
                    (0..2).all { channel -> service.getCharacteristic(standardUuid(channel)) != null }
                }
                check(services.size == 1) { "未找到兼容的车辆服务，请检查车辆协议类型" }
                (0..2).forEach { channel -> channels[channel] = checkNotNull(services.single().getCharacteristic(standardUuid(channel))) }
                services.single().getCharacteristic(standardUuid(4))?.takeIf {
                    it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 &&
                        it.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")) != null
                }?.let { channels[4]=it }
                val audioWrite = connected.services.flatMap { it.characteristics }.singleOrNull { it.uuid == UUID.fromString("00007001-0000-1000-8000-00805f9b34fb") }
                val audioRead = connected.services.flatMap { it.characteristics }.singleOrNull { it.uuid == UUID.fromString("00007002-0000-1000-8000-00805f9b34fb") }
                if(audioWrite != null && audioRead != null) { channels[3]=audioRead; writers[3]=audioWrite }
                subscriptions = channels.values.toList()
                selectChannel(0)
            } else {
                val pairs = connected.services.mapNotNull { service ->
                    val notify = service.characteristics.filter { it.uuid.toString().contains("adb1",true) }
                    val write = service.characteristics.filter { it.uuid.toString().contains("adb2",true) }
                    if(notify.size == 1 && write.size == 1) notify.single() to write.single() else null
                }
                check(pairs.size == 1) { "未找到兼容的车辆服务，请检查车辆协议类型" }
                reader = pairs.single().first; writer = pairs.single().second
                subscriptions = listOf(pairs.single().first)
            }
            subscriptions.forEach { characteristic ->
                val indicate = characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                check(indicate || characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) { "车辆缺少应答特征" }
                check(connected.setCharacteristicNotification(characteristic,true)) { "无法订阅车辆应答" }
                val descriptor = characteristic.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")) ?: error("车辆缺少应答描述符")
                val value = if(indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                await(Operation.DESCRIPTOR,{
                    if(Build.VERSION.SDK_INT >= 33) connected.writeDescriptor(descriptor,value) == BluetoothStatusCodes.SUCCESS
                    else { descriptor.value = value; connected.writeDescriptor(descriptor) }
                })
            }
            await(Operation.MTU,{ connected.requestMtu(517) })
            ready=true
        } catch(error: Exception) { close(); throw error }
    }

    override fun write(packet: ByteArray) {
        checkActive()
        val connected = checkNotNull(gatt) { "车辆尚未连接" }
        val characteristic = checkNotNull(writer)
        val writeType = if(characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            else if(characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else error("车辆缺少写入特征")
        require(packet.isNotEmpty() && packet.size <= mtu-3) { "车辆的蓝牙数据长度不足，请重新连接" }
        await(Operation.WRITE,{
            if(Build.VERSION.SDK_INT >= 33) connected.writeCharacteristic(characteristic,packet,writeType) == BluetoothStatusCodes.SUCCESS
            else { characteristic.writeType = writeType; characteristic.value = packet; connected.writeCharacteristic(characteristic) }
        })
    }

    override fun read(timeoutMs: Long): ByteArray =
        (indications.poll(timeoutMs,TimeUnit.MILLISECONDS) ?: throw TimeoutException("车辆应答超时")).getOrThrow()

    override fun readValue(): ByteArray {
        val connected = checkNotNull(gatt)
        val characteristic = checkNotNull(writer)
        check(characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) { "车辆缺少认证读取特征" }
        val value = CompletableFuture<ByteArray>()
        pendingValue = characteristic.uuid to value
        try {
            await(Operation.READ,{ connected.readCharacteristic(characteristic) })
            return value.get(1,TimeUnit.SECONDS)
        } finally { pendingValue = null }
    }

    private fun standardUuid(channel: Int) = UUID.fromString("0000780$channel-0000-1000-8000-00805f9b34fb")
    override fun selectChannel(channel: Int) {
        require((standard || yadea) && channels.containsKey(channel))
        reader = checkNotNull(channels[channel]); writer = writers[channel] ?: reader
    }
    override fun discardResponses() { indications.clear() }

    @Synchronized fun readConnectedRssi(): Int? {
        if(!isConnected || cancelled) return null
        val connected=gatt ?: return null
        val request=CompletableFuture<Int>()
        rssiRequest=request
        return try {
            if(!connected.readRemoteRssi()) null else request.get(1000,TimeUnit.MILLISECONDS).takeIf { it in -127..-1 }
        } catch(_: Exception) { null }
        finally { if(rssiRequest === request) rssiRequest=null }
    }

    override fun close() {
        active.remove(this)
        val previous = gatt
        ready=false; isConnected=false; onConnectionChanged(false)
        rssiRequest?.completeExceptionally(IllegalStateException("车辆会话已结束")); rssiRequest=null
        gatt = null; reader = null; writer = null
        channels.clear()
        writers.clear()
        pendingValue?.second?.completeExceptionally(IllegalStateException("车辆会话已结束"))
        pendingValue = null
        runCatching { previous?.disconnect() }
        runCatching { previous?.close() }
        operation?.second?.completeExceptionally(IllegalStateException("车辆会话已结束"))
        operation = null
        indications.clear()
    }
}
