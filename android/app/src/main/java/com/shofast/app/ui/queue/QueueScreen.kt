package com.shofast.app.ui.queue

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.ShoppingBag
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.shofast.app.data.local.PairedDeviceSummary
import com.shofast.app.data.local.ProductEntity
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.ui.common.ShoFastFormatters
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens
import com.shofast.app.ui.theme.ShoFastTheme
import kotlinx.coroutines.delay
import java.io.File
import java.time.Instant

@Composable
fun QueueScreen(
    onOpenPermissionChecker: () -> Unit,
    onNavigateToStudioCreate: () -> Unit,
    onEditQueueItem: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: QueueViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var pendingDeleteItem by remember { mutableStateOf<QueueEntity?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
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

    LaunchedEffect(state.errorMessage) {
        val err = state.errorMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(err, duration = SnackbarDuration.Long)
        viewModel.clearError()
    }

    Box(modifier = modifier.fillMaxSize()) {
        QueueScreenContent(
            state = state,
            onRefresh = viewModel::refreshFromServer,
            onSelectDeviceFilter = viewModel::selectDeviceFilter,
            onSelectTab = viewModel::selectTab,
            onRunNow = { item -> viewModel.runNow(context, item) },
            onEditItem = onEditQueueItem,
            onRescheduleRandom = viewModel::rescheduleRandom,
            onRetryItem = viewModel::retryItem,
            onRequestDeleteItem = { pendingDeleteItem = it },
            onFabAddVideo = onNavigateToStudioCreate,
        )

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 72.dp),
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

    val toDelete = pendingDeleteItem
    if (toDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteItem = null },
            containerColor = ShoFastColors.SurfaceWhite,
            title = {
                Text(
                    text = "Hapus Video #${toDelete.sequenceNumber}?",
                    style = MaterialTheme.typography.titleMedium,
                    color = ShoFastColors.TextPrimary,
                )
            },
            text = {
                Text(
                    text = "Video '${toDelete.videoTitle}' akan dihapus dari antrean server & lokal beserta file staging MP4 jika ada.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ShoFastColors.TextSecondary,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDeleteItem = null
                        viewModel.deleteItem(context, toDelete.id)
                    },
                    shape = ShoFastShapeTokens.CtaButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShoFastColors.ShoFastRed,
                        contentColor = ShoFastColors.SurfaceWhite,
                    ),
                ) {
                    Text("Hapus")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteItem = null }) {
                    Text("Batal", color = ShoFastColors.TextSecondary)
                }
            },
        )
    }
}

