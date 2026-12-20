package com.ray.flowmeter.data

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.ray.flowmeter.R
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.util.Calendar

// NetworkStatsManager only retains ~90 days; stay safely inside the retention window when backfilling.
private const val USAGE_RETENTION_DAYS = 89L

// Epoch day of the "usage day" containing timeMillis, where a day starts at resetHour:resetMinute.
fun usageDayOf(timeMillis: Long, resetHour: Int, resetMinute: Int): Long {
    val cal = Calendar.getInstance().apply {
        timeInMillis = timeMillis
        set(Calendar.HOUR_OF_DAY, resetHour)
        set(Calendar.MINUTE, resetMinute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    if (timeMillis < cal.timeInMillis) {
        cal.add(Calendar.DAY_OF_YEAR, -1)
    }
    return LocalDate.of(cal[Calendar.YEAR], cal[Calendar.MONTH] + 1, cal[Calendar.DAY_OF_MONTH]).toEpochDay()
}

// Start timestamp of the usage day labelled epochDay at resetHour:resetMinute (local time).
fun usageDayStartMillis(epochDay: Long, resetHour: Int, resetMinute: Int): Long {
    val date = LocalDate.ofEpochDay(epochDay)
    return Calendar.getInstance().apply {
        clear()
        set(date.year, date.monthValue - 1, date.dayOfMonth, resetHour, resetMinute, 0)
    }.timeInMillis
}

data class ResolvedUidInfo(
    val packageName: String,
    val appName: String,
    val icon: ImageBitmap?,
    val isSystem: Boolean,
    val isProcess: Boolean = false,
)

// Resolves a uid to a stable app identity (and optionally its icon) using PackageManager.
class UidResolver(context: Context) {
    private val appContext = context.applicationContext
    private val packageManager = appContext.packageManager
    private val iconCache = mutableMapOf<String, ImageBitmap?>()

    fun systemIcon(): ImageBitmap? = loadIcon("android")

    private fun loadIcon(pkg: String): ImageBitmap? = synchronized(iconCache) {
        iconCache.getOrPut(pkg) {
            try {
                val appInfo = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationIcon(appInfo).toBitmap(width = 96, height = 96).asImageBitmap()
            } catch (_: Exception) {
                null
            }
        }
    }

    // Icon for an already stored app identity (e.g. from history snapshots).
    fun iconForAppId(appId: String, isSystem: Boolean): ImageBitmap? {
        val pkg = appId.substringBeforeLast('_', missingDelimiterValue = "")
        if (pkg.isNotEmpty()) {
            loadIcon(pkg)?.let { return it }
        }
        return if (isSystem) systemIcon() else null
    }

    fun resolve(uid: Int, loadIcons: Boolean = true): ResolvedUidInfo {
        val systemIcon = if (loadIcons) systemIcon() else null

        when (uid) {
            -2, -4 -> return ResolvedUidInfo("removed_$uid", appContext.getString(R.string.label_removed_apps), null, isSystem = true, isProcess = true)
            -3, -5 -> return ResolvedUidInfo("tethering_$uid", appContext.getString(R.string.label_tethering), null, isSystem = true, isProcess = true)
            0 -> return ResolvedUidInfo("root_0", appContext.getString(R.string.label_root), systemIcon, isSystem = true, isProcess = true)
            1000 -> return ResolvedUidInfo("android.system_$uid", appContext.getString(R.string.label_android_system), systemIcon, isSystem = true, isProcess = true)
            1051, 1052 -> return ResolvedUidInfo("android.dns_$uid", appContext.getString(R.string.label_dns_resolver), systemIcon, isSystem = true, isProcess = true)
            1020 -> return ResolvedUidInfo("android.mdns_$uid", appContext.getString(R.string.label_mdns_responder), systemIcon, isSystem = true, isProcess = true)
            1013 -> return ResolvedUidInfo("android.media_$uid", appContext.getString(R.string.label_media_service), systemIcon, isSystem = true, isProcess = true)
            1061, 2904 -> return ResolvedUidInfo("android.ota_$uid", appContext.getString(R.string.label_system_update), systemIcon, isSystem = true, isProcess = true)
        }

        val packages = try {
            packageManager.getPackagesForUid(uid)
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }

        if (packages.isNullOrEmpty()) {
            val systemName = try {
                packageManager.getNameForUid(uid)
            } catch (_: SecurityException) {
                null
            } catch (_: Exception) {
                null
            } ?: (appContext.getString(R.string.label_system_processes) + " ($uid)")
            val icon = if (uid < 10000) systemIcon else null
            return ResolvedUidInfo("uid_$uid", systemName, icon, isSystem = true, isProcess = true)
        }

        var isSystem = uid < 10000
        if (!isSystem) {
            var isUserApp = false
            for (pkg in packages) {
                try {
                    val appInfo = packageManager.getApplicationInfo(pkg, 0)
                    val isSystemPkg = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    val isUpdatedSystem = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    val hasLaunchIntent = packageManager.getLaunchIntentForPackage(pkg) != null

                    if (!isSystemPkg || isUpdatedSystem || hasLaunchIntent) {
                        isUserApp = true
                        break
                    }
                } catch (_: Exception) {
                }
            }
            isSystem = !isUserApp
        }

        for (pkg in packages) {
            val info = try {
                val appInfo = packageManager.getApplicationInfo(pkg, 0)
                val name = packageManager.getApplicationLabel(appInfo).toString()
                val icon = if (loadIcons) {
                    synchronized(iconCache) {
                        iconCache.getOrPut(pkg) {
                            try {
                                packageManager.getApplicationIcon(appInfo).toBitmap(width = 96, height = 96).asImageBitmap()
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                } else {
                    null
                }
                ResolvedUidInfo("${pkg}_$uid", name, icon, isSystem)
            } catch (_: Exception) {
                null
            }
            info?.let { return it }
        }

        return ResolvedUidInfo("${packages[0]}_$uid", packages[0], if (uid < 10000) systemIcon else null, isSystem)
    }
}

// Snapshots completed usage days into Room so history outlives the system's 90-day window.
object UsageSnapshotRecorder {
    private val whitespaceRegex = Regex("\\s+")

    suspend fun snapshotMissingDays(context: Context): Int {
        val preferences = UserPreferencesRepository(context)
        val resetHour = preferences.resetTimeHour.first()
        val resetMinute = preferences.resetTimeMinute.first()
        val dao = FlowMeterDatabase.getDatabase(context).dailyAppUsageDao()
        val now = System.currentTimeMillis()

        val currentDay = usageDayOf(now, resetHour, resetMinute)
        val earliestDay = usageDayOf(now - USAGE_RETENTION_DAYS * 24L * 60L * 60L * 1000L, resetHour, resetMinute)
        val lastCompletedDay = currentDay - 1
        if (lastCompletedDay < earliestDay) return 0

        val maxDay = dao.maxEpochDay()
        val firstDay = if (maxDay == null) earliestDay else maxOf(maxDay + 1, earliestDay)
        if (firstDay > lastCompletedDay) return 0

        val resolver = UidResolver(context)
        val networkStatsManager = context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager ?: return 0

        var savedDays = 0
        for (day in firstDay..lastCompletedDay) {
            val dayStart = usageDayStartMillis(day, resetHour, resetMinute)
            val dayEnd = minOf(usageDayStartMillis(day + 1, resetHour, resetMinute), now)
            if (dayStart >= dayEnd) continue
            try {
                val rows = queryDay(day, dayStart, dayEnd, networkStatsManager, resolver)
                dao.replaceDay(day, rows)
                savedDays++
            } catch (_: Exception) {
                // Day is outside the system retention window or stats access is unavailable; skip it and keep newer days.
            }
        }
        return savedDays
    }

    private fun queryDay(
        day: Long,
        dayStart: Long,
        dayEnd: Long,
        networkStatsManager: NetworkStatsManager,
        resolver: UidResolver,
    ): List<DailyAppUsage> {
        val totals = hashMapOf<Int, LongArray>()
        collectTotals(networkStatsManager, NetworkCapabilities.TRANSPORT_WIFI, dayStart, dayEnd, totals, rxIndex = 0, txIndex = 1)
        collectTotals(networkStatsManager, NetworkCapabilities.TRANSPORT_CELLULAR, dayStart, dayEnd, totals, rxIndex = 2, txIndex = 3)

        return totals.mapNotNull { (uid, values) ->
            val total = values[0] + values[1] + values[2] + values[3]
            if (total <= 0L) return@mapNotNull null
            val info = resolver.resolve(uid, loadIcons = false)
            DailyAppUsage(
                epochDay = day,
                uid = uid,
                packageName = info.packageName,
                appName = info.appName.replace(whitespaceRegex, " ").trim(),
                isSystem = info.isSystem,
                isProcess = info.isProcess,
                wifiRx = values[0],
                wifiTx = values[1],
                cellRx = values[2],
                cellTx = values[3],
            )
        }
    }

    private fun collectTotals(
        manager: NetworkStatsManager,
        transport: Int,
        start: Long,
        end: Long,
        totals: HashMap<Int, LongArray>,
        rxIndex: Int,
        txIndex: Int,
    ) {
        val stats = manager.querySummary(transport, null, start, end)
        try {
            val bucket = NetworkStats.Bucket()
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bucket)
                val values = totals.getOrPut(bucket.uid) { LongArray(4) }
                values[rxIndex] += bucket.rxBytes
                values[txIndex] += bucket.txBytes
            }
        } finally {
            stats.close()
        }
    }
}
