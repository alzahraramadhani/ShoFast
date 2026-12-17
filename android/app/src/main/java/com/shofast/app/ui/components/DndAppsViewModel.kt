package com.shofast.app.ui.components

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shofast.app.data.local.DndAppsPreferences
import com.shofast.app.domain.autopilot.ForegroundAppDetector
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class InstalledAppItem(
    val packageName: String,
    val appName: String,
    val isSelected: Boolean,
    val categoryHint: String? = null,
)

data class DndAppsUiState(
    val apps: List<InstalledAppItem> = emptyList(),
    val searchQuery: String = "",
    val selectedCount: Int = 0,
    val hasUsageStatsPermission: Boolean = false,
    val isLoading: Boolean = true,
    val needsRestrictedSettingsHint: Boolean = false,
)

private data class DiscoveredAppEntry(
    val packageName: String,
    val appName: String,
    val categoryHint: String?,
)

@HiltViewModel
class DndAppsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dndAppsPreferences: DndAppsPreferences,
    private val foregroundAppDetector: ForegroundAppDetector,
) : ViewModel() {

    private val discoveredAppsFlow = MutableStateFlow<List<DiscoveredAppEntry>>(emptyList())
    private val searchQueryFlow = MutableStateFlow("")
    private val hasUsagePermissionFlow = MutableStateFlow(foregroundAppDetector.hasUsageStatsPermission())
    private val isLoadingFlow = MutableStateFlow(true)

    val uiState: StateFlow<DndAppsUiState> = combine(
        discoveredAppsFlow,
        dndAppsPreferences.dndPackagesFlow,
        searchQueryFlow,
        hasUsagePermissionFlow,
        isLoadingFlow,
    ) { discovered, selectedPackages, query, hasUsagePerm, isLoading ->
        val entriesByPkg = LinkedHashMap<String, DiscoveredAppEntry>(discovered.size + selectedPackages.size)
        for (entry in discovered) {
            entriesByPkg[entry.packageName] = entry
        }
        // Keep any previously selected package visible even if launcher activity is temporarily hidden
        for (pkg in selectedPackages) {
            if (pkg !in entriesByPkg && !dndAppsPreferences.isProtectedPackage(pkg)) {
                val label = foregroundAppDetector.resolveAppLabel(pkg)
                entriesByPkg[pkg] = DiscoveredAppEntry(
                    packageName = pkg,
                    appName = label,
                    categoryHint = inferCategoryHint(pkg, label, null),
                )
            }
        }

        val normalizedQuery = query.trim().lowercase()
        val mapped = entriesByPkg.values
            .asSequence()
            .map { entry ->
                InstalledAppItem(
                    packageName = entry.packageName,
                    appName = entry.appName,
                    isSelected = entry.packageName in selectedPackages,
                    categoryHint = entry.categoryHint,
                )
            }
            .filter { item ->
                normalizedQuery.isEmpty() ||
                    item.appName.lowercase().contains(normalizedQuery) ||
                    item.packageName.lowercase().contains(normalizedQuery) ||
                    (item.categoryHint?.lowercase()?.contains(normalizedQuery) == true)
            }
            .sortedWith(
                compareByDescending<InstalledAppItem> { it.isSelected }
                    .thenBy { it.appName.lowercase() }
                    .thenBy { it.packageName },
            )
            .toList()

        DndAppsUiState(
            apps = mapped,
            searchQuery = query,
            selectedCount = selectedPackages.size,
            hasUsageStatsPermission = hasUsagePerm,
            isLoading = isLoading,
            needsRestrictedSettingsHint = !hasUsagePerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = DndAppsUiState(
            selectedCount = dndAppsPreferences.getDndPackages().size,
            hasUsageStatsPermission = foregroundAppDetector.hasUsageStatsPermission(),
            isLoading = true,
            needsRestrictedSettingsHint = !foregroundAppDetector.hasUsageStatsPermission() &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        ),
    )

    init {
        refresh()
    }

    fun refresh() {
        refreshUsagePermission()
        viewModelScope.launch {
            isLoadingFlow.value = true
            val loaded = withContext(Dispatchers.IO) {
                loadLaunchableInstalledApps()
            }
            discoveredAppsFlow.value = loaded
            isLoadingFlow.value = false
        }
    }

    fun refreshUsagePermission() {
        hasUsagePermissionFlow.value = foregroundAppDetector.hasUsageStatsPermission()
    }

    fun onSearchQueryChanged(query: String) {
        searchQueryFlow.value = query
    }

    fun toggleApp(packageName: String) {
        dndAppsPreferences.togglePackage(packageName)
    }

    fun clearAll() {
        dndAppsPreferences.clearAll()
    }

    fun buildUsageAccessSettingsIntent(): Intent {
        val pkgUri = Uri.fromParts("package", context.packageName, null)
        return Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, pkgUri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun buildFallbackUsageAccessIntent(): Intent {
        return Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun buildAppInfoIntent(): Intent {
        val pkgUri = Uri.fromParts("package", context.packageName, null)
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun loadLaunchableInstalledApps(): List<DiscoveredAppEntry> {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    launcherIntent,
                    PackageManager.ResolveInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
        }.getOrDefault(emptyList())

        val seen = LinkedHashMap<String, DiscoveredAppEntry>()
        for (resolveInfo in resolveInfos) {
            val activityInfo = resolveInfo.activityInfo ?: continue
            val pkg = activityInfo.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg in seen || dndAppsPreferences.isProtectedPackage(pkg)) {
                continue
            }
            val appInfo = activityInfo.applicationInfo
            val label = runCatching {
                resolveInfo.loadLabel(pm).toString().trim()
            }.getOrDefault("").ifEmpty {
                foregroundAppDetector.resolveAppLabel(pkg)
            }
            seen[pkg] = DiscoveredAppEntry(
                packageName = pkg,
                appName = label,
                categoryHint = inferCategoryHint(pkg, label, appInfo),
            )
        }
        return seen.values.toList()
    }

    private fun inferCategoryHint(
        packageName: String,
        appLabel: String,
        appInfo: ApplicationInfo?,
    ): String? {
        if (appInfo != null) {
            when (appInfo.category) {
                ApplicationInfo.CATEGORY_GAME -> return "Game"
                ApplicationInfo.CATEGORY_MAPS -> return "Maps"
            }
        }
        val pkgLower = packageName.lowercase()
        val labelLower = appLabel.lowercase()
        return when {
            pkgLower.contains("maps") || pkgLower.contains("waze") -> "Maps"
            pkgLower.contains("camera") || labelLower == "kamera" || labelLower == "camera" -> "Kamera"
            BANKING_KEYWORDS.any { pkgLower.contains(it) } -> "Perbankan"
            else -> null
        }
    }

    companion object {
        private val BANKING_KEYWORDS = listOf(
            "bank",
            "bca",
            "mandiri",
            "livin",
            "bni",
            "bri",
            "brimo",
            "cimb",
            "octo",
            "jago",
            "seabank",
            "jenius",
            "bsi",
            "dana",
            "ovo",
            "gopay",
            "linkaja",
        )
    }
}
