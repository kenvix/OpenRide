package org.openride.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.openride.core.VehicleProtocol
import org.openride.core.VehicleTransport

internal val Context.vehicleConnections get() = (applicationContext as RideApplication).connections

internal class VehicleConnections(private val context: Context) {
    private data class Entry(val protocol: VehicleProtocol, val transport: GattVehicleTransport, var leases: Int = 0)
    private val entries=mutableMapOf<String,Entry>()
    private var retainedAddress: String? = null
    val connected=MutableStateFlow<Map<String,Boolean>>(emptyMap())

    @Synchronized fun retain(address: String?) {
        retainedAddress=address?.uppercase()
        entries.toMap().forEach { (key,entry) ->
            entry.transport.keepConnected=key == retainedAddress
            if(key != retainedAddress && entry.leases == 0) {
                entries.remove(key); entry.transport.close()
            }
        }
    }

    @Synchronized fun acquire(address: String, protocol: VehicleProtocol): VehicleTransport {
        val key=address.uppercase()
        var entry=entries[key]
        if(entry == null || entry.protocol != protocol || entry.transport.isCancelled) {
            entry?.transport?.close()
            entry=Entry(protocol,GattVehicleTransport(context,key,protocol,autoConnect=key == retainedAddress) { value ->
                synchronized(this) { connected.value=connected.value+(key to value) }
            })
            entries[key]=entry
        }
        val selected=entry
        selected.transport.keepConnected=key == retainedAddress
        selected.leases++
        return object : VehicleTransport by selected.transport {
            private var released=false
            override fun close() = synchronized(this@VehicleConnections) {
                if(!released) {
                    released=true
                    selected.leases--
                    selected.transport.release()
                    if(key != retainedAddress || selected.transport.isCancelled) {
                        if(entries[key] === selected) entries.remove(key)
                        selected.transport.close()
                    }
                }
            }
        }
    }

    @Synchronized fun invalidate(address: String) {
        entries.remove(address.uppercase())?.transport?.close()
    }
    @Synchronized fun generation(address: String): Long? = entries[address.uppercase()]?.transport?.takeIf { it.isConnected && !it.isCancelled }?.generation

    fun readRssi(address: String): Int? {
        val transport=synchronized(this) { entries[address.uppercase()]?.transport }
        return transport?.readConnectedRssi()
    }
}
