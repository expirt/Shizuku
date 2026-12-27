package moe.shizuku.manager.guard

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity

class AppGuardActivity : AppBarActivity() {

    private lateinit var masterSwitch: MaterialSwitch
    private lateinit var statusText: TextView
    private lateinit var blockedText: TextView
    private lateinit var permissionsCard: MaterialCardView
    private lateinit var permissionsText: TextView
    private lateinit var grantUsageButton: MaterialButton
    private lateinit var appsListContainer: LinearLayout
    private lateinit var emptyView: TextView

    private var cachedInstalledApps: List<InstalledAppEntry> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppGuardStore.init(this)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.imd_guard_title)

        val dp = resources.displayMetrics.density
        fun px(v: Int): Int = (v * dp).toInt()

        val rootScroll = ScrollView(this).apply {
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(12), px(16), px(28))
        }
        rootScroll.addView(content)

        // Subtitle
        content.addView(
            TextView(this).apply {
                text = getString(R.string.imd_guard_summary)
                textSize = 14f
                alpha = 0.78f
                setPadding(0, 0, 0, px(14))
            },
        )

        // Master status card
        val masterCard = MaterialCardView(this).apply {
            radius = px(20).toFloat()
            cardElevation = 0f
            strokeWidth = px(1)
            setContentPadding(px(16), px(14), px(16), px(14))
        }
        val masterColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val masterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val masterLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val masterTitle = TextView(this).apply {
            text = getString(R.string.imd_guard_master_label)
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        statusText = TextView(this).apply {
            textSize = 13f
            alpha = 0.78f
        }
        masterLabels.addView(masterTitle)
        masterLabels.addView(statusText)

        masterSwitch = MaterialSwitch(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (AppGuardStore.masterEnabled.value != isChecked) {
                    AppGuardStore.setMasterEnabled(this@AppGuardActivity, isChecked)
                    if (isChecked) {
                        AppGuardService.start(this@AppGuardActivity)
                    } else {
                        AppGuardService.stop(this@AppGuardActivity)
                    }
                }
            }
        }
        masterRow.addView(masterLabels)
        masterRow.addView(masterSwitch)
        masterColumn.addView(masterRow)

        blockedText = TextView(this).apply {
            textSize = 12f
            visibility = View.GONE
            setPadding(0, px(8), 0, 0)
        }
        masterColumn.addView(blockedText)
        masterCard.addView(masterColumn)
        content.addView(
            masterCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(12)
            },
        )

        // Permissions card (shown only if something is missing)
        permissionsCard = MaterialCardView(this).apply {
            radius = px(20).toFloat()
            cardElevation = 0f
            strokeWidth = px(1)
            setContentPadding(px(16), px(12), px(16), px(12))
            visibility = View.GONE
        }
        val permCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        permissionsText = TextView(this).apply { textSize = 13f }
        grantUsageButton = MaterialButton(this).apply {
            text = getString(R.string.imd_guard_open_usage_access)
            setOnClickListener { AppGuardPermissions.openUsageStatsSettings(this@AppGuardActivity) }
        }
        permCol.addView(permissionsText)
        permCol.addView(
            grantUsageButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(8)
            },
        )
        permissionsCard.addView(permCol)
        content.addView(
            permissionsCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(12)
            },
        )

        // Section header + Add button
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(4), 0, px(10))
        }
        val sectionTitle = TextView(this).apply {
            text = getString(R.string.imd_guard_apps_header)
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val addButton = MaterialButton(this).apply {
            text = getString(R.string.imd_guard_add_app)
            setOnClickListener { showAddAppDialog() }
        }
        headerRow.addView(sectionTitle)
        headerRow.addView(addButton)
        content.addView(headerRow)

        emptyView = TextView(this).apply {
            text = getString(R.string.imd_guard_empty)
            textSize = 13f
            alpha = 0.72f
            gravity = Gravity.CENTER
            setPadding(px(16), px(28), px(16), px(28))
        }
        content.addView(emptyView)

        appsListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(appsListContainer)

        setContentView(rootScroll)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AppGuardStore.masterEnabled.collect { enabled ->
                        if (masterSwitch.isChecked != enabled) {
                            masterSwitch.isChecked = enabled
                        }
                    }
                }
                launch {
                    AppGuardStore.runtimeState.collect { state ->
                        updateStatusUi(state)
                    }
                }
                launch {
                    AppGuardStore.configs.collect { configs ->
                        val st = AppGuardStore.runtimeState.value
                        renderAppCards(configs, st.activePackage, st.activeUserId)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionsUi()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun updateStatusUi(state: AppGuardRuntimeState) {
        statusText.text = when {
            state.activePackage != null -> getString(
                R.string.imd_guard_status_active,
                state.activeAppLabel ?: state.activePackage,
            )
            state.serviceRunning -> getString(R.string.imd_guard_status_monitoring)
            else -> getString(R.string.imd_guard_status_stopped)
        }
        if (state.blockedToggleCount > 0L) {
            blockedText.visibility = View.VISIBLE
            val last = state.lastBlockedKey?.let { " (${AppGuardKeys.displayName(it)})" }.orEmpty()
            blockedText.text = getString(R.string.imd_guard_blocked_count, state.blockedToggleCount) + last
        } else {
            blockedText.visibility = View.GONE
        }
        renderAppCards(AppGuardStore.configs.value, state.activePackage, state.activeUserId)
    }

    private fun refreshPermissionsUi() {
        val hasWrite = AppGuardPermissions.hasWriteSecureSettings(this)
        val hasUsage = AppGuardPermissions.hasUsageStatsAccess(this)
        val hasDump = AppGuardPermissions.hasDumpPermission(this)
        if (hasWrite && hasUsage && hasDump) {
            permissionsCard.visibility = View.GONE
            return
        }
        permissionsCard.visibility = View.VISIBLE
        val lines = buildList {
            add("WRITE_SECURE_SETTINGS: " + if (hasWrite) "Granted" else "Missing")
            add("Usage Access: " + if (hasUsage) "Granted" else "Missing (needed to detect apps)")
            add("DUMP (swipe-from-recents): " + if (hasDump) "Granted" else "Missing (optional)")
        }
        permissionsText.text = lines.joinToString("\n")
        grantUsageButton.visibility = if (hasUsage) View.GONE else View.VISIBLE
    }

    private fun renderAppCards(configs: List<GuardedAppConfig>, activePkg: String?, activeUserId: Int = 0) {
        val dp = resources.displayMetrics.density
        fun px(v: Int): Int = (v * dp).toInt()

        appsListContainer.removeAllViews()
        emptyView.visibility = if (configs.isEmpty()) View.VISIBLE else View.GONE

        for (config in configs) {
            val isActive = config.packageName == activePkg && config.userId == activeUserId
            val card = MaterialCardView(this).apply {
                radius = px(18).toFloat()
                cardElevation = 0f
                strokeWidth = px(if (isActive) 2 else 1)
                setContentPadding(px(14), px(12), px(14), px(12))
            }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val badge = config.profileBadge?.let { " [$it]" }.orEmpty()
            infoCol.addView(
                TextView(this).apply {
                    text = if (isActive) "${config.appLabel}$badge • ACTIVE" else "${config.appLabel}$badge"
                    textSize = 15f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                },
            )
            infoCol.addView(
                TextView(this).apply {
                    text = config.packageName
                    textSize = 12f
                    alpha = 0.72f
                },
            )
            val enableSwitch = MaterialSwitch(this).apply {
                isChecked = config.enabled
                setOnCheckedChangeListener { _, checked ->
                    AppGuardStore.updateConfig(this@AppGuardActivity, config.packageName, config.userId) {
                        it.copy(enabled = checked)
                    }
                }
            }
            val deleteBtn = ImageButton(this).apply {
                setImageResource(android.R.drawable.ic_menu_delete)
                background = null
                contentDescription = getString(R.string.imd_guard_remove)
                setOnClickListener {
                    AppGuardStore.removeConfig(this@AppGuardActivity, config.packageName, config.userId)
                }
            }
            topRow.addView(infoCol)
            topRow.addView(enableSwitch)
            topRow.addView(deleteBtn)
            col.addView(topRow)

            val chips = ChipGroup(this).apply {
                setPadding(0, px(8), 0, 0)
            }
            chips.addView(
                createSettingChip(getString(R.string.imd_guard_dev_options), config.hideDeveloperOptions) { checked ->
                    AppGuardStore.updateConfig(this@AppGuardActivity, config.packageName, config.userId) {
                        it.copy(hideDeveloperOptions = checked)
                    }
                },
            )
            chips.addView(
                createSettingChip(getString(R.string.imd_guard_usb_debugging), config.hideUsbDebugging) { checked ->
                    AppGuardStore.updateConfig(this@AppGuardActivity, config.packageName, config.userId) {
                        it.copy(hideUsbDebugging = checked)
                    }
                },
            )
            chips.addView(
                createSettingChip(getString(R.string.imd_guard_wireless_adb), config.hideWirelessDebugging) { checked ->
                    AppGuardStore.updateConfig(this@AppGuardActivity, config.packageName, config.userId) {
                        it.copy(hideWirelessDebugging = checked)
                    }
                },
            )
            col.addView(chips)

            card.addView(col)
            appsListContainer.addView(
                card,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = px(10)
                },
            )
        }
    }

    private fun createSettingChip(
        label: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit,
    ): Chip = Chip(this).apply {
        text = label
        isCheckable = true
        isChecked = checked
        setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
    }

    private fun showAddAppDialog() {
        lifecycleScope.launch {
            // Always refresh across all users (user 0 + Xiaomi/ColorOS/Samsung/Huawei clone profiles).
            cachedInstalledApps = withContext(Dispatchers.IO) {
                AppGuardClones.listInstalledAcrossUsers(this@AppGuardActivity).map { info ->
                    InstalledAppEntry(
                        packageName = info.packageName,
                        label = info.label,
                        userId = info.userId,
                        isSystem = info.isSystem,
                    )
                }
            }

            val dp = resources.displayMetrics.density
            fun px(v: Int): Int = (v * dp).toInt()

            val existing = AppGuardStore.configs.value.map { it.configKey }.toSet()
            var showSystem = false
            var query = ""

            val container = LinearLayout(this@AppGuardActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(16), px(8), px(16), px(8))
            }
            val search = EditText(this@AppGuardActivity).apply {
                hint = getString(R.string.imd_guard_search_apps)
                isSingleLine = true
            }
            val systemCheck = CheckBox(this@AppGuardActivity).apply {
                text = getString(R.string.imd_guard_show_system)
            }
            val recycler = RecyclerView(this@AppGuardActivity).apply {
                layoutManager = LinearLayoutManager(this@AppGuardActivity)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(340))
            }

            var dialogRef: androidx.appcompat.app.AlertDialog? = null
            val adapter = InstalledAppsAdapter { entry ->
                AppGuardStore.upsertConfig(
                    this@AppGuardActivity,
                    GuardedAppConfig(
                        packageName = entry.packageName,
                        appLabel = entry.label,
                        userId = entry.userId,
                        enabled = true,
                        hideDeveloperOptions = true,
                        hideUsbDebugging = true,
                        hideWirelessDebugging = true,
                    ),
                )
                if (!AppGuardStore.masterEnabled.value) {
                    AppGuardStore.setMasterEnabled(this@AppGuardActivity, true)
                }
                AppGuardService.start(this@AppGuardActivity)
                dialogRef?.dismiss()
            }
            recycler.adapter = adapter

            fun applyFilter() {
                val q = query.trim().lowercase()
                adapter.submit(
                    cachedInstalledApps.filter { app ->
                        "${app.userId}:${app.packageName}" !in existing &&
                            (showSystem || !app.isSystem) &&
                            (q.isEmpty() ||
                                app.label.lowercase().contains(q) ||
                                app.packageName.lowercase().contains(q) ||
                                (AppGuardClones.profileBadge(app.userId)?.lowercase()?.contains(q) == true))
                    },
                )
            }

            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    query = s?.toString().orEmpty()
                    applyFilter()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
            systemCheck.setOnCheckedChangeListener { _, checked ->
                showSystem = checked
                applyFilter()
            }

            container.addView(search)
            container.addView(systemCheck)
            container.addView(recycler)
            applyFilter()

            dialogRef = MaterialAlertDialogBuilder(this@AppGuardActivity)
                .setTitle(R.string.imd_guard_add_app)
                .setView(container)
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private data class InstalledAppEntry(
        val packageName: String,
        val label: String,
        val userId: Int = 0,
        val isSystem: Boolean,
    )

    private class InstalledAppsAdapter(
        private val onClick: (InstalledAppEntry) -> Unit,
    ) : RecyclerView.Adapter<InstalledAppsAdapter.VH>() {

        private var items: List<InstalledAppEntry> = emptyList()

        fun submit(newItems: List<InstalledAppEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val dp = parent.resources.displayMetrics.density
            fun px(v: Int): Int = (v * dp).toInt()
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(8), px(10), px(8), px(10))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            val title = TextView(parent.context).apply {
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val pkg = TextView(parent.context).apply {
                textSize = 12f
                alpha = 0.7f
            }
            row.addView(title)
            row.addView(pkg)
            return VH(row, title, pkg)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val badge = AppGuardClones.profileBadge(item.userId)?.let { " [$it]" }.orEmpty()
            holder.title.text = "${item.label}$badge"
            holder.pkg.text = item.packageName
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(
            itemView: View,
            val title: TextView,
            val pkg: TextView,
        ) : RecyclerView.ViewHolder(itemView)
    }
}
