package com.shofast.app.data.local

import android.content.Context
import android.content.SharedPreferences
import com.shofast.app.domain.accessibility.ShopeeSelectorRegistry
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Abstraction over package-set persistence so [DndAppsPreferences] can be unit-tested cleanly.
 */
interface DndAppsStorageBackend {
    fun getPackageSet(): Set<String>
    fun putPackageSet(packages: Set<String>)
}

class SharedPrefsDndAppsStorageBackend(
    private val prefs: SharedPreferences,
) : DndAppsStorageBackend {

    override fun getPackageSet(): Set<String> {
        // Always copy the SharedPreferences StringSet before returning (never mutate the framework set).
        val stored = prefs.getStringSet(KEY_DND_PACKAGE_NAMES, null) ?: return emptySet()
        return stored.map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
    }

    override fun putPackageSet(packages: Set<String>) {
        val copy = packages.map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
        prefs.edit().putStringSet(KEY_DND_PACKAGE_NAMES, copy).apply()
    }

    companion object {
        const val PREFS_FILE_NAME = "shofast_dnd_apps_prefs"
        private const val KEY_DND_PACKAGE_NAMES = "dnd_package_names"
    }
}

/**
 * Device-local storage for user-selected "Daftar Aplikasi Jangan Ganggu" (Do Not Disturb apps).
 *
 * Protected packages (`com.shofast.app`, own package, and `com.shopee.id`) cannot be added so
 * ShoFast never deadlocks its own execution or Shopee automation.
 */
@Singleton
class DndAppsPreferences internal constructor(
    private val backend: DndAppsStorageBackend,
    private val ownPackageName: String = DEFAULT_OWN_PACKAGE,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        backend = SharedPrefsDndAppsStorageBackend(
            context.getSharedPreferences(
                SharedPrefsDndAppsStorageBackend.PREFS_FILE_NAME,
                Context.MODE_PRIVATE,
            ),
        ),
        ownPackageName = context.packageName,
    )

    private val _dndPackagesFlow = MutableStateFlow(sanitizePackages(backend.getPackageSet()))
    val dndPackagesFlow: StateFlow<Set<String>> = _dndPackagesFlow.asStateFlow()

    fun getDndPackages(): Set<String> = _dndPackagesFlow.value

    fun isProtectedPackage(packageName: String): Boolean {
        val normalized = packageName.trim()
        if (normalized.isEmpty()) return true
        return normalized == ownPackageName ||
            normalized == DEFAULT_OWN_PACKAGE ||
            normalized == ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME
    }

    fun setDndPackages(packages: Set<String>) {
        val sanitized = sanitizePackages(packages)
        backend.putPackageSet(sanitized)
        _dndPackagesFlow.value = sanitized
    }

    /**
     * Toggles [packageName] in the DND list. Returns `false` if [packageName] is protected
     * or invalid, or `true` if the set was updated.
     */
    fun togglePackage(packageName: String): Boolean {
        val normalized = packageName.trim()
        if (isProtectedPackage(normalized)) {
            return false
        }
        val next = LinkedHashSet(_dndPackagesFlow.value)
        if (!next.add(normalized)) {
            next.remove(normalized)
        }
        setDndPackages(next)
        return true
    }

    fun clearAll() {
        setDndPackages(emptySet())
    }

    private fun sanitizePackages(packages: Set<String>): Set<String> =
        packages.asSequence()
            .map { it.trim() }
            .filter { !isProtectedPackage(it) }
            .toCollection(LinkedHashSet())

    companion object {
        private const val DEFAULT_OWN_PACKAGE = "com.shofast.app"
    }
}
