package com.shofast.app.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.ShoppingBag
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.shofast.app.data.local.LogEntity
import com.shofast.app.data.local.ProductEntity
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.domain.permissions.DevicePermissionEvaluator
import com.shofast.app.domain.permissions.PermissionHealthReport
import com.shofast.app.domain.permissions.PermissionHealthSnapshot
import com.shofast.app.domain.permissions.ShoFastPermissionType
import com.shofast.app.ui.common.ShoFastFormatters
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens
import com.shofast.app.ui.theme.ShoFastTheme
import kotlinx.coroutines.delay
import java.io.File
import java.time.Instant

@Composable
fun HomeScreen(
    onOpenPermissionChecker: () -> Unit,
    onOpenServerPairing: () -> Unit,
    onNavigateToStudio: () -> Unit,
    onNavigateToBatch: () -> Unit,
    onEditQueueItem: (String) -> Unit,
    dndAppsCount: Int = 0,
    onOpenDndApps: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showAllLogsSheet by rememberSaveable { mutableStateOf(false) }

    // Live Accessibility + 5-permission update whenever user returns from Android Settings
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshPermissions(context)
        viewModel.refreshFromServer()
    }

    LaunchedEffect(state.feedbackMessage, state.promptOpenPermissions) {
        val msg = state.feedbackMessage ?: return@LaunchedEffect
        val actionLabel = if (state.promptOpenPermissions) "Cek Izin" else null
        val result = snackbarHostState.showSnackbar(
            message = msg,
            actionLabel = actionLabel,
            duration = SnackbarDuration.Long,
        )
        if (result == SnackbarResult.ActionPerformed && state.promptOpenPermissions) {
            onOpenPermissionChecker()
        }
        viewModel.clearFeedback()
    }

    Box(modifier = modifier.fillMaxSize()) {
        HomeScreenContent(
            state = state,
            onOpenPermissionChecker = onOpenPermissionChecker,
            onOpenServerPairing = onOpenServerPairing,
            onRefresh = viewModel::refreshFromServer,
            onManualRun = { viewModel.triggerManualRun(context) },
            onEditPost = onEditQueueItem,
            onNavigateToStudio = onNavigateToStudio,
            onNavigateToBatch = onNavigateToBatch,
            onOpenAllLogs = { showAllLogsSheet = true },
            dndAppsCount = dndAppsCount,
            onOpenDndApps = onOpenDndApps,
        )

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) { data ->
            Snackbar(
                snackbarData = data,
                containerColor = ShoFastColors.NavDarkPill,
                contentColor = ShoFastColors.SurfaceWhite,
                actionColor = ShoFastColors.ShoFastRedSoft,
                shape = ShoFastShapeTokens.Input,
            )
        }
    }

    if (showAllLogsSheet) {
        AllLogsSheet(
            logs = state.allLogs,
            onDismiss = { showAllLogsSheet = false },
            onAcknowledgeRead = viewModel::acknowledgeAllLogsRead,
            nowInstant = state.nowInstant,
        )
    }
}

