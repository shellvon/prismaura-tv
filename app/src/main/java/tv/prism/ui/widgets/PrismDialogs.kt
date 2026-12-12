package tv.prism.ui.widgets

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import tv.prism.PartyRequestNotice
import tv.prism.ui.LocalDeviceProfile
import tv.prism.ui.requestKeyboardModeIfRemote

/** Bottom scroll clearance dynamically raised when the floating MiniPlayer is visible. */
internal val LocalMiniPlayerClearance = compositionLocalOf { 18.dp }

/** Horizontal inset shared by the page shell and playback controls. */
val PrismPagePadding = 32.dp

@Composable internal fun PrismNav(
    label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier,
    focused: Boolean, previewed: Boolean = selected, showIndicator: Boolean = true,
) {
    val c = LocalPrismColors.current
    val idle = c.muted
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Column(modifier.widthIn(min = 64.dp)
        .hoverable(interaction)
        .auraFocus(RoundedCornerShape(50), 1f)
        .clip(RoundedCornerShape(50))
        .tvClickable(onClick = onClick, focusOnClick = false)
        .semantics { this.selected = selected }
        .padding(horizontal = 18.dp, vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val innerModifier = if (showIndicator) Modifier.width(IntrinsicSize.Max) else Modifier
        Column(innerModifier, horizontalAlignment = Alignment.CenterHorizontally) {
            Box(contentAlignment = Alignment.Center) {
                Text(label, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, modifier = Modifier.alpha(0f).clearAndSetSemantics { })
                Text(label, color = if (selected || focused || hovered) c.foreground else idle, fontSize = 16.sp, fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal, maxLines = 1)
            }
            Spacer(Modifier.height(5.dp))
            if (showIndicator) {
                Box(Modifier.fillMaxWidth().height(2.dp).background(if (previewed) c.accent else Color.Transparent, CircleShape))
            } else {
                Spacer(Modifier.height(2.dp))
            }
        }
    }
}

private const val ORBIT_FPS = 24L

@Composable internal fun AuraOrbit(modifier: Modifier = Modifier, active: Boolean = true) {
    val c = LocalPrismColors.current
    val motion = LocalAuraMotion.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(active, motion, lifecycle) {
        if (active && motion) {
            val stepNanos = 1_000_000_000L / ORBIT_FPS
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var last = withFrameNanos { it }
                while (true) withFrameNanos { now ->
                    if (now - last >= stepNanos) {
                        phase.floatValue = (phase.floatValue + (now - last) / 1_000_000_000f * 4f) % 360f
                        last = now
                    }
                }
            }
        }
    }
    Box(modifier) {
        Spacer(Modifier.fillMaxSize().drawWithCache {
            val r = size.minDimension * .49f
            val mid = Offset(size.width * .5f, size.height * .5f)
            val halo = Brush.radialGradient(
                listOf(Color.Transparent, c.glow.copy(alpha = .18f), Color.Transparent),
                center = mid,
                radius = r,
            )
            onDrawBehind { drawCircle(halo, radius = r) }
        })
        Spacer(Modifier.fillMaxSize().graphicsLayer {
            rotationZ = phase.floatValue
        }.drawWithCache {
            val r = size.minDimension * .49f
            val mid = Offset(size.width * .5f, size.height * .5f)
            val light = Brush.sweepGradient(
                listOf(c.accent.copy(alpha = .02f), c.accent.copy(alpha = .65f), c.glow.copy(alpha = .12f), Color.Transparent, c.accent.copy(alpha = .02f)),
                mid,
            )
            val mainStroke = Stroke(1.dp.toPx())
            val outerStroke = Stroke(.5.dp.toPx())
            val outerColor = c.accent.copy(alpha = .08f)
            onDrawBehind {
                drawCircle(light, radius = r * .87f, style = mainStroke)
                drawCircle(outerColor, radius = r * .96f, style = outerStroke)
            }
        })
    }
}

@Composable
internal fun rememberSkeletonPulse(active: Boolean): State<Float> {
    val tier = LocalAuraVisualTier.current
    val motion = LocalAuraMotion.current
    val marqueeSuspended = LocalMarqueeSuspended.current
    if (!active || !motion || tier == AuraVisualTier.Lite) {
        return remember { mutableFloatStateOf(.075f) }
    }
    val transition = rememberInfiniteTransition(label = "skeleton breath")
    val animated = transition.animateFloat(
        initialValue = .055f,
        targetValue = .115f,
        animationSpec = infiniteRepeatable(
            tween(2200, easing = FastOutSlowInEasing),
            RepeatMode.Reverse,
        ),
        label = "skeleton alpha",
    )
    return remember(animated, marqueeSuspended) {
        derivedStateOf { if (marqueeSuspended()) .075f else animated.value }
    }
}