@Composable
internal fun QueueScreenContent(
    state: QueueUiState,
    onRefresh: () -> Unit,
    onSelectDeviceFilter: (QueueDeviceFilter) -> Unit,
    onSelectTab: (QueueFilterTab) -> Unit,
    onRunNow: (QueueEntity) -> Unit,
    onEditItem: (String) -> Unit,
    onRescheduleRandom: (String) -> Unit,
    onRetryItem: (String) -> Unit,
    onRequestDeleteItem: (QueueEntity) -> Unit,
    onFabAddVideo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(ShoFastColors.BackgroundCream),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Header: Manajemen Antrean + Total N Video + Device Filter Chips (HP Ini / Semua HP)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Manajemen Antrean",
                            style = MaterialTheme.typography.headlineMedium,
                            color = ShoFastColors.TextPrimary,
                        )
                        Text(
                            text = "Total ${state.tabCounts.total} Video",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ShoFastColors.TextSecondary,
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QueueDeviceFilter.entries.forEach { filter ->
                            val selected = state.deviceFilter == filter
                            Surface(
                                shape = ShoFastShapeTokens.Pill,
                                color = if (selected) ShoFastColors.NavDarkPill else ShoFastColors.SurfaceWhite,
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) ShoFastColors.NavDarkPill else ShoFastColors.BorderSubtle,
                                ),
                                modifier = Modifier.clickable { onSelectDeviceFilter(filter) },
                            ) {
                                Text(
                                    text = filter.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) ShoFastColors.SurfaceWhite else ShoFastColors.TextPrimary,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                )
                            }
                        }

                        if (state.isPaired) {
                            IconButton(
                                onClick = onRefresh,
                                enabled = !state.isRefreshing,
                                modifier = Modifier.size(34.dp),
                            ) {
                                if (state.isRefreshing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = ShoFastColors.ShoFastRed,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = "Segarkan antrean",
                                        tint = ShoFastColors.TextSecondary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                if (!state.offlineNotice.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(ShoFastShapeTokens.Input)
                            .background(ShoFastColors.InputBackground)
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CloudOff,
                            contentDescription = null,
                            tint = ShoFastColors.TextSecondary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = state.offlineNotice,
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextSecondary,
                        )
                    }
                }

                // 4 Filter Tabs with Contrast Counters
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(QueueFilterTab.entries, key = { it.name }) { tab ->
                        val selected = state.selectedTab == tab
                        val count = state.tabCounts.countFor(tab)
                        QueueFilterTabPill(
                            tab = tab,
                            count = count,
                            selected = selected,
                            onClick = { onSelectTab(tab) },
                        )
                    }
                }
            }

            if (state.items.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = ShoFastShapeTokens.Card,
                        color = ShoFastColors.SurfaceWhite,
                        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                        shadowElevation = 2.dp,
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.VideoLibrary,
                                contentDescription = null,
                                tint = ShoFastColors.TextMuted,
                                modifier = Modifier.size(36.dp),
                            )
                            Text(
                                text = "Belum ada video di tab ${state.selectedTab.label}",
                                style = MaterialTheme.typography.titleSmall,
                                color = ShoFastColors.TextPrimary,
                            )
                            Text(
                                text = "Tekan tombol '+ Tambah Video' di kanan bawah untuk membuat postingan baru di Studio.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = ShoFastColors.TextSecondary,
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(
                        start = 20.dp,
                        end = 20.dp,
                        top = 4.dp,
                        bottom = 88.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(state.items, key = { it.item.id }) { itemWithProducts ->
                        val targetDeviceLabel = state.deviceMap[itemWithProducts.item.targetDeviceId]
                            ?.shortBadgeLabel
                            ?: itemWithProducts.item.targetDeviceId.take(6)
                        QueueVideoCard(
                            itemWithProducts = itemWithProducts,
                            targetDeviceBadge = targetDeviceLabel,
                            isCurrentDeviceItem = itemWithProducts.item.targetDeviceId == state.currentDeviceId,
                            isBusy = state.busyItemId == itemWithProducts.item.id,
                            serverBaseUrl = state.serverBaseUrl,
                            nowInstant = state.nowInstant,
                            onRunNow = { onRunNow(itemWithProducts.item) },
                            onEdit = { onEditItem(itemWithProducts.item.id) },
                            onRescheduleRandom = { onRescheduleRandom(itemWithProducts.item.id) },
                            onRetry = { onRetryItem(itemWithProducts.item.id) },
                            onDelete = { onRequestDeleteItem(itemWithProducts.item) },
                        )
                    }
                }
            }
        }

        // Red Extended FAB "+ Tambah Video" -> directly navigates to Content Studio (per /grill-me)
        ExtendedFloatingActionButton(
            onClick = onFabAddVideo,
            containerColor = ShoFastColors.ShoFastRed,
            contentColor = ShoFastColors.SurfaceWhite,
            shape = ShoFastShapeTokens.Pill,
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            },
            text = {
                Text(
                    text = "Tambah Video",
                    style = MaterialTheme.typography.labelLarge,
                )
            },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 20.dp, bottom = 12.dp),
        )
    }
}

