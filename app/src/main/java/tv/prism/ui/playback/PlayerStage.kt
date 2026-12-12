package tv.prism.ui.playback

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Text
import tv.prism.library.Song
import tv.prism.lyrics.LyricStatus
import tv.prism.sources.MusicPlatform
import tv.prism.ui.widgets.AuraOrbit
import tv.prism.ui.widgets.AuraVisualTier
import tv.prism.ui.widgets.LocalAuraVisualTier
import tv.prism.ui.widgets.LocalPrismColors
import tv.prism.ui.widgets.pointerTapWithPress
import kotlin.math.PI
import kotlin.math.sin

@Composable
internal fun PlayerCoverAndIdentityStage(
    song: Song?,
    title: String,
    artistName: String?,
    qualityText: String,
    platform: MusicPlatform?,
    lyricPending: Boolean,
    lyricStatus: LyricStatus,
    centeredCover: Boolean,
    portraitStack: Boolean,
    compactLyricsHeader: Boolean,
    compactIdentity: Boolean,
    playing: Boolean,
    motion: Boolean,
    occluded: Boolean = false,
    stageWidth: Dp,
    stageHeight: Dp,
    stageTop: Dp,
    availStageHeight: Dp,
    effPadX: Dp,
    identityX: Dp,
    identityY: Dp,
    artSize: Dp,
    identityGap: Dp,
    lockupText: Dp,
    columnWidth: Dp,
    entranceProgress: () -> Float,
    onTogglePortraitCover: (() -> Unit)? = null,
) {
    val c = LocalPrismColors.current
    val tier = LocalAuraVisualTier.current
    val isLight = c.background.luminance() > .5f
    val quietCaption = remember(song?.title, lyricStatus, lyricPending) {
        if (lyricPending) null else resolveQuietLyricCaption(song, lyricStatus)
    }
    val quietBreathing = centeredCover && !lyricPending && quietCaption?.isQuietBreathing == true
    val auraAlpha by animateFloatAsState(
        if (quietBreathing) 1f else 0f,
        tween(if (motion) 560 else 0, easing = FastOutSlowInEasing),
        label = "standard quiet aura",
    )
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val breathPhase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(quietBreathing, playing, motion, tier, lifecycle) {
        if (!quietBreathing || !playing || !motion || tier == AuraVisualTier.Lite) return@LaunchedEffect
        val stepNanos = 1_000_000_000L / 24L
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var start = 0L
            var last = 0L
            while (true) {
                withFrameNanos { now ->
                    if (start == 0L) start = now
                    if (last == 0L || now - last >= stepNanos) {
                        last = now
                        breathPhase.floatValue = ((now - start) / 1_000_000_000f) * (2f * PI.toFloat() / 7.8f)
                    }
                }
            }
        }
    }

    val textSettleProgress: () -> Float = {
        val s = ((entranceProgress() - .54f) / .46f).coerceIn(0f, 1f)
        s * s * (3f - 2f * s)
    }
    val textAlpha: () -> Float = {
        (textSettleProgress() * 1.18f).coerceIn(0f, 1f)
    }
    val identityTextMotion = Modifier.graphicsLayer {
        val s = textSettleProgress()
        translationY = 10.dp.toPx() * (1f - s)
    }
    val occludedSemantics = if (occluded) Modifier.clearAndSetSemantics {} else Modifier
    val currentToggleCover by rememberUpdatedState(onTogglePortraitCover)

    // 1) Ultra-narrow portrait window WITH lyrics: compact horizontal track header above full-width RollingLyrics.
    if (compactLyricsHeader) {
        Row(
            Modifier.offset { IntOffset(effPadX.roundToPx(), stageTop.roundToPx()) }
                .fillMaxWidth()
                .padding(end = effPadX * 2)
                .height(54.dp)
                .then(
                    if (onTogglePortraitCover != null) {
                        Modifier.clip(RoundedCornerShape(12.dp))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = "封面"
                                onClick { currentToggleCover?.invoke(); true }
                            }
                            .pointerTapWithPress { currentToggleCover?.invoke() }
                    } else Modifier
                )
                .then(identityTextMotion)
                .then(occludedSemantics),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CoverPlate(song, Modifier.size(48.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, color = c.foreground, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val sub = listOfNotNull(artistName, qualityText.takeIf(String::isNotBlank)).joinToString(" · ")
                if (sub.isNotBlank()) {
                    Text(sub, color = c.muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (onTogglePortraitCover != null) {
                Box(
                    Modifier.clip(RoundedCornerShape(999.dp))
                        .background(c.panel.copy(alpha = .75f))
                        .border(0.75.dp, c.line.copy(alpha = .7f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("封面", color = c.muted, fontSize = 11.sp, maxLines = 1)
                }
            }
        }
        return
    }

    // 2) Narrow portrait / split-screen WITHOUT lyrics (or toggled to big cover view): vertical centerpiece stack.
    if (portraitStack && centeredCover) {
        Box(
            Modifier.offset { IntOffset(0, stageTop.roundToPx()) }
                .fillMaxWidth()
                .height(availStageHeight)
                .padding(horizontal = effPadX)
                .then(occludedSemantics),
            contentAlignment = Alignment.Center,
        ) {
            if (auraAlpha > 0.01f) {
                QuietBreathingAura(
                    song = song,
                    active = playing,
                    intensity = auraAlpha * .82f,
                    modifier = Modifier.size(artSize * 1.85f),
                )
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                CoverPlate(
                    song,
                    Modifier.size(artSize)
                        .then(if (onTogglePortraitCover != null) Modifier.pointerTapWithPress { currentToggleCover?.invoke() } else Modifier)
                        .graphicsLayer {
                            val pulse = if (quietBreathing && playing && motion && tier != AuraVisualTier.Lite) {
                                1f + .014f * sin(breathPhase.floatValue) * auraAlpha
                            } else 1f
                            scaleX = pulse
                            scaleY = pulse
                        },
                )
                Spacer(Modifier.height(10.dp))
                IdentityText(
                    title = title,
                    artistName = artistName,
                    stream = qualityText,
                    platform = platform,
                    status = if (onTogglePortraitCover != null || lyricPending) "" else lyricStatus.message,
                    stacked = true,
                    textAlpha = textAlpha,
                    quietCaption = if (onTogglePortraitCover != null) null else quietCaption,
                    playing = playing,
                    compact = true,
                    centeredAlign = true,
                )
                if (onTogglePortraitCover != null) {
                    Spacer(Modifier.height(10.dp))
                    Box(
                        Modifier.clip(RoundedCornerShape(999.dp))
                            .background(c.panel.copy(alpha = .78f))
                            .border(0.75.dp, c.accent.copy(alpha = .38f), RoundedCornerShape(999.dp))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = "查看歌词"
                                onClick { currentToggleCover?.invoke(); true }
                            }
                            .pointerTapWithPress { currentToggleCover?.invoke() }
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        Text("查看歌词", color = c.accent, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                    }
                }
            }
        }
        return
    }

    // 3) Standard landscape TV / tablet / wide car layout.
    val sleeveMotion = Modifier.graphicsLayer {
        val e = entranceProgress()
        val appear = (e / .34f).coerceIn(0f, 1f)
        val settle = ((e - .22f) / .58f).coerceIn(0f, 1f)
        val eased = settle * settle * (3f - 2f * settle)
        translationX = (stageWidth / 2 - (identityX + artSize / 2)).toPx() * (1f - eased)
        translationY = (stageHeight / 2 - (identityY + artSize / 2)).toPx() * (1f - eased)
        val pulse = if (quietBreathing && playing && motion && tier != AuraVisualTier.Lite) {
            1f + .014f * sin(breathPhase.floatValue) * auraAlpha
        } else 1f
        val s = (.94f + .06f * appear) * pulse
        scaleX = s
        scaleY = s
        alpha = appear
    }

    if (auraAlpha > 0.01f) {
        val haloExtent = artSize * 2.05f
        val haloOffsetX = identityX + artSize / 2 - haloExtent / 2
        val haloOffsetY = identityY + artSize / 2 - haloExtent / 2
        QuietBreathingAura(
            song = song,
            active = playing,
            intensity = auraAlpha * .88f,
            modifier = Modifier
                .offset { IntOffset(haloOffsetX.roundToPx(), haloOffsetY.roundToPx()) }
                .size(haloExtent),
        )
        val orbitExtent = artSize + 34.dp
        val orbitOffsetX = identityX - 17.dp
        val orbitOffsetY = identityY - 17.dp
        AuraOrbit(
            Modifier
                .offset { IntOffset(orbitOffsetX.roundToPx(), orbitOffsetY.roundToPx()) }
                .size(orbitExtent)
                .alpha(auraAlpha * (if (isLight) .32f else .46f)),
            active = playing && motion && tier != AuraVisualTier.Lite,
        )
    }

    Box(Modifier.offset { IntOffset(identityX.roundToPx(), identityY.roundToPx()) }.size(artSize).then(sleeveMotion).then(occludedSemantics)) {
        CoverPlate(song, Modifier.fillMaxSize())
    }
    if (centeredCover) {
        // Use the full available stage height rather than clipping to artSize so ultra-wide short
        // car displays (e.g. 960x300 dp) never truncate the bottom quality or lyric status pill.
        val boxHeight = maxOf(artSize, availStageHeight)
        val boxTop = (identityY + artSize / 2 - boxHeight / 2).coerceAtLeast(stageTop)
        Box(
            Modifier.offset { IntOffset((identityX + artSize + 40.dp).roundToPx(), boxTop.roundToPx()) }
                .width(lockupText)
                .heightIn(min = artSize, max = boxHeight)
                .then(identityTextMotion)
                .then(occludedSemantics),
            contentAlignment = Alignment.CenterStart,
        ) {
            IdentityText(
                title = title, artistName = artistName, stream = qualityText,
                platform = platform,
                status = if (lyricPending) "" else lyricStatus.message,
                stacked = true, textAlpha = textAlpha,
                quietCaption = quietCaption,
                playing = playing,
                compact = compactIdentity,
            )
        }
    } else {
        IdentityText(
            title = title, artistName = artistName, stream = qualityText,
            platform = platform, status = "", stacked = false, textAlpha = textAlpha,
            modifier = Modifier.offset { IntOffset(identityX.roundToPx(), (identityY + artSize + identityGap).roundToPx()) }
                .width(columnWidth)
                .then(identityTextMotion)
                .then(occludedSemantics),
        )
    }
}
