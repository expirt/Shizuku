package moe.shizuku.manager.guard

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object AppGuardStore {
    private const val PREFS_NAME = "imd_app_guard_prefs"
    private const val KEY_MASTER_ENABLED = "master_enabled"
    private const val KEY_CONFIGS_JSON = "configs_json"
    private const val KEY_SNAPSHOT_JSON = "snapshot_json"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _masterEnabled = MutableStateFlow(false)
    val masterEnabled: StateFlow<Boolean> = _masterEnabled.asStateFlow()

    private val _configs = MutableStateFlow<List<GuardedAppConfig>>(emptyList())
    val configs: StateFlow<List<GuardedAppConfig>> = _configs.asStateFlow()

    private val _runtimeState = MutableStateFlow(AppGuardRuntimeState())
    val runtimeState: StateFlow<AppGuardRuntimeState> = _runtimeState.asStateFlow()

    fun init(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            val storageContext = context.createDeviceProtectedStorageContext() ?: context
            val sp = storageContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = sp
            val enabled = sp.getBoolean(KEY_MASTER_ENABLED, false)
            _masterEnabled.value = enabled
            _configs.value = loadConfigs(sp)
            _runtimeState.update { it.copy(masterEnabled = enabled) }
        }
    }

    fun setMasterEnabled(context: Context, enabled: Boolean) {
        init(context)
        prefs?.edit()?.putBoolean(KEY_MASTER_ENABLED, enabled)?.apply()
        _masterEnabled.value = enabled
        _runtimeState.update { it.copy(masterEnabled = enabled) }
    }

    fun upsertConfig(context: Context, config: GuardedAppConfig) {
        init(context)
        val updated = _configs.value
            .filterNot { it.packageName == config.packageName && it.userId == config.userId }
            .plus(config)
            .sortedWith(compareBy({ it.appLabel.lowercase() }, { it.userId }))
        saveConfigs(updated)
    }

    fun removeConfig(context: Context, packageName: String, userId: Int = 0) {
        init(context)
        saveConfigs(_configs.value.filterNot { it.packageName == packageName && it.userId == userId })
    }

    fun updateConfig(
        context: Context,
        packageName: String,
        userId: Int = 0,
        transform: (GuardedAppConfig) -> GuardedAppConfig,
    ) {
        init(context)
        saveConfigs(
            _configs.value.map {
                if (it.packageName == packageName && it.userId == userId) transform(it) else it
            },
        )
    }

    fun findActiveConfig(packageName: String, userId: Int? = null): GuardedAppConfig? {
        val list = _configs.value
        if (userId != null) {
            list.firstOrNull { it.packageName == packageName && it.userId == userId && it.enabled }
                ?.let { return it }
        }
        return list.firstOrNull { it.packageName == packageName && it.enabled }
    }

    fun setServiceRunning(running: Boolean) {
        _runtimeState.update {
            if (running) {
                it.copy(serviceRunning = true)
            } else {
                it.copy(
                    serviceRunning = false,
                    activePackage = null,
                    activeUserId = 0,
                    activeAppLabel = null,
                    enforcedKeys = emptySet(),
                )
            }
        }
    }

    fun setActiveGuard(
        packageName: String?,
        appLabel: String?,
        enforcedKeys: Set<String>,
        userId: Int = 0,
    ) {
        _runtimeState.update {
            it.copy(
                activePackage = packageName,
                activeUserId = userId,
                activeAppLabel = appLabel,
                enforcedKeys = enforcedKeys,
            )
        }
    }

    fun recordBlockedToggle(key: String) {
        _runtimeState.update {
            it.copy(
                blockedToggleCount = it.blockedToggleCount + 1L,
                lastBlockedKey = key,
            )
        }
    }

    fun saveSnapshot(context: Context, snapshot: Map<String, String>) {
        init(context)
        val encoded = if (snapshot.isEmpty()) "" else runCatching { json.encodeToString(snapshot) }.getOrDefault("")
        prefs?.edit()?.putString(KEY_SNAPSHOT_JSON, encoded)?.apply()
    }

    fun loadSnapshot(context: Context): Map<String, String> {
        init(context)
        val raw = prefs?.getString(KEY_SNAPSHOT_JSON, null).orEmpty()
        if (raw.isBlank()) return emptyMap()
        return runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
    }

    fun clearSnapshot(context: Context) {
        init(context)
        prefs?.edit()?.remove(KEY_SNAPSHOT_JSON)?.apply()
    }

    private fun loadConfigs(sp: SharedPreferences): List<GuardedAppConfig> {
        val raw = sp.getString(KEY_CONFIGS_JSON, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<GuardedAppConfig>>(raw) }.getOrDefault(emptyList())
    }

    private fun saveConfigs(list: List<GuardedAppConfig>) {
        val encoded = runCatching { json.encodeToString(list) }.getOrDefault("[]")
        prefs?.edit()?.putString(KEY_CONFIGS_JSON, encoded)?.apply()
        _configs.value = list
    }
}