@Composable
private fun QueueFilterTabPill(
    tab: QueueFilterTab,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bgColor = when {
        selected && tab == QueueFilterTab.COMPLETED -> ShoFastColors.StatusGreen
        selected -> ShoFastColors.ShoFastRed
        tab == QueueFilterTab.COMPLETED && count > 0 -> ShoFastColors.StatusGreenBg
        else -> ShoFastColors.SurfaceWhite
    }
    val textColor = when {
        selected -> ShoFastColors.SurfaceWhite
        tab == QueueFilterTab.COMPLETED && count > 0 -> ShoFastColors.StatusGreen
        else -> ShoFastColors.TextPrimary
    }
    val badgeBg = if (selected) {
        ShoFastColors.SurfaceWhite.copy(alpha = 0.22f)
    } else if (tab == QueueFilterTab.COMPLETED && count > 0) {
        ShoFastColors.StatusGreen.copy(alpha = 0.14f)
    } else {
        ShoFastColors.InputBackground
    }

    Surface(
        shape = ShoFastShapeTokens.Pill,
        color = bgColor,
        border = BorderStroke(
            1.dp,
            if (selected) bgColor else ShoFastColors.BorderSubtle,
        ),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = tab.label,
                style = MaterialTheme.typography.labelMedium,
                color = textColor,
            )
            Box(
                modifier = Modifier
                    .clip(ShoFastShapeTokens.Pill)
                    .background(badgeBg)
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            ) {
                Text(
                    text = count.toString(),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = textColor,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QueueVideoCard(
    itemWithProducts: QueueItemWithProducts,
    targetDeviceBadge: String,
    isCurrentDeviceItem: Boolean,
    isBusy: Boolean,
    serverBaseUrl: String?,
    nowInstant: Instant,
    onRunNow: () -> Unit,
    onEdit: () -> Unit,
    onRescheduleRandom: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val item = itemWithProducts.item
    val productCount = itemWithProducts.products.size
    var menuExpanded by remember { mutableStateOf(false) }

    val localThumbFile = item.localThumbnailPath?.takeIf { it.isNotBlank() }?.let { File(it) }
    val resolvedRemoteThumb = ShoFastFormatters.resolveMediaUrl(item.thumbnailUrl, serverBaseUrl)
    val thumbModel: Any? = when {
        localThumbFile != null && localThumbFile.exists() -> localThumbFile
        else -> resolvedRemoteThumb
    }
    val thumbCacheKey = remember(item.thumbnailTaskId, item.backendTaskId, resolvedRemoteThumb) {
        ShoFastFormatters.thumbnailCacheKey(item.thumbnailTaskId ?: item.backendTaskId, resolvedRemoteThumb)
    }

    val statusStyle = queueStatusPillStyle(item.status, item.retryCount)
    val canRunNow = item.status in setOf("scheduled", "downloading", "ready") && isCurrentDeviceItem
    val canEdit = item.status !in setOf("completed", "processing")
    val canReschedule = item.status != "completed"
    val canRetry = item.status in setOf("failed", "cancelled")

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShoFastShapeTokens.Card,
        color = ShoFastColors.SurfaceWhite,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        shadowElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            // Local/cached thumbnail 84.dp x 104.dp rounded 14.dp (Figma Antrean Page.svg)
            Box(
                modifier = Modifier
                    .size(width = 84.dp, height = 104.dp)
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

                // Top-left play badge
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(ShoFastColors.NavDarkPill.copy(alpha = 0.72f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = ShoFastColors.SurfaceWhite,
                        modifier = Modifier.size(14.dp),
                    )
                }

                // Bottom-right dark duration pill
                if (item.videoDurationSec > 0) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(ShoFastColors.NavDarkPill.copy(alpha = 0.8f))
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = item.videoTitle,
                        style = MaterialTheme.typography.titleSmall,
                        color = ShoFastColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )

                    Box {
                        if (isBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .padding(6.dp)
                                    .size(16.dp),
                                strokeWidth = 2.dp,
                                color = ShoFastColors.ShoFastRed,
                            )
                        } else {
                            IconButton(
                                onClick = { menuExpanded = true },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.MoreVert,
                                    contentDescription = "Aksi antrean",
                                    tint = ShoFastColors.TextSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            containerColor = ShoFastColors.SurfaceWhite,
                        ) {
                            if (canRunNow) {
                                DropdownMenuItem(
                                    text = { Text("Jalankan Sekarang") },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = ShoFastColors.NavDarkPill)
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        onRunNow()
                                    },
                                )
                            }
                            if (canEdit) {
                                DropdownMenuItem(
                                    text = { Text("Edit di Studio") },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.Edit, contentDescription = null, tint = ShoFastColors.TextPrimary)
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        onEdit()
                                    },
                                )
                            }
                            if (canReschedule) {
                                DropdownMenuItem(
                                    text = { Text("Jadwalkan Ulang Acak") },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.Shuffle, contentDescription = null, tint = ShoFastColors.TextPrimary)
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        onRescheduleRandom()
                                    },
                                )
                            }
                            if (canRetry) {
                                DropdownMenuItem(
                                    text = { Text("Coba Ulang (Retry)") },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.Replay, contentDescription = null, tint = ShoFastColors.StatusGreen)
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        onRetry()
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Hapus dari Antrean", color = ShoFastColors.ShoFastRed) },
                                leadingIcon = {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = ShoFastColors.ShoFastRed)
                                },
                                onClick = {
                                    menuExpanded = false
                                    onDelete()
                                },
                            )
                        }
                    }
                }

                // WIB Schedule Time + Video #N
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Schedule,
                        contentDescription = null,
                        tint = ShoFastColors.TextSecondary,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "${ShoFastFormatters.formatQueueScheduleWib(item.scheduledAt, nowInstant)} • ${
                            ShoFastFormatters.formatVideoSequenceLabel(item.sequenceNumber)
                        }",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Optional redacted error reason on failed items with 1-tap copy
                if (item.status == "failed" && !item.errorMessage.isNullOrBlank()) {
                    val clipboardManager = LocalClipboardManager.current
                    var errorCopied by remember(item.id, item.errorMessage) { mutableStateOf(false) }
                    val safeErr = remember(item.errorMessage) { LogRedactor.redact(item.errorMessage) }

                    LaunchedEffect(errorCopied) {
                        if (errorCopied) {
                            delay(2_000L)
                            errorCopied = false
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = safeErr,
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.ShoFastRedBatchAccent,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Surface(
                            shape = ShoFastShapeTokens.Pill,
                            color = if (errorCopied) ShoFastColors.StatusGreenBg else ShoFastColors.ShoFastRedSoft,
                            modifier = Modifier.clickable {
                                clipboardManager.setText(
                                    AnnotatedString(formatQueueErrorForClipboard(item)),
                                )
                                errorCopied = true
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (errorCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    contentDescription = "Salin pesan error",
                                    tint = if (errorCopied) ShoFastColors.StatusGreen else ShoFastColors.ShoFastRed,
                                    modifier = Modifier.size(11.dp),
                                )
                                Text(
                                    text = if (errorCopied) "Tersalin" else "Salin",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                    color = if (errorCopied) ShoFastColors.StatusGreen else ShoFastColors.ShoFastRed,
                                )
                            }
                        }
                    }
                }

                // Badges Row: Status Pill + Target HP Badge + Product Count Pill
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(ShoFastShapeTokens.Pill)
                            .background(statusStyle.bgColor)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = statusStyle.label,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = statusStyle.textColor,
                        )
                    }

                    Row(
                        modifier = Modifier
                            .clip(ShoFastShapeTokens.Pill)
                            .background(ShoFastColors.InputBackground)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Smartphone,
                            contentDescription = null,
                            tint = ShoFastColors.TextSecondary,
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            text = targetDeviceBadge,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = ShoFastColors.TextPrimary,
                        )
                    }

                    Row(
                        modifier = Modifier
                            .clip(ShoFastShapeTokens.Pill)
                            .background(ShoFastColors.ShoFastRedSoft)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ShoppingBag,
                            contentDescription = null,
                            tint = ShoFastColors.ShoFastRed,
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            text = "$productCount Produk",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = ShoFastColors.ShoFastRed,
                        )
                    }
                }
            }
        }
    }
}