@Composable
internal fun HomeScreenContent(
    state: HomeUiState,
    onOpenPermissionChecker: () -> Unit,
    onOpenServerPairing: () -> Unit,
    onRefresh: () -> Unit,
    onManualRun: () -> Unit,
    onEditPost: (String) -> Unit,
    onNavigateToStudio: () -> Unit,
    onNavigateToBatch: () -> Unit,
    onOpenAllLogs: () -> Unit,
    dndAppsCount: Int = 0,
    onOpenDndApps: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(ShoFastColors.BackgroundCream),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Offline / Pending sync info banner (subtle, non-intrusive)
        if (!state.offlineNotice.isNullOrBlank() || state.pendingSyncCount > 0) {
            item(key = "offline_banner") {
                OfflineStatusPill(
                    offlineNotice = state.offlineNotice,
                    pendingSyncCount = state.pendingSyncCount,
                )
            }
        }

        // 1. Live Accessibility Service & 5-Permission Status Card
        item(key = "accessibility_status") {
            AccessibilityStatusCard(
                report = state.permissionReport,
                onCheckPermissionsClick = onOpenPermissionChecker,
            )
        }

        // 1b. Daftar Aplikasi Jangan Ganggu (DND App List)
        item(key = "dnd_apps_card") {
            DndAppsCard(
                selectedCount = dndAppsCount,
                onClick = onOpenDndApps,
            )
        }

        // 2. Jadwal Berikutnya (Next Scheduled Video #N)
        item(key = "next_schedule") {
            NextScheduleSection(
                isPaired = state.isPaired,
                deviceLabel = buildDeviceLabel(state.currentDeviceName, state.currentAccountLabel),
                nextSchedule = state.nextSchedule,
                serverBaseUrl = state.serverBaseUrl,
                nowInstant = state.nowInstant,
                isRefreshing = state.isRefreshing,
                onRefresh = onRefresh,
                onManualRun = onManualRun,
                onEditPost = onEditPost,
                onOpenServerPairing = onOpenServerPairing,
                onNavigateToStudio = onNavigateToStudio,
            )
        }

        // 3. Aksi Cepat (Buat Post Baru + Batch Ingestion)
        item(key = "quick_actions") {
            QuickActionsSection(
                onCreateSinglePost = onNavigateToStudio,
                onOpenBatchIngestion = onNavigateToBatch,
            )
        }

        // 4. Aktivitas Terakhir (Recent 2-3 Logs + Semua Log link)
        item(key = "recent_activity") {
            RecentActivitySection(
                logs = state.recentLogs,
                unreadErrorCount = state.unreadErrorCount,
                nowInstant = state.nowInstant,
                onOpenAllLogs = onOpenAllLogs,
            )
        }

        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun OfflineStatusPill(
    offlineNotice: String?,
    pendingSyncCount: Int,
) {
    val text = buildString {
        if (!offlineNotice.isNullOrBlank()) {
            append(offlineNotice)
        }
        if (pendingSyncCount > 0) {
            if (isNotEmpty()) append(" • ")
            append("$pendingSyncCount sinkronisasi tertunda")
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShoFastShapeTokens.Input,
        color = ShoFastColors.InputBackground,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.CloudOff,
                contentDescription = null,
                tint = ShoFastColors.TextSecondary,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = ShoFastColors.TextSecondary,
            )
        }
    }
}

