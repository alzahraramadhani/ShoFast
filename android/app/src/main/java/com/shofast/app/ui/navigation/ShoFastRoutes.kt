package com.shofast.app.ui.navigation

/**
 * Canonical navigation routes for ShoFast.
 * Bottom navigation strictly exposes 3 tabs (Home, Studio, Antrean) — zero Komisi tab.
 */
object ShoFastRoutes {
    const val HOME = "home"
    const val STUDIO = "studio"
    const val QUEUE = "queue"
    const val BATCH = "batch"
}

enum class ShoFastBottomTab(
    val route: String,
    val label: String,
) {
    HOME(ShoFastRoutes.HOME, "Home"),
    STUDIO(ShoFastRoutes.STUDIO, "Studio"),
    QUEUE(ShoFastRoutes.QUEUE, "Antrean"),
}
