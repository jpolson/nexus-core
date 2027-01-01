package dev.jpolson.nexuscore.mcp.nativepack

import android.Manifest
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Layer 1 Device, Sensors, Hardware Controls, Clipboard, Settings, and App/Intent launcher helper.
 */
class DeviceSystemTools(private val context: Context) {

    private val appContext: Context = context.applicationContext ?: context

    suspend fun handleDevice(
        op: String,
        value: String?,
        minutes: Int?,
        label: String?
    ): Pair<Boolean, String> {
        return when (op.lowercase(Locale.ROOT).trim()) {
            "telemetry" -> false to readTelemetry()
            "location" -> readLocation()
            "sensors" -> readSensorsSnapshot()
            "flashlight" -> toggleFlashlight(value)
            "volume" -> handleVolume(value, label)
            "alarm" -> setAlarm(value, label)
            "timer" -> setTimer(minutes, label)
            "clipboard" -> handleClipboard(value, label)
            "settings_read" -> readSettings(value)
            else -> true to "Unknown device op '$op'. Use: telemetry|location|sensors|flashlight|volume|alarm|timer|clipboard|settings_read."
        }
    }

    fun readTelemetry(): String {
        val bm = appContext.getSystemService(BatteryManager::class.java)
        val batteryIntent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?: batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val pm = appContext.getSystemService(PowerManager::class.java)
        val thermalHeadroom = runCatching { pm?.getThermalHeadroom(10) }.getOrNull()
        val thermalStatus = runCatching { pm?.currentThermalStatus }.getOrNull()

        val am = appContext.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val availMb = memInfo.availMem / (1024L * 1024L)
        val totalMb = memInfo.totalMem / (1024L * 1024L)

        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val netDesc = buildList {
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("WIFI")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("CELLULAR")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN/TAILSCALE")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ETH")
        }.ifEmpty { listOf("OFFLINE") }.joinToString("+")

