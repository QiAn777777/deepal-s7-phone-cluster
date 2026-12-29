package com.deepal.s7cluster

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

/**
 * 原生桥接：向页面提供不依赖 HTTPS 安全上下文的 GPS 与加速度传感器数据。
 * JS 侧优先调用 window.S7Native，网页版回退到浏览器 API。
 */
class S7NativeBridge(private val activity: MainActivity, private val web: WebView) {

    private val locMgr = activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val sensorMgr = activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val handler = Handler(Looper.getMainLooper())

    private var gpsRunning = false
    private var motionRunning = false
    private var pendingGpsStart = false
    private var lastGpsTime = -1L
    private var lastGpsLoc: Location? = null
    private var ble: ObdBleManager? = null

    @JavascriptInterface
    fun isNative(): Boolean = true

    @JavascriptInterface
    fun startGps() {
        if (!activity.hasFineLocation()) {
            pendingGpsStart = true
            activity.requestLocationPermission()
            return
        }
        if (gpsRunning) return
        gpsRunning = true
        activity.startClusterService()
        try {
            locMgr.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, locationListener)
            if (locMgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locMgr.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 200L, 0f, locationListener)
            }
        } catch (_: SecurityException) {
            gpsRunning = false
        }
    }

    @JavascriptInterface
    fun startMotion() {
        val acc = sensorMgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        if (motionRunning) return
        motionRunning = true
        registerMotion(acc)
    }

    @JavascriptInterface
    fun obdScan() {
        activity.requestBlePermissions {
            val m = getBle()
            m.scan { list ->
                callJs("window.onS7ObdDevices && window.onS7ObdDevices(${m.devicesJson(list)})")
            }
        }
    }

    @JavascriptInterface
    fun obdConnect(address: String) {
        activity.requestBlePermissions {
            getBle().connect(
                address,
                ok = { name -> callJs("if(window.__obdConnCb) window.__obdConnCb.ok(${JSONObject.quote(name)})") },
                err = { msg -> callJs("if(window.__obdConnCb) window.__obdConnCb.err(${JSONObject.quote(msg)})") }
            )
        }
    }

    @JavascriptInterface
    fun obdSend(cmd: String) {
        getBle().write(cmd)
    }

    @JavascriptInterface
    fun obdDisconnect() {
        ble?.disconnect()
    }

    private fun getBle(): ObdBleManager {
        if (ble == null) {
            ble = ObdBleManager(activity) { chunk ->
                callJs("window.onS7BleData && window.onS7BleData(${JSONObject.quote(chunk)})")
            }
        }
        return ble!!
    }

    @JavascriptInterface
    fun keepScreenOn(enabled: Boolean) {
        handler.post {
            if (enabled) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun onPermissionsGranted() {
        if (pendingGpsStart) {
            pendingGpsStart = false
            startGps()
        } else {
            activity.startClusterService()
        }
    }

    fun onResume() {
        if (motionRunning) registerMotion(sensorMgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER))
    }

    fun onPause() {
        if (motionRunning) sensorMgr.unregisterListener(motionListener)
    }

    fun onDestroy() {
        try { locMgr.removeUpdates(locationListener) } catch (_: SecurityException) {}
        sensorMgr.unregisterListener(motionListener)
        ble?.disconnect()
    }

    private fun registerMotion(sensor: Sensor?) {
        if (sensor == null) return
        sensorMgr.registerListener(motionListener, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            if (loc.provider == LocationManager.GPS_PROVIDER &&
                loc.time != 0L && loc.time == lastGpsTime
            ) return
            lastGpsTime = loc.time
            val satellites = if (Build.VERSION.SDK_INT >= 26 && loc.extras != null) {
                loc.extras!!.getInt("satellites", -1)
            } else -1
            val prev = lastGpsLoc
            val fallbackSpeed = if (prev != null && prev.provider == loc.provider && loc.time > prev.time) {
                val dt = (loc.time - prev.time) / 1000.0
                if (dt > 0.2 && loc.accuracy < 30) prev.distanceTo(loc) / dt * 3.6 else -1.0
            } else -1.0
            lastGpsLoc = loc
            val json = JSONObject().apply {
                put("speed", (loc.speed * 3.6).toDouble())
                put("hasSpeed", loc.hasSpeed())
                put("fallbackSpeed", fallbackSpeed)
                put("accuracy", loc.accuracy.toDouble())
                put("heading", loc.bearing.toDouble())
                put("hasHeading", loc.hasBearing())
                put("altitude", loc.altitude)
                put("satellites", satellites)
                put("provider", loc.provider)
                put("ts", loc.time)
            }
            callJs("window.onS7Gps && window.onS7Gps($json)")
        }

        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private val motionListener = object : SensorEventListener {
        private var gx = 0f
        private var gy = 0f
        private var gz = 0f
        private var initialized = false

        override fun onSensorChanged(event: SensorEvent) {
            val a = event.values
            if (!initialized) {
                gx = a[0]; gy = a[1]; gz = a[2]
                initialized = true
                return
            }
            gx = gx * 0.92f + a[0] * 0.08f
            gy = gy * 0.92f + a[1] * 0.08f
            gz = gz * 0.92f + a[2] * 0.08f
            val lx = a[0] - gx
            val ly = a[1] - gy
            val rotation = activity.windowManager.defaultDisplay.rotation
            val (longAcc, latAcc) = when (rotation) {
                Surface.ROTATION_90 -> Pair(-ly, lx)
                Surface.ROTATION_270 -> Pair(ly, -lx)
                Surface.ROTATION_180 -> Pair(-lx, -ly)
                else -> Pair(lx, ly)
            }
            val json = JSONObject().apply {
                put("long", (longAcc / 9.81).toDouble())
                put("lat", (latAcc / 9.81).toDouble())
                put("ts", System.currentTimeMillis())
            }
            callJs("window.onS7Motion && window.onS7Motion($json)")
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun callJs(script: String) {
        handler.post { web.evaluateJavascript(script, null) }
    }
}