@Composable
private fun AccessibilityStatusCard(
    report: PermissionHealthReport?,
    onCheckPermissionsClick: () -> Unit,
) {
    val accessibilityActive = report?.items
        ?.firstOrNull { it.type == ShoFastPermissionType.ACCESSIBILITY }
        ?.isGranted ?: false
    val grantedCount = report?.grantedCount ?: 0
    val totalCount = report?.totalCount ?: 5

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCheckPermissionsClick),
        shape = ShoFastShapeTokens.Card,
        color = ShoFastColors.SurfaceWhite,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        shadowElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(
                            if (accessibilityActive) ShoFastColors.StatusGreenBg else ShoFastColors.ShoFastRedSoft,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AccessibilityNew,
                        contentDescription = null,
                        tint = if (accessibilityActive) ShoFastColors.StatusGreen else ShoFastColors.ShoFastRed,
                        modifier = Modifier.size(22.dp),
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Accessibility Service",
                            style = MaterialTheme.typography.titleSmall,
                            color = ShoFastColors.TextPrimary,
                        )
                        Box(
                            modifier = Modifier
                                .clip(ShoFastShapeTokens.Pill)
                                .background(
                                    if (accessibilityActive) ShoFastColors.StatusGreenBg else ShoFastColors.ShoFastRedSoft,
                                )
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = if (accessibilityActive) "Aktif" else "Nonaktif",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (accessibilityActive) ShoFastColors.StatusGreen else ShoFastColors.ShoFastRed,
                            )
                        }
                    }
                    Text(
                        text = if (report?.allGranted == true) {
                            "Semua 5 izin aktif • Siap Autopilot Shopee Video"
                        } else {
                            "$grantedCount/$totalCount izin aktif • Cek kesehatan izin OneUI"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Cek Izin",
                    style = MaterialTheme.typography.labelMedium,
                    color = ShoFastColors.ShoFastRed,
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = "Cek Izin",
                    tint = ShoFastColors.ShoFastRed,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun DndAppsCard(
    selectedCount: Int,
    onClick: () -> Unit,
) {
    val active = selectedCount > 0
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = ShoFastShapeTokens.Card,
        color = ShoFastColors.SurfaceWhite,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        shadowElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(
                            if (active) ShoFastColors.StatusGreenBg else ShoFastColors.InputBackground,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DoNotDisturbOn,
                        contentDescription = null,
                        tint = if (active) ShoFastColors.StatusGreen else ShoFastColors.TextSecondary,
                        modifier = Modifier.size(22.dp),
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Aplikasi Jangan Ganggu",
                            style = MaterialTheme.typography.titleSmall,
                            color = ShoFastColors.TextPrimary,
                        )
                        Box(
                            modifier = Modifier
                                .clip(ShoFastShapeTokens.Pill)
                                .background(
                                    if (active) ShoFastColors.StatusGreenBg else ShoFastColors.InputBackground,
                                )
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = if (active) "Aktif • $selectedCount" else "Nonaktif",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (active) ShoFastColors.StatusGreen else ShoFastColors.TextSecondary,
                            )
                        }
                    }
                    Text(
                        text = if (active) {
                            "Otomatis tunda saat $selectedCount aplikasi penting dibuka"
                        } else {
                            "Pilih Mobile Banking, Maps, Kamera, atau Game"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Atur",
                    style = MaterialTheme.typography.labelMedium,
                    color = ShoFastColors.ShoFastRed,
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = "Atur Aplikasi Jangan Ganggu",
                    tint = ShoFastColors.ShoFastRed,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun NextScheduleSection(
    isPaired: Boolean,
    deviceLabel: String,
    nextSchedule: QueueItemWithProducts?,
    serverBaseUrl: String?,
    nowInstant: Instant,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onManualRun: () -> Unit,
    onEditPost: (String) -> Unit,
    onOpenServerPairing: () -> Unit,
    onNavigateToStudio: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "Jadwal Berikutnya",
                    style = MaterialTheme.typography.titleMedium,
                    color = ShoFastColors.TextPrimary,
                )
                if (deviceLabel.isNotBlank()) {
                    Text(
                        text = deviceLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                    )
                }
            }
            if (isPaired) {
                IconButton(
                    onClick = onRefresh,
                    enabled = !isRefreshing,
                    modifier = Modifier.size(34.dp),
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = ShoFastColors.ShoFastRed,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Segarkan jadwal",
                            tint = ShoFastColors.TextSecondary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        if (nextSchedule == null) {
            NextScheduleEmptyCard(
                isPaired = isPaired,
                onOpenServerPairing = onOpenServerPairing,
                onNavigateToStudio = onNavigateToStudio,
            )
        } else {
            NextScheduleCard(
                itemWithProducts = nextSchedule,
                serverBaseUrl = serverBaseUrl,
                nowInstant = nowInstant,
                onManualRun = onManualRun,
                onEditPost = { onEditPost(nextSchedule.item.id) },
            )
        }
    }
}

@Composable
private fun NextScheduleCard(
    itemWithProducts: QueueItemWithProducts,
    serverBaseUrl: String?,
    nowInstant: Instant,
    onManualRun: () -> Unit,
    onEditPost: () -> Unit,
) {
    val context = LocalContext.current
    val item = itemWithProducts.item
    val productCount = itemWithProducts.products.size
    val countdownLabel = ShoFastFormatters.formatNextScheduleCountdownWib(item.scheduledAt, nowInstant)
    val isReady = item.status == "ready" || !item.localFilePath.isNullOrBlank()
    val statusBadgeText = when {
        isReady -> "• Siap Tayang"
        item.status == "downloading" -> "• Mengunduh"
        else -> "• Terjadwal"
    }
    val statusBg = if (isReady) ShoFastColors.StatusGreenBg else ShoFastColors.InputBackground
    val statusFg = if (isReady) ShoFastColors.StatusGreen else ShoFastColors.TextSecondary

    val localThumbFile = item.localThumbnailPath?.takeIf { it.isNotBlank() }?.let { File(it) }
    val resolvedRemoteThumb = ShoFastFormatters.resolveMediaUrl(item.thumbnailUrl, serverBaseUrl)
    val thumbModel: Any? = when {
        localThumbFile != null && localThumbFile.exists() -> localThumbFile
        else -> resolvedRemoteThumb
    }
    val thumbCacheKey = remember(item.thumbnailTaskId, item.backendTaskId, resolvedRemoteThumb) {
        ShoFastFormatters.thumbnailCacheKey(item.thumbnailTaskId ?: item.backendTaskId, resolvedRemoteThumb)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShoFastShapeTokens.Card,
        color = ShoFastColors.SurfaceWhite,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        shadowElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Top Pills: Red Countdown Pill + Status Pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .clip(ShoFastShapeTokens.Pill)
                        .background(ShoFastColors.ShoFastRedSoft)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Schedule,
                        contentDescription = null,
                        tint = ShoFastColors.ShoFastRed,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = countdownLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.ShoFastRed,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Box(
                    modifier = Modifier
                        .clip(ShoFastShapeTokens.Pill)
                        .background(statusBg)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = statusBadgeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusFg,
                    )
                }
            }

            // Middle: Thumbnail + Video Metadata
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 74.dp, height = 92.dp)
                        .clip(ShoFastShapeTokens.Input)
                        .background(ShoFastColors.InputBackground),
                    contentAlignment = Alignment.Center,
                ) {
                    if (thumbModel != null) {
                        AsyncImage(
                            model = ImageRequest.Builder(context)
                                .data(thumbModel)
                                .apply {
                                    if (thumbCacheKey != null && thumbModel is String) {
                                        diskCacheKey(thumbCacheKey)
                                        memoryCacheKey(thumbCacheKey)
                                    }
                                }
                                .diskCachePolicy(CachePolicy.ENABLED)
                                .memoryCachePolicy(CachePolicy.ENABLED)
                                .crossfade(true)
                                .build(),
                            contentDescription = item.videoTitle,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.VideoLibrary,
                            contentDescription = null,
                            tint = ShoFastColors.TextMuted,
                            modifier = Modifier.size(28.dp),
                        )
                    }

                    if (item.videoDurationSec > 0) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(5.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(ShoFastColors.NavDarkPill.copy(alpha = 0.78f))
                                .padding(horizontal = 5.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = ShoFastFormatters.formatDuration(item.videoDurationSec),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = ShoFastColors.SurfaceWhite,
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(ShoFastShapeTokens.Pill)
                            .background(ShoFastColors.InputBackground)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = ShoFastFormatters.formatVideoSequenceLabel(item.sequenceNumber),
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextSecondary,
                        )
                    }

                    Text(
                        text = item.videoTitle,
                        style = MaterialTheme.typography.titleSmall,
                        color = ShoFastColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ShoppingBag,
                            contentDescription = null,
                            tint = ShoFastColors.ShoFastRed,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "$productCount Produk Disematkan",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ShoFastColors.TextSecondary,
                        )
                    }
                }
            }

            // Bottom Actions: Jalankan Manual (Dark) + Edit Post (White Outlined)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onManualRun,
                    shape = ShoFastShapeTokens.CtaButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShoFastColors.NavDarkPill,
                        contentColor = ShoFastColors.SurfaceWhite,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier
                        .weight(1.25f)
                        .height(46.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Jalankan Manual",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                }

                OutlinedButton(
                    onClick = onEditPost,
                    shape = ShoFastShapeTokens.CtaButton,
                    border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = null,
                        tint = ShoFastColors.TextPrimary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Edit Post",
                        style = MaterialTheme.typography.labelMedium,
                        color = ShoFastColors.TextPrimary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun NextScheduleEmptyCard(
    isPaired: Boolean,
    onOpenServerPairing: () -> Unit,
    onNavigateToStudio: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShoFastShapeTokens.Card,
        color = ShoFastColors.SurfaceWhite,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        shadowElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = if (isPaired) {
                    "Belum ada antrean terjadwal"
                } else {
                    "Perangkat belum terhubung ke server"
                },
                style = MaterialTheme.typography.titleSmall,
                color = ShoFastColors.TextPrimary,
            )
            Text(
                text = if (isPaired) {
                    "Tambahkan video TikTok & 1–6 produk affiliate lewat Content Studio atau Batch Ingestion."
                } else {
                    "Ketuk ikon profil di kanan atas atau tombol di bawah untuk pairing HP ini (Samsung A53/A54)."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = ShoFastColors.TextSecondary,
            )
            Button(
                onClick = if (isPaired) onNavigateToStudio else onOpenServerPairing,
                shape = ShoFastShapeTokens.CtaButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = ShoFastColors.ShoFastRed,
                    contentColor = ShoFastColors.SurfaceWhite,
                ),
            ) {
                Text(
                    text = if (isPaired) "Buat Post Pertama" else "Pairing Server Sekarang",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
private fun QuickActionsSection(
    onCreateSinglePost: () -> Unit,
    onOpenBatchIngestion: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "Aksi Cepat",
            style = MaterialTheme.typography.titleMedium,
            color = ShoFastColors.TextPrimary,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Left: Red Gradient Card ("Buat Post Baru")
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(ShoFastShapeTokens.Card)
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                ShoFastColors.ShoFastRed,
                                ShoFastColors.ShoFastRedBatchAccent,
                            ),
                        ),
                    )
                    .clickable(onClick = onCreateSinglePost)
                    .padding(16.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(ShoFastColors.SurfaceWhite.copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoFixHigh,
                            contentDescription = null,
                            tint = ShoFastColors.SurfaceWhite,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Buat Post Baru",
                            style = MaterialTheme.typography.titleSmall,
                            color = ShoFastColors.SurfaceWhite,
                        )
                        Text(
                            text = "Single video di Studio",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.SurfaceWhite.copy(alpha = 0.88f),
                        )
                    }
                }
            }

            // Right: White Card ("Batch Ingestion")
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clickable(onClick = onOpenBatchIngestion),
                shape = ShoFastShapeTokens.Card,
                color = ShoFastColors.SurfaceWhite,
                border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                shadowElevation = 2.dp,
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(ShoFastColors.ShoFastRedSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.PlaylistAdd,
                            contentDescription = null,
                            tint = ShoFastColors.ShoFastRed,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Batch Ingestion",
                            style = MaterialTheme.typography.titleSmall,
                            color = ShoFastColors.TextPrimary,
                        )
                        Text(
                            text = "Multi-link acak anti-bot",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextSecondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentActivitySection(
    logs: List<LogEntity>,
    unreadErrorCount: Int,
    nowInstant: Instant,
    onOpenAllLogs: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Aktivitas Terakhir",
                style = MaterialTheme.typography.titleMedium,
                color = ShoFastColors.TextPrimary,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clickable(onClick = onOpenAllLogs),
            ) {
                if (unreadErrorCount > 0) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(ShoFastColors.ShoFastRed),
                    )
                }
                Text(
                    text = "Semua Log",
                    style = MaterialTheme.typography.labelMedium,
                    color = ShoFastColors.ShoFastRed,
                )
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = ShoFastShapeTokens.Card,
            color = ShoFastColors.SurfaceWhite,
            border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
            shadowElevation = 2.dp,
        ) {
            if (logs.isEmpty()) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Belum ada aktivitas terbaru",
                        style = MaterialTheme.typography.titleSmall,
                        color = ShoFastColors.TextPrimary,
                    )
                    Text(
                        text = "Riwayat posting berhasil, peringatan keranjang, dan error akan tampil otomatis di sini.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextSecondary,
                    )
                }
            } else {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    logs.forEachIndexed { index, log ->
                        RecentActivityRow(
                            log = log,
                            nowInstant = nowInstant,
                            onClick = onOpenAllLogs,
                        )
                        if (index < logs.lastIndex) {
                            HorizontalDivider(
                                color = ShoFastColors.DividerSubtle,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentActivityRow(
    log: LogEntity,
    nowInstant: Instant,
    onClick: () -> Unit,
) {
    val clipboardManager = LocalClipboardManager.current
    var copied by remember(log.id) { mutableStateOf(false) }
    val visual = logStatusVisual(log.status)
    val safeMessage = remember(log.message) { LogRedactor.redact(log.message) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000L)
            copied = false
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(visual.bgColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = visual.icon,
                contentDescription = null,
                tint = visual.tintColor,
                modifier = Modifier.size(17.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = safeMessage,
                style = MaterialTheme.typography.bodyLarge,
                color = ShoFastColors.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = log.stepName,
                    style = MaterialTheme.typography.labelSmall,
                    color = visual.tintColor,
                )
                Text(
                    text = "•",
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.TextMuted,
                )
                Text(
                    text = ShoFastFormatters.formatLogTimestampWib(log.createdAt, nowInstant),
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.TextMicro,
                )
            }
        }
        IconButton(
            onClick = {
                clipboardManager.setText(
                    AnnotatedString(formatLogForClipboard(log = log, nowInstant = nowInstant)),
                )
                copied = true
            },
            modifier = Modifier.size(32.dp),
        ) {
            Icon(
                imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                contentDescription = "Salin log",
                tint = if (copied) ShoFastColors.StatusGreen else ShoFastColors.TextSecondary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

private fun buildDeviceLabel(deviceName: String, accountLabel: String): String {
    val cleanName = deviceName.trim()
    val cleanAccount = accountLabel.trim()
    return when {
        cleanName.isNotEmpty() && cleanAccount.isNotEmpty() -> "$cleanName • $cleanAccount"
        cleanName.isNotEmpty() -> cleanName
        else -> ""
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenPreview() {
    val previewNow = Instant.parse("2026-12-05T12:15:00Z") // 19:15 WIB
    val sampleReport = DevicePermissionEvaluator.evaluate(
        PermissionHealthSnapshot(
            accessibilityGranted = true,
            overlayGranted = true,
            exactAlarmGranted = true,
            batteryUnrestrictedGranted = true,
            notificationsGranted = true,
            sdkInt = 34,
            manufacturer = "samsung",
        ),
    )
    val sampleQueue = QueueItemWithProducts(
        item = QueueEntity(
            id = "q-preview",
            sequenceNumber = 8L,
            ownerId = "owner-1",
            targetDeviceId = "dev-a53",
            tiktokUrl = "https://vt.tiktok.com/abc",
            videoTitle = "Kipas Angin Leher Portable Super Dingin",
            videoDurationSec = 45,
            localFilePath = "/staging/video_8.mp4",
            scheduledAt = "2026-12-05T13:00:00.000000Z", // 20:00 WIB (45 min later)
            status = "ready",
            createdAt = "2026-12-05T08:00:00.000000Z",
            updatedAt = "2026-12-05T08:00:00.000000Z",
        ),
        products = listOf(
            ProductEntity(
                id = "p-1",
                queueItemId = "q-preview",
                shopeeUrl = "https://s.shopee.co.id/1",
                productName = "Kipas Leher Mini",
                sortOrder = 1,
                createdAt = "2026-12-05T08:00:00.000000Z",
            ),
            ProductEntity(
                id = "p-2",
                queueItemId = "q-preview",
                shopeeUrl = "https://s.shopee.co.id/2",
                productName = "Powerbank 10000mAh",
                sortOrder = 2,
                createdAt = "2026-12-05T08:00:00.000000Z",
            ),
        ),
    )
    val sampleLogs = listOf(
        LogEntity(
            id = "l-1",
            stepName = "STATE_7_POST",
            status = "success",
            message = "Kipas Angin Leher Portable — Berhasil diunggah ke Shopee Video",
            createdAt = "2026-12-05T12:00:00.000000Z",
        ),
        LogEntity(
            id = "l-2",
            stepName = "STATE_5_PRODUCT",
            status = "warning",
            message = "1 dari 3 produk stok habis, lanjut posting dengan 2 produk",
            createdAt = "2026-12-05T10:30:00.000000Z",
        ),
    )
    ShoFastTheme {
        HomeScreenContent(
            state = HomeUiState(
                isPaired = true,
                currentDeviceName = "Samsung A53",
                currentAccountLabel = "Akun 1",
                permissionReport = sampleReport,
                nextSchedule = sampleQueue,
                recentLogs = sampleLogs,
                allLogs = sampleLogs,
                unreadErrorCount = 1,
                nowInstant = previewNow,
            ),
            onOpenPermissionChecker = {},
            onOpenServerPairing = {},
            onRefresh = {},
            onManualRun = {},
            onEditPost = {},
            onNavigateToStudio = {},
            onNavigateToBatch = {},
            onOpenAllLogs = {},
        )
    }
}