private data class QueueStatusStyle(
    val label: String,
    val textColor: Color,
    val bgColor: Color,
)

private fun queueStatusPillStyle(status: String, retryCount: Int): QueueStatusStyle = when (status) {
    "ready" -> QueueStatusStyle(
        label = "• Siap Tayang",
        textColor = ShoFastColors.StatusGreen,
        bgColor = ShoFastColors.StatusGreenBg,
    )

    "downloading" -> QueueStatusStyle(
        label = "• Mengunduh",
        textColor = ShoFastColors.ShoFastRed,
        bgColor = ShoFastColors.ShoFastRedSoft,
    )

    "scheduled" -> QueueStatusStyle(
        label = if (retryCount > 0) "• Menunggu Retry ($retryCount/2)" else "• Terjadwal",
        textColor = ShoFastColors.TextSecondary,
        bgColor = ShoFastColors.InputBackground,
    )

    "processing" -> QueueStatusStyle(
        label = "• Sedang Diproses",
        textColor = ShoFastColors.ShoFastRed,
        bgColor = ShoFastColors.ShoFastRedSoft,
    )

    "completed" -> QueueStatusStyle(
        label = "• Berhasil",
        textColor = ShoFastColors.StatusGreen,
        bgColor = ShoFastColors.StatusGreenBg,
    )

    "failed" -> QueueStatusStyle(
        label = "• Gagal",
        textColor = ShoFastColors.ShoFastRedBatchAccent,
        bgColor = ShoFastColors.ShoFastRedSoft,
    )

    "cancelled" -> QueueStatusStyle(
        label = "• Dibatalkan",
        textColor = ShoFastColors.TextSecondary,
        bgColor = ShoFastColors.InputBackground,
    )

    else -> QueueStatusStyle(
        label = "• $status",
        textColor = ShoFastColors.TextSecondary,
        bgColor = ShoFastColors.InputBackground,
    )
}

