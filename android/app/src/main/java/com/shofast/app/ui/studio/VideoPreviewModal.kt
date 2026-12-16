package com.shofast.app.ui.studio

import android.net.Uri
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.shofast.app.ui.common.ClientUrlValidator
import com.shofast.app.ui.common.ShoFastFormatters
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens
import java.io.File

/**
 * Full-screen preview dialog backed by Media3 ExoPlayer.
 *
 * Security & lifecycle guarantees:
 * - Streams only authorized signed backend download URLs or app-local staging MP4s.
 * - Falls back cleanly to the local/cached thumbnail if playback fails or URL is unauthorized.
 * - Always releases ExoPlayer on `DisposableEffect.onDispose` and pauses on `ON_STOP`.
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoPreviewModal(
    video: FetchedTikTokVideo,
    serverBaseUrl: String?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val resolvedDownloadUrl = remember(video.downloadUrl, serverBaseUrl) {
        ShoFastFormatters.resolveMediaUrl(video.downloadUrl, serverBaseUrl)
    }
    val resolvedThumbUrl = remember(video.thumbnailUrl, serverBaseUrl) {
        ShoFastFormatters.resolveMediaUrl(video.thumbnailUrl, serverBaseUrl)
    }
    val localVideoFile = remember(video.localFilePath) {
        video.localFilePath?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }
    }
    val localThumbFile = remember(video.localThumbnailPath) {
        video.localThumbnailPath?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }
    }

    val authorizedMediaUri: Uri? = remember(localVideoFile, resolvedDownloadUrl, serverBaseUrl) {
        when {
            localVideoFile != null -> Uri.fromFile(localVideoFile)
            ClientUrlValidator.isAuthorizedSignedVideoUrl(resolvedDownloadUrl, serverBaseUrl) -> {
                Uri.parse(resolvedDownloadUrl)
            }

            else -> null
        }
    }

    var playbackFailed by remember(authorizedMediaUri) { mutableStateOf(authorizedMediaUri == null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            shape = ShoFastShapeTokens.Card,
            color = ShoFastColors.NavDarkPill,
            border = BorderStroke(1.dp, ShoFastColors.SurfaceWhite.copy(alpha = 0.12f)),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Pratinjau Clean HD",
                            style = MaterialTheme.typography.titleSmall,
                            color = ShoFastColors.SurfaceWhite,
                        )
                        Text(
                            text = video.title,
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Tutup pratinjau",
                            tint = ShoFastColors.SurfaceWhite,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(9f / 14f)
                        .clip(ShoFastShapeTokens.Input)
                        .background(ShoFastColors.TextPrimaryBatch),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!playbackFailed && authorizedMediaUri != null) {
                        val exoPlayer = remember(authorizedMediaUri) {
                            ExoPlayer.Builder(context).build().apply {
                                setMediaItem(MediaItem.fromUri(authorizedMediaUri))
                                repeatMode = Player.REPEAT_MODE_ONE
                                playWhenReady = true
                                prepare()
                            }
                        }

                        LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
                            exoPlayer.pause()
                        }

                        DisposableEffect(exoPlayer) {
                            val listener = object : Player.Listener {
                                override fun onPlayerError(error: PlaybackException) {
                                    playbackFailed = true
                                }
                            }
                            exoPlayer.addListener(listener)
                            onDispose {
                                exoPlayer.removeListener(listener)
                                exoPlayer.release()
                            }
                        }

                        AndroidView(
                            factory = { ctx ->
                                PlayerView(ctx).apply {
                                    player = exoPlayer
                                    useController = true
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                    )
                                }
                            },
                            update = { view ->
                                if (view.player != exoPlayer) {
                                    view.player = exoPlayer
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        val fallbackThumb: Any? = localThumbFile ?: resolvedThumbUrl
                        val thumbCacheKey = remember(video.taskId, resolvedThumbUrl) {
                            ShoFastFormatters.thumbnailCacheKey(video.taskId, resolvedThumbUrl)
                        }
                        if (fallbackThumb != null) {
                            AsyncImage(
                                model = ImageRequest.Builder(context)
                                    .data(fallbackThumb)
                                    .apply {
                                        if (thumbCacheKey != null && fallbackThumb is String) {
                                            diskCacheKey(thumbCacheKey)
                                            memoryCacheKey(thumbCacheKey)
                                        }
                                    }
                                    .diskCachePolicy(CachePolicy.ENABLED)
                                    .memoryCachePolicy(CachePolicy.ENABLED)
                                    .build(),
                                contentDescription = video.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Surface(
                            shape = ShoFastShapeTokens.Input,
                            color = ShoFastColors.NavDarkPill.copy(alpha = 0.86f),
                            modifier = Modifier.padding(16.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = ShoFastColors.ShoFastRedSoft,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "Stream video belum tersedia (menampilkan thumbnail lokal).",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ShoFastColors.SurfaceWhite,
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = buildString {
                            if (video.author.isNotBlank()) {
                                append(if (video.author.startsWith("@")) video.author else "@${video.author}")
                                append(" • ")
                            }
                            append(video.resolution.ifBlank { "MP4 HD" })
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextMuted,
                    )
                    Text(
                        text = "${ShoFastFormatters.formatDuration(video.durationSec)} • ${
                            ShoFastFormatters.formatFileSizeMb(video.sizeBytes)
                        }",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.ShoFastRedSoft,
                    )
                }
            }
        }
    }
}
