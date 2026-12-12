package tv.prism.ui.playback

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import tv.prism.playback.PlaybackPhase
import tv.prism.ui.widgets.AuraBrand
import tv.prism.ui.widgets.LocalPrismColors

@Composable
internal fun PlayerTopChrome(
    isTv: Boolean,
    touchFirst: Boolean,
    showQuietBack: Boolean,
    innerWidth: Dp,
    ultraShort: Boolean = false,
    narrowChrome: Boolean,
    effPadX: Dp,
    effPadTop: Dp,
    topChromeInsets: Modifier,
    controlsAlpha: () -> Float,
    controlSemantics: Modifier,
    controlFocus: Modifier,
    chromeEnabled: Boolean,
    queueIndex: Int,
    queueSize: Int,
    hasMv: Boolean,
    mvResolving: Boolean,
    galleryStyle: String,
    mvFocus: FocusRequester,
    immersiveFocus: FocusRequester,
    galleryFocus: FocusRequester,
    railFocus: FocusRequester,
    rememberControl: (FocusRequester) -> Modifier,
    onBack: () -> Unit,
    onMv: () -> Unit,
    onOpenImmersion: () -> Unit,
    onOpenGallery: () -> Unit,
    onTopControl: (String) -> Unit,
    onHint: (String) -> Unit,
) {
    val c = LocalPrismColors.current
    val galleryHint = galleryStyleOf(galleryStyle).focusHint
    var galleryFocused by remember { mutableStateOf(false) }
    LaunchedEffect(galleryFocused, galleryHint) {
        if (galleryFocused) onHint(galleryHint)
    }
    val ultraNarrow = innerWidth < 460.dp
    val showQueueCount = queueSize > 0 && innerWidth >= (if (hasMv) 430.dp else 370.dp)
    val topActionSize = when {
        ultraNarrow || ultraShort -> 38.dp
        touchFirst -> 48.dp
        else -> 44.dp
    }
    val topActionGap = when {
        ultraNarrow -> 5.dp
        narrowChrome -> 6.dp
        else -> 10.dp
    }
    Row(
        Modifier.fillMaxWidth()
            .then(topChromeInsets)
            .padding(start = effPadX, end = effPadX, top = effPadTop, bottom = effPadTop)
            .graphicsLayer { alpha = controlsAlpha() }.then(controlSemantics),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val backHitSize = if (ultraNarrow || ultraShort) 38.dp else if (touchFirst) 48.dp else 44.dp
        if (isTv || showQuietBack) {
            Box(Modifier.size(backHitSize), contentAlignment = Alignment.Center) {
                if (showQuietBack) {
                    PlayerQuietBackButton(
                        onClick = onBack,
                        enabled = chromeEnabled,
                    )
                }
            }
            Spacer(Modifier.width(if (ultraNarrow) 4.dp else if (narrowChrome) 6.dp else 8.dp))
        }
        AuraBrand(compact = narrowChrome, iconOnly = ultraNarrow)
        if (!narrowChrome) {
            Spacer(Modifier.width(18.dp))
            Text("正在聆听", color = c.muted, fontSize = 12.sp)
        }
        if (showQueueCount) {
            Spacer(Modifier.width(if (narrowChrome) 8.dp else 10.dp))
            Text(
                "%02d / %d".format(queueIndex + 1, queueSize),
                color = c.muted.copy(alpha = .7f),
                fontSize = 11.sp,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
        }
        Spacer(Modifier.weight(1f))
        if (hasMv) {
            PlayerIcon("mv", if (mvResolving) "正在解析 MV" else "MV", onMv,
                Modifier.focusRequester(mvFocus).then(rememberControl(mvFocus)).then(controlFocus)
                    .focusProperties { left = FocusRequester.Cancel; down = railFocus; right = immersiveFocus },
                onFocused = { onTopControl("mv"); onHint("观看 MV") },
                text = if (ultraNarrow) null else if (mvResolving) "…" else "MV",
                size = topActionSize)
            Spacer(Modifier.width(topActionGap))
        }
        PlayerIcon("immersion", "沉浸", onOpenImmersion,
            Modifier.focusRequester(immersiveFocus).then(rememberControl(immersiveFocus)).then(controlFocus)
                .focusProperties {
                    down = railFocus
                    left = if (hasMv) mvFocus else FocusRequester.Cancel
                    right = galleryFocus
                },
            onFocused = { onTopControl("immersive"); onHint("沉浸播放 · 纯享居中歌词") },
            size = topActionSize)
        Spacer(Modifier.width(topActionGap))
        PlayerIcon("gallery", "画框", onOpenGallery,
            Modifier.focusRequester(galleryFocus).then(rememberControl(galleryFocus)).then(controlFocus)
                .onFocusChanged { galleryFocused = it.isFocused }
                .focusProperties { down = railFocus; left = immersiveFocus; right = FocusRequester.Cancel },
            onFocused = { onTopControl("gallery"); onHint(galleryHint) },
            size = topActionSize)
    }
}

@Composable
internal fun BoxScope.PlayerTransportDeck(
    songKey: String?,
    visualModeKey: Any,
    touchFirst: Boolean,
    touchUi: Boolean,
    innerWidth: Dp,
    ultraShort: Boolean = false,
    narrowChrome: Boolean,
    effPadX: Dp,
    effPadBottom: Dp,
    bottomChromeInsets: Modifier,
    controlsAlpha: () -> Float,
    controlSemantics: Modifier,
    controlFocus: Modifier,
    chromeEnabled: Boolean,
    supportsSeek: Boolean,
    streamSeekable: Boolean,
    duration: Long,
    position: () -> Long,
    transportClock: State<Long>,
    preview: MutableState<Long?>,
    seekKey: Key?,
    draggingRail: Boolean,
    onDraggingRailChange: (Boolean) -> Unit,
    progressFocused: Boolean,
    onProgressFocusedChange: (Boolean) -> Unit,
    onPlayFocusedChange: (Boolean) -> Unit,
    playing: Boolean,
    visible: Boolean,
    controlsVisible: Boolean,
    favorite: Boolean,
    phase: PlaybackPhase,
    playbackDetail: String,
    transportMessage: String,
    seekHint: String,
    hint: String,
    playAction: String,
    topControl: String,
    hasMv: Boolean,
    railFocus: FocusRequester,
    favFocus: FocusRequester,
    prevFocus: FocusRequester,
    playFocus: FocusRequester,
    nextFocus: FocusRequester,
    otherSourceFocus: FocusRequester,
    queueFocus: FocusRequester,
    dotsFocus: FocusRequester,
    mvFocus: FocusRequester,
    immersiveFocus: FocusRequester,
    galleryFocus: FocusRequester,
    rememberControl: (FocusRequester) -> Modifier,
    commitSeek: (Long) -> Unit,
    onInteraction: () -> Unit,
    onHint: (String) -> Unit,
    onPlay: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onFavorite: () -> Unit,
    onQueue: () -> Unit,
    onOtherSources: (() -> Unit)?,
    onOpenMoreMenu: () -> Unit,
) {
    val c = LocalPrismColors.current
    var favBtnFocused by remember { mutableStateOf(false) }
    var playBtnFocused by remember { mutableStateOf(false) }
    val currentDuration by rememberUpdatedState(duration)
    val currentChromeEnabled by rememberUpdatedState(chromeEnabled)
    val currentSupportsSeek by rememberUpdatedState(supportsSeek)
    val currentSeekKey by rememberUpdatedState(seekKey)
    val currentCommitSeek by rememberUpdatedState(commitSeek)
    val currentOnDraggingRailChange by rememberUpdatedState(onDraggingRailChange)
    val currentOnInteraction by rememberUpdatedState(onInteraction)
    LaunchedEffect(chromeEnabled, supportsSeek) {
        if ((!chromeEnabled || !supportsSeek) && draggingRail) {
            onDraggingRailChange(false)
            preview.value = null
        }
    }
    Column(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .graphicsLayer { alpha = controlsAlpha() }.then(controlSemantics)
            .then(bottomChromeInsets)
            .padding(start = effPadX, end = effPadX, bottom = effPadBottom),
    ) {
        val railHitHeight = if (ultraShort) 24.dp else if (touchFirst || touchUi) 36.dp else 28.dp
        Box(
            Modifier.fillMaxWidth().height(railHitHeight).focusRequester(railFocus).then(rememberControl(railFocus)).then(controlFocus)
                .then(if (chromeEnabled && supportsSeek) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                .onFocusChanged {
                    onProgressFocusedChange(it.isFocused)
                }
                .seekRailPointerInput(
                    key1 = songKey,
                    key2 = visualModeKey,
                    canScrub = { currentChromeEnabled && currentSupportsSeek && currentSeekKey == null },
                    durationMs = { currentDuration },
                    onPreview = { preview.value = it },
                    onDraggingChange = { currentOnDraggingRailChange(it) },
                    onInteraction = { currentOnInteraction() },
                    onCommitSeek = { currentCommitSeek(it) },
                )
                .focusProperties {
                    down = playFocus
                    up = when {
                        topControl == "mv" && hasMv -> mvFocus
                        topControl == "gallery" -> galleryFocus
                        else -> immersiveFocus
                    }
                }
                .semantics {
                    contentDescription = "播放进度"
                    if (duration > 0) stateDescription = "${formatPlayerClock(position().coerceAtLeast(0L))} / ${formatPlayerClock(duration)}"
                    onClick(label = playAction) { onPlay(); true }
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        if (duration > 0) (position().toFloat() / duration).coerceIn(0f, 1f) else 0f, 0f..1f,
                    )
                    setProgress { v ->
                        if (chromeEnabled && streamSeekable && duration > 0) { commitSeek((duration * v.coerceIn(0f, 1f)).toLong()); true } else false
                    }
                }
                .focusable(),
            contentAlignment = Alignment.Center,
        ) {
            ProgressRail(
                progress = { if (duration > 0) (transportClock.value.toFloat() / duration).coerceIn(0f, 1f) else 0f },
                focused = progressFocused,
                playing = playing && visible && controlsVisible,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            ClockText(transportClock, duration, forward = true)
            val inTouchMode = androidx.compose.ui.platform.LocalView.current.isInTouchMode ||
                (touchFirst && androidx.compose.ui.platform.LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Touch)
            val liveControlHint = when {
                playBtnFocused -> playAction
                favBtnFocused -> if (favorite) "取消收藏" else "收藏"
                else -> hint
            }
            val centerHint = transportMessage.ifBlank {
                when {
                    draggingRail || seekHint.isNotEmpty() -> seekHint
                    inTouchMode -> ""
                    !progressFocused -> liveControlHint
                    touchUi -> ""
                    supportsSeek -> "← → 调进度 · 确定$playAction"
                    else -> "确定$playAction"
                }
            }
            Text(
                centerHint,
                color = if (transportMessage.isNotBlank()) c.foreground else c.accent.copy(alpha = .72f),
                fontSize = 11.sp, letterSpacing = 1.1.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center, modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            )
            ClockText(transportClock, duration, forward = false)
        }
        if (phase == PlaybackPhase.Failed && playbackDetail.isNotBlank()) {
            Text(playbackDetail, color = c.muted, fontSize = 12.sp, textAlign = TextAlign.Center,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
        }
        val showFailedSourceAction = phase == PlaybackPhase.Failed && onOtherSources != null
        val availRowW = (innerWidth - effPadX * 2).coerceAtLeast(180.dp)
        val iconBtnSize = when {
            availRowW < 310.dp && showFailedSourceAction -> 33.dp
            availRowW < 340.dp || ultraShort -> 38.dp
            availRowW < 440.dp -> 40.dp
            narrowChrome -> 42.dp
            touchFirst -> 48.dp
            else -> 44.dp
        }
        val playBtnSize = when {
            availRowW < 310.dp && showFailedSourceAction -> 42.dp
            availRowW < 340.dp || ultraShort -> 46.dp
            availRowW < 440.dp -> 50.dp
            narrowChrome -> 52.dp
            else -> 58.dp
        }
        val clusterGap = when {
            availRowW < 340.dp -> 5.dp
            narrowChrome -> 8.dp
            else -> 14.dp
        }
        val utilGap = when {
            availRowW < 340.dp -> 4.dp
            narrowChrome -> 6.dp
            else -> 10.dp
        }
        val favButton = @Composable {
            PlayerIcon(
                if (favorite) "heartFilled" else "heart",
                if (favorite) "取消收藏" else "收藏",
                onFavorite,
                active = favorite,
                modifier = Modifier.focusRequester(favFocus).then(rememberControl(favFocus)).then(controlFocus)
                    .onFocusChanged { favBtnFocused = it.isFocused }
                    .focusProperties { right = prevFocus; up = railFocus },
                onFocused = { onHint(if (favorite) "取消收藏" else "收藏") },
                size = iconBtnSize,
            )
        }
        val transportCluster = @Composable { spacing: Dp ->
            Row(horizontalArrangement = Arrangement.spacedBy(spacing), verticalAlignment = Alignment.CenterVertically) {
                PlayerIcon("prev", "上一首", onPrevious,
                    modifier = Modifier.focusRequester(prevFocus).then(rememberControl(prevFocus)).then(controlFocus)
                        .focusProperties { left = favFocus; right = playFocus; up = railFocus },
                    onFocused = { onHint("上一首") },
                    size = iconBtnSize)
                PlayButton(playing, onPlay,
                    Modifier.focusRequester(playFocus).then(rememberControl(playFocus)).then(controlFocus)
                        .onFocusChanged {
                            playBtnFocused = it.isFocused
                            onPlayFocusedChange(it.isFocused)
                        }
                        .focusProperties { left = prevFocus; right = nextFocus; up = railFocus },
                    onFocused = { onHint(playAction) },
                    size = playBtnSize)
                PlayerIcon("next", "下一首", onNext,
                    modifier = Modifier.focusRequester(nextFocus).then(rememberControl(nextFocus)).then(controlFocus)
                        .focusProperties {
                            left = playFocus
                            right = if (showFailedSourceAction) otherSourceFocus else queueFocus
                            up = railFocus
                        },
                    onFocused = { onHint("下一首") },
                    size = iconBtnSize)
            }
        }
        val utilityCluster = @Composable { spacing: Dp ->
            Row(horizontalArrangement = Arrangement.spacedBy(spacing), verticalAlignment = Alignment.CenterVertically) {
                if (showFailedSourceAction) {
                    PlayerIcon("layers", "其他音源", { onInteraction(); onOtherSources?.invoke() },
                        modifier = Modifier.focusRequester(otherSourceFocus).then(rememberControl(otherSourceFocus)).then(controlFocus)
                            .focusProperties { left = nextFocus; right = queueFocus; up = railFocus },
                        onFocused = { onHint("其他音源 · 切换可播放来源") },
                        text = if (narrowChrome) null else "换源",
                        size = iconBtnSize)
                }
                PlayerIcon("list", "接下来播放", onQueue,
                    modifier = Modifier.focusRequester(queueFocus).then(rememberControl(queueFocus)).then(controlFocus)
                        .focusProperties {
                            left = if (showFailedSourceAction) otherSourceFocus else nextFocus
                            right = dotsFocus
                            up = railFocus
                        },
                    onFocused = { onHint("接下来播放 · 查看队列") },
                    size = iconBtnSize)
                MoreDots(
                    onClick = onOpenMoreMenu,
                    modifier = Modifier.focusRequester(dotsFocus).then(rememberControl(dotsFocus)).then(controlFocus)
                        .focusProperties { left = queueFocus; up = railFocus }
                        .onFocusChanged { if (it.isFocused) onHint("更多 · 歌手、专辑、音质与歌词") },
                    size = iconBtnSize,
                )
            }
        }
        val buttonRowTopPad = if (ultraShort) 4.dp else 8.dp
        if (narrowChrome) {
            Row(
                Modifier.fillMaxWidth().padding(top = buttonRowTopPad),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                favButton()
                transportCluster(clusterGap)
                utilityCluster(utilGap)
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(top = buttonRowTopPad), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    favButton()
                }
                transportCluster(clusterGap)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    utilityCluster(utilGap)
                }
            }
        }
    }
}
