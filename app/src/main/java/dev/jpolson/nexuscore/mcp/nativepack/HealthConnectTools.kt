package dev.jpolson.nexuscore.mcp.nativepack

import android.content.Context
import android.health.connect.DeviceDataSource
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.os.Build
import android.os.OutcomeReceiver
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Layer 1 Health Connect domain helper (`androidx.health.connect.client.HealthConnectClient`).
 *
 * - Safely checks `permissionController.getGrantedPermissions()` before every read.
 * - Uses `StepsRecord.COUNT_TOTAL` with Android 14+ / SDK Ext 22
 *   `HealthConnectManager.getCurrentDeviceDataSource()` SPN deduping when available.
 */
class HealthConnectTools(private val context: Context) {

    private val appContext: Context = context.applicationContext ?: context

    suspend fun queryHealth(metric: String, daysBack: Int): Pair<Boolean, String> {
        val status = runCatching { HealthConnectClient.getSdkStatus(appContext) }
            .getOrDefault(HealthConnectClient.SDK_UNAVAILABLE)
        if (status != HealthConnectClient.SDK_AVAILABLE) {
            return true to "Health Connect unavailable (sdkStatus=$status). Install/enable Health Connect in Android Settings."
        }

        val client = runCatching { HealthConnectClient.getOrCreate(appContext) }.getOrNull()
            ?: return true to "Failed to initialize HealthConnectClient."

        val granted = runCatching { client.permissionController.getGrantedPermissions() }
            .getOrElse { err ->
                return true to "Failed checking Health Connect permissions: ${err.message}"
            }

        val days = daysBack.coerceIn(1, 30)
        val end = Instant.now()
        val start = end.minus(days.toLong(), ChronoUnit.DAYS)
        val filter = TimeRangeFilter.between(start, end)
        val norm = metric.lowercase(Locale.ROOT).trim()

        return when (norm) {
            "steps" -> readSteps(client, granted, filter, days)
            "sleep" -> readSleep(client, granted, filter, days)
            "heart_rate", "hr" -> readHeartRate(client, granted, filter, days)
            "resting_hr", "rhr" -> readRestingHeartRate(client, granted, filter, days)
            "summary", "all" -> readSummary(client, granted, filter, days)
            else -> true to "Unknown health metric '$metric'. Use: steps|sleep|heart_rate|resting_hr|summary."
        }
    }

    private suspend fun readSteps(
        client: HealthConnectClient,
        granted: Set<String>,
        filter: TimeRangeFilter,
        days: Int
    ): Pair<Boolean, String> {
        val perm = HealthPermission.getReadPermission(StepsRecord::class)
        if (perm !in granted) {
            return true to "PERMISSION_REQUIRED: Grant Health Connect $perm first."
        }

        val deviceSpnOrigin = resolveCurrentDeviceSpnOrigin()
        val dataOriginFilter = if (!deviceSpnOrigin.isNullOrBlank()) {
            setOf(DataOrigin(deviceSpnOrigin))
        } else {
            emptySet()
        }

        val agg = runCatching {
            client.aggregate(
                AggregateRequest(
                    metrics = setOf(StepsRecord.COUNT_TOTAL),
                    timeRangeFilter = filter,
                    dataOriginFilter = dataOriginFilter
                )
            )
        }.getOrElse { err ->
            return true to "Health Connect steps read failed: ${err.message}"
        }

        var totalSteps = agg[StepsRecord.COUNT_TOTAL]
        var originNote = deviceSpnOrigin ?: "merged_default"
        if (totalSteps == null && dataOriginFilter.isNotEmpty()) {
            // Fallback to merged aggregation if device SPN origin had no records in range
            val fallbackAgg = runCatching {
                client.aggregate(AggregateRequest(setOf(StepsRecord.COUNT_TOTAL), filter))
            }.getOrNull()
            totalSteps = fallbackAgg?.get(StepsRecord.COUNT_TOTAL)
            originNote = "merged_fallback (spn=$deviceSpnOrigin empty)"
        }

        val countStr = totalSteps?.toString() ?: "0"
        return false to "STEPS (${days}d): total=$countStr | dataSource=$originNote"
    }

    private suspend fun readSleep(
        client: HealthConnectClient,
        granted: Set<String>,
        filter: TimeRangeFilter,
        days: Int
    ): Pair<Boolean, String> {
        val perm = HealthPermission.getReadPermission(SleepSessionRecord::class)
        if (perm !in granted) {
            return true to "PERMISSION_REQUIRED: Grant Health Connect $perm first."
        }

        val response = runCatching {
            client.readRecords(
                ReadRecordsRequest(
                    recordType = SleepSessionRecord::class,
                    timeRangeFilter = filter,
                    ascendingOrder = false,
                    pageSize = 15
                )
            )
        }.getOrElse { err ->
            return true to "Health Connect sleep read failed: ${err.message}"
        }

        if (response.records.isEmpty()) {
            return false to "SLEEP (${days}d): 0 sessions recorded."
        }

        val lines = response.records.take(5).map { rec ->
            val mins = Duration.between(rec.startTime, rec.endTime).toMinutes()
            val hrs = String.format(Locale.US, "%.1fh", mins / 60.0)
            val deepMin = stageMinutes(rec, SleepSessionRecord.STAGE_TYPE_DEEP)
            val remMin = stageMinutes(rec, SleepSessionRecord.STAGE_TYPE_REM)
            val lightMin = stageMinutes(rec, SleepSessionRecord.STAGE_TYPE_LIGHT)
            "${rec.startTime.toString().take(16)}..${rec.endTime.toString().substring(11, 16)} ($hrs; deep=${deepMin}m rem=${remMin}m light=${lightMin}m)"
        }
        return false to "SLEEP (${days}d, ${response.records.size} sessions):\n" + lines.joinToString("\n")
    }

