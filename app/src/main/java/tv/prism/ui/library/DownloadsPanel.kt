package tv.prism.ui.library

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import tv.prism.download.DownloadManager
import tv.prism.download.DownloadState
import tv.prism.download.DownloadTask
import tv.prism.download.DownloadedTrack
import tv.prism.library.Song
import tv.prism.playback.audioQualityLabel
import tv.prism.ui.widgets.*
import java.util.Locale

/**
 * 我的音乐 -> 下载管理面板
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DownloadsPanel(
    downloads: DownloadManager,
    onPlayDownloaded: (List<Song>, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val snapshot by downloads.state.collectAsState()
    val c = LocalPrismColors.current
    val miniClearance = LocalMiniPlayerClearance.current
    var showQueue by remember { mutableStateOf(snapshot.queue.isNotEmpty()) }
    var pendingDelete by remember { mutableStateOf<DownloadedTrack?>(null) }

    val queueCount = snapshot.queue.size
    val doneCount = snapshot.completed.size
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val downloadQualityLabel = remember(ctx) {
        val prefs = ctx.getSharedPreferences("playback", android.content.Context.MODE_PRIVATE)
        audioQualityLabel(tv.prism.AppPreferences.safeString(prefs, "download_quality", "standard"))
    }

    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PrismPillChip(
                label = "进行中 ($queueCount)",
                selected = showQueue,
                onClick = { showQueue = true },
            )
            PrismPillChip(
                label = "已完成 ($doneCount)",
                selected = !showQueue,
                onClick = { showQueue = false },
            )
        }
        Text(
            text = "当前下载音质：$downloadQualityLabel · 保存至 Music/PrismAura · 可在「设置 → 播放与搜索 → 下载」修改",
            color = c.muted,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(bottom = 12.dp),
        )

        val bringSpec = rememberEdgeBringIntoViewSpec(12.dp)
        CompositionLocalProvider(
            LocalBringIntoViewSpec provides bringSpec,
            LocalFocusRevealInScroll provides true,
        ) {
            if (showQueue) {
                if (snapshot.queue.isEmpty()) {
                    DownloadsEmptyState("暂无下载任务", "在任意歌曲菜单中选择「下载歌曲」即可离线保存")
                } else {
                    val queueListState = rememberLazyListState()
                    LazyColumn(
                        state = queueListState,
                        modifier = Modifier.fillMaxSize().viewportScrollFade(queueListState),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = miniClearance + 24.dp),
                    ) {
                        items(snapshot.queue, key = { it.songKey }) { task ->
                            DownloadQueueRow(
                                task = task,
                                onTogglePause = {
                                    if (task.state.isActive || task.state == DownloadState.PENDING) {
                                        downloads.pause(task.songKey)
                                    } else {
                                        downloads.resume(task.songKey)
                                    }
                                },
                                onCancel = { downloads.cancel(task.songKey) },
                            )
                        }
                    }
                }
            } else {
                if (snapshot.completed.isEmpty()) {
                    DownloadsEmptyState("还没有已下载的歌曲", "下载完成的歌曲会优先走本地播放，节省流量")
                } else {
                    val songs = remember(snapshot.completed) { snapshot.completed.map { it.toSong() } }
                    val doneListState = rememberLazyListState()
                    LazyColumn(
                        state = doneListState,
                        modifier = Modifier.fillMaxSize().viewportScrollFade(doneListState),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = miniClearance + 24.dp),
                    ) {
                        items(snapshot.completed.size, key = { snapshot.completed[it].songKey }) { idx ->
                            val track = snapshot.completed[idx]
                            DownloadedTrackRow(
                                track = track,
                                onPlay = { onPlayDownloaded(songs, idx) },
                                onDelete = { pendingDelete = track },
                            )
                        }
                    }
                }
            }
        }
    }
    pendingDelete?.let { track ->
        PrismConfirmDialog(
            title = "删除已下载文件",
            message = "确定删除「${track.title}」的本地音频文件吗？删除后将无法离线播放。",
            confirmLabel = "删除",
            destructive = true,
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                downloads.deleteDownloaded(track.songKey)
            },
        )
    }
}

@Composable
private fun DownloadQueueRow(
    task: DownloadTask,
    onTogglePause: () -> Unit,
    onCancel: () -> Unit,
) {
    val c = LocalPrismColors.current
    val shape = RoundedCornerShape(12.dp)
    val stateLabel = when (task.state) {
        DownloadState.PENDING -> if (task.waitingWifi) "等待 Wi-Fi" else "排队中"
        DownloadState.RESOLVING -> "正在解析音源…"
        DownloadState.DOWNLOADING -> {
            val pct = task.progress?.let { "${(it * 100).toInt()}%" } ?: ""
            val bytes = formatBytes(task.downloadedBytes) +
                if (task.totalBytes > 0L) " / ${formatBytes(task.totalBytes)}" else ""
            listOf("下载中", pct, bytes).filter { it.isNotBlank() }.joinToString(" · ")
        }
        DownloadState.PAUSED -> "已暂停" + if (task.downloadedBytes > 0L) " · ${formatBytes(task.downloadedBytes)}" else ""
        DownloadState.FAILED -> task.errorMessage.ifBlank { task.failureReason?.label ?: "下载失败" }
    }
    val actionLabel = when (task.state) {
        DownloadState.FAILED -> "重试"
        DownloadState.PAUSED -> "继续"
        else -> "暂停"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.panel)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = task.title,
                color = c.foreground,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${task.artist} · $stateLabel",
                color = if (task.state == DownloadState.FAILED) c.danger else c.muted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val progress = task.progress
            if (task.state == DownloadState.DOWNLOADING && progress != null) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(c.foreground.copy(alpha = 0.12f)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(progress)
                            .fillMaxHeight()
                            .background(c.accent),
                    )
                }
            }
        }
        LibraryToolbarAction(label = actionLabel, onClick = onTogglePause)
        LibraryToolbarAction(label = "取消", onClick = onCancel, destructive = true)
    }
}

@Composable
private fun DownloadedTrackRow(
    track: DownloadedTrack,
    onPlay: () -> Unit,
    onDelete: () -> Unit,
) {
    val c = LocalPrismColors.current
    val shape = RoundedCornerShape(12.dp)
    val meta = listOf(
        track.artist,
        audioQualityLabel(track.quality),
        formatBytes(track.fileSize),
        track.extension.uppercase(Locale.ROOT),
    ).filter { it.isNotBlank() }.joinToString(" · ")

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.panel)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = track.title,
                color = c.foreground,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = meta,
                color = c.muted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        LibraryToolbarAction(label = "播放", onClick = onPlay, style = LibraryActionStyle.AccentSoft)
        LibraryToolbarAction(label = "删除", onClick = onDelete, destructive = true)
    }
}

@Composable
private fun DownloadsEmptyState(title: String, hint: String) {
    val c = LocalPrismColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Glyph("download", Modifier.size(32.dp), color = c.muted)
        Text(title, color = c.foreground, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Text(hint, color = c.muted, fontSize = 12.sp)
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.ROOT, "%.0f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.ROOT, "%.1f MB", mb)
}
