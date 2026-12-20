package com.ray.flowmeter.ui.viewmodels

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ray.flowmeter.R
import com.ray.flowmeter.data.FlowMeterDatabase
import com.ray.flowmeter.data.UidResolver
import com.ray.flowmeter.data.UserPreferencesRepository
import com.ray.flowmeter.data.usageDayOf
import com.ray.flowmeter.data.usageDayStartMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import kotlin.time.Duration.Companion.milliseconds
import java.util.Calendar
import java.util.Locale

data class AppUsageInfo(
    val packageName: String,
    val appName: String,
    val iconBitmap: ImageBitmap?,
    val totalUsage: Long,
    val downUsage: Long,
    val upUsage: Long,
    val wifiUsage: Long,
    val cellUsage: Long,
    val wifiDown: Long,
    val wifiUp: Long,
    val cellDown: Long,
    val cellUp: Long,
    val isSystemGroup: Boolean = false,
)

// ViewModel that processes and caches per-app traffic data and structures app categories.
class AppUsageViewModel(
    private val repository: UserPreferencesRepository,
    private val applicationContext: Context,
) : ViewModel() {

    private val _appUsageList = MutableStateFlow<List<AppUsageInfo>>(emptyList())
    private var monthlyResetDay = 1

    private val _systemAppUsageList = MutableStateFlow<List<AppUsageInfo>>(emptyList())

    val timeFilter: StateFlow<String> = repository.usageTimeFilter
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "day")

    val networkFilter: StateFlow<String> = repository.usageNetworkFilter
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "all")

    val filteredAppUsageList: StateFlow<List<AppUsageInfo>> = combine(
        _appUsageList,
        networkFilter,
    ) { list, filter ->
        filterAndSort(list, filter)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredSystemAppUsageList: StateFlow<List<AppUsageInfo>> = combine(
        _systemAppUsageList,
        networkFilter,
    ) { list, filter ->
        filterAndSort(list, filter)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Sorts the app list based on selected network transport filter and total usage.
    private fun filterAndSort(list: List<AppUsageInfo>, filter: String): List<AppUsageInfo> {
        return list.asSequence().filter { app ->
            when (filter) {
                "mobile" -> app.cellUsage > 0
                "wifi" -> app.wifiUsage > 0
                else -> true
            }
        }.sortedByDescending { app ->
            when (filter) {
                "mobile" -> app.cellUsage
                "wifi" -> app.wifiUsage
                else -> app.totalUsage
            }
        }.toList()
    }

    private val uidResolver = UidResolver(applicationContext)

    var globalWifiDown by mutableLongStateOf(0L)
    var globalWifiUp by mutableLongStateOf(0L)
    var globalCellDown by mutableLongStateOf(0L)
    var globalCellUp by mutableLongStateOf(0L)

    var isLoading by mutableStateOf(false)
    var isRefreshing by mutableStateOf(false)
    var selectedDateString by mutableStateOf("")
    var currentViewDate: Calendar by mutableStateOf(Calendar.getInstance())

    var isViewingSystemApps by mutableStateOf(false)

    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            combine(
                repository.resetTimeHour,
                repository.resetTimeMinute,
                repository.usageTimeFilter,
                repository.monthlyResetDay,
                repository.language
            ) { h, m, f, r, lang -> Triple(h, m, f) to r }.collect { (triple, resetDay) ->
                val (resetHour, resetMinute, savedTime) = triple
                monthlyResetDay = resetDay
                val start: Long
                val end: Long
                val now = System.currentTimeMillis()

                when (savedTime) {
                    "year" -> {
                        val cal = Calendar.getInstance()
                        cal.set(Calendar.DAY_OF_YEAR, 1)
                        cal.set(Calendar.HOUR_OF_DAY, resetHour)
                        cal.set(Calendar.MINUTE, resetMinute)
                        cal.set(Calendar.SECOND, 0)
                        cal.set(Calendar.MILLISECOND, 0)
                        start = cal.timeInMillis
                        end = now
                        currentViewDate = Calendar.getInstance()
                        selectedDateString = ""
                    }
                    "total" -> {
                        start = resolveEternityStart(resetHour, resetMinute, now)
                        end = now
                        currentViewDate = Calendar.getInstance()
                        selectedDateString = ""
                    }
                    "month" -> {
                        val cal = Calendar.getInstance()
                        val clampedDay = monthlyResetDay.coerceAtMost(cal.getActualMaximum(Calendar.DAY_OF_MONTH))
                        cal.set(Calendar.DAY_OF_MONTH, clampedDay)
                        cal.set(Calendar.HOUR_OF_DAY, resetHour)
                        cal.set(Calendar.MINUTE, resetMinute)
                        cal.set(Calendar.SECOND, 0)
                        cal.set(Calendar.MILLISECOND, 0)
                        
                        if (now < cal.timeInMillis) {
                            cal.add(Calendar.MONTH, -1)
                            val prevMaxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
                            cal.set(Calendar.DAY_OF_MONTH, monthlyResetDay.coerceAtMost(prevMaxDay))
                        }
                        
                        start = cal.timeInMillis
                        end = now
                        currentViewDate = (cal.clone() as Calendar)
                        selectedDateString = ""
                    }
                    "custom" -> {
                        start = repository.usageCustomStart.first() ?: (now - 86400000L)
                        val rawEnd = repository.usageCustomEnd.first() ?: now
                        
                        val endCal = Calendar.getInstance().apply { timeInMillis = rawEnd }
                        endCal.set(Calendar.HOUR_OF_DAY, 23)
                        endCal.set(Calendar.MINUTE, 59)
                        endCal.set(Calendar.SECOND, 59)
                        endCal.set(Calendar.MILLISECOND, 999)
                        end = if (endCal.timeInMillis > now) now else endCal.timeInMillis
                        
                        selectedDateString = formatRange(start, rawEnd)
                    }
                    else -> {
                        val cal = Calendar.getInstance()
                        cal.set(Calendar.HOUR_OF_DAY, resetHour)
                        cal.set(Calendar.MINUTE, resetMinute)
                        cal.set(Calendar.SECOND, 0)
                        cal.set(Calendar.MILLISECOND, 0)
                        
                        if (now < cal.timeInMillis) {
                            cal.add(Calendar.DAY_OF_YEAR, -1)
                        }
                        
                        start = cal.timeInMillis
                        end = now
                        currentViewDate = (cal.clone() as Calendar)
                        selectedDateString = ""
                    }
                }
                loadDataInternal(start, end)
            }
        }
    }

    private fun loadDataInternal(start: Long, end: Long) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            isLoading = true
            _appUsageList.value = getAppUsageList(start, end)
            isLoading = false
        }
    }

    fun setTimeFilter(filter: String) {
        viewModelScope.launch {
            repository.saveUsageTimeFilter(filter)
        }
    }

    fun setNetworkFilter(filter: String) {
        viewModelScope.launch {
            repository.saveUsageNetworkFilter(filter)
        }
    }

    fun refreshData(isManual: Boolean = true) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            if (isManual) isRefreshing = true
            else if (_appUsageList.value.isEmpty()) isLoading = true
            
            val resetHour = repository.resetTimeHour.first()
            val resetMinute = repository.resetTimeMinute.first()
            
            val filter = repository.usageTimeFilter.first()
            val now = System.currentTimeMillis()
            val start: Long
            val end: Long

            when (filter) {
                "year" -> {
                    val cal = Calendar.getInstance()
                    cal.set(Calendar.DAY_OF_YEAR, 1)
                    cal.set(Calendar.HOUR_OF_DAY, resetHour)
                    cal.set(Calendar.MINUTE, resetMinute)
                    cal.set(Calendar.SECOND, 0)
                    cal.set(Calendar.MILLISECOND, 0)
                    start = cal.timeInMillis
                    end = now
                    currentViewDate = Calendar.getInstance()
                    selectedDateString = ""
                }
                "total" -> {
                    start = resolveEternityStart(resetHour, resetMinute, now)
                    end = now
                    currentViewDate = Calendar.getInstance()
                    selectedDateString = ""
                }
                "month" -> {
                    val cal = (currentViewDate.clone() as Calendar)
                    val clampedDay = monthlyResetDay.coerceAtMost(cal.getActualMaximum(Calendar.DAY_OF_MONTH))
                    cal.set(Calendar.DAY_OF_MONTH, clampedDay)
                    cal.set(Calendar.HOUR_OF_DAY, resetHour)
                    cal.set(Calendar.MINUTE, resetMinute)
                    cal.set(Calendar.SECOND, 0)
                    cal.set(Calendar.MILLISECOND, 0)
                    
                    if (now < cal.timeInMillis) {
                        cal.add(Calendar.MONTH, -1)
                        val prevMaxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
                        cal.set(Calendar.DAY_OF_MONTH, monthlyResetDay.coerceAtMost(prevMaxDay))
                    }
                    start = cal.timeInMillis
                    
                    cal.add(Calendar.MONTH, 1)
                    val nextMaxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
                    cal.set(Calendar.DAY_OF_MONTH, monthlyResetDay.coerceAtMost(nextMaxDay))
                    cal.set(Calendar.MILLISECOND, -1) // End of month
                    end = if (cal.timeInMillis > now) now else cal.timeInMillis
                }
                "custom" -> {
                    start = repository.usageCustomStart.first() ?: (now - 86400000L)
                    val rawEnd = repository.usageCustomEnd.first() ?: now
                    
                    // Inclusive end of day for custom range
                    val endCal = Calendar.getInstance().apply { timeInMillis = rawEnd }
                    endCal.set(Calendar.HOUR_OF_DAY, 23)
                    endCal.set(Calendar.MINUTE, 59)
                    endCal.set(Calendar.SECOND, 59)
                    endCal.set(Calendar.MILLISECOND, 999)
                    end = if (endCal.timeInMillis > now) now else endCal.timeInMillis
                }
                else -> {
                    val cal = (currentViewDate.clone() as Calendar)
                    cal.set(Calendar.HOUR_OF_DAY, resetHour)
                    cal.set(Calendar.MINUTE, resetMinute)
                    cal.set(Calendar.SECOND, 0)
                    cal.set(Calendar.MILLISECOND, 0)
                    start = cal.timeInMillis
                    
                    val endCal = (cal.clone() as Calendar)
                    endCal.add(Calendar.DAY_OF_YEAR, 1)
                    endCal.set(Calendar.MILLISECOND, -1) // End of day
                    end = if (endCal.timeInMillis > now) now else endCal.timeInMillis
                }
            }
            _appUsageList.value = getAppUsageList(start, end)
            if (isManual) {
                delay(500.milliseconds)
                isRefreshing = false
            } else {
                isLoading = false
            }
        }
    }

    private fun loadAppUsageForDateInternal(millis: Long) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            isLoading = true
            val now = System.currentTimeMillis()
            
            val resetHour = repository.resetTimeHour.first()
            val resetMinute = repository.resetTimeMinute.first()
            
            val cal = Calendar.getInstance()
            cal.timeInMillis = millis
            cal.set(Calendar.HOUR_OF_DAY, resetHour)
            cal.set(Calendar.MINUTE, resetMinute)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            currentViewDate = (cal.clone() as Calendar)

            val todayStart = Calendar.getInstance()
            todayStart.set(Calendar.HOUR_OF_DAY, resetHour)
            todayStart.set(Calendar.MINUTE, resetMinute)
            todayStart.set(Calendar.SECOND, 0)
            todayStart.set(Calendar.MILLISECOND, 0)
            if (now < todayStart.timeInMillis) {
                todayStart.add(Calendar.DAY_OF_YEAR, -1)
            }

            selectedDateString = if (
                cal[Calendar.YEAR] == todayStart[Calendar.YEAR] &&
                cal[Calendar.DAY_OF_YEAR] == todayStart[Calendar.DAY_OF_YEAR]
            ) {
                ""
            } else {
                SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(cal.time)
            }

            val start = cal.timeInMillis
            val endCal = (cal.clone() as Calendar)
            endCal.add(Calendar.DAY_OF_YEAR, 1)
            endCal.set(Calendar.MILLISECOND, -1)
            val end = if (endCal.timeInMillis > now) now else endCal.timeInMillis

            _appUsageList.value = getAppUsageList(start, end)
            isLoading = false
        }
    }

    private fun updateCustomRangeFilterInternal(startMillis: Long, endMillis: Long) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            isLoading = true
            val now = System.currentTimeMillis()
            
            val resetHour = repository.resetTimeHour.first()
            val resetMinute = repository.resetTimeMinute.first()
            
            repository.saveUsageCustomRange(startMillis, endMillis)
            selectedDateString = formatRange(startMillis, endMillis)
            
            val startCal = Calendar.getInstance().apply { timeInMillis = startMillis }
            startCal.set(Calendar.HOUR_OF_DAY, resetHour)
            startCal.set(Calendar.MINUTE, resetMinute)
            startCal.set(Calendar.SECOND, 0)
            startCal.set(Calendar.MILLISECOND, 0)
            
            val endCal = Calendar.getInstance().apply { timeInMillis = endMillis }
            endCal.set(Calendar.HOUR_OF_DAY, resetHour)
            endCal.set(Calendar.MINUTE, resetMinute)
            endCal.set(Calendar.SECOND, 0)
            endCal.set(Calendar.MILLISECOND, 0)
            endCal.add(Calendar.DAY_OF_YEAR, 1)
            endCal.add(Calendar.MILLISECOND, -1)
            
            val finalEnd = if (endCal.timeInMillis > now) now else endCal.timeInMillis
            
            _appUsageList.value = getAppUsageList(startCal.timeInMillis, finalEnd)
            isLoading = false
        }
    }

    fun updateToThisMonth() {
        viewModelScope.launch {
            val resetHour = repository.resetTimeHour.first()
            val resetMinute = repository.resetTimeMinute.first()
            val now = System.currentTimeMillis()

            val cal = Calendar.getInstance()
            val clampedDay = monthlyResetDay.coerceAtMost(cal.getActualMaximum(Calendar.DAY_OF_MONTH))
            cal.set(Calendar.DAY_OF_MONTH, clampedDay)
            cal.set(Calendar.HOUR_OF_DAY, resetHour)
            cal.set(Calendar.MINUTE, resetMinute)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            
            if (now < cal.timeInMillis) {
                cal.add(Calendar.MONTH, -1)
                val prevMaxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
                cal.set(Calendar.DAY_OF_MONTH, monthlyResetDay.coerceAtMost(prevMaxDay))
            }
            
            currentViewDate = cal
            selectedDateString = ""
            
            repository.saveUsageTimeFilter("month")
            refreshData(isManual = false)
        }
    }

    fun updateMonthFilter(year: Int, month: Int) {
        viewModelScope.launch {
            val resetHour = repository.resetTimeHour.first()
            val resetMinute = repository.resetTimeMinute.first()
            val now = System.currentTimeMillis()

            val cal = Calendar.getInstance()
            cal.set(year, month, 1)
            val clampedDay = monthlyResetDay.coerceAtMost(cal.getActualMaximum(Calendar.DAY_OF_MONTH))
            cal.set(Calendar.DAY_OF_MONTH, clampedDay)
            cal.set(Calendar.HOUR_OF_DAY, resetHour)
            cal.set(Calendar.MINUTE, resetMinute)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            currentViewDate = (cal.clone() as Calendar)

            val thisMonthStart = Calendar.getInstance()
            val clampedDayThis = monthlyResetDay.coerceAtMost(thisMonthStart.getActualMaximum(Calendar.DAY_OF_MONTH))
            thisMonthStart.set(Calendar.DAY_OF_MONTH, clampedDayThis)
            thisMonthStart.set(Calendar.HOUR_OF_DAY, resetHour)
            thisMonthStart.set(Calendar.MINUTE, resetMinute)
            thisMonthStart.set(Calendar.SECOND, 0)
            thisMonthStart.set(Calendar.MILLISECOND, 0)
            if (now < thisMonthStart.timeInMillis) {
                thisMonthStart.add(Calendar.MONTH, -1)
                val prevMaxDay = thisMonthStart.getActualMaximum(Calendar.DAY_OF_MONTH)
                thisMonthStart.set(Calendar.DAY_OF_MONTH, monthlyResetDay.coerceAtMost(prevMaxDay))
            }

            selectedDateString = if (
                cal[Calendar.YEAR] == thisMonthStart[Calendar.YEAR] && 
                cal[Calendar.MONTH] == thisMonthStart[Calendar.MONTH]
            ) {
                ""
            } else {
                SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(cal.time)
            }

            repository.saveUsageTimeFilter("month")
            refreshData(isManual = false)
        }
    }

    fun updateCustomRangeFilter(start: Long, end: Long) {
        viewModelScope.launch {
            repository.saveUsageTimeFilter("custom")
            updateCustomRangeFilterInternal(start, end)
        }
    }

    fun loadAppUsageForDate(millis: Long) {
        viewModelScope.launch {
            repository.saveUsageTimeFilter("day")
            loadAppUsageForDateInternal(millis)
        }
    }

    private fun formatRange(start: Long, end: Long): String {
        val sdf = SimpleDateFormat("MMM d", Locale.getDefault())
        return "${sdf.format(start)} - ${sdf.format(end)}"
    }

    fun moveDate(backwards: Boolean) {
        val filter = timeFilter.value
        val amount = if (backwards) -1 else 1
        if (filter == "month") {
            currentViewDate.add(Calendar.MONTH, amount)
            updateMonthFilter(currentViewDate[Calendar.YEAR], currentViewDate[Calendar.MONTH])
        } else {
            currentViewDate.add(Calendar.DAY_OF_YEAR, amount)
            loadAppUsageForDate(currentViewDate.timeInMillis)
        }
    }

    private fun cleanAppName(name: String): String {
        return name.replace(Regex("\\s+"), " ").trim()
    }

    private suspend fun resolveEternityStart(resetHour: Int, resetMinute: Int, now: Long): Long {
        val dao = FlowMeterDatabase.getDatabase(applicationContext).dailyAppUsageDao()
        val minDay = withContext(Dispatchers.IO) { dao.minEpochDay() }
        return if (minDay != null) {
            usageDayStartMillis(minDay, resetHour, resetMinute)
        } else {
            now - 89L * 24L * 60L * 60L * 1000L
        }
    }

    private class UsageAccumulator(
        val appId: String,
        val appName: String,
        var icon: ImageBitmap?,
        val isSystem: Boolean,
        val isProcess: Boolean,
    ) {
        var wifiRx = 0L
        var wifiTx = 0L
        var cellRx = 0L
        var cellTx = 0L
    }

    private suspend fun getAppUsageList(startTime: Long, endTime: Long): List<AppUsageInfo> = withContext(Dispatchers.IO) {
        val resetHour = repository.resetTimeHour.first()
        val resetMinute = repository.resetTimeMinute.first()
        val dao = FlowMeterDatabase.getDatabase(applicationContext).dailyAppUsageDao()
        val lastSnapshottedDay = dao.maxEpochDay()

        val accumulators = LinkedHashMap<String, UsageAccumulator>()

        fun accumulate(
            appId: String,
            appName: String,
            icon: ImageBitmap?,
            isSystem: Boolean,
            isProcess: Boolean,
            wifiRx: Long,
            wifiTx: Long,
            cellRx: Long,
            cellTx: Long,
        ) {
            val acc = accumulators.getOrPut(appId) {
                UsageAccumulator(appId, cleanAppName(appName), icon, isSystem, isProcess)
            }
            if (acc.icon == null && icon != null) {
                acc.icon = icon
            }
            acc.wifiRx += wifiRx
            acc.wifiTx += wifiTx
            acc.cellRx += cellRx
            acc.cellTx += cellTx
        }

        // Snapshotted days that are completely contained in [startTime, endTime).
        if (lastSnapshottedDay != null) {
            var firstHistoryDay = usageDayOf(startTime, resetHour, resetMinute)
            if (usageDayStartMillis(firstHistoryDay, resetHour, resetMinute) < startTime) {
                firstHistoryDay += 1
            }
            val lastCoveredDay = usageDayOf(endTime - 1, resetHour, resetMinute)
            val lastHistoryDay = minOf(lastSnapshottedDay, lastCoveredDay)
            if (firstHistoryDay <= lastHistoryDay) {
                dao.getRange(firstHistoryDay, lastHistoryDay).forEach { row ->
                    accumulate(
                        appId = row.packageName,
                        appName = row.appName,
                        icon = null,
                        isSystem = row.isSystem,
                        isProcess = row.isProcess,
                        wifiRx = row.wifiRx,
                        wifiTx = row.wifiTx,
                        cellRx = row.cellRx,
                        cellTx = row.cellTx,
                    )
                }
            }
        }

        // Live NetworkStatsManager data for the part of the range not covered by snapshots.
        val historyCoveredUntil = if (lastSnapshottedDay != null) {
            usageDayStartMillis(lastSnapshottedDay + 1, resetHour, resetMinute)
        } else {
            startTime
        }
        val liveStart = maxOf(startTime, historyCoveredUntil)

        if (liveStart < endTime) {
            val networkStatsManager = applicationContext.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager

            val wifiDownMap = mutableMapOf<Int, Long>()
            val wifiUpMap = mutableMapOf<Int, Long>()
            val cellDownMap = mutableMapOf<Int, Long>()
            val cellUpMap = mutableMapOf<Int, Long>()

            coroutineScope {
                val wifiJob = async {
                    queryDetailedUsage(networkStatsManager, NetworkCapabilities.TRANSPORT_WIFI, liveStart, endTime, wifiDownMap, wifiUpMap)
                }
                val cellJob = async {
                    queryDetailedUsage(networkStatsManager, NetworkCapabilities.TRANSPORT_CELLULAR, liveStart, endTime, cellDownMap, cellUpMap)
                }
                wifiJob.await()
                cellJob.await()
            }

            val allUids = (wifiDownMap.keys + wifiUpMap.keys + cellDownMap.keys + cellUpMap.keys).toSet()
            val resolvedInfos = coroutineScope {
                allUids.map { uid ->
                    async { uid to uidResolver.resolve(uid) }
                }.awaitAll().toMap()
            }

            allUids.forEach { uid ->
                val info = resolvedInfos[uid] ?: return@forEach
                accumulate(
                    appId = info.packageName,
                    appName = info.appName,
                    icon = info.icon,
                    isSystem = info.isSystem,
                    isProcess = info.isProcess,
                    wifiRx = wifiDownMap[uid] ?: 0L,
                    wifiTx = wifiUpMap[uid] ?: 0L,
                    cellRx = cellDownMap[uid] ?: 0L,
                    cellTx = cellUpMap[uid] ?: 0L,
                )
            }
        }

        val systemIcon = uidResolver.systemIcon()
        val systemApps = mutableListOf<AppUsageInfo>()
        val systemProcesses = mutableListOf<AppUsageInfo>()
        val userList = mutableListOf<AppUsageInfo>()

        accumulators.values.forEach { acc ->
            val totalWifi = acc.wifiRx + acc.wifiTx
            val totalCell = acc.cellRx + acc.cellTx
            val absoluteTotal = totalWifi + totalCell
            if (absoluteTotal <= 0L) return@forEach

            val appUsage = AppUsageInfo(
                packageName = acc.appId,
                appName = acc.appName,
                iconBitmap = acc.icon ?: uidResolver.iconForAppId(acc.appId, acc.isSystem),
                totalUsage = absoluteTotal,
                downUsage = acc.wifiRx + acc.cellRx,
                upUsage = acc.wifiTx + acc.cellTx,
                wifiUsage = totalWifi,
                cellUsage = totalCell,
                wifiDown = acc.wifiRx,
                wifiUp = acc.wifiTx,
                cellDown = acc.cellRx,
                cellUp = acc.cellTx,
                isSystemGroup = false,
            )

            if (acc.isSystem) {
                if (acc.isProcess) {
                    systemProcesses.add(appUsage)
                } else {
                    systemApps.add(appUsage)
                }
            } else {
                userList.add(appUsage)
            }
        }

        val finalSystemList = mutableListOf<AppUsageInfo>()
        finalSystemList.addAll(systemApps)

        if (systemProcesses.isNotEmpty()) {
            val totalProcessUsage = systemProcesses.sumOf { it.totalUsage }
            if (totalProcessUsage > 0) {
                val processGroup = AppUsageInfo(
                    packageName = "system_processes_group",
                    appName = applicationContext.getString(R.string.label_system_processes),
                    iconBitmap = systemIcon,
                    totalUsage = totalProcessUsage,
                    downUsage = systemProcesses.sumOf { it.downUsage },
                    upUsage = systemProcesses.sumOf { it.upUsage },
                    wifiUsage = systemProcesses.sumOf { it.wifiUsage },
                    cellUsage = systemProcesses.sumOf { it.cellUsage },
                    wifiDown = systemProcesses.sumOf { it.wifiDown },
                    wifiUp = systemProcesses.sumOf { it.wifiUp },
                    cellDown = systemProcesses.sumOf { it.cellDown },
                    cellUp = systemProcesses.sumOf { it.cellUp },
                    isSystemGroup = false,
                )
                finalSystemList.add(processGroup)
            }
        }

        _systemAppUsageList.value = finalSystemList

        val totalSystemUsage = finalSystemList.sumOf { it.totalUsage }
        if (totalSystemUsage > 0) {
            val systemGroup = AppUsageInfo(
                packageName = "system_group",
                appName = applicationContext.getString(R.string.label_system_apps),
                iconBitmap = systemIcon,
                totalUsage = totalSystemUsage,
                downUsage = finalSystemList.sumOf { it.downUsage },
                upUsage = finalSystemList.sumOf { it.upUsage },
                wifiUsage = finalSystemList.sumOf { it.wifiUsage },
                cellUsage = finalSystemList.sumOf { it.cellUsage },
                wifiDown = finalSystemList.sumOf { it.wifiDown },
                wifiUp = finalSystemList.sumOf { it.wifiUp },
                cellDown = finalSystemList.sumOf { it.cellDown },
                cellUp = finalSystemList.sumOf { it.cellUp },
                isSystemGroup = true,
            )
            userList.add(systemGroup)
        }

        val sumWifiDown = accumulators.values.sumOf { it.wifiRx }
        val sumWifiUp = accumulators.values.sumOf { it.wifiTx }
        val sumCellDown = accumulators.values.sumOf { it.cellRx }
        val sumCellUp = accumulators.values.sumOf { it.cellTx }

        withContext(Dispatchers.Main) {
            globalWifiDown = sumWifiDown
            globalWifiUp = sumWifiUp
            globalCellDown = sumCellDown
            globalCellUp = sumCellUp
        }

        return@withContext userList
    }

    private fun queryDetailedUsage(
        manager: NetworkStatsManager,
        transportType: Int,
        startTime: Long,
        endTime: Long,
        downMap: MutableMap<Int, Long>,
        upMap: MutableMap<Int, Long>,
    ) {
        try {
            val stats = manager.querySummary(transportType, null, startTime, endTime)
            val bucket = NetworkStats.Bucket()
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bucket)
                val uid = bucket.uid
                downMap[uid] = (downMap[uid] ?: 0L) + bucket.rxBytes
                upMap[uid] = (upMap[uid] ?: 0L) + bucket.txBytes
            }
            stats.close()
        } catch (_: Exception) {
        }
    }
}