    private suspend fun readHeartRate(
        client: HealthConnectClient,
        granted: Set<String>,
        filter: TimeRangeFilter,
        days: Int
    ): Pair<Boolean, String> {
        val perm = HealthPermission.getReadPermission(HeartRateRecord::class)
        if (perm !in granted) {
            return true to "PERMISSION_REQUIRED: Grant Health Connect $perm first."
        }

        val agg = runCatching {
            client.aggregate(
                AggregateRequest(
                    metrics = setOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX),
                    timeRangeFilter = filter
                )
            )
        }.getOrNull()

        val recent = runCatching {
            client.readRecords(
                ReadRecordsRequest(
                    recordType = HeartRateRecord::class,
                    timeRangeFilter = filter,
                    ascendingOrder = false,
                    pageSize = 5
                )
            )
        }.getOrNull()

        val latestBpm = recent?.records?.firstOrNull()?.samples?.lastOrNull()?.beatsPerMinute
        val avg = agg?.get(HeartRateRecord.BPM_AVG)
        val min = agg?.get(HeartRateRecord.BPM_MIN)
        val max = agg?.get(HeartRateRecord.BPM_MAX)

        return false to "HEART_RATE (${days}d): latest=${latestBpm ?: "—"} bpm | avg=${avg ?: "—"} | min=${min ?: "—"} | max=${max ?: "—"}"
    }

    private suspend fun readRestingHeartRate(
        client: HealthConnectClient,
        granted: Set<String>,
        filter: TimeRangeFilter,
        days: Int
    ): Pair<Boolean, String> {
        val perm = HealthPermission.getReadPermission(RestingHeartRateRecord::class)
        if (perm !in granted) {
            return true to "PERMISSION_REQUIRED: Grant Health Connect $perm first."
        }

        val agg = runCatching {
            client.aggregate(AggregateRequest(setOf(RestingHeartRateRecord.BPM_AVG), filter))
        }.getOrNull()
        val records = runCatching {
            client.readRecords(
                ReadRecordsRequest(
                    recordType = RestingHeartRateRecord::class,
                    timeRangeFilter = filter,
                    ascendingOrder = false,
                    pageSize = 5
                )
            )
        }.getOrNull()

        val latest = records?.records?.firstOrNull()?.beatsPerMinute
        val avg = agg?.get(RestingHeartRateRecord.BPM_AVG)
        return false to "RESTING_HR (${days}d): latest=${latest ?: "—"} bpm | avg=${avg ?: "—"}"
    }

    private suspend fun readSummary(
        client: HealthConnectClient,
        granted: Set<String>,
        filter: TimeRangeFilter,
        days: Int
    ): Pair<Boolean, String> {
        val parts = listOf(
            readSteps(client, granted, filter, days).second,
            readSleep(client, granted, filter, days).second,
            readHeartRate(client, granted, filter, days).second,
            readRestingHeartRate(client, granted, filter, days).second
        )
        return false to parts.joinToString("\n")
    }

    private fun stageMinutes(rec: SleepSessionRecord, stageType: Int): Long {
        var total = 0L
        for (stage in rec.stages) {
            if (stage.stage == stageType) {
                total += Duration.between(stage.startTime, stage.endTime).toMinutes()
            }
        }
        return total
    }

    /**
     * Queries platform `HealthConnectManager.getCurrentDeviceDataSource()` (Android 14+ SDK Ext 22 / API 36+)
     * for single-device SPN deduplication of step counts.
     */
    private suspend fun resolveCurrentDeviceSpnOrigin(): String? {
        if (Build.VERSION.SDK_INT < 34) return null
        val platformMgr = runCatching {
            appContext.getSystemService(HealthConnectManager::class.java)
        }.getOrNull() ?: return null

        val deferred = CompletableDeferred<String?>()
        return try {
            platformMgr.getCurrentDeviceDataSource(
                appContext.mainExecutor,
                object : OutcomeReceiver<DeviceDataSource, HealthConnectException> {
                    override fun onResult(result: DeviceDataSource) {
                        val pkg = runCatching { result.deviceDataOrigin.packageName }.getOrNull()
                        deferred.complete(pkg)
                    }

                    override fun onError(error: HealthConnectException) {
                        deferred.complete(null)
                    }
                }
            )
            withTimeoutOrNull(1500L) { deferred.await() }
        } catch (_: Throwable) {
            null
        }
    }
}