@Composable
internal fun PartyRequestOverlay(
    notice: () -> PartyRequestNotice?,
    hidden: () -> Boolean,
    endPadding: Dp = 32.dp,
    bottomPadding: Dp = 92.dp,
) {
    val c = LocalPrismColors.current
    val motion = LocalAuraMotion.current
    val current = notice()
    var shown by remember { mutableStateOf<PartyRequestNotice?>(null) }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(current?.token) {
        if (current == null) {
            visible = false
            return@LaunchedEffect
        }
        shown = current
        visible = true
        delay(4500)
        visible = false
    }
    val item = shown
    Box(Modifier.fillMaxSize()) {
        androidx.compose.animation.AnimatedVisibility(
            visible = visible && item != null && !hidden(),
            enter = androidx.compose.animation.fadeIn(tween(if (motion) 220 else 0)),
            exit = androidx.compose.animation.fadeOut(tween(if (motion) 320 else 0)),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .prismSafeDrawingPadding(WindowInsetsSides.End + WindowInsetsSides.Bottom)
                .padding(end = endPadding, bottom = bottomPadding),
        ) {
            if (item != null) {
                val badge = when {
                    item.guest.isNotBlank() && item.next -> "${item.guest} 插播下一首"
                    item.guest.isNotBlank() -> "${item.guest} 点歌"
                    item.next -> "插播下一首"
                    else -> "新点歌"
                }
                val meta = item.artist.takeIf { it.isNotBlank() && it != "未知歌手" }.orEmpty()
                Row(
                    Modifier.widthIn(min = 200.dp, max = 420.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.panel.copy(alpha = .94f))
                        .border(1.dp, c.accent.copy(alpha = .38f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
                ) {
                    Box(
                        Modifier.size(30.dp).clip(CircleShape).background(c.accent.copy(alpha = .14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph("party", Modifier.size(16.dp), c.accent)
                    }
                    Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(badge, color = c.accent, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (meta.isNotEmpty()) "${item.title} · $meta" else item.title,
                            color = c.foreground,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun BoxScope.StatusOverlay(
    status: () -> String,
    keepVisible: () -> Boolean,
    token: () -> Int = { 0 },
    suppressed: () -> Boolean = { false },
    endPadding: Dp = 32.dp,
    bottomPadding: Dp = 26.dp,
) {
    val c = LocalPrismColors.current
    val motion = LocalAuraMotion.current
    val notice = status().takeUnless {
        it.startsWith("正在播放") || it.startsWith("正在解析") ||
            it.startsWith("已暂停") || it.startsWith("上次听到") || it == "播放完毕"
    }.orEmpty()
    val noticeToken = token()
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(notice, noticeToken) {
        visible = notice.isNotBlank()
        if (visible) {
            delay(4500)
            visible = false
        }
    }
    val isError = notice.contains("失败") || notice.contains("不可用") || notice.contains("无法") || notice.contains("错误")
    androidx.compose.animation.AnimatedVisibility(
        visible = notice.isNotBlank() && !suppressed() && (visible || keepVisible()),
        enter = androidx.compose.animation.fadeIn(tween(if (motion) 160 else 0)),
        exit = androidx.compose.animation.fadeOut(tween(if (motion) 220 else 0)),
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .prismSafeDrawingPadding(WindowInsetsSides.Bottom + WindowInsetsSides.End)
            .padding(bottom = bottomPadding, end = endPadding),
    ) {
        Row(
            Modifier.widthIn(max = 520.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(c.panel.copy(alpha = .95f))
                .border(1.dp, if (isError) c.danger.copy(alpha = .45f) else c.line, RoundedCornerShape(10.dp))
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(if (isError) c.danger else c.accent))
            Text(notice, color = c.foreground, fontSize = 12.sp, maxLines = 2)
        }
    }
}

@Composable
internal fun PrismSkeletonLine(label: String, modifier: Modifier = Modifier) {
    val c = LocalPrismColors.current
    val pulse = rememberSkeletonPulse(active = true)
    val description = if (label.isEmpty()) Modifier else Modifier.semantics { contentDescription = label }
    Box(modifier.then(description).clip(RoundedCornerShape(7.dp)).drawBehind {
        drawRect(c.foreground.copy(alpha = pulse.value))
    })
}

@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun PrismConfirmDialog(
    title: String, message: String, confirmLabel: String,
    onDismiss: () -> Unit, onConfirm: () -> Unit,
    confirmIcon: String? = null,
    destructive: Boolean = false,
) {
    val c = LocalPrismColors.current
    val cancelFocus = remember { FocusRequester() }
    val shape = RoundedCornerShape(20.dp)
    PrismDialog(onDismissRequest = onDismiss) {
        ApplyPrismDialogWindow()
        val reveal by rememberPrismDialogReveal()
        val deviceProfile = LocalDeviceProfile.current
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        val inputMode = LocalInputModeManager.current
        LaunchedEffect(windowFocused) {
            if (!windowFocused) return@LaunchedEffect
            for (attempt in 0 until 4) {
                withFrameNanos { }
                inputMode.requestKeyboardModeIfRemote(deviceProfile)
                if (deviceProfile.touchFirst && inputMode.inputMode == InputMode.Touch) return@LaunchedEffect
                if (runCatching { cancelFocus.requestFocus() }.getOrDefault(false)) break
            }
        }
        Column(
            Modifier.padding(horizontal = 16.dp).widthIn(max = 420.dp).fillMaxWidth().prismDialogMotion(reveal)
                .prismOpticalSurface(shape, c, isDialog = true)
                .focusProperties {
                    onEnter = { cancelFocus.requestFocus() }
                }
                .focusGroup()
                .padding(24.dp),
        ) {
            Text(title, color = c.foreground, fontSize = 20.sp, fontWeight = FontWeight.Medium)
            Text(message, color = c.muted, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 8.dp))
            Row(Modifier.fillMaxWidth().padding(top = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                PrismAction("取消", onDismiss, Modifier.widthIn(min = 96.dp).focusRequester(cancelFocus))
                PrismAction(confirmLabel, onConfirm, Modifier.widthIn(min = 96.dp), primary = true, icon = confirmIcon, destructive = destructive)
            }
        }
    }
}

/* subtitle 为空时整行不画：只有一个动作的菜单，标题下面再补一句说明只会把弹窗撑高。 */
@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
fun PrismContentDialog(
    title: String, subtitle: String, onDismiss: () -> Unit, initialFocus: FocusRequester? = null,
    width: Dp = 520.dp, closeFocus: FocusRequester? = null, content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalPrismColors.current
    val shape = RoundedCornerShape(20.dp)
    PrismDialog(onDismissRequest = onDismiss) {
        ApplyPrismDialogWindow()
        val reveal by rememberPrismDialogReveal()
        val deviceProfile = LocalDeviceProfile.current
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        val inputMode = LocalInputModeManager.current
        var didInitialFocus by remember(initialFocus) { mutableStateOf(false) }
        var dialogHasFocus by remember { mutableStateOf(false) }
        LaunchedEffect(initialFocus, windowFocused) {
            if (windowFocused && initialFocus != null) {
                inputMode.requestKeyboardModeIfRemote(deviceProfile)
                if (deviceProfile.touchFirst && inputMode.inputMode == InputMode.Touch) return@LaunchedEffect
                if (!didInitialFocus) {
                    didInitialFocus = true
                    withFrameNanos { }
                    initialFocus.requestAfterScroll { }
                } else {
                    repeat(2) { withFrameNanos { } }
                    if (!dialogHasFocus) initialFocus.requestAfterScroll { }
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val shortDialog = maxHeight < 420.dp
            val dialogPad = if (shortDialog) 18.dp else 26.dp
            val dialogScroll = rememberScrollState()
            val revealSpec = rememberEdgeBringIntoViewSpec(12.dp)
            CompositionLocalProvider(
                LocalBringIntoViewSpec provides revealSpec,
                LocalFocusRevealInScroll provides true,
            ) {
                Column(
                    Modifier.padding(horizontal = 16.dp)
                        .widthIn(max = width)
                        .fillMaxWidth()
                        .heightIn(max = (maxHeight - 16.dp).coerceAtLeast(112.dp))
                        .onFocusChanged { dialogHasFocus = it.hasFocus }
                        .prismDialogMotion(reveal)
                        .prismOpticalSurface(shape, c, isDialog = true)
                        .viewportScrollFade(dialogScroll)
                        .verticalScroll(dialogScroll)
                        .padding(dialogPad),
                    verticalArrangement = Arrangement.spacedBy(if (shortDialog) 10.dp else 14.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(title, color = c.foreground, fontSize = 20.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (subtitle.isNotBlank()) Text(subtitle, color = c.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        AuraIconButton("close", "关闭", onDismiss,
                            if (closeFocus != null) Modifier.focusRequester(closeFocus) else Modifier)
                    }
                    content()
                }
            }
        }
    }
}
