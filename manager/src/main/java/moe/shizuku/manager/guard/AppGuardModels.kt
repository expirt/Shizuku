package moe.shizuku.manager.guard

import kotlinx.serialization.Serializable

@Serializable
data class GuardedAppConfig(
    val packageName: String,
    val appLabel: String,
    val userId: Int = 0,
    val enabled: Boolean = true,
    val hideDeveloperOptions: Boolean = true,
    val hideUsbDebugging: Boolean = true,
    val hideWirelessDebugging: Boolean = true,
) {
    val isClone: Boolean get() = userId != 0
    val configKey: String get() = "$userId:$packageName"
    val profileBadge: String? get() = AppGuardClones.profileBadge(userId)

    fun activeKeys(): Set<String> = buildSet {
        if (hideDeveloperOptions) add(AppGuardKeys.DEVELOPMENT_SETTINGS_ENABLED)
        if (hideUsbDebugging) add(AppGuardKeys.ADB_ENABLED)
        if (hideWirelessDebugging) add(AppGuardKeys.ADB_WIFI_ENABLED)
    }
}

data class AppGuardRuntimeState(
    val masterEnabled: Boolean = false,
    val serviceRunning: Boolean = false,
    val activePackage: String? = null,
    val activeUserId: Int = 0,
    val activeAppLabel: String? = null,
    val enforcedKeys: Set<String> = emptySet(),
    val blockedToggleCount: Long = 0L,
    val lastBlockedKey: String? = null,
)

object AppGuardKeys {
    const val DEVELOPMENT_SETTINGS_ENABLED = "development_settings_enabled"
    const val ADB_ENABLED = "adb_enabled"
    const val ADB_WIFI_ENABLED = "adb_wifi_enabled"

    val ALL_KEYS = listOf(
        DEVELOPMENT_SETTINGS_ENABLED,
        ADB_ENABLED,
        ADB_WIFI_ENABLED,
    )

    fun displayName(key: String): String = when (key) {
        DEVELOPMENT_SETTINGS_ENABLED -> "Developer options"
        ADB_ENABLED -> "USB debugging"
        ADB_WIFI_ENABLED -> "Wireless ADB"
        else -> key
    }
}
