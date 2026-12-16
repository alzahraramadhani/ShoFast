package com.shofast.app.ui.navigation

/**
 * Canonical navigation routes for ShoFast.
 * Bottom navigation strictly exposes 3 tabs (Home, Studio, Antrean) — zero Komisi tab.
 */
object ShoFastRoutes {
    const val HOME = "home"
    const val STUDIO = "studio"
    const val STUDIO_EDIT_ARG = "queueId"
    const val STUDIO_EDIT = "studio/edit/{$STUDIO_EDIT_ARG}"
    const val QUEUE = "queue"
    const val BATCH = "batch"

    fun studioEditRoute(queueId: String): String = "studio/edit/$queueId"
}

enum class ShoFastBottomTab(
    val route: String,
    val label: String,
) {
    HOME(ShoFastRoutes.HOME, "Home"),
    STUDIO(ShoFastRoutes.STUDIO, "Studio"),
    QUEUE(ShoFastRoutes.QUEUE, "Antrean"),
}