@Preview(showBackground = true)
@Composable
private fun QueueScreenPreview() {
    val now = Instant.parse("2026-12-05T05:00:00Z")
    val sample = QueueItemWithProducts(
        item = QueueEntity(
            id = "q-1",
            sequenceNumber = 8L,
            ownerId = "o1",
            targetDeviceId = "dev-a53",
            tiktokUrl = "https://vt.tiktok.com/abc",
            videoTitle = "Kipas Angin Leher Portable Super Dingin",
            videoDurationSec = 45,
            scheduledAt = "2026-12-05T13:00:00.000000Z",
            status = "ready",
            createdAt = "2026-12-05T08:00:00.000000Z",
            updatedAt = "2026-12-05T08:00:00.000000Z",
        ),
        products = listOf(
            ProductEntity(
                id = "p-1",
                queueItemId = "q-1",
                shopeeUrl = "https://s.shopee.co.id/1",
                productName = "Kipas Leher Mini",
                sortOrder = 1,
                createdAt = "2026-12-05T08:00:00.000000Z",
            ),
            ProductEntity(
                id = "p-2",
                queueItemId = "q-1",
                shopeeUrl = "https://s.shopee.co.id/2",
                productName = "Powerbank 10000mAh",
                sortOrder = 2,
                createdAt = "2026-12-05T08:00:00.000000Z",
            ),
        ),
    )
    ShoFastTheme {
        QueueScreenContent(
            state = QueueUiState(
                isPaired = true,
                currentDeviceId = "dev-a53",
                items = listOf(sample),
                tabCounts = QueueTabCounts(scheduled = 1, processing = 0, completed = 2, failed = 1),
                deviceMap = mapOf(
                    "dev-a53" to PairedDeviceSummary("dev-a53", "Samsung A53", "Akun 1"),
                ),
                nowInstant = now,
            ),
            onRefresh = {},
            onSelectDeviceFilter = {},
            onSelectTab = {},
            onRunNow = {},
            onEditItem = {},
            onRescheduleRandom = {},
            onRetryItem = {},
            onRequestDeleteItem = {},
            onFabAddVideo = {},
        )
    }
}

internal fun formatQueueErrorForClipboard(item: QueueEntity): String = buildString {
    append("[Error] ")
    append(ShoFastFormatters.formatVideoSequenceLabel(item.sequenceNumber))
    append(" — ")
    append(item.videoTitle.trim())
    append('\n')
    append(LogRedactor.redact(item.errorMessage.orEmpty()))
}
