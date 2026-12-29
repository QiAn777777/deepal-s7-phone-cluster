package com.deepal.s7cluster

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** BLE UART 传输层：扫描、连接、收发 ELM327 命令，不解析车辆协议（解析在页面 JS 中）。 */
class ObdBleManager(private val ctx: Context, private val onData: (String) -> Unit) {

    data class Device(val name: String, val address: String)

    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var connOk: ((String) -> Unit)? = null
    private var connErr: ((String) -> Unit)? = null

    private val profiles = listOf(
        Triple(
            "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
            "6e400002-b5a3-f393-e0a9-e50e24dcca9e",
            "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
        ),
        Triple(
            "0000ffe0-0000-1000-8000-00805f9b34fb",
            "0000ffe1-0000-1000-8000-00805f9b34fb",
            "0000ffe1-0000-1000-8000-00805f9b34fb"
        ),
        Triple(
            "49535343-fe7d-4ae5-8fa9-9fafd205e455",
            "49535343-8841-43f4-a8d4-ecbe34729bb3",
            "49535343-1e4d-4bd9-ba61-23c2476475df"
        ),
        Triple(
            "0000fff0-0000-1000-8000-00805f9b34fb",
            "0000fff1-0000-1000-8000-00805f9b34fb",
            "0000fff2-0000-1000-8000-00805f9b34fb"
        )
    )

    fun hasPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun scan(done: (List<Device>) -> Unit) {
        val scanner = adapter?.bluetoothLeScanner
        if (!hasPermission() || scanner == null) {
            done(emptyList())
            return
        }
        val found = LinkedHashMap<String, String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device
                val name = try { dev.name } catch (_: SecurityException) { null }
                if (!name.isNullOrBlank()) found[dev.address] = name
            }
            override fun onScanFailed(errorCode: Int) = done(emptyList())
        }
        scanner.startScan(cb)
        handler.postDelayed({
            try { scanner.stopScan(cb) } catch (_: SecurityException) {}
            done(found.map { Device(it.value, it.key) })
        }, 4000)
    }

    fun devicesJson(list: List<Device>): JSONArray {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().apply {
                put("name", it.name)
                put("address", it.address)
            })
        }
        return arr
    }

    @SuppressLint("MissingPermission")
    fun connect(address: String, ok: (String) -> Unit, err: (String) -> Unit) {
        val bt = adapter
        if (bt == null || !bt.isEnabled) { err("蓝牙未开启"); return }
        if (!hasPermission()) { err("缺少蓝牙权限"); return }
        val dev: BluetoothDevice = try {
            bt.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) { err("设备地址无效"); return }
        connOk = ok
        connErr = err
        disconnect()
        gatt = dev.connectGatt(ctx, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    fun write(text: String) {
        val c = rx ?: return
        val g = gatt ?: return
        c.value = text.toByteArray(Charsets.US_ASCII)
        c.writeType = if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        try { g.writeCharacteristic(c) } catch (_: SecurityException) {}
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        try { gatt?.close() } catch (_: SecurityException) {}
        gatt = null
        rx = null
        tx = null
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                connErr?.invoke("连接失败 status=$status")
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
            else if (newState == BluetoothProfile.STATE_DISCONNECTED) connErr?.invoke("设备已断开")
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) { connErr?.invoke("服务发现失败"); return }
            for (p in profiles) {
                val svc = g.getService(UUID.fromString(p.first)) ?: continue
                val w = svc.characteristics.firstOrNull {
                    (it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                }
                val n = svc.characteristics.firstOrNull {
                    (it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                }
                if (w == null || n == null) continue
                rx = w
                tx = n
                g.setCharacteristicNotification(n, true)
                val desc = n.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
                if (desc != null) {
                    desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(desc)
                }
                val name = try { g.device.name } catch (_: SecurityException) { null } ?: "BLE OBD"
                connOk?.invoke(name)
                return
            }
            connErr?.invoke("未找到兼容的 BLE UART 服务")
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val text = if (Build.VERSION.SDK_INT >= 33) {
                try { c.getStringValue(0) } catch (_: Exception) { String(c.value, Charsets.US_ASCII) }
            } else {
                String(c.value, Charsets.US_ASCII)
            }
            onData(text)
        }
    }
}
