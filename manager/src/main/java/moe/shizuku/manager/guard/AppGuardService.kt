package moe.shizuku.manager.guard

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbStarter
import moe.shizuku.manager.receiver.ShizukuReceiverStarter
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShizukuStateMachine

class AppGuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var screenOn: Boolean = true

    @Volatile
    private var activePackage: String? = null

    @Volatile
    private var activeUserId: Int = 0

    @Volatile
    private var activeLabel: String? = null

    @Volatile
    private var activeEnteredAtMillis: Long = 0L

    @Volatile
    private var enforcedKeys: Set<String> = emptySet()

    @Volatile
    private var lastObservedPackage: String? = null

    @Volatile
    private var lastUsageQueryTime: Long = 0L

    private var savedSnapshot: MutableMap<String, String> = mutableMapOf()
    private var leaveJob: Job? = null
    private var observerRegistered: Boolean = false

    private val ignoredTransientPackages = setOf(
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
    )

    private val settingsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            super.onChange(selfChange, uri)
            val currentEnforced = enforcedKeys
            val currentPkg = activePackage
            if (currentPkg == null || currentEnforced.isEmpty()) return

            val changedKey = uri?.lastPathSegment
            val keysToCheck = if (changedKey != null && changedKey in currentEnforced) {
                listOf(changedKey)
            } else {
                currentEnforced.toList()
            }

            scope.launch {
                enforceKeysNow(keysToCheck, reason = "observer")
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    scope.launch {
                        leaveJob?.cancel()
                        leaveJob = null
                        deactivateAndRestore(reason = "screen_off")
                    }
                }

                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    lastUsageQueryTime = System.currentTimeMillis() - 5_000L
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppGuardStore.init(this)
        ensureNotificationChannel()
        savedSnapshot = AppGuardStore.loadSnapshot(this).toMutableMap()

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(getString(R.string.imd_guard_notif_monitoring)),
            foregroundServiceType(),
        )

        AppGuardStore.setServiceRunning(true)
        registerSettingsObservers()
        registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
        )

        scope.launch {
            AppGuardStore.configs.collect { configs ->
                val currentPkg = activePackage ?: return@collect
                val updated = configs.firstOrNull {
                    it.packageName == currentPkg && it.userId == activeUserId && it.enabled
                } ?: configs.firstOrNull { it.packageName == currentPkg && it.enabled }
                if (updated == null) {
                    deactivateAndRestore(reason = "config_removed")
                } else if (updated.activeKeys() != enforcedKeys) {
                    activateForConfig(updated)
                }
            }
        }

        lastUsageQueryTime = System.currentTimeMillis() - 10_000L
        scope.launch {
            while (isActive) {
                val currentPkg = activePackage
                val keys = enforcedKeys
                if (currentPkg != null && keys.isNotEmpty() && wasClosedByUser(currentPkg, activeEnteredAtMillis, activeUserId)) {
                    leaveJob?.cancel()
                    leaveJob = null
                    deactivateAndRestore(reason = "swiped_from_recents")
                } else if (screenOn) {
                    pollUsageStatsForeground()?.let { (pkg, uid) ->
                        onForegroundPackageDetected(pkg, uid)
                    }
                }
                delay(USAGE_POLL_INTERVAL_MS)
            }
        }

        scope.launch {
            while (isActive) {
                val currentPkg = activePackage
                val keys = enforcedKeys
                if (currentPkg != null && keys.isNotEmpty()) {
                    if (wasClosedByUser(currentPkg, activeEnteredAtMillis, activeUserId)) {
                        leaveJob?.cancel()
                        leaveJob = null
                        deactivateAndRestore(reason = "swiped_from_recents")
                    } else {
                        enforceKeysNow(keys.toList(), reason = "watchdog_poll")
                    }
                }
                delay(WATCHDOG_POLL_INTERVAL_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AppGuardStore.setMasterEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        unregisterSettingsObservers()
        leaveJob?.cancel()
        leaveJob = null

        val snapshotToRestore = savedSnapshot.toMap()
        if (snapshotToRestore.isNotEmpty()) {
            CoroutineScope(Dispatchers.IO + NonCancellable).launch {
                restoreKeys(snapshotToRestore)
                AppGuardStore.clearSnapshot(this@AppGuardService)
            }
        }

        AppGuardStore.setServiceRunning(false)
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerSettingsObservers() {
        if (observerRegistered) return
        AppGuardKeys.ALL_KEYS.forEach { key ->
            val uri = Settings.Global.getUriFor(key) ?: return@forEach
            runCatching {
                contentResolver.registerContentObserver(uri, false, settingsObserver)
            }
        }
        observerRegistered = true
    }

    private fun unregisterSettingsObservers() {
        if (!observerRegistered) return
        runCatching { contentResolver.unregisterContentObserver(settingsObserver) }
        observerRegistered = false
    }

    private fun onForegroundPackageDetected(packageName: String, userId: Int? = null) {
        if (!AppGuardStore.masterEnabled.value || packageName.isBlank()) return
        if (packageName in ignoredTransientPackages || isDefaultImePackage(packageName)) return

        if (packageName == lastObservedPackage && activePackage != null && (userId == null || userId == activeUserId)) {
            leaveJob?.cancel()
            leaveJob = null
            return
        }
        lastObservedPackage = packageName

        val matched = AppGuardStore.findActiveConfig(packageName, userId)
        if (matched != null && matched.activeKeys().isNotEmpty()) {
            leaveJob?.cancel()
            leaveJob = null
            scope.launch { activateForConfig(matched) }
        } else if (activePackage != null) {
            if (packageName == this.packageName) {
                // Returning directly to Shizuku: restore immediately with zero grace delay.
                leaveJob?.cancel()
                leaveJob = null
                scope.launch { deactivateAndRestore(reason = "returned_to_shizuku") }
            } else if (leaveJob?.isActive != true) {
                leaveJob = scope.launch {
                    delay(LEAVE_GRACE_PERIOD_MS)
                    deactivateAndRestore(reason = "left_to_$packageName")
                }
            }
        }
    }

    private suspend fun activateForConfig(config: GuardedAppConfig) = stateMutex.withLock {
        val desiredKeys = config.activeKeys()
        if (desiredKeys.isEmpty()) return@withLock

        val switchingApp = activePackage != config.packageName || activeUserId != config.userId

        val noLongerNeeded = savedSnapshot.keys.filterNot { it in desiredKeys }
        if (noLongerNeeded.isNotEmpty()) {
            val partial = noLongerNeeded.associateWith { savedSnapshot.getValue(it) }
            restoreKeys(partial, restartShizuku = false)
            noLongerNeeded.forEach { savedSnapshot.remove(it) }
        }

        // Record whether Shizuku was running before we touch any debugging setting so we always
        // bring it back when leaving/swiping the guarded app — even if only one toggle was hidden.
        if (switchingApp && SNAPSHOT_SHIZUKU_WAS_RUNNING !in savedSnapshot) {
            val running = runCatching { ShizukuStateMachine.update() == ShizukuStateMachine.State.RUNNING }
                .getOrDefault(false)
            savedSnapshot[SNAPSHOT_SHIZUKU_WAS_RUNNING] = if (running) "1" else "0"
        }

        for (key in desiredKeys) {
            if (key !in savedSnapshot) {
                val current = readGlobalSetting(key)
                if (current != null) savedSnapshot[key] = current
            }
        }
        AppGuardStore.saveSnapshot(this@AppGuardService, savedSnapshot)

        activePackage = config.packageName
        activeUserId = config.userId
        activeLabel = config.appLabel
        if (switchingApp) {
            activeEnteredAtMillis = System.currentTimeMillis()
        }
        enforcedKeys = desiredKeys
        AppGuardStore.setActiveGuard(config.packageName, config.appLabel, desiredKeys, config.userId)

        orderedForDisable(desiredKeys).forEach { key ->
            writeGlobalSetting(key, "0")
        }

        updateNotification()
        Log.i(AppConstants.TAG, "AppGuard activated for ${config.packageName} keys=$desiredKeys")
    }

    private suspend fun enforceKeysNow(keys: List<String>, reason: String) = stateMutex.withLock {
        val currentPkg = activePackage ?: return@withLock
        val currentEnforced = enforcedKeys
        orderedForDisable(keys.filter { it in currentEnforced }.toSet()).forEach { key ->
            val currentVal = readGlobalSetting(key)
            if (currentVal != null && currentVal != "0") {
                if (savedSnapshot[key] == null) {
                    savedSnapshot[key] = currentVal
                    AppGuardStore.saveSnapshot(this@AppGuardService, savedSnapshot)
                }
                if (writeGlobalSetting(key, "0")) {
                    AppGuardStore.recordBlockedToggle(key)
                    updateNotification()
                    Log.i(AppConstants.TAG, "AppGuard blocked $key=$currentVal -> 0 ($currentPkg, $reason)")
                }
            }
        }
    }

    private suspend fun deactivateAndRestore(reason: String) = stateMutex.withLock {
        if (activePackage == null && savedSnapshot.isEmpty()) return@withLock

        val prevPkg = activePackage
        val snapshotToRestore = savedSnapshot.toMap()

        activePackage = null
        activeUserId = 0
        activeLabel = null
        activeEnteredAtMillis = 0L
        enforcedKeys = emptySet()
        savedSnapshot.clear()
        AppGuardStore.clearSnapshot(this@AppGuardService)
        AppGuardStore.setActiveGuard(null, null, emptySet(), 0)

        withContext(NonCancellable) {
            restoreKeys(snapshotToRestore, restartShizuku = true)
        }

        updateNotification()
        Log.i(AppConstants.TAG, "AppGuard deactivated for $prevPkg reason=$reason")
    }

    private suspend fun restoreKeys(
        snapshot: Map<String, String>,
        restartShizuku: Boolean = true,
    ) {
        if (snapshot.isEmpty()) return
        val shouldRestartShizuku = snapshot[SNAPSHOT_SHIZUKU_WAS_RUNNING] == "1" ||
            snapshot.any { (key, value) -> value == "1" && key in AppGuardKeys.ALL_KEYS }

        val settingsOnly = snapshot.filterKeys { it != SNAPSHOT_SHIZUKU_WAS_RUNNING }
        val restoreOrder = settingsOnly.keys.sortedBy { key ->
            when (key) {
                AppGuardKeys.DEVELOPMENT_SETTINGS_ENABLED -> 0
                AppGuardKeys.ADB_ENABLED -> 1
                AppGuardKeys.ADB_WIFI_ENABLED -> 2
                else -> 3
            }
        }
        for (key in restoreOrder) {
            val targetValue = settingsOnly[key] ?: continue
            writeGlobalSetting(key, targetValue)
            if (key == AppGuardKeys.DEVELOPMENT_SETTINGS_ENABLED && targetValue == "1") {
                delay(100L)
            } else if (key == AppGuardKeys.ADB_ENABLED && targetValue == "1") {
                delay(100L)
            }
        }

        if (restartShizuku && shouldRestartShizuku) {
            restartShizukuNow()
        }
    }

    private suspend fun restartShizukuNow() {
        val alreadyRunning = runCatching {
            ShizukuStateMachine.update() == ShizukuStateMachine.State.RUNNING
        }.getOrDefault(false)
        if (alreadyRunning) return

        // Root mode: delegate straight to ShizukuReceiverStarter.
        if (ShizukuSettings.getLastLaunchMode() == ShizukuSettings.LaunchMethod.ROOT) {
            runCatching { ShizukuReceiverStarter.start(this@AppGuardService, forceStart = true) }
            return
        }

        // ADB mode: try direct AdbStarter on active TCP port first (instant, no WorkManager
        // queue delay and no Wi-Fi constraint!), then fall back to ShizukuReceiverStarter (mDNS).
        writeGlobalSetting("adb_allowed_connection_time", "0")
        val tcpPort = runCatching { EnvironmentUtils.getAdbTcpPort() }.getOrDefault(-1)
            .takeIf { it > 0 }
            ?: if (ShizukuSettings.getTcpMode()) ShizukuSettings.getTcpPort() else -1

        if (tcpPort > 0) {
            var started = false
            repeat(3) { attempt ->
                if (started) return@repeat
                if (attempt > 0) delay(500L)
                runCatching {
                    AdbStarter.startAdb(this@AppGuardService, tcpPort)
                    started = ShizukuStateMachine.update() == ShizukuStateMachine.State.RUNNING
                }.onFailure { err ->
                    Log.w(AppConstants.TAG, "AppGuard direct AdbStarter attempt ${attempt + 1} on port $tcpPort failed: $err")
                }
            }
            if (started) {
                Log.i(AppConstants.TAG, "AppGuard restarted Shizuku directly on port $tcpPort")
                return
            }
        }

        // Fallback: Wireless Debugging mDNS via ShizukuReceiverStarter / AdbStartWorker.
        runCatching {
            ShizukuReceiverStarter.start(this@AppGuardService, forceStart = true)
            Log.i(AppConstants.TAG, "AppGuard triggered ShizukuReceiverStarter fallback")
        }
    }

    private fun readGlobalSetting(key: String): String? = runCatching {
        Settings.Global.getString(contentResolver, key)
    }.getOrNull()

    private fun writeGlobalSetting(key: String, value: String): Boolean = runCatching {
        Settings.Global.putString(contentResolver, key, value)
    }.getOrDefault(false)

    private fun orderedForDisable(keys: Set<String>): List<String> = keys.sortedBy { key ->
        when (key) {
            AppGuardKeys.ADB_WIFI_ENABLED -> 0
            AppGuardKeys.ADB_ENABLED -> 1
            AppGuardKeys.DEVELOPMENT_SETTINGS_ENABLED -> 2
            else -> 3
        }
    }

    private fun wasClosedByUser(packageName: String, sinceMillis: Long, userId: Int = 0): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || sinceMillis <= 0L) return false
        if (userId == 0) {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            return runCatching {
                am.getHistoricalProcessExitReasons(packageName, 0, 5).any { info ->
                    info.timestamp >= sinceMillis && info.reason == ApplicationExitInfo.REASON_USER_REQUESTED
                }
            }.getOrDefault(false)
        }
        // For cloned/dual-app user profiles (Xiaomi/ColorOS user 999, Samsung 95, Huawei 128),
        // query IActivityManager.getHistoricalProcessExitReasons with explicit userId via reflection.
        return runCatching {
            val getService = ActivityManager::class.java.getMethod("getService")
            val iam = getService.invoke(null) ?: return false
            val method = iam.javaClass.getMethod(
                "getHistoricalProcessExitReasons",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            val slice = method.invoke(iam, packageName, 0, 5, userId) ?: return false
            val getList = slice.javaClass.getMethod("getList")
            @Suppress("UNCHECKED_CAST")
            val list = getList.invoke(slice) as? List<ApplicationExitInfo> ?: return false
            list.any { info ->
                info.timestamp >= sinceMillis && info.reason == ApplicationExitInfo.REASON_USER_REQUESTED
            }
        }.getOrDefault(false)
    }

    private fun pollUsageStatsForeground(): Pair<String, Int?>? {
        if (!AppGuardPermissions.hasUsageStatsAccess(this)) return null
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val now = System.currentTimeMillis()
        val start = lastUsageQueryTime.coerceAtLeast(now - 60_000L)
        val events = runCatching { usm.queryEvents(start, now) }.getOrNull() ?: return null
        val event = UsageEvents.Event()
        var latestPkg: String? = null
        var latestUserId: Int? = null
        var latestTime = start

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val isForeground = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
            } else {
                @Suppress("DEPRECATION")
                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            }
            if (isForeground && event.timeStamp >= latestTime && !event.packageName.isNullOrBlank()) {
                latestTime = event.timeStamp
                latestPkg = event.packageName
                latestUserId = extractEventUserId(event)
            }
        }
        lastUsageQueryTime = latestTime
        return latestPkg?.let { it to latestUserId }
    }

    private fun extractEventUserId(event: UsageEvents.Event): Int? = runCatching {
        val field = UsageEvents.Event::class.java.getDeclaredField("mUserId")
        field.isAccessible = true
        field.getInt(event)
    }.getOrNull()

    private fun isDefaultImePackage(packageName: String): Boolean {
        val defaultIme = runCatching {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        }.getOrNull() ?: return false
        return defaultIme.startsWith("$packageName/")
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.imd_guard_title),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val text = if (activePackage != null) {
            val blocked = AppGuardStore.runtimeState.value.blockedToggleCount
            val label = activeLabel ?: activePackage
            if (blocked > 0L) {
                getString(R.string.imd_guard_notif_active_blocked, label, blocked)
            } else {
                getString(R.string.imd_guard_notif_active, label)
            }
        } else {
            getString(R.string.imd_guard_notif_monitoring)
        }
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, AppGuardActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, AppGuardService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.imd_guard_title))
            .setContentText(statusText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.imd_guard_stop), stopPending)
            .build()
    }

    private fun foregroundServiceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }

    companion object {
        const val CHANNEL_ID = "imd_app_guard_channel"
        const val NOTIFICATION_ID = 4202
        const val ACTION_STOP = "moe.shizuku.manager.guard.ACTION_STOP"
        private const val SNAPSHOT_SHIZUKU_WAS_RUNNING = "__shizuku_was_running__"

        private const val USAGE_POLL_INTERVAL_MS = 250L
        private const val WATCHDOG_POLL_INTERVAL_MS = 350L
        private const val LEAVE_GRACE_PERIOD_MS = 300L

        fun start(context: Context) {
            val intent = Intent(context, AppGuardService::class.java)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AppGuardService::class.java)
            runCatching { context.stopService(intent) }
        }
    }
}