        val headroomStr = thermalHeadroom?.let { String.format(Locale.US, "%.2f", it) } ?: "—"
        return "DEVICE=${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT}) | " +
            "BATT=${level}% (charging=$charging) | THERMAL_HEADROOM_10S=$headroomStr (status=$thermalStatus) | " +
            "RAM=${availMb}MB/${totalMb}MB free | NET=$netDesc"
    }

    @Suppress("MissingPermission")
    private fun readLocation(): Pair<Boolean, String> {
        val fine = appContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = appContext.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            return true to "PERMISSION_REQUIRED: ACCESS_FINE_LOCATION or ACCESS_COARSE_LOCATION not granted."
        }
        val lm = appContext.getSystemService(LocationManager::class.java)
            ?: return true to "LocationManager unavailable."
        val providers = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        var best: Location? = null
        for (prov in providers) {
            val loc = runCatching { lm.getLastKnownLocation(prov) }.getOrNull() ?: continue
            if (best == null || loc.time > best.time) best = loc
        }
        return if (best == null) {
            false to "LOCATION: No cached fix available yet."
        } else {
            false to String.format(
                Locale.US,
                "LOCATION: lat=%.6f, lon=%.6f, acc=%.1fm, prov=%s, ageSec=%d",
                best.latitude,
                best.longitude,
                best.accuracy,
                best.provider ?: "?",
                ((System.currentTimeMillis() - best.time) / 1000L).coerceAtLeast(0L)
            )
        }
    }

    private suspend fun readSensorsSnapshot(): Pair<Boolean, String> = withContext(Dispatchers.Default) {
        val sm = appContext.getSystemService(SensorManager::class.java)
            ?: return@withContext true to "SensorManager unavailable."

        val targets = listOf(
            Sensor.TYPE_PRESSURE to "pressure_hpa",
            Sensor.TYPE_LIGHT to "light_lux",
            Sensor.TYPE_ACCELEROMETER to "accel_ms2",
            Sensor.TYPE_STEP_COUNTER to "step_counter"
        )

        val readings = LinkedHashMap<String, String>()
        val listenerMap = mutableListOf<Pair<Sensor, SensorEventListener>>()
        val deferred = CompletableDeferred<Unit>()

        for ((type, label) in targets) {
            val sensor = sm.getDefaultSensor(type) ?: continue
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val v = event.values.take(3).joinToString(",") {
                        String.format(Locale.US, "%.2f", it)
                    }
                    synchronized(readings) {
                        readings[label] = v
                        if (readings.size >= listenerMap.size && !deferred.isCompleted) {
                            deferred.complete(Unit)
                        }
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            listenerMap.add(sensor to listener)
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        }

        if (listenerMap.isEmpty()) {
            return@withContext false to "SENSORS: No matching hardware sensors found."
        }

        withTimeoutOrNull(700L) { deferred.await() }
        for ((_, listener) in listenerMap) {
            sm.unregisterListener(listener)
        }

        val summary = targets.map { (_, label) ->
            "$label=${readings[label] ?: "—"}"
        }.joinToString(" | ")
        false to "SENSORS: $summary"
    }

    private fun toggleFlashlight(value: String?): Pair<Boolean, String> {
        val cm = appContext.getSystemService(CameraManager::class.java)
            ?: return true to "CameraManager unavailable."
        val enable = when (value?.lowercase(Locale.ROOT)?.trim()) {
            "on", "true", "1", "enable" -> true
            "off", "false", "0", "disable" -> false
            else -> return true to "flashlight value must be 'on' or 'off'."
        }
        return runCatching {
            val backFlashId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: throw IllegalStateException("No camera with flash found")
            cm.setTorchMode(backFlashId, enable)
            false to "Flashlight torch=${if (enable) "ON" else "OFF"} (camera=$backFlashId)"
        }.getOrElse { err ->
            true to "Flashlight toggle failed: ${err.message}"
        }
    }

    private fun handleVolume(value: String?, streamLabel: String?): Pair<Boolean, String> {
        val am = appContext.getSystemService(AudioManager::class.java)
            ?: return true to "AudioManager unavailable."
        val stream = when (streamLabel?.lowercase(Locale.ROOT)?.trim()) {
            "ring" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "call", "voice" -> AudioManager.STREAM_VOICE_CALL
            "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
            else -> AudioManager.STREAM_MUSIC
        }
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        val curr = am.getStreamVolume(stream)
        val reqPct = value?.trim()?.toIntOrNull()
        if (reqPct == null) {
            return false to "VOLUME (${streamLabel ?: "music"}): $curr/$max (${(curr * 100) / max}%)"
        }
        val targetVol = ((reqPct.coerceIn(0, 100) / 100.0) * max).toInt().coerceIn(0, max)
        return runCatching {
            am.setStreamVolume(stream, targetVol, 0)
            false to "VOLUME (${streamLabel ?: "music"}) set to $targetVol/$max (${reqPct.coerceIn(0, 100)}%)"
        }.getOrElse { err ->
            true to "Volume set failed: ${err.message}"
        }
    }

    private fun setAlarm(value: String?, label: String?): Pair<Boolean, String> {
        val parts = value.orEmpty().trim().split(':')
        val hour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23)
            ?: return true to "alarm requires value='HH:MM' (24h)."
        val minute = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(intent)
            false to String.format(Locale.US, "Alarm scheduled for %02d:%02d (%s)", hour, minute, label ?: "NEXUS")
        }.getOrElse { err ->
            true to "Alarm intent failed: ${err.message}"
        }
    }

    private fun setTimer(minutes: Int?, label: String?): Pair<Boolean, String> {
        val mins = (minutes ?: 1).coerceIn(1, 1440)
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, mins * 60)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(intent)
            false to "Timer set for ${mins}m (${label ?: "NEXUS"})"
        }.getOrElse { err ->
            true to "Timer intent failed: ${err.message}"
        }
    }

    private fun handleClipboard(value: String?, label: String?): Pair<Boolean, String> {
        val cm = appContext.getSystemService(ClipboardManager::class.java)
            ?: return true to "ClipboardManager unavailable."
        return if (value == null) {
            val txt = cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
            false to if (txt.isEmpty()) "CLIPBOARD: (empty)" else "CLIPBOARD: ${txt.take(1200)}"
        } else {
            cm.setPrimaryClip(ClipData.newPlainText(label ?: "nexus_core", value))
            false to "CLIPBOARD: copied ${value.length} chars."
        }
    }

    private fun readSettings(keySpec: String?): Pair<Boolean, String> {
        val raw = keySpec.orEmpty().trim()
        if (raw.isEmpty()) {
            return true to "settings_read requires value='namespace:key' (e.g. 'global:adb_enabled' or 'secure:enabled_accessibility_services')."
        }
        val (ns, key) = if (':' in raw) {
            raw.substringBefore(':').lowercase(Locale.ROOT) to raw.substringAfter(':')
        } else {
            "system" to raw
        }
        val value = runCatching {
            when (ns) {
                "secure" -> Settings.Secure.getString(appContext.contentResolver, key)
                "global" -> Settings.Global.getString(appContext.contentResolver, key)
                else -> Settings.System.getString(appContext.contentResolver, key)
            }
        }.getOrNull()
        return false to "SETTING[$ns:$key]=${value ?: "<unset>"}"
    }

    fun handleApps(
        op: String,
        query: String?,
        packageName: String?,
        action: String?,
        uri: String?
    ): Pair<Boolean, String> {
        return when (op.lowercase(Locale.ROOT).trim()) {
            "list" -> {
                val pm = appContext.packageManager
                val q = query.orEmpty().trim().lowercase(Locale.ROOT)
                val apps = runCatching {
                    pm.getInstalledApplications(PackageManager.GET_META_DATA)
                }.getOrElse { err ->
                    return true to "Package listing failed: ${err.message}"
                }
                val filtered = apps.asSequence()
                    .filter { app ->
                        val isLaunchable = pm.getLaunchIntentForPackage(app.packageName) != null
                        val isUser = (app.flags and ApplicationInfo.FLAG_SYSTEM) == 0
                        isLaunchable || isUser || q.isNotEmpty()
                    }
                    .map { app ->
                        val label = runCatching { pm.getApplicationLabel(app).toString() }.getOrDefault(app.packageName)
                        label to app.packageName
                    }
                    .filter { (label, pkg) ->
                        q.isEmpty() || label.lowercase(Locale.ROOT).contains(q) || pkg.lowercase(Locale.ROOT).contains(q)
                    }
                    .sortedBy { it.first.lowercase(Locale.ROOT) }
                    .take(40)
                    .map { (label, pkg) -> "$label ($pkg)" }
                    .toList()
                false to if (filtered.isEmpty()) "APPS: 0 matches." else filtered.joinToString("\n")
            }

            "launch" -> {
                val pkg = packageName.orEmpty().trim()
                if (pkg.isEmpty()) return true to "apps launch requires packageName."
                val intent = appContext.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                } ?: return true to "No launchable Activity found for $pkg."
                return runCatching {
                    appContext.startActivity(intent)
                    false to "Launched $pkg"
                }.getOrElse { err ->
                    true to "Launch failed for $pkg: ${err.message}"
                }
            }

            "intent" -> {
                val act = action?.takeIf { it.isNotBlank() } ?: Intent.ACTION_VIEW
                val intent = Intent(act).apply {
                    if (!uri.isNullOrBlank()) data = Uri.parse(uri)
                    if (!packageName.isNullOrBlank()) `package` = packageName
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                return runCatching {
                    appContext.startActivity(intent)
                    false to "Started intent action=$act uri=${uri ?: "—"} pkg=${packageName ?: "—"}"
                }.getOrElse { err ->
                    true to "Intent failed: ${err.message}"
                }
            }

            "share" -> {
                val text = uri ?: query ?: ""
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                    if (!packageName.isNullOrBlank()) `package` = packageName
                }
                val chooser = Intent.createChooser(shareIntent, "Share via NEXUS").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                return runCatching {
                    appContext.startActivity(chooser)
                    false to "Opened Android share sheet (${text.length} chars)."
                }.getOrElse { err ->
                    true to "Share failed: ${err.message}"
                }
            }

            else -> true to "Unknown apps op '$op'. Use: list|launch|intent|share."
        }
    }
}
