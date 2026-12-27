package moe.shizuku.manager.guard

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.UserHandle
import android.os.UserManager
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Discovers cloned/dual-app user profiles across system cloners:
 * - Xiaomi Dual Apps (user 999)
 * - ColorOS / OnePlus / Realme App Cloner (user 999 / multi-app profile)
 * - Samsung Dual Messenger (user 95)
 * - Huawei / Honor App Twin (user 128)
 * - Standard Android work/clone profiles from [UserManager.getUserProfiles]
 */
object AppGuardClones {

    data class ClonedAppInfo(
        val packageName: String,
        val label: String,
        val userId: Int,
        val isSystem: Boolean,
    )

    private val USER_ID_REGEX = Regex("""UserInfo\{(\d+):""")

    fun listInstalledAcrossUsers(context: Context): List<ClonedAppInfo> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val results = LinkedHashMap<String, ClonedAppInfo>()

        // 1. Primary user (0) — full ApplicationInfo including non-launcher and system apps.
        val user0Infos = runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList())

        val user0Labels = HashMap<String, String>(user0Infos.size)
        val user0System = HashMap<String, Boolean>(user0Infos.size)

        for (info in user0Infos) {
            if (info.packageName == selfPkg) continue
            val label = runCatching { pm.getApplicationLabel(info).toString() }
                .getOrDefault(info.packageName)
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            user0Labels[info.packageName] = label
            user0System[info.packageName] = isSystem
            results["0:${info.packageName}"] = ClonedAppInfo(
                packageName = info.packageName,
                label = label,
                userId = 0,
                isSystem = isSystem,
            )
        }

        val discoveredUserIds = LinkedHashSet<Int>()

        // 2. Visible secondary/clone profiles via UserManager + LauncherApps (works even when Shizuku is stopped).
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
        val profiles = runCatching { userManager?.userProfiles }.getOrNull().orEmpty()

        for (profile in profiles) {
            val uid = extractUserId(profile) ?: continue
            if (uid == 0) continue
            discoveredUserIds.add(uid)

            val activities = runCatching { launcherApps?.getActivityList(null, profile) }
                .getOrNull()
                .orEmpty()
            for (activity in activities) {
                val pkg = activity.componentName.packageName
                if (pkg == selfPkg) continue
                val key = "$uid:$pkg"
                if (key in results) continue
                val label = activity.label?.toString()?.takeIf { it.isNotBlank() }
                    ?: user0Labels[pkg]
                    ?: pkg
                results[key] = ClonedAppInfo(
                    packageName = pkg,
                    label = label,
                    userId = uid,
                    isSystem = user0System[pkg] ?: false,
                )
            }
        }

        // 3. Hidden system-cloner profiles (Xiaomi MIUI Dual Apps / ColorOS MultiApp often hide user 999
        //    from UserManager.getUserProfiles). Query directly via Shizuku server if available.
        val shellUserIds = runShizukuShell("pm list users")
            .mapNotNull { line -> USER_ID_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            .filter { it != 0 }

        discoveredUserIds.addAll(shellUserIds)

        // Probe well-known clone user IDs if none returned from pm list users.
        if (shellUserIds.isEmpty() && isShizukuReady()) {
            discoveredUserIds.addAll(listOf(999, 95, 128))
        }

        for (uid in discoveredUserIds) {
            val lines = runShizukuShell("pm list packages -3 --user $uid")
            for (line in lines) {
                if (!line.startsWith("package:")) continue
                val pkg = line.removePrefix("package:").trim()
                if (pkg.isBlank() || pkg == selfPkg) continue
                val key = "$uid:$pkg"
                if (key in results) continue
                val label = user0Labels[pkg] ?: pkg
                results[key] = ClonedAppInfo(
                    packageName = pkg,
                    label = label,
                    userId = uid,
                    isSystem = false,
                )
            }
        }

        return results.values.sortedWith(
            compareBy<ClonedAppInfo>({ it.label.lowercase() }, { it.userId }, { it.packageName }),
        )
    }

    fun getCloneUserIds(context: Context): Set<Int> {
        val ids = LinkedHashSet<Int>()
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
        runCatching { userManager?.userProfiles }.getOrNull().orEmpty().forEach { profile ->
            val uid = extractUserId(profile)
            if (uid != null && uid != 0) ids.add(uid)
        }
        runShizukuShell("pm list users").forEach { line ->
            val uid = USER_ID_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (uid != null && uid != 0) ids.add(uid)
        }
        return ids
    }

    fun profileBadge(userId: Int): String? = when (userId) {
        0 -> null
        999 -> "Clone (999)"
        95 -> "Dual (95)"
        128 -> "Twin (128)"
        else -> "User $userId"
    }

    fun extractUserId(handle: UserHandle): Int? {
        runCatching {
            val m = UserHandle::class.java.getMethod("getIdentifier")
            return m.invoke(handle) as? Int
        }
        return handle.hashCode().takeIf { it >= 0 }
    }

    private fun isShizukuReady(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun runShizukuShell(command: String): List<String> {
        if (!isShizukuReady()) return emptyList()
        return runCatching {
            val binder = Shizuku.getBinder() ?: return emptyList()
            val service = IShizukuService.Stub.asInterface(binder)
            val proc = service.newProcess(arrayOf("sh", "-c", command), null, null)
            val lines = ArrayList<String>()
            ParcelFileDescriptor.AutoCloseInputStream(proc.inputStream).use { stream ->
                BufferedReader(InputStreamReader(stream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        line?.let { lines.add(it) }
                    }
                }
            }
            runCatching { proc.destroy() }
            lines
        }.getOrDefault(emptyList())
    }
}
